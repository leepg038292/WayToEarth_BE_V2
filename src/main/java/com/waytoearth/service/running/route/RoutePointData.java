package com.waytoearth.service.running.route;

/**
 * 경로 인코딩(RouteCodec)의 입력·출력 단위. JPA 엔티티와 분리된 순수 값이다.
 *
 * <p>accuracy(GPS 정확도)는 의도적으로 없다 — 앱의 노이즈 필터 용도이고 서버에서 읽는 곳이 없다
 * (설계 문서 06 §5.5, D3). 위도·경도만 필수이고 나머지는 점마다 null일 수 있다.
 */
public record RoutePointData(
        int sequence,
        double latitude,
        double longitude,
        Integer timestampSeconds,
        Integer heartRate,
        Integer paceSeconds,
        Double altitude,
        Integer cumulativeDistanceMeters
) {
}
