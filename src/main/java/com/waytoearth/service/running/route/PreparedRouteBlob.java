package com.waytoearth.service.running.route;

import java.util.List;

/**
 * 완료 트랜잭션 전에 만들어 둔 경로 blob (07 §8-1 최종 결정: 인코딩은 트랜잭션 전, INSERT는 트랜잭션 안).
 *
 * @param outcome 인코딩 결과. {@link Outcome#ENCODED}일 때만 data·decodedPoints가 있다.
 * @param data    RouteCodec 바이트 — 그대로 running_route_blob에 INSERT
 * @param decodedPoints data를 다시 디코딩한 점(저장 순서). 완료 응답·캐시를 blob 내용과 같게 만들 때 쓴다(rev-01).
 */
public record PreparedRouteBlob(Outcome outcome, byte[] data, List<RoutePointData> decodedPoints) {

    public enum Outcome {
        /** 인코딩·왕복 확인 성공 → blob을 쓴다 */
        ENCODED,
        /** 요청에 점이 없음(null·빈 목록) → blob을 안 쓴다(07 §8-3, 폴백 조회 + Phase 3 백필) */
        NO_POINTS,
        /** 인코딩 실패(5만 점 초과·정제 후 유효한 점 0개 등) → 경로 없이 완료 성공(07 §8-1, G5, §18 R3-1). 무효 점은 정제로 빼고 인코딩(R3-1b) */
        ENCODE_FAILED
    }

    public boolean hasBlob() {
        return outcome == Outcome.ENCODED;
    }

    public static PreparedRouteBlob noPoints() {
        return new PreparedRouteBlob(Outcome.NO_POINTS, null, null);
    }

    public static PreparedRouteBlob encodeFailed() {
        return new PreparedRouteBlob(Outcome.ENCODE_FAILED, null, null);
    }
}
