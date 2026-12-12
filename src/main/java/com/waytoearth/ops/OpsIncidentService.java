package com.waytoearth.ops;

import com.waytoearth.entity.crew.CrewStatUpdateOutbox;
import com.waytoearth.entity.crew.CrewStatUpdateOutbox.OutboxStatus;
import com.waytoearth.exception.InvalidParameterException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * 누락(LOST) = 크루 통계 아웃박스에서 FAILED로 남은 항목.
 * 조건 from/to는 서버 시간 기준 아웃박스 등록 시각이며 to는 포함하지 않는다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OpsIncidentService {

    static final String TYPE_LOST = "LOST";
    private static final int MAX_IDS = 500;

    private final OpsIncidentRepository repository;

    @Transactional(readOnly = true)
    public OpsResponses.Affected affected(String type, String from, String to) {
        Range range = range(type, from, to);
        if (hasPending(range)) {
            return OpsResponses.Affected.unknown();
        }
        return OpsResponses.Affected.of(failedIds(range));
    }

    @Transactional(readOnly = true)
    public OpsResponses.Verify verify(String type, String from, String to) {
        Range range = range(type, from, to);
        if (hasPending(range)) {
            return OpsResponses.Verify.unknown();
        }
        return OpsResponses.Verify.of(failedIds(range).size());
    }

    @Transactional
    public OpsResponses.Recover recover(OpsRecoverRequest request) {
        if (request.conditions() == null) {
            throw new InvalidParameterException("conditions는 필수입니다.");
        }
        Range range = range(request.type(), request.conditions().from(), request.conditions().to());
        if (request.requestId() == null || request.requestId().isBlank()) {
            throw new InvalidParameterException("requestId는 필수입니다.");
        }
        if (request.dryRun() == null) {
            throw new InvalidParameterException("dryRun은 필수입니다.");
        }
        List<Long> ids = parseIds(request.ids());

        // 지금도 FAILED이고 조건 범위 안에 있는 것만 대상이다. 같은 요청이 다시 와도 이미 처리된 건은 빠진다.
        List<Long> targets = repository.lock(ids, OutboxStatus.FAILED, range.from(), range.to()).stream()
                .map(CrewStatUpdateOutbox::getId)
                .sorted()
                .toList();

        if (!request.dryRun() && !targets.isEmpty()) {
            repository.requeue(targets, OutboxStatus.FAILED, OutboxStatus.PENDING);
        }
        log.info("장애 복구 요청: requestId={}, dryRun={}, requested={}, targets={}",
                request.requestId(), request.dryRun(), ids.size(), targets);
        return OpsResponses.Recover.of(request.dryRun(), targets);
    }

    private boolean hasPending(Range range) {
        return !repository.findIds(OutboxStatus.PENDING, range.from(), range.to()).isEmpty();
    }

    private List<Long> failedIds(Range range) {
        return repository.findIds(OutboxStatus.FAILED, range.from(), range.to());
    }

    private Range range(String type, String from, String to) {
        if (!TYPE_LOST.equals(type)) {
            throw new InvalidParameterException("지원하지 않는 장애 유형입니다: " + type);
        }
        LocalDateTime start = parseTime("from", from);
        LocalDateTime end = parseTime("to", to);
        if (!start.isBefore(end)) {
            throw new InvalidParameterException("from은 to보다 앞서야 합니다.");
        }
        return new Range(start, end);
    }

    private LocalDateTime parseTime(String name, String value) {
        if (value == null || value.isBlank()) {
            throw new InvalidParameterException(name + "은 필수입니다.");
        }
        try {
            // 시간대가 붙어 오면 서버 시간으로 바꾼다.
            if (value.matches(".*(Z|[+-]\\d{2}:\\d{2})$")) {
                return OffsetDateTime.parse(value).atZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime();
            }
            return LocalDateTime.parse(value);
        } catch (DateTimeParseException e) {
            throw new InvalidParameterException(name + " 형식이 잘못됐습니다: " + value);
        }
    }

    private List<Long> parseIds(List<String> ids) {
        if (ids == null || ids.isEmpty() || ids.size() > MAX_IDS) {
            throw new InvalidParameterException("ids는 1개 이상 " + MAX_IDS + "개 이하여야 합니다.");
        }
        try {
            return ids.stream().map(Long::valueOf).distinct().toList();
        } catch (NumberFormatException e) {
            throw new InvalidParameterException("ids는 숫자 문자열이어야 합니다.");
        }
    }

    private record Range(LocalDateTime from, LocalDateTime to) {
    }
}
