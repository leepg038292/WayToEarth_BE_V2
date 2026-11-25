package com.waytoearth.service.running.route.backfill;

import com.waytoearth.service.running.route.RoutePointData;
import com.waytoearth.service.running.route.backfill.RouteBackfillPolicy.Rule;
import com.waytoearth.service.running.route.backfill.RouteBackfillPolicy.StoredPoint;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RouteBackfillPolicyTest {

    private static final LocalDateTime ENDED = LocalDateTime.of(2026, 11, 25, 10, 0, 0);

    private static StoredPoint p(int seq, LocalDateTime createdAt) {
        return new StoredPoint(new RoutePointData(seq, 37.5 + seq * 1e-4, 127.0, null, null, null, null, null), createdAt);
    }

    @Test
    void 완료_점이_있으면_완료_점만_저장_순서_그대로() {
        var rows = List.of(
                p(1, ENDED.minusMinutes(10)),   // update 샘플
                p(2, ENDED.minusMinutes(5)),    // update 샘플
                p(1, ENDED.plusNanos(300_000)), // 완료
                p(3, ENDED.plusNanos(400_000)), // 완료 (순서 섞여도 저장 순서 유지)
                p(2, ENDED.plusNanos(500_000)));
        var sel = RouteBackfillPolicy.select(rows, ENDED);
        assertThat(sel.rule()).isEqualTo(Rule.COMPLETE_POINTS);
        assertThat(sel.points()).extracting(RoutePointData::sequence).containsExactly(1, 3, 2);
        assertThat(sel.lateSuspects()).isZero();
    }

    @Test
    void 경계_ended_at과_같으면_포함_1마이크로초_앞은_제외() {
        var rows = List.of(p(1, ENDED.minusNanos(1_000)), p(2, ENDED));
        var sel = RouteBackfillPolicy.select(rows, ENDED);
        assertThat(sel.rule()).isEqualTo(Rule.COMPLETE_POINTS);
        assertThat(sel.points()).extracting(RoutePointData::sequence).containsExactly(2);
    }

    @Test
    void 완료_직전_샘플만_있는_여정은_전부_bf01() {
        // 1초 여유였다면 마지막 샘플 하나만 남고 앞의 경로를 버렸다
        var rows = List.of(p(1, ENDED.minusSeconds(3)), p(2, ENDED.minusSeconds(2)), p(3, ENDED.minusNanos(500_000_000)));
        var sel = RouteBackfillPolicy.select(rows, ENDED);
        assertThat(sel.rule()).isEqualTo(Rule.ALL_POINTS_FALLBACK);
        assertThat(sel.points()).hasSize(3);
    }

    @Test
    void 완료_묶음_없이_늦은_update만_있으면_전부_bf01() {
        var rows = List.of(p(1, ENDED.minusMinutes(5)), p(2, ENDED.minusMinutes(1)), p(3, ENDED.plusSeconds(120)));
        var sel = RouteBackfillPolicy.select(rows, ENDED);
        assertThat(sel.rule()).isEqualTo(Rule.ALL_POINTS_FALLBACK);
        assertThat(sel.points()).hasSize(3);
        assertThat(sel.lateSuspects()).isZero();
    }

    @Test
    void ended_at이_없으면_전부_bf05() {
        var rows = List.of(p(1, ENDED), p(2, ENDED));
        assertThat(RouteBackfillPolicy.select(rows, null).rule()).isEqualTo(Rule.ALL_POINTS_FALLBACK);
    }

    @Test
    void 완료_점이_없으면_전부_여정_기록_L4() {
        var rows = List.of(p(1, ENDED.minusMinutes(3)), p(2, ENDED.minusMinutes(2)));
        var sel = RouteBackfillPolicy.select(rows, ENDED);
        assertThat(sel.rule()).isEqualTo(Rule.ALL_POINTS_FALLBACK);
        assertThat(sel.points()).hasSize(2);
    }

    @Test
    void 같은_sequence_중복은_그대로_BF2() {
        var rows = List.of(p(1, ENDED), p(1, ENDED), p(2, ENDED));
        assertThat(RouteBackfillPolicy.select(rows, ENDED).points()).hasSize(3);
    }

    @Test
    void 완료_60초_뒤_점은_늦은_update_의심으로_센다() {
        var rows = List.of(p(1, ENDED), p(2, ENDED.plusSeconds(61)));
        var sel = RouteBackfillPolicy.select(rows, ENDED);
        assertThat(sel.points()).hasSize(2);
        assertThat(sel.lateSuspects()).isEqualTo(1);
    }

    @Test
    void 점이_없으면_NO_POINTS() {
        assertThat(RouteBackfillPolicy.select(List.of(), ENDED).rule()).isEqualTo(Rule.NO_POINTS);
    }
}
