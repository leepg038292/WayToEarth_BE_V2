package com.waytoearth.service.running.route;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * 실제 러닝과 비슷한 형태의 가상 경로. 실제 GPS 기록은 저장소에 없어서 가정으로 만든다(문서에 [가정]으로 표기).
 * 가정: 1초 간격, 속도 2.6~3.4m/s(페이스 약 4:54~6:24/km), 진행 방향은 조금씩 바뀜,
 * GPS 오차 표준편차 3m(06 D4 근거의 3~8m 하단), 위경도는 폰이 주는 그대로 double(소수 7자리 이상),
 * 심박 140~175 무작위 보행, 고도 0.1m 미만 잡음이 섞인 완만한 변화, 누적 거리는 앱이 거른 정수 m.
 */
final class RouteFixtures {

    private RouteFixtures() {
    }

    static List<RoutePointData> realistic(int seconds, long seed) {
        return realistic(seconds, seed, 3.0, true);
    }

    /** @param gpsNoiseM GPS 오차 표준편차(m) — 크기 민감도 확인용. @param withHeart false면 심박 null(워치 없는 폰 러닝). */
    static List<RoutePointData> realistic(int seconds, long seed, double gpsNoiseM, boolean withHeart) {
        Random rnd = new Random(seed);
        double lat = 37.5665 + rnd.nextDouble() * 0.01;
        double lon = 126.9780 + rnd.nextDouble() * 0.01;
        double heading = rnd.nextDouble() * 2 * Math.PI;
        double speed = 3.0;
        double hr = 150;
        double alt = 30 + rnd.nextDouble() * 20;
        double cum = 0;
        List<RoutePointData> pts = new ArrayList<>(seconds);
        for (int i = 0; i < seconds; i++) {
            heading += rnd.nextGaussian() * 0.05;
            speed = Math.max(2.6, Math.min(3.4, speed + rnd.nextGaussian() * 0.05));
            lat += speed * Math.cos(heading) / 111_320.0;
            lon += speed * Math.sin(heading) / (111_320.0 * Math.cos(Math.toRadians(lat)));
            double noisyLat = lat + rnd.nextGaussian() * gpsNoiseM / 111_320.0;
            double noisyLon = lon + rnd.nextGaussian() * gpsNoiseM / (111_320.0 * Math.cos(Math.toRadians(lat)));
            hr = Math.max(140, Math.min(175, hr + rnd.nextGaussian()));
            alt += rnd.nextGaussian() * 0.3;
            cum += speed;
            pts.add(new RoutePointData(
                    i + 1,
                    noisyLat,
                    noisyLon,
                    i,
                    withHeart ? (int) Math.round(hr) : null,
                    (int) Math.round(1000 / speed),
                    alt + rnd.nextDouble() * 0.09,
                    (int) Math.floor(cum)));
        }
        return pts;
    }
}
