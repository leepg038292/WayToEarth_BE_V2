package com.waytoearth.service.running.route;

import com.waytoearth.dto.request.running.RunningCompleteRequest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** v1 이중 쓰기 인코딩 단계: 어떤 입력에도 예외를 던지지 않고 결과만 나눈다 (07 §8-1, G5). */
class RouteBlobPreparerTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final RouteBlobPreparer preparer = new RouteBlobPreparer(registry);

    private static RunningCompleteRequest.RoutePoint pt(Integer seq, Double lat, Double lng) {
        return RunningCompleteRequest.RoutePoint.builder()
                .sequence(seq).latitude(lat).longitude(lng)
                .timestampSeconds(seq).accuracy(5.0).altitude(12.34).build();
    }

    private static RunningCompleteRequest req(List<RunningCompleteRequest.RoutePoint> pts) {
        return RunningCompleteRequest.builder().sessionId("s").routePoints(pts).build();
    }

    private double count(String outcome) {
        return registry.get("running.route.blob.prepare").tag("outcome", outcome).counter().count();
    }

    @Test
    void 점이_없으면_NO_POINTS() {
        assertThat(preparer.prepare(req(null)).outcome()).isEqualTo(PreparedRouteBlob.Outcome.NO_POINTS);
        assertThat(preparer.prepare(req(List.of())).outcome()).isEqualTo(PreparedRouteBlob.Outcome.NO_POINTS);
        assertThat(count("no_points")).isEqualTo(2);
    }

    @Test
    void 정상이면_인코딩과_왕복_디코딩_결과를_돌려준다() {
        // 요청 순서가 sequence 순서가 아니어도 저장은 요청 순서 그대로(정렬은 읽는 쪽, B11)
        var prepared = preparer.prepare(req(List.of(pt(2, 37.5665001, 126.978), pt(1, 37.5, 127.0))));
        assertThat(prepared.hasBlob()).isTrue();
        assertThat(RouteCodec.pointCount(prepared.data())).isEqualTo(2);
        assertThat(prepared.decodedPoints()).extracting(RoutePointData::sequence).containsExactly(2, 1);
        assertThat(prepared.decodedPoints().get(0).latitude()).isEqualTo(37.566500); // 6자리 반올림(L7)
        assertThat(count("encoded")).isEqualTo(1);
    }

    @Test
    void null_좌표나_sequence면_ENCODE_FAILED_예외없음() {
        assertThat(preparer.prepare(req(List.of(pt(1, null, 127.0)))).outcome())
                .isEqualTo(PreparedRouteBlob.Outcome.ENCODE_FAILED);
        assertThat(preparer.prepare(req(List.of(pt(null, 37.0, 127.0)))).outcome())
                .isEqualTo(PreparedRouteBlob.Outcome.ENCODE_FAILED);
        assertThat(count("encode_failed")).isEqualTo(2);
    }

    @Test
    void NaN이나_점수_상한_초과면_ENCODE_FAILED() {
        assertThat(preparer.prepare(req(List.of(pt(1, Double.NaN, 127.0)))).outcome())
                .isEqualTo(PreparedRouteBlob.Outcome.ENCODE_FAILED);
        List<RunningCompleteRequest.RoutePoint> many = new ArrayList<>();
        for (int i = 0; i <= RouteCodec.MAX_POINTS; i++) many.add(pt(i, 37.0, 127.0));
        var prepared = preparer.prepare(req(many));
        assertThat(prepared.outcome()).isEqualTo(PreparedRouteBlob.Outcome.ENCODE_FAILED);
        assertThat(prepared.data()).isNull();
    }
}
