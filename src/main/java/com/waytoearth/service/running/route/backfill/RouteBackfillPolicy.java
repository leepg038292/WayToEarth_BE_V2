package com.waytoearth.service.running.route.backfill;

import com.waytoearth.service.running.route.RoutePointData;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 백필(06 §8.1 순서 2) 점 선택 규칙 — 순수 로직. 결정 장부 07 §17 BF1·BF1-r·BF2.
 *
 * <p>v1 running_route에는 완료 요청의 전체 경로와 러닝 중 update 샘플 점이 섞여 있다(07 F8). 완료 점은 완료 트랜잭션에서
 * {@code ended_at}을 정한 뒤 INSERT되므로 {@code created_at ≥ ended_at}(실측: 첫 완료 점 +1.6ms, 직전 update 샘플 −427ms). 그래서:
 * <ol>
 *   <li>{@code created_at ≥ ended_at}인 점 중 하나라도 {@code ended_at + 60초} 안에 있으면(= 완료 트랜잭션의 묶음이 있음)
 *       {@code created_at ≥ ended_at}인 점들만 = 완료 경로 (새 기록의 이중 쓰기와 같은 규칙)</li>
 *   <li>아니면 전부 — update 점만 있는 여정 기록(07 §15 L4), 완료 묶음 없이 E3 전 '늦은 update'만 있는 기록,
 *       ended_at이 없는 기록. 버리면 유실이므로 어긋나면 항상 이쪽으로 떨어진다.</li>
 * </ol>
 * 여유(margin)를 두지 않는다: 1초 여유는 완료 직전 update 샘플을 완료 점으로 잡아, 완료 점 없는 기록에서 마지막 샘플만
 * 남기고 경로를 버렸다(독립 검토 bf-01, 실데이터 12,911건에서 여유 구간에 샘플 존재).
 * 저장 순서(running_route.id)를 그대로 유지하고 같은 sequence 중복도 그대로 둔다(BF2 — 원본 변경 없음, 읽기가 안정 정렬).
 *
 * <p>한계(장부에 명시): created_at은 JVM 시간대, ended_at은 서울 고정. JVM이 UTC면 완료 점도 9시간 앞서 보여 2번으로 떨어진다
 * — 샘플이 섞일 뿐 유실은 없음. 완료 묶음이 있는 기록에서 E3 전 '완료 뒤 늦은 update' 점은 1번에 섞인다 →
 * {@link Selection#lateSuspects()}로 센다.
 */
public final class RouteBackfillPolicy {

    /** 완료 묶음 판정 창: 완료 트랜잭션의 점은 ended_at 직후 같은 flush에 들어간다. 이 창 밖의 점은 늦은 update로 의심. */
    static final long COMPLETE_WINDOW_SECONDS = 60;

    private RouteBackfillPolicy() {
    }

    public enum Rule { COMPLETE_POINTS, ALL_POINTS_FALLBACK, NO_POINTS }

    /** running_route 한 행 (id 순서로 들어온다고 가정). */
    public record StoredPoint(RoutePointData point, LocalDateTime createdAt) {
    }

    public record Selection(Rule rule, List<RoutePointData> points, int lateSuspects) {
    }

    /** @param endedAt null이면 완료 시각을 모르므로 전부(bf-05) */
    public static Selection select(List<StoredPoint> rowsInIdOrder, LocalDateTime endedAt) {
        if (rowsInIdOrder.isEmpty()) {
            return new Selection(Rule.NO_POINTS, List.of(), 0);
        }
        if (endedAt != null) {
            LocalDateTime windowEnd = endedAt.plusSeconds(COMPLETE_WINDOW_SECONDS);
            List<RoutePointData> complete = new ArrayList<>();
            boolean batchInWindow = false;
            int lateSuspects = 0;
            for (StoredPoint row : rowsInIdOrder) {
                if (!row.createdAt().isBefore(endedAt)) {
                    complete.add(row.point());
                    if (row.createdAt().isAfter(windowEnd)) {
                        lateSuspects++;
                    } else {
                        batchInWindow = true;
                    }
                }
            }
            if (batchInWindow) {
                return new Selection(Rule.COMPLETE_POINTS, complete, lateSuspects);
            }
        }
        List<RoutePointData> all = new ArrayList<>(rowsInIdOrder.size());
        for (StoredPoint row : rowsInIdOrder) {
            all.add(row.point());
        }
        return new Selection(Rule.ALL_POINTS_FALLBACK, all, 0);
    }
}
