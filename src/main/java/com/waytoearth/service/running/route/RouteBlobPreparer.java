package com.waytoearth.service.running.route;

import com.waytoearth.dto.request.running.RunningCompleteRequest;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * v1 이중 쓰기의 인코딩 단계. <b>트랜잭션 밖에서</b> 호출한다(컨트롤러) — 인코딩 시간이 DB 커넥션 점유에 들어가지 않게
 * (07 §8-1 판단 기준: 대규모 트래픽에서 완료 요청의 커넥션 점유 시간).
 *
 * <p>실패는 절대 던지지 않는다. v1 구버전 앱은 완료 실패 시 재시도 없이 기록을 지우므로(07 §15.1 L11)
 * blob 때문에 완료가 실패하면 안 된다 → 실패하면 {@link PreparedRouteBlob.Outcome#ENCODE_FAILED}로 blob만 건너뛰고
 * 경고 로그 + 카운터를 남긴다. 그 기록은 기존 테이블로 폴백 조회되고 Phase 3 백필 대상이 된다.
 *
 * <p>인코딩 직후 한 번 디코딩한다: ① 인코더 결함으로 깨진 바이트를 저장하지 않게 하는 왕복 확인 ② 완료 응답·캐시를
 * 나중에 blob에서 읽을 내용과 정확히 같게 만드는 재료(반올림·accuracy=null 포함, rev-01).
 *
 * <p>지표: {@code running_route_blob_prepare_total{outcome=encoded|no_points|encode_failed}}.
 */
@Slf4j
@Component
public class RouteBlobPreparer {

    private final Map<PreparedRouteBlob.Outcome, Counter> counters = new EnumMap<>(PreparedRouteBlob.Outcome.class);

    public RouteBlobPreparer(MeterRegistry meterRegistry) {
        for (PreparedRouteBlob.Outcome o : PreparedRouteBlob.Outcome.values()) {
            counters.put(o, Counter.builder("running.route.blob.prepare")
                    .description("완료 요청 경로의 blob 인코딩 결과(트랜잭션 전)")
                    .tag("outcome", o.name().toLowerCase())
                    .register(meterRegistry));
        }
    }

    public PreparedRouteBlob prepare(RunningCompleteRequest request) {
        List<RunningCompleteRequest.RoutePoint> points = request.getRoutePoints();
        if (points == null || points.isEmpty()) {
            counters.get(PreparedRouteBlob.Outcome.NO_POINTS).increment();
            return PreparedRouteBlob.noPoints();
        }
        try {
            List<RoutePointData> data = new ArrayList<>(points.size());
            for (RunningCompleteRequest.RoutePoint p : points) {
                // sequence·위경도가 null이면 언박싱 NPE → 아래 catch에서 ENCODE_FAILED (컨트롤러에 @Valid가 없어 null이 올 수 있음)
                data.add(new RoutePointData(
                        p.getSequence(),
                        p.getLatitude(),
                        p.getLongitude(),
                        p.getTimestampSeconds(),
                        p.getHeartRate(),
                        p.getPaceSeconds(),
                        p.getAltitude(),
                        p.getCumulativeDistanceMeters()
                ));
            }
            byte[] encoded = RouteCodec.encode(data);
            List<RoutePointData> decoded = RouteCodec.decode(encoded);
            counters.get(PreparedRouteBlob.Outcome.ENCODED).increment();
            return new PreparedRouteBlob(PreparedRouteBlob.Outcome.ENCODED, encoded, decoded);
        } catch (RuntimeException e) {
            // RouteCodecException(상한·NaN·범위) + NPE(null 필드). 완료는 계속 진행한다.
            counters.get(PreparedRouteBlob.Outcome.ENCODE_FAILED).increment();
            log.warn("경로 blob 인코딩 실패 — blob만 건너뛰고 완료 진행: sessionId={}, points={}, cause={}",
                    request.getSessionId(), points.size(), e.toString());
            return PreparedRouteBlob.encodeFailed();
        }
    }
}
