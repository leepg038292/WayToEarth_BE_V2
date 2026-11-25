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
 * blob 때문에 완료가 실패하면 안 된다 → 실패하면 {@link PreparedRouteBlob.Outcome#ENCODE_FAILED}로 경로 없이 완료하고
 * ERROR 로그 + 카운터를 남긴다. 06 §8.1 순서 3부터 blob이 유일한 저장처라 그 기록의 경로는 남지 않는다(07 §18 R3-1).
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
    /** 점 정제(07 §18 R3-1b): 뺀 점 수 — 위도·경도·sequence가 없거나 유한하지 않거나 지구 범위 밖 */
    private final Counter pointsDropped;
    /** 점 정제: 점은 남기고 null로 바꾼 고도 수 — 유한하지 않거나 코덱 상한(|고도×10| > 1e15) 초과 */
    private final Counter altitudeNulled;

    /** 코덱 scale()의 넘침 상한과 같은 값 — 고도는 ×10으로 담는다(RouteCodec.ALTITUDE_SCALE). */
    private static final double CODEC_ABS_LIMIT = 1e15;

    public RouteBlobPreparer(MeterRegistry meterRegistry) {
        pointsDropped = Counter.builder("running.route.blob.points.dropped")
                .description("완료 요청 경로에서 뺀 점 수(좌표·sequence 무효)").register(meterRegistry);
        altitudeNulled = Counter.builder("running.route.blob.field.nulled")
                .description("완료 요청 경로에서 null로 바꾼 부가 필드 수").tag("field", "altitude").register(meterRegistry);
        for (PreparedRouteBlob.Outcome o : PreparedRouteBlob.Outcome.values()) {
            counters.put(o, Counter.builder("running.route.blob.prepare")
                    .description("완료 요청 경로의 blob 인코딩 결과(트랜잭션 전)")
                    .tag("outcome", o.name().toLowerCase())
                    .register(meterRegistry));
        }
    }

    private static boolean validCoord(Double v, double bound) {
        return v != null && Double.isFinite(v) && v >= -bound && v <= bound;
    }

    public PreparedRouteBlob prepare(RunningCompleteRequest request) {
        List<RunningCompleteRequest.RoutePoint> points = request.getRoutePoints();
        if (points == null || points.isEmpty()) {
            counters.get(PreparedRouteBlob.Outcome.NO_POINTS).increment();
            return PreparedRouteBlob.noPoints();
        }
        try {
            // 점 정제 (07 §18 R3-1b, 06 §5.7 v2 값 규칙과 같은 기준): 이상한 점 하나 때문에 경로 전체를 버리지 않는다(검토 d7-01).
            //  - 위도·경도·sequence 없음 / 유한하지 않음 / 위도 −90~90·경도 −180~180 밖 → 그 점을 뺀다(경로의 뼈대)
            //  - 고도가 유한하지 않거나 코덱 상한 초과 → 점은 남기고 고도만 null
            //  - 나머지 Integer 필드(시각·심박·페이스·누적거리)는 NaN·넘침이 없어 그대로
            //  - 5만 점 초과는 그대로 코덱이 거부 → ENCODE_FAILED(다운샘플은 06 F11 후속)
            List<RoutePointData> data = new ArrayList<>(points.size());
            int dropped = 0, nulledAlt = 0;
            for (RunningCompleteRequest.RoutePoint p : points) {
                if (p == null || !validCoord(p.getLatitude(), 90) || !validCoord(p.getLongitude(), 180) || p.getSequence() == null) {
                    dropped++;
                    continue;
                }
                Double alt = p.getAltitude();
                if (alt != null && (!Double.isFinite(alt) || Math.abs(alt * RouteCodec.ALTITUDE_SCALE) > CODEC_ABS_LIMIT)) {
                    alt = null;
                    nulledAlt++;
                }
                data.add(new RoutePointData(
                        p.getSequence(),
                        p.getLatitude(),
                        p.getLongitude(),
                        p.getTimestampSeconds(),
                        p.getHeartRate(),
                        p.getPaceSeconds(),
                        alt,
                        p.getCumulativeDistanceMeters()
                ));
            }
            if (dropped > 0 || nulledAlt > 0) {
                pointsDropped.increment(dropped);
                altitudeNulled.increment(nulledAlt);
                log.warn("경로 점 정제: sessionId={}, points={}, dropped={}, altitudeNulled={}",
                        request.getSessionId(), points.size(), dropped, nulledAlt);
            }
            if (data.isEmpty()) {
                // 점은 왔는데 전부 무효 → 저장할 경로 없음. 유실이므로 ENCODE_FAILED로 센다.
                throw new RouteCodecException("유효한 점이 없음(전부 정제로 제외): " + points.size());
            }
            byte[] encoded = RouteCodec.encode(data);
            List<RoutePointData> decoded = RouteCodec.decode(encoded);
            counters.get(PreparedRouteBlob.Outcome.ENCODED).increment();
            return new PreparedRouteBlob(PreparedRouteBlob.Outcome.ENCODED, encoded, decoded);
        } catch (RuntimeException e) {
            // RouteCodecException(5만 점 초과·전부 무효) + 예상 못 한 런타임 예외. 완료는 계속 진행한다.
            counters.get(PreparedRouteBlob.Outcome.ENCODE_FAILED).increment();
            // blob이 유일한 저장처라(06 §8.1 순서 3) 실패 = 이 기록의 경로 유실 → ERROR (07 §18 결정 R3-1).
            log.error("경로 blob 인코딩 실패 — 경로 없이 완료 진행(경로 유실): sessionId={}, points={}, cause={}",
                    request.getSessionId(), points.size(), e.toString());
            return PreparedRouteBlob.encodeFailed();
        }
    }
}
