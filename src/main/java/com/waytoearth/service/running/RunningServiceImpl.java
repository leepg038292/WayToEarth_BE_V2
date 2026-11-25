package com.waytoearth.service.running;

import com.waytoearth.dto.request.running.*;
import com.waytoearth.dto.response.common.CursorPageResponse;
import com.waytoearth.dto.response.emblem.EmblemAwardResult;
import com.waytoearth.dto.response.running.RunningCompleteResponse;
import com.waytoearth.dto.response.running.RunningRecordSummaryResponse;
import com.waytoearth.dto.response.running.RunningStartResponse;
import com.waytoearth.entity.enums.RunningStatus;
import com.waytoearth.entity.enums.RunningType;
import com.waytoearth.entity.running.RunningRecord;
import com.waytoearth.entity.running.RunningRoute;
import com.waytoearth.entity.running.RunningRouteArchive;
import com.waytoearth.entity.user.User;
import com.waytoearth.event.RunningRouteArchiveRequestedEvent;
import com.waytoearth.event.RunningRouteArchiveRequestedEvent.PointSnapshot;
import com.waytoearth.service.running.route.PreparedRouteBlob;
import com.waytoearth.service.running.route.RouteBlobPreparer;
import com.waytoearth.service.running.route.RouteCodec;
import com.waytoearth.service.running.route.RouteCodecException;
import com.waytoearth.service.running.route.RoutePointData;
import com.waytoearth.exception.*;
import com.waytoearth.repository.running.RunningRecordRepository;
import com.waytoearth.repository.running.RunningRouteArchiveRepository;
import com.waytoearth.repository.running.RunningRouteBlobRepository;
import com.waytoearth.repository.running.RunningRouteRepository;
import com.waytoearth.repository.user.UserRepository;
import com.waytoearth.security.AuthenticatedUser;
import com.waytoearth.service.emblem.EmblemService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class RunningServiceImpl implements RunningService {

    private final RunningRecordRepository runningRecordRepository;
    private final RunningRouteRepository runningRouteRepository;
    private final RunningRouteArchiveRepository runningRouteArchiveRepository;
    private final RunningRouteBlobRepository runningRouteBlobRepository;
    private final UserRepository userRepository;
    private final EmblemService emblemService;  // 엠블럼 자동 지급
    private final com.waytoearth.service.crew.CrewStatisticsUpdater crewStatisticsUpdater;  // 크루 통계 반영 아웃박스 등록
    private final RedisTemplate<String, Object> redisTemplate;  // 완료된 러닝 상세 캐시 (write-through)
    private final ApplicationEventPublisher eventPublisher;  // 러닝 경로 아카이브 복제 등 부가 이벤트 발행
    private final RouteBlobPreparer routeBlobPreparer;  // 경로 blob 인코딩 (여정 경로용 — 컨트롤러는 트랜잭션 전에 직접 호출)
    private final RunningRouteBlobWriter runningRouteBlobWriter;  // blob 1행 persist (완료 트랜잭션 안)

    private static final String RUNNING_DETAIL_CACHE_KEY_PREFIX = "running:detail:";
    private static final Duration RUNNING_DETAIL_CACHE_TTL = Duration.ofDays(60);

    /**
     * 캐시 히트 시 DB를 아예 안 타고 소유자 검증까지 끝내야 하므로, 응답과 함께 소유자 userId를 같이 저장.
     */
    private record RunningDetailCacheEntry(Long userId, RunningCompleteResponse response) {}

    /**
     * 완료된 러닝의 경로 데이터는 이후 절대 수정되지 않으므로(수정 API 없음) 캐시 무효화가 필요 없음.
     * 실패해도 DB가 source of truth이므로 예외를 삼켜 응답 흐름을 막지 않음.
     */
    private void cacheRunningDetail(Long recordId, Long userId, RunningCompleteResponse response) {
        try {
            redisTemplate.opsForValue().set(
                    RUNNING_DETAIL_CACHE_KEY_PREFIX + recordId,
                    new RunningDetailCacheEntry(userId, response),
                    RUNNING_DETAIL_CACHE_TTL
            );
        } catch (Exception e) {
            log.warn("러닝 상세 캐시 적재 실패 (DB는 정상 저장됨): recordId={}", recordId, e);
        }
    }

    private RunningDetailCacheEntry getCachedRunningDetail(Long recordId) {
        try {
            Object cached = redisTemplate.opsForValue().get(RUNNING_DETAIL_CACHE_KEY_PREFIX + recordId);
            return cached instanceof RunningDetailCacheEntry entry ? entry : null;
        } catch (Exception e) {
            log.warn("러닝 상세 캐시 조회 실패, DB로 폴백: recordId={}", recordId, e);
            return null;
        }
    }

    @Override
    public RunningStartResponse startRunning(AuthenticatedUser authUser, RunningStartRequest request) {
        User runner = userRepository.findById(authUser.getUserId())
                .orElseThrow(() -> new UserNotFoundException(authUser.getUserId()));

        RunningRecord record = RunningRecord.builder()
                .sessionId(request.getSessionId())
                .user(runner)
                .runningType(request.getRunningType() != null ? request.getRunningType() : RunningType.SINGLE)
                .status(RunningStatus.RUNNING)
                .startedAt(LocalDateTime.now(ZoneId.of("Asia/Seoul")))
                .isCompleted(false)
                .build();

        runningRecordRepository.save(record);
        return new RunningStartResponse(record.getSessionId(), record.getStartedAt());
    }

    @Override
    public void updateRunning(AuthenticatedUser authUser, RunningUpdateRequest request) {
        if (request.getSessionId() == null || request.getSessionId().isBlank()) {
            throw new InvalidParameterException("sessionId는 필수입니다.");
        }

        // E3: 행 잠금으로 읽는다. 잠금 없이 읽으면 완료 커밋 전 스냅샷(미완료·RUNNING)을 들고 있다가
        // 완료 뒤에 엔티티 전 컬럼을 덮어써 완료를 지웠다(카드 D4). 잠금은 같은 기록의 동시 update끼리의
        // 데드락(좌표 INSERT의 부모 S락 → 기록 UPDATE X락)도 줄 세워 없앤다.
        RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())
                .orElseThrow(() -> new RunningSessionNotFoundException("세션을 찾을 수 없습니다."));

        if (!record.getUser().getId().equals(authUser.getUserId())) {
            throw new UnauthorizedAccessException("해당 세션에 대한 권한이 없습니다.");
        }

        if (ignoreIfCompleted(record, "update")) {
            return;
        }

        record.setDistance(BigDecimal.valueOf(request.getDistanceMeters() / 1000.0));
        record.setDuration(request.getDurationSeconds());
        record.setAveragePaceSeconds(request.getAveragePaceSeconds());
        record.setCalories(request.getCalories());

        if (request.getCurrentPoint() != null) {
            record.addRoutePoint(
                    request.getCurrentPoint().getLatitude(),
                    request.getCurrentPoint().getLongitude(),
                    request.getCurrentPoint().getSequence()
            );
        }

        runningRecordRepository.save(record);
    }

    @Override
    public void pauseRunning(AuthenticatedUser authUser, RunningPauseResumeRequest request) {
        if (request.getSessionId() == null || request.getSessionId().isBlank()) {
            throw new InvalidParameterException("sessionId는 필수입니다.");
        }

        RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())
                .orElseThrow(() -> new RunningSessionNotFoundException("세션을 찾을 수 없습니다."));

        if (!record.getUser().getId().equals(authUser.getUserId())) {
            throw new UnauthorizedAccessException("해당 세션에 대한 권한이 없습니다.");
        }

        if (ignoreIfCompleted(record, "pause")) {
            return;
        }

        record.setStatus(RunningStatus.PAUSED);
        runningRecordRepository.save(record);
    }

    @Override
    public void resumeRunning(AuthenticatedUser authUser, RunningPauseResumeRequest request) {
        if (request.getSessionId() == null || request.getSessionId().isBlank()) {
            throw new InvalidParameterException("sessionId는 필수입니다.");
        }

        RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())
                .orElseThrow(() -> new RunningSessionNotFoundException("세션을 찾을 수 없습니다."));

        if (!record.getUser().getId().equals(authUser.getUserId())) {
            throw new UnauthorizedAccessException("해당 세션에 대한 권한이 없습니다.");
        }

        if (ignoreIfCompleted(record, "resume")) {
            return;
        }

        record.setStatus(RunningStatus.RUNNING);
        runningRecordRepository.save(record);
    }

    /**
     * E3·E4: 완료된 기록에 뒤늦게 온 update·pause·resume은 아무것도 바꾸지 않고 정상 응답(200)으로 끝낸다.
     * 앱은 이 응답을 쓰지 않는다(폰 pause·resume은 에러를 삼키고, 워치 update는 응답을 안 기다림) — 409를 돌려도 받는 쪽이 없다.
     * 호출 전에 행 잠금으로 읽었어야 완료 커밋 이후의 상태를 본다.
     */
    private boolean ignoreIfCompleted(RunningRecord record, String action) {
        if (Boolean.TRUE.equals(record.getIsCompleted())) {
            log.info("완료된 세션의 {} 요청 무시: sessionId={}, recordId={}", action, record.getSessionId(), record.getId());
            return true;
        }
        return false;
    }

    /**
     * 러닝 완료
     *
     * 캐시 무효화: 러닝 완료 시 사용자의 통계가 업데이트되므로 캐시 삭제
     * - userInfo: 총 거리, 러닝 횟수 변경
     * - userSummary: 통계 정보 변경
     */
    @Override
    @CacheEvict(value = {"userInfo", "userSummary"}, key = "#authUser.userId")
    public RunningCompleteResponse completeRunning(AuthenticatedUser authUser, RunningCompleteRequest request) {
        // 여정 진행 경로(JourneyServiceImpl)만 여기로 온다 — 그 요청은 routePoints가 없어 prepare가 즉시 NO_POINTS.
        // 점이 있는 요청이 이 경로로 오면 인코딩이 트랜잭션 안에서 일어나지만 결과(blob 저장)는 같다.
        return doCompleteRunning(authUser, request, routeBlobPreparer.prepare(request));
    }

    @Override
    @CacheEvict(value = {"userInfo", "userSummary"}, key = "#authUser.userId")
    public RunningCompleteResponse completeRunning(AuthenticatedUser authUser, RunningCompleteRequest request,
                                                   PreparedRouteBlob preparedRoute) {
        return doCompleteRunning(authUser, request, preparedRoute);
    }

    private RunningCompleteResponse doCompleteRunning(AuthenticatedUser authUser, RunningCompleteRequest request,
                                                      PreparedRouteBlob preparedRoute) {
        if (request.getSessionId() == null || request.getSessionId().isBlank()) {
            throw new InvalidParameterException("sessionId는 필수입니다.");
        }

        RunningRecord record = runningRecordRepository.findBySessionIdWithLock(request.getSessionId())
                .orElseThrow(() -> new RunningSessionNotFoundException("세션을 찾을 수 없습니다."));

        if (!record.getUser().getId().equals(authUser.getUserId())) {
            throw new UnauthorizedAccessException("해당 세션에 대한 권한이 없습니다.");
        }

        // 멱등: 이미 완료된 세션이면 부수효과(통계·크루·경로·엠블럼·아카이브) 없이 첫 완료 결과를 그대로 돌려준다.
        // 재시도·응답 유실 후 재전송·이중 탭으로 같은 완료가 여러 번 와도 한 번만 반영 (설계 06 §2 E1, 원칙 P3).
        // 행 잠금(findBySessionIdWithLock)이 동시 요청을 줄 세우므로, 뒤에 온 요청은 앞 요청 커밋 후의 완료 상태를 본다.
        // 반복 요청의 본문이 달라도 첫 완료 값을 유지한다(sessionId = 멱등 키).
        if (Boolean.TRUE.equals(record.getIsCompleted())) {
            log.info("이미 완료된 세션의 완료 요청 — 첫 결과 반환: sessionId={}, recordId={}", request.getSessionId(), record.getId());
            RunningDetailCacheEntry cached = getCachedRunningDetail(record.getId());
            if (cached != null && authUser.getUserId().equals(cached.userId())) {
                return cached.response();   // 첫 응답과 동일(엠블럼 지급 결과 포함)
            }
            // 캐시가 없으면 저장된 기록으로 재구성 — 이번 호출에서 새로 지급한 엠블럼은 없음.
            // 경로는 상세 조회와 같은 순서(blob → archive → route)로: 캐시를 커밋 후에 쓰게 되면서(loss-07) 첫 완료 커밋 직후
            // 캐시 쓰기 전에 재전송이 오면 여기로 온다 — getRoutes()(update 샘플 섞임)로 만들면 첫 응답과 점이 달라진다.
            return buildCompleteResponse(record, new EmblemAwardResult(0, List.of()), resolveRoutePoints(record.getId()));
        }

        BigDecimal distanceKm = BigDecimal.valueOf(request.getDistanceMeters() / 1000.0);

        // 사용자 행 X잠금을 기록 저장보다 먼저 잡는다 (E10).
        // 기록을 먼저 저장하면 FK 검사로 users 행에 S잠금이 걸리고, 같은 사용자의 다른 완료도 S를 쥔 채
        // 둘 다 X로 올리려다 데드락 → 한쪽 500·기록 유실 (D5-20261125-003744: 동시 완료 20건 중 4건).
        // X를 먼저 잡으면 같은 사용자의 완료끼리는 줄을 선다.
        userRepository.updateRunningStatsAtomic(authUser.getUserId(), distanceKm);

        record.complete(
                distanceKm,
                request.getDurationSeconds(),
                request.getAveragePaceSeconds(),
                request.getCalories(),
                request.getAverageHeartRate(),
                request.getMaxHeartRate(),
                LocalDateTime.now(ZoneId.of("Asia/Seoul"))
        );

        if (request.getRoutePoints() != null) {
            request.getRoutePoints().forEach(p ->
                    record.addRoutePoint(
                            p.getLatitude(),
                            p.getLongitude(),
                            p.getSequence(),
                            p.getTimestampSeconds(),
                            p.getHeartRate(),
                            p.getPaceSeconds(),
                            p.getAltitude(),
                            p.getAccuracy(),
                            p.getCumulativeDistanceMeters()
                    )
            );
        }

        RunningRecord savedRecord = runningRecordRepository.save(record);

        // v1 이중 쓰기: running_route(N행)와 같은 트랜잭션에 blob 1행 (07 §8-1 최종 — 커밋 후 비동기는 조용한 누락이 생겨 기각).
        // 인코딩은 이미 트랜잭션 전에 끝났다. 인코딩 실패·점 없음이면 blob만 없음 → 조회는 archive/route로 폴백.
        if (preparedRoute.hasBlob()) {
            runningRouteBlobWriter.write(savedRecord, preparedRoute.data());
        }
        runningRecordRepository.flush();

        User user = record.getUser();

        // 크루 통계 반영은 아웃박스에 등록만 하고 실제 반영은 트랜잭션 밖(AFTER_COMMIT)에서 처리.
        // 등록(INSERT)만 하는 거라 경합이 없어 핵심 트랜잭션 안에 있어도 안전함.
        try {
            crewStatisticsUpdater.enqueueCrewStatisticsUpdate(
                    user.getId(),
                    distanceKm.doubleValue(),
                    request.getDurationSeconds()
            );
        } catch (Exception e) {
            // 아웃박스 등록 자체가 실패해도 로깅만 하고 러닝 완료는 유지
            log.error("크루 통계 반영 요청 등록 실패: userId={}, error={}",
                    user.getId(), e.getMessage());
        }

        var awardResult = emblemService.scanAndAward(user.getId(), "DISTANCE");

        // 응답(=60일 캐시)의 경로: blob을 썼으면 blob 내용(디코딩한 요청 점, sequence 정렬) — 캐시 히트든 미스(blob 조회)든
        // 같은 점이 나오게 (검토 rev-01). getRoutes()에는 러닝 중 update 샘플 점이 섞여 있다(07 §8-3 F8).
        // blob이 없으면 기존대로 running_route 기준(캐시 만료 후 폴백 조회와 같은 원본).
        RunningCompleteResponse response = preparedRoute.hasBlob()
                ? buildCompleteResponse(savedRecord, awardResult, toSortedResponsePoints(preparedRoute.decodedPoints()))
                : buildCompleteResponse(savedRecord, awardResult);

        // 캐시는 커밋 후에 쓴다 (유실 검토 loss-07). 트랜잭션 안에서 쓰면 커밋이 실패해도 Redis에만 60일 남는다.
        // 여정 경로처럼 바깥 트랜잭션에 참여한 경우엔 바깥 커밋 뒤에 실행된다.
        Long recordId = savedRecord.getId();
        Long ownerId = user.getId();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cacheRunningDetail(recordId, ownerId, response);
                }
            });
        } else {
            cacheRunningDetail(recordId, ownerId, response);
        }

        // 좌표를 running_route_archive에 복제 요청 (AFTER_COMMIT + @Async로 처리, 실패해도 running_route로 폴백됨)
        eventPublisher.publishEvent(new RunningRouteArchiveRequestedEvent(
                savedRecord.getId(),
                toPointSnapshots(savedRecord.getRoutes())
        ));

        return response;
    }

    private RunningCompleteResponse buildCompleteResponse(RunningRecord savedRecord, EmblemAwardResult awardResult) {
        return buildCompleteResponse(savedRecord, awardResult, savedRecord.getRoutes().stream()
                .map(rt -> RunningCompleteResponse.RoutePoint.builder()
                        .latitude(rt.getLatitude())
                        .longitude(rt.getLongitude())
                        .sequence(rt.getSequence())
                        .timestampSeconds(rt.getTimestampSeconds())
                        .heartRate(rt.getHeartRate())
                        .paceSeconds(rt.getPaceSeconds())
                        .altitude(rt.getAltitude())
                        .accuracy(rt.getAccuracy())
                        .cumulativeDistanceMeters(rt.getCumulativeDistanceMeters())
                        .build()
                )
                .collect(Collectors.toList()));
    }

    private RunningCompleteResponse buildCompleteResponse(RunningRecord savedRecord, EmblemAwardResult awardResult,
                                                          List<RunningCompleteResponse.RoutePoint> routePoints) {
        return RunningCompleteResponse.builder()
                .runningRecordId(savedRecord.getId())
                .title(savedRecord.getTitle())
                .totalDistanceKm(savedRecord.getDistance() != null ? savedRecord.getDistance().doubleValue() : 0.0)
                .averagePace(formatPace(savedRecord.getAveragePaceSeconds()))
                .durationSeconds(savedRecord.getDuration())
                .calories(savedRecord.getCalories())
                .averageHeartRate(savedRecord.getAverageHeartRate())
                .maxHeartRate(savedRecord.getMaxHeartRate())
                .startedAt(savedRecord.getStartedAt() != null ? savedRecord.getStartedAt().toString() : null)
                .endedAt(savedRecord.getEndedAt() != null ? savedRecord.getEndedAt().toString() : null)
                .routePoints(routePoints)
                .routePointsCount(routePoints.size())
                .emblemAwardResult(awardResult)
                .runningType(savedRecord.getRunningType().name())
                .build();
    }

    private List<PointSnapshot> toPointSnapshots(List<RunningRoute> routes) {
        LocalDateTime now = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
        return routes.stream()
                .map(rt -> new PointSnapshot(
                        rt.getSequence(),
                        rt.getLatitude(),
                        rt.getLongitude(),
                        rt.getTimestampSeconds(),
                        rt.getHeartRate(),
                        rt.getPaceSeconds(),
                        rt.getAltitude(),
                        rt.getAccuracy(),
                        rt.getCumulativeDistanceMeters(),
                        now,
                        now
                ))
                .collect(Collectors.toList());
    }

    @Override
    public void updateTitle(AuthenticatedUser authUser, Long recordId, RunningTitleUpdateRequest request) {
        RunningRecord record = runningRecordRepository.findById(recordId)
                .orElseThrow(() -> new RunningRecordNotFoundException(recordId));

        if (!record.getUser().getId().equals(authUser.getUserId())) {
            throw new UnauthorizedAccessException("해당 기록에 대한 권한이 없습니다.");
        }

        record.setTitle(request.getTitle());
        runningRecordRepository.save(record);
    }

    @Override
    @Transactional(readOnly = true)
    public RunningCompleteResponse getDetail(AuthenticatedUser authUser, Long recordId) {
        RunningDetailCacheEntry cached = getCachedRunningDetail(recordId);
        if (cached != null) {
            if (!cached.userId().equals(authUser.getUserId())) {
                throw new UnauthorizedAccessException("해당 기록에 대한 권한이 없습니다.");
            }
            return cached.response();
        }

        RunningRecord r = runningRecordRepository.findById(recordId)
                .orElseThrow(() -> new RunningRecordNotFoundException(recordId));

        if (!r.getUser().getId().equals(authUser.getUserId())) {
            throw new UnauthorizedAccessException("해당 기록에 대한 권한이 없습니다.");
        }

        List<RunningCompleteResponse.RoutePoint> routePoints = resolveRoutePoints(recordId);

        RunningCompleteResponse response = RunningCompleteResponse.builder()
                .runningRecordId(r.getId())
                .title(r.getTitle())
                .totalDistanceKm(r.getDistance() != null ? r.getDistance().doubleValue() : 0.0)
                .averagePace(formatPace(r.getAveragePaceSeconds()))
                .durationSeconds(r.getDuration())
                .calories(r.getCalories())
                .averageHeartRate(r.getAverageHeartRate())
                .maxHeartRate(r.getMaxHeartRate())
                .startedAt(r.getStartedAt() != null ? r.getStartedAt().toString() : null)
                .endedAt(r.getEndedAt() != null ? r.getEndedAt().toString() : null)
                .routePoints(routePoints)
                .routePointsCount(routePoints.size())
                .emblemAwardResult(null)
                .runningType(r.getRunningType().name())
                .build();

        cacheRunningDetail(r.getId(), r.getUser().getId(), response);

        return response;
    }

    /**
     * 조회 순서: running_route_blob(기록당 1행) → running_route_archive(복합키) → running_route (06 §5.8, 07 §5).
     * blob이 없으면(Phase 2 이중 쓰기 이전 기록) 아카이브로, 아카이브도 없으면(도입 이전이거나 비동기 복제 실패)
     * running_route로 내려간다. blob이 손상돼 디코딩이 실패해도 원본 테이블이 남아 있는 전환 기간에는
     * 500 대신 다음 단계로 내려가고 오류 로그를 남긴다(07 B6).
     */
    private List<RunningCompleteResponse.RoutePoint> resolveRoutePoints(Long recordId) {
        var blob = runningRouteBlobRepository.findDataByRunningRecordId(recordId);
        if (blob.isPresent()) {
            try {
                return toSortedResponsePoints(RouteCodec.decode(blob.get()));
            } catch (RouteCodecException e) {
                log.error("running_route_blob 디코딩 실패 — 아카이브/원본으로 폴백: runningRecordId={}", recordId, e);
            }
        }

        List<RunningRouteArchive> archived =
                runningRouteArchiveRepository.findById_RunningRecordIdOrderById_SequenceAsc(recordId);

        if (!archived.isEmpty()) {
            return archived.stream()
                    .map(a -> RunningCompleteResponse.RoutePoint.builder()
                            .latitude(a.getLatitude())
                            .longitude(a.getLongitude())
                            .sequence(a.getId().getSequence())
                            .timestampSeconds(a.getTimestampSeconds())
                            .heartRate(a.getHeartRate())
                            .paceSeconds(a.getPaceSeconds())
                            .altitude(a.getAltitude())
                            .accuracy(a.getAccuracy())
                            .cumulativeDistanceMeters(a.getCumulativeDistanceMeters())
                            .build())
                    .collect(Collectors.toList());
        }

        return runningRouteRepository.findByRunningRecord_IdOrderBySequenceAsc(recordId).stream()
                .map(rt -> RunningCompleteResponse.RoutePoint.builder()
                        .latitude(rt.getLatitude())
                        .longitude(rt.getLongitude())
                        .sequence(rt.getSequence())
                        .timestampSeconds(rt.getTimestampSeconds())
                        .heartRate(rt.getHeartRate())
                        .paceSeconds(rt.getPaceSeconds())
                        .altitude(rt.getAltitude())
                        .accuracy(rt.getAccuracy())
                        .cumulativeDistanceMeters(rt.getCumulativeDistanceMeters())
                        .build())
                .collect(Collectors.toList());
    }

    /** accuracy는 blob에 저장하지 않으므로 null(07 C11 — 서버·FE 모두 응답의 accuracy를 읽지 않음). */
    /**
     * blob 점 → 응답 점. archive·running_route는 sequence 정렬로 돌려준다 → blob도 같은 순서로(07 B11, 검토 지적 #7).
     * List.sort는 안정 정렬이라 같은 sequence(레거시 E6 중복)끼리는 저장 순서 유지.
     * 조회(blob 출처)와 완료 응답(rev-01)이 같은 함수를 써서 캐시 히트·미스의 점이 같다.
     */
    private static List<RunningCompleteResponse.RoutePoint> toSortedResponsePoints(List<RoutePointData> points) {
        List<RoutePointData> sorted = new java.util.ArrayList<>(points);
        sorted.sort(java.util.Comparator.comparingInt(RoutePointData::sequence));
        return sorted.stream()
                .map(RunningServiceImpl::toResponsePoint)
                .collect(Collectors.toList());
    }

    private static RunningCompleteResponse.RoutePoint toResponsePoint(RoutePointData p) {
        return RunningCompleteResponse.RoutePoint.builder()
                .latitude(p.latitude())
                .longitude(p.longitude())
                .sequence(p.sequence())
                .timestampSeconds(p.timestampSeconds())
                .heartRate(p.heartRate())
                .paceSeconds(p.paceSeconds())
                .altitude(p.altitude())
                .accuracy(null)
                .cumulativeDistanceMeters(p.cumulativeDistanceMeters())
                .build();
    }

    private String formatPace(Integer paceSeconds) {
        if (paceSeconds == null) return "00:00";
        int m = paceSeconds / 60;
        int s = paceSeconds % 60;
        return String.format("%02d:%02d", m, s);
    }

    @Transactional(readOnly = true)
    @Override
    public Page<RunningRecordSummaryResponse> getRecords(AuthenticatedUser authUser, Pageable pageable) {
        User user = userRepository.findById(authUser.getUserId())
                .orElseThrow(() -> new UserNotFoundException(authUser.getUserId()));

        Page<RunningRecord> pageResult = runningRecordRepository
                .findByUserAndIsCompletedTrueOrderByStartedAtDesc(user, pageable);

        return pageResult.map(r ->
                new RunningRecordSummaryResponse(
                        r.getId(),
                        r.getTitle(),
                        r.getDistance() != null ? r.getDistance().doubleValue() : 0.0,
                        r.getDuration() != null ? r.getDuration() : 0,
                        formatPace(r.getAveragePaceSeconds()),
                        r.getCalories() != null ? r.getCalories() : 0,
                        r.getStartedAt() != null ? r.getStartedAt().toString() : null,
                        r.getRunningType().name()
                )
        );
    }

    @Override
    public CursorPageResponse<RunningRecordSummaryResponse> getRecordsByCursor(
            AuthenticatedUser authUser, Long cursor, int size) {

        User user = userRepository.findById(authUser.getUserId())
                .orElseThrow(() -> new UserNotFoundException(authUser.getUserId()));

        // size + 1개 조회하여 hasNext 판단
        Pageable pageable = PageRequest.of(0, size + 1);
        List<RunningRecord> records;

        if (cursor == null) {
            // 첫 페이지: 최신 데이터부터
            records = runningRecordRepository.findTopNByUserOrderByIdDesc(user, pageable);
        } else {
            // 다음 페이지: cursor 이후 데이터
            records = runningRecordRepository.findNextPageByUserAndCursor(user, cursor, pageable);
        }

        // hasNext 판단
        boolean hasNext = records.size() > size;
        if (hasNext) {
            records = records.subList(0, size);
        }

        // nextCursor 계산
        Long nextCursor = hasNext && !records.isEmpty()
                ? records.get(records.size() - 1).getId()
                : null;

        // DTO 변환
        List<RunningRecordSummaryResponse> content = records.stream()
                .map(r -> new RunningRecordSummaryResponse(
                        r.getId(),
                        r.getTitle(),
                        r.getDistance() != null ? r.getDistance().doubleValue() : 0.0,
                        r.getDuration() != null ? r.getDuration() : 0,
                        formatPace(r.getAveragePaceSeconds()),
                        r.getCalories() != null ? r.getCalories() : 0,
                        r.getStartedAt() != null ? r.getStartedAt().toString() : null,
                        r.getRunningType().name()
                ))
                .collect(Collectors.toList());

        return CursorPageResponse.of(content, nextCursor, hasNext);
    }

}

