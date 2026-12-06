package com.waytoearth.service.running.route;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

/**
 * 크기·시간 실측 리포트(06 §9.3 "§5.5 크기를 실제 형태 데이터로 재확인", D4 1e5 vs 1e6).
 * 기본 시험 실행에서는 건너뛴다: ROUTE_SIZE_REPORT=1 ./gradlew test --tests '*RouteCodecSizeReport'
 * 결과: build/route-size-report.md (리포지토리 밖으로 복사해 보관)
 *
 * 형태 2개 [외부-FE a9410d0]:
 *  - phone: 위도·경도·sequence만(utils/api/running.ts:102-107 — `t`는 보내지만 서버 DTO에 없어 버려짐)
 *  - watch: 전 필드(lib/watchSync.ts:183-193), accuracy는 v1 형식에 저장 안 함
 * 간격 1초(useLiveRunTracker.ts:417 SINGLE timeInterval 1000).
 */
@EnabledIfEnvironmentVariable(named = "ROUTE_SIZE_REPORT", matches = "1")
class RouteCodecSizeReport {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void report() throws Exception {
        StringBuilder md = new StringBuilder();
        md.append("# RouteCodec 크기·시간 실측 (").append(LocalDateTime.now()).append(")\n\n");
        md.append("JDK ").append(System.getProperty("java.version")).append(", ")
                .append(System.getProperty("os.arch")).append(", 가상 경로 RouteFixtures(seed 고정)\n\n");

        int[] durations = {1800, 3600, 4 * 3600, 12 * 3600};
        md.append("## 1. 크기 (바이트) — 좌표 6자리, 압축 AUTO 기준 + 비교\n\n");
        md.append("| 형태 | 길이 | 점 | v1 JSON(현재 요청 본문의 routePoints) | JSON+gzip | blob 6자리 무압축 | blob 6자리 AUTO | blob 5자리 AUTO | blob 7자리 AUTO | AUTO 점당 B | AUTO가 deflate 사용 |\n");
        md.append("|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (String shape : List.of("phone", "watch")) {
            for (int sec : durations) {
                List<RoutePointData> pts = shape(shape, sec, 3.0, 42L);
                byte[] json = jsonOf(pts, shape);
                byte[] raw6 = RouteCodec.encode(pts, 6, RouteCodec.Compression.NEVER);
                byte[] auto6 = RouteCodec.encode(pts, 6, RouteCodec.Compression.AUTO);
                byte[] auto5 = RouteCodec.encode(pts, 5, RouteCodec.Compression.AUTO);
                byte[] auto7 = RouteCodec.encode(pts, 7, RouteCodec.Compression.AUTO);
                md.append(String.format("| %s | %s | %d | %,d | %,d | %,d | %,d | %,d | %,d | %.2f | %s |%n",
                        shape, label(sec), pts.size(), json.length, gzip(json).length, raw6.length, auto6.length,
                        auto5.length, auto7.length, auto6.length / (double) pts.size(), auto6.length < raw6.length ? "예" : "아니오"));
            }
        }

        md.append("\n## 2. GPS 오차 민감도 — watch 30분, 좌표 자릿수별 AUTO 크기\n\n");
        md.append("| GPS 오차 σ(m) | 5자리 | 6자리 | 7자리 | 6자리−5자리 | 6자리 점당 B |\n|---|---|---|---|---|---|\n");
        for (double noise : new double[]{0.0, 1.0, 3.0, 8.0}) {
            List<RoutePointData> pts = shape("watch", 1800, noise, 42L);
            int s5 = RouteCodec.encode(pts, 5, RouteCodec.Compression.AUTO).length;
            int s6 = RouteCodec.encode(pts, 6, RouteCodec.Compression.AUTO).length;
            int s7 = RouteCodec.encode(pts, 7, RouteCodec.Compression.AUTO).length;
            md.append(String.format("| %.0f | %,d | %,d | %,d | %+,d | %.2f |%n", noise, s5, s6, s7, s6 - s5, s6 / 1800.0));
        }

        md.append("\n## 3. 필드별 기여 — watch 30분, 6자리 무압축 (필드 하나씩 제거한 크기 차이)\n\n");
        List<RoutePointData> base = shape("watch", 1800, 3.0, 42L);
        int full = RouteCodec.encode(base, 6, RouteCodec.Compression.NEVER).length;
        md.append("| 제거한 필드 | 크기 | 그 필드 몫 | 점당 B |\n|---|---|---|---|\n");
        md.append(String.format("| (없음) | %,d | — | %.2f |%n", full, full / 1800.0));
        String[] names = {"timestampSeconds", "heartRate", "paceSeconds", "altitude", "cumulativeDistanceMeters"};
        for (int k = 0; k < names.length; k++) {
            List<RoutePointData> cut = new ArrayList<>();
            for (RoutePointData p : base) cut.add(drop(p, k));
            int s = RouteCodec.encode(cut, 6, RouteCodec.Compression.NEVER).length;
            md.append(String.format("| %s | %,d | %,d | %.2f |%n", names[k], s, full - s, (full - s) / 1800.0));
        }
        int latlonOnly = RouteCodec.encode(shape("phone", 1800, 3.0, 42L), 6, RouteCodec.Compression.NEVER).length;
        md.append(String.format("| (위경도만 = phone) | %,d | — | %.2f |%n", latlonOnly, latlonOnly / 1800.0));

        md.append("\n## 4. 시간 (대략값 — JMH 아님, 워밍업 30회 후 50회 중앙값, 단일 스레드)\n\n");
        md.append("| 형태 | 길이 | encode AUTO(ms) | decode AUTO(ms) | encode NEVER(ms) | decode NEVER(ms) | JSON 직렬화(ms) | JSON 역직렬화(ms) |\n|---|---|---|---|---|---|---|---|\n");
        for (String shape : List.of("phone", "watch")) {
            for (int sec : new int[]{1800, 4 * 3600}) {
                List<RoutePointData> pts = shape(shape, sec, 3.0, 42L);
                byte[] auto = RouteCodec.encode(pts);
                byte[] never = RouteCodec.encode(pts, 6, RouteCodec.Compression.NEVER);
                byte[] json = jsonOf(pts, shape);
                md.append(String.format("| %s | %s | %.3f | %.3f | %.3f | %.3f | %.3f | %.3f |%n", shape, label(sec),
                        median(() -> RouteCodec.encode(pts)),
                        median(() -> RouteCodec.decode(auto)),
                        median(() -> RouteCodec.encode(pts, 6, RouteCodec.Compression.NEVER)),
                        median(() -> RouteCodec.decode(never)),
                        median(() -> jsonOfUnchecked(pts, shape)),
                        median(() -> readJsonUnchecked(json))));
            }
        }

        md.append("\n## 5. deflate 레벨 — 크기와 인코딩 시간(중앙값 ms)\n\n");
        md.append("| 형태 | 길이 | 무압축 B | L1 B | L1 ms | L6 B | L6 ms | L9 B | L9 ms |\n|---|---|---|---|---|---|---|---|---|\n");
        for (String shape : List.of("phone", "watch")) {
            for (int sec : new int[]{1800, 4 * 3600, 12 * 3600}) {
                List<RoutePointData> pts = shape(shape, sec, 3.0, 42L);
                int raw = RouteCodec.encode(pts, 6, RouteCodec.Compression.NEVER).length;
                StringBuilder row = new StringBuilder(String.format("| %s | %s | %,d", shape, label(sec), raw));
                for (int lv : new int[]{1, 6, 9}) {
                    int size = RouteCodec.encode(pts, 6, RouteCodec.Compression.ALWAYS, lv).length;
                    double ms = median(() -> RouteCodec.encode(pts, 6, RouteCodec.Compression.ALWAYS, lv));
                    row.append(String.format(" | %,d | %.3f", size, ms));
                }
                md.append(row).append(" |\n");
            }
        }

        Path out = Path.of("build", "route-size-report.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md.toString());
        System.out.println(md);
    }

    // ------------------------------------------------------------------

    private static List<RoutePointData> shape(String shape, int seconds, double noise, long seed) {
        List<RoutePointData> w = RouteFixtures.realistic(seconds, seed, noise, true);
        if (shape.equals("watch")) return w;
        List<RoutePointData> phone = new ArrayList<>(w.size());
        for (RoutePointData p : w) {
            phone.add(new RoutePointData(p.sequence(), p.latitude(), p.longitude(), null, null, null, null, null));
        }
        return phone;
    }

    private static RoutePointData drop(RoutePointData p, int k) {
        return new RoutePointData(p.sequence(), p.latitude(), p.longitude(),
                k == 0 ? null : p.timestampSeconds(), k == 1 ? null : p.heartRate(), k == 2 ? null : p.paceSeconds(),
                k == 3 ? null : p.altitude(), k == 4 ? null : p.cumulativeDistanceMeters());
    }

    /** 현재 v1 완료 요청의 routePoints JSON과 같은 모양. watch는 accuracy까지(앱이 실제로 보냄). */
    private static byte[] jsonOf(List<RoutePointData> pts, String shape) throws Exception {
        List<Map<String, Object>> list = new ArrayList<>(pts.size());
        for (RoutePointData p : pts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("latitude", p.latitude());
            m.put("longitude", p.longitude());
            m.put("sequence", p.sequence());
            if (shape.equals("phone")) {
                m.put("t", 1764000000 + p.sequence()); // 앱이 보내는 epoch 초(서버는 버림) — 전송 크기에는 포함
            } else {
                m.put("timestampSeconds", p.timestampSeconds());
                m.put("heartRate", p.heartRate());
                m.put("paceSeconds", p.paceSeconds());
                m.put("altitude", p.altitude());
                m.put("accuracy", 4.7);
                m.put("cumulativeDistanceMeters", p.cumulativeDistanceMeters());
            }
            list.add(m);
        }
        return JSON.writeValueAsBytes(list);
    }

    private static Object jsonOfUnchecked(List<RoutePointData> pts, String shape) {
        try {
            return jsonOf(pts, shape);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Object readJsonUnchecked(byte[] json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] gzip(byte[] b) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(bos)) {
            g.write(b);
        }
        return bos.toByteArray();
    }

    private static double median(java.util.function.Supplier<Object> f) {
        for (int i = 0; i < 30; i++) f.get();
        long[] t = new long[50];
        for (int i = 0; i < t.length; i++) {
            long s = System.nanoTime();
            f.get();
            t[i] = System.nanoTime() - s;
        }
        Arrays.sort(t);
        return t[t.length / 2] / 1e6;
    }

    private static String label(int sec) {
        return sec >= 3600 ? (sec / 3600) + "시간" : (sec / 60) + "분";
    }

    @SuppressWarnings("unused")
    private static String utf8(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }
}
