package com.waytoearth.service.journey;

import com.waytoearth.dto.request.journey.JourneyStartRequest;
import com.waytoearth.dto.request.journey.JourneyProgressUpdateRequest;
import com.waytoearth.dto.response.journey.JourneySummaryResponse;
import com.waytoearth.dto.response.journey.JourneyProgressResponse;
import com.waytoearth.dto.response.journey.JourneyCompletionEstimateResponse;
import com.waytoearth.dto.response.journey.JourneyRouteResponse;
import com.waytoearth.dto.response.journey.LandmarkSummaryResponse;
import com.waytoearth.entity.journey.JourneyEntity;
import com.waytoearth.entity.journey.UserJourneyProgressEntity;
import com.waytoearth.entity.user.User;
import com.waytoearth.repository.journey.JourneyRepository;
import com.waytoearth.repository.journey.JourneyRouteRepository;
import com.waytoearth.repository.journey.LandmarkRepository;
import com.waytoearth.repository.journey.StampRepository;
import com.waytoearth.repository.journey.UserJourneyProgressRepository;
import com.waytoearth.repository.user.UserRepository;
import com.waytoearth.service.running.RunningService;
import com.waytoearth.dto.request.running.RunningStartRequest;
import com.waytoearth.dto.request.running.RunningCompleteRequest;
import com.waytoearth.dto.response.running.RunningStartResponse;
import com.waytoearth.entity.enums.RunningType;
import com.waytoearth.entity.enums.JourneyCategory;
import com.waytoearth.entity.enums.JourneyProgressStatus;
import com.waytoearth.security.AuthenticatedUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
@Transactional(readOnly = true)
public class JourneyServiceImpl implements JourneyService {

    private final JourneyRepository journeyRepository;
    private final JourneyRouteRepository journeyRouteRepository;
    private final UserJourneyProgressRepository progressRepository;
    private final LandmarkRepository landmarkRepository;
    private final StampRepository stampRepository;
    private final UserRepository userRepository;
    private final RunningService runningService;

    @Override
    public List<JourneySummaryResponse> getActiveJourneys() {
        // QueryDSL로 최적화: 101개 쿼리 → 1개 쿼리
        return journeyRepository.findActiveJourneysWithStats();
    }

    @Override
    public List<JourneySummaryResponse> getJourneysByCategory(JourneyCategory category) {
        // QueryDSL로 최적화: N+1 문제 해결
        return journeyRepository.findJourneysByCategoryWithStats(category);
    }

    @Override
    public JourneyEntity getJourneyById(Long journeyId) {
        return journeyRepository.findActiveJourneyWithLandmarks(journeyId)
                .orElseThrow(() -> new IllegalArgumentException("활성화된 여행을 찾을 수 없습니다: " + journeyId));
    }

    @Override
    @Transactional
    public JourneyProgressResponse startJourney(JourneyStartRequest request) {
        User user = userRepository.findById(request.userId())
                .orElseThrow(() -> new IllegalArgumentException("사용자를 찾을 수 없습니다: " + request.userId()));

        JourneyEntity journey = journeyRepository.findById(request.journeyId())
                .orElseThrow(() -> new IllegalArgumentException("여행을 찾을 수 없습니다: " + request.journeyId()));

        if (!journey.getIsActive()) {
            throw new IllegalArgumentException("비활성화된 여행입니다: " + request.journeyId());
        }

        // 이미 진행 중인 여행이 있는지 확인
        Optional<UserJourneyProgressEntity> existingProgress =
                progressRepository.findByUserIdAndJourneyId(request.userId(), request.journeyId());

        if (existingProgress.isPresent()) {
            UserJourneyProgressEntity progress = existingProgress.get();
            if (progress.getStatus() == JourneyProgressStatus.COMPLETED) {
                throw new IllegalArgumentException("이미 완료된 여행입니다.");
            }

            // 기존 진행 상태 반환
            return buildProgressResponse(progress);
        }

        // 새로운 여행 진행 생성
        UserJourneyProgressEntity newProgress = UserJourneyProgressEntity.builder()
                .user(user)
                .journey(journey)
                .build();

        UserJourneyProgressEntity savedProgress = progressRepository.save(newProgress);

        // 러닝 레코드 시작 (Journey Running)
        String sessionId = "journey-" + savedProgress.getId() + "-" + System.currentTimeMillis();
        RunningStartRequest runningRequest = RunningStartRequest.builder()
                .sessionId(sessionId)
                .runningType(RunningType.JOURNEY)
                .build();

        AuthenticatedUser authUser = new AuthenticatedUser(user.getId(), user.getRole());
        RunningStartResponse runningResponse = runningService.startRunning(authUser, runningRequest);

        // sessionId 저장
        savedProgress.setSessionId(sessionId);
        savedProgress = progressRepository.save(savedProgress);

        log.info("새로운 여행 시작: userId={}, journeyId={}, progressId={}, sessionId={}",
                request.userId(), request.journeyId(), savedProgress.getId(), sessionId);

        return buildProgressResponse(savedProgress);
    }

    @Override
    @Transactional
    public JourneyProgressResponse updateProgress(Long progressId, JourneyProgressUpdateRequest request) {
        UserJourneyProgressEntity progress = progressRepository.findById(progressId)
                .orElseThrow(() -> new IllegalArgumentException("여행 진행을 찾을 수 없습니다: " + progressId));

        return updateProgressInternal(progress, request);
    }

    @Override
    @Transactional
    public JourneyProgressResponse updateProgressBySessionId(String sessionId, JourneyProgressUpdateRequest request) {
        UserJourneyProgressEntity progress = progressRepository.findBySessionIdWithJourney(sessionId)
                .orElseThrow(() -> new IllegalArgumentException("해당 세션의 여행 진행을 찾을 수 없습니다: " + sessionId));

        return updateProgressInternal(progress, request);
    }

    private JourneyProgressResponse updateProgressInternal(UserJourneyProgressEntity progress, JourneyProgressUpdateRequest request) {
        // E2: 같은 세션 재전송이면 부수효과 없이 현재 상태 반환 (완료 체크보다 먼저 — 이 세션으로 100% 달성한 경우 재전송도 200)
        if (progress.isAlreadyApplied(request.sessionId())) {
            log.info("여행 진행 재전송 무시: progressId={}, sessionId={}", progress.getId(), request.sessionId());
            return buildProgressResponse(progress);
        }
        if (progress.getStatus() == JourneyProgressStatus.COMPLETED) {
            throw new IllegalArgumentException("이미 완료된 여행입니다.");
        }

        // 진행률 업데이트
        progress.applySessionProgress(request.sessionId(), request.distanceKm());
        progress.setSessionId(request.sessionId());

        // 러닝 레코드 완료 처리
        // E7: 예외를 잡지 않는다. completeRunning은 같은 트랜잭션에 참여하므로, 예외가 나면 이미 rollback-only라
        // catch로 삼켜도 커밋 시점에 UnexpectedRollbackException(500)으로 여정까지 롤백됐다(카드 D3 실측).
        // 규칙(설계 06 §2 E7): 러닝 완료가 실패하면 여정 진행도 저장하지 않고 원래 예외의 상태(404/403 등)를 돌려준다.
        if (request.durationSeconds() != null && request.calories() != null) {
            RunningCompleteRequest runningCompleteRequest = RunningCompleteRequest.builder()
                    .sessionId(request.sessionId())
                    .distanceMeters((int) (request.distanceKm() * 1000)) // km -> meters
                    .durationSeconds(request.durationSeconds())
                    .averagePaceSeconds(request.averagePaceSeconds() != null ? request.averagePaceSeconds() : 0)
                    .calories(request.calories())
                    .build();

            AuthenticatedUser authUser = new AuthenticatedUser(progress.getUser().getId(), progress.getUser().getRole());
            runningService.completeRunning(authUser, runningCompleteRequest);

            log.info("러닝 레코드 완료: sessionId={}, 거리={}km, 시간={}초",
                    request.sessionId(), request.distanceKm(), request.durationSeconds());
        }

        UserJourneyProgressEntity updatedProgress = progressRepository.save(progress);

        log.info("여행 진행률 업데이트: progressId={}, journeyId={}, 추가거리={}km, 총거리={}km, 진행률={}%",
                updatedProgress.getId(), updatedProgress.getJourney().getId(), request.distanceKm(),
                updatedProgress.getCurrentDistanceKm(), updatedProgress.getProgressPercent());

        return buildProgressResponse(updatedProgress);
    }

    @Override
    public JourneyProgressResponse getProgress(Long progressId) {
        UserJourneyProgressEntity progress = progressRepository.findByIdWithJourney(progressId)
                .orElseThrow(() -> new IllegalArgumentException("여행 진행을 찾을 수 없습니다: " + progressId));

        return buildProgressResponse(progress);
    }

    @Override
    public List<JourneyProgressResponse> getUserJourneys(Long userId) {
        return progressRepository.findProgressResponsesByUserId(userId);
    }

    @Override
    public JourneyProgressResponse getUserJourneyProgress(Long userId, Long journeyId) {
        UserJourneyProgressEntity progress = progressRepository.findByUserIdAndJourneyIdWithJourney(userId, journeyId)
                .orElseThrow(() -> new IllegalArgumentException(
                    "해당 사용자의 여정 진행 정보를 찾을 수 없습니다. userId: " + userId + ", journeyId: " + journeyId));

        return buildProgressResponse(progress);
    }

    @Override
    public List<JourneySummaryResponse> searchJourneysByTitle(String keyword) {
        // QueryDSL로 최적화: N+1 문제 해결
        return journeyRepository.searchJourneysByTitleWithStats(keyword);
    }

    @Override
    public JourneyCompletionEstimateResponse calculateCompletionEstimate(Long journeyId, Integer runsPerWeek, Double averageDistancePerRun) {
        JourneyEntity journey = journeyRepository.findById(journeyId)
                .orElseThrow(() -> new IllegalArgumentException("여행을 찾을 수 없습니다: " + journeyId));

        return JourneyCompletionEstimateResponse.calculate(
                journey.getTotalDistanceKm(),
                runsPerWeek,
                averageDistancePerRun
        );
    }

    private JourneyProgressResponse buildProgressResponse(UserJourneyProgressEntity progress) {
        // 다음 랜드마크 조회
        LandmarkSummaryResponse nextLandmark = landmarkRepository
                .findNextLandmarkByDistance(progress.getJourney().getId(), progress.getCurrentDistanceKm())
                .map(LandmarkSummaryResponse::from)
                .orElse(null);

        // 수집된 스탬프 수
        Long collectedStamps = stampRepository.countStampsByProgressId(progress.getId());

        // 총 랜드마크 수
        Long totalLandmarks = landmarkRepository.countLandmarksByJourneyId(progress.getJourney().getId());

        // 함께 뛰는 러너 수 (진행 중 + 완료)
        Long runningTogether = progressRepository.countActiveOrCompletedRunnersByJourneyId(progress.getJourney().getId());

        return JourneyProgressResponse.from(
                progress,
                nextLandmark,
                collectedStamps.intValue(),
                totalLandmarks.intValue(),
                runningTogether
        );
    }

    @Override
    public Page<JourneyRouteResponse> getJourneyRoutes(Long journeyId, Pageable pageable) {
        // 여정 존재 확인
        if (!journeyRepository.existsById(journeyId)) {
            throw new IllegalArgumentException("여정을 찾을 수 없습니다: " + journeyId);
        }

        return journeyRouteRepository.findByJourneyIdWithPaging(journeyId, pageable)
                .map(JourneyRouteResponse::from);
    }

    @Override
    public List<JourneyRouteResponse> getJourneyRoutes(Long journeyId) {
        // 여정 존재 확인
        if (!journeyRepository.existsById(journeyId)) {
            throw new IllegalArgumentException("여정을 찾을 수 없습니다: " + journeyId);
        }

        return journeyRouteRepository.findByJourneyIdOrderBySequenceAsc(journeyId)
                .stream()
                .map(JourneyRouteResponse::from)
                .toList();
    }

    @Override
    public List<JourneyRouteResponse> getJourneyRoutesBySequenceRange(Long journeyId, Integer fromSequence, Integer toSequence) {
        // 여정 존재 확인
        if (!journeyRepository.existsById(journeyId)) {
            throw new IllegalArgumentException("여정을 찾을 수 없습니다: " + journeyId);
        }

        return journeyRouteRepository.findByJourneyIdAndSequenceRange(journeyId, fromSequence, toSequence)
                .stream()
                .map(JourneyRouteResponse::from)
                .toList();
    }

    @Override
    public Page<JourneyRouteResponse> getJourneyRoutesBySequenceRange(Long journeyId, Integer fromSequence, Integer toSequence, Pageable pageable) {
        // 여정 존재 확인
        if (!journeyRepository.existsById(journeyId)) {
            throw new IllegalArgumentException("여정을 찾을 수 없습니다: " + journeyId);
        }

        return journeyRouteRepository.findByJourneyIdAndSequenceRangeWithPaging(journeyId, fromSequence, toSequence, pageable)
                .map(JourneyRouteResponse::from);
    }

    @Override
    public JourneyRouteStatistics getJourneyRouteStatistics(Long journeyId) {
        // 여정 존재 확인
        if (!journeyRepository.existsById(journeyId)) {
            throw new IllegalArgumentException("여정을 찾을 수 없습니다: " + journeyId);
        }

        Long totalRoutePoints = journeyRouteRepository.countByJourneyId(journeyId);
        Integer maxSequence = journeyRouteRepository.findMaxSequenceByJourneyId(journeyId);
        Integer minSequence = journeyRouteRepository.findMinSequenceByJourneyId(journeyId);

        return new JourneyRouteStatistics(totalRoutePoints, maxSequence, minSequence);
    }
}