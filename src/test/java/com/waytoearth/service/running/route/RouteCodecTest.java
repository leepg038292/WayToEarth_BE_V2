package com.waytoearth.service.running.route;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RouteCodec 왕복·경계·손상 시험 (설계 문서 06 §9.1 "인코딩 왕복", Phase 1 완료 조건).
 * 허용 오차는 실행 전에 형식에서 정한 값: 좌표 0.5×10^-digits, 고도 0.05m, 정수 필드·sequence는 정확히 일치.
 */
class RouteCodecTest {

    // ------------------------------------------------------------ 왕복

    @Test
    void 실제형태_30분_전필드_왕복() {
        assertRoundTrip(RouteFixtures.realistic(1800, 42L), 6);
    }

    @Test
    void 마라톤_4시간_왕복() {
        assertRoundTrip(RouteFixtures.realistic(4 * 3600, 7L), 6);
    }

    @Test
    void 상한_5만점_왕복() {
        assertRoundTrip(RouteFixtures.realistic(RouteCodec.MAX_POINTS, 9L), 6);
    }

    @Test
    void 좌표자릿수_5와_7_왕복() {
        List<RoutePointData> pts = RouteFixtures.realistic(600, 3L);
        assertRoundTrip(pts, 5);
        assertRoundTrip(pts, 7);
    }

    @Test
    void 선택필드_전부_null_왕복() {
        List<RoutePointData> pts = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            pts.add(new RoutePointData(i + 1, 37.5 + i * 1e-5, 127.0 - i * 1e-5, null, null, null, null, null));
        }
        byte[] data = RouteCodec.encode(pts);
        assertEquals(0, RouteCodec.fieldMask(data) & ~RouteCodec.F_LATLON, "선택 필드 비트가 꺼져 있어야 함");
        assertRoundTrip(pts, 6);
    }

    @Test
    void 점마다_null이_섞인_필드_왕복_null과_0을_구분() {
        Random rnd = new Random(11);
        List<RoutePointData> base = RouteFixtures.realistic(1000, 5L);
        List<RoutePointData> pts = new ArrayList<>();
        for (RoutePointData p : base) {
            pts.add(new RoutePointData(p.sequence(), p.latitude(), p.longitude(),
                    rnd.nextInt(5) == 0 ? null : p.timestampSeconds(),
                    rnd.nextInt(3) == 0 ? null : (rnd.nextBoolean() ? 0 : p.heartRate()),
                    rnd.nextInt(7) == 0 ? null : p.paceSeconds(),
                    rnd.nextInt(2) == 0 ? null : (rnd.nextBoolean() ? 0.0 : p.altitude()),
                    rnd.nextInt(9) == 0 ? null : p.cumulativeDistanceMeters()));
        }
        assertRoundTrip(pts, 6);
    }

    @Test
    void sequence가_1부터_연속이면_sequence필드를_저장하지_않음() {
        byte[] data = RouteCodec.encode(RouteFixtures.realistic(50, 1L));
        assertEquals(0, RouteCodec.fieldMask(data) & RouteCodec.F_SEQ);
    }

    @Test
    void sequence가_0부터_시작해도_연속이면_저장하지_않음() {
        List<RoutePointData> pts = renumber(RouteFixtures.realistic(50, 1L), 0);
        byte[] data = RouteCodec.encode(pts);
        assertEquals(0, RouteCodec.fieldMask(data) & RouteCodec.F_SEQ);
        assertRoundTrip(pts, 6);
    }

    @Test
    void sequence_빈번호와_중복_레거시E6_무손실() {
        List<RoutePointData> base = RouteFixtures.realistic(40, 2L);
        List<RoutePointData> pts = new ArrayList<>();
        int[] seqs = new int[base.size()];
        for (int i = 0; i < seqs.length; i++) seqs[i] = i < 20 ? i + 1 : i - 9; // 1..20, 11..30 (중복 10개)
        seqs[5] = 100;                                                           // 빈 번호·역순
        for (int i = 0; i < base.size(); i++) pts.add(withSeq(base.get(i), seqs[i]));
        byte[] data = RouteCodec.encode(pts);
        assertNotEquals(0, RouteCodec.fieldMask(data) & RouteCodec.F_SEQ);
        assertRoundTrip(pts, 6);
    }

    @Test
    void 빈경로와_한점() {
        assertRoundTrip(List.of(), 6);
        assertEquals(0, RouteCodec.pointCount(RouteCodec.encode(List.of())));
        assertRoundTrip(List.of(new RoutePointData(1, 37.1, 127.1, 0, 150, 300, 12.3, 0)), 6);
    }

    @Test
    void 극값_좌표와_정수경계() {
        List<RoutePointData> pts = List.of(
                new RoutePointData(1, 90.0, 180.0, 0, Integer.MAX_VALUE, Integer.MIN_VALUE, -430.5, 0),
                new RoutePointData(2, -90.0, -180.0, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, 8848.9, Integer.MAX_VALUE),
                new RoutePointData(3, 0.0, 0.0, Integer.MIN_VALUE, 0, 0, 0.0, Integer.MIN_VALUE));
        assertRoundTrip(pts, 7);
    }

    @Test
    void 압축모드_무관하게_같은_결과_AUTO는_더_작은쪽() {
        List<RoutePointData> pts = RouteFixtures.realistic(1800, 42L);
        byte[] never = RouteCodec.encode(pts, 6, RouteCodec.Compression.NEVER);
        byte[] always = RouteCodec.encode(pts, 6, RouteCodec.Compression.ALWAYS);
        byte[] auto = RouteCodec.encode(pts, 6, RouteCodec.Compression.AUTO);
        assertEquals(RouteCodec.decode(never), RouteCodec.decode(always));
        assertEquals(RouteCodec.decode(never), RouteCodec.decode(auto));
        assertEquals(Math.min(never.length, always.length), auto.length);

        List<RoutePointData> one = List.of(new RoutePointData(1, 37.1, 127.1, null, null, null, null, null));
        byte[] tinyAuto = RouteCodec.encode(one);
        byte[] tinyNever = RouteCodec.encode(one, 6, RouteCodec.Compression.NEVER);
        assertEquals(tinyNever.length, tinyAuto.length, "짧은 경로는 deflate를 쓰지 않아야 함");
    }

    @Test
    void 같은_입력은_같은_바이트() {
        List<RoutePointData> pts = RouteFixtures.realistic(1000, 8L);
        assertArrayEquals(RouteCodec.encode(pts), RouteCodec.encode(new ArrayList<>(pts)));
    }

    @Test
    void 헤더만으로_점개수() {
        assertEquals(1234, RouteCodec.pointCount(RouteCodec.encode(RouteFixtures.realistic(1234, 4L))));
    }

    // ------------------------------------------------------------ 거절

    @Test
    void 상한초과_인코딩_거절() {
        assertThrows(RouteCodecException.class,
                () -> RouteCodec.encode(RouteFixtures.realistic(RouteCodec.MAX_POINTS + 1, 1L)));
    }

    @Test
    void 유한하지_않은_값_거절() {
        assertThrows(RouteCodecException.class, () -> RouteCodec.encode(
                List.of(new RoutePointData(1, Double.NaN, 127.0, null, null, null, null, null))));
        assertThrows(RouteCodecException.class, () -> RouteCodec.encode(
                List.of(new RoutePointData(1, 37.0, 127.0, null, null, null, Double.POSITIVE_INFINITY, null))));
    }

    @Test
    void 잘못된_헤더_거절() {
        byte[] good = RouteCodec.encode(RouteFixtures.realistic(10, 1L));
        byte[] badMagic = good.clone();
        badMagic[0] = 'X';
        assertThrows(RouteCodecException.class, () -> RouteCodec.decode(badMagic));
        byte[] badVersion = good.clone();
        badVersion[4] = 2;
        assertThrows(RouteCodecException.class, () -> RouteCodec.decode(badVersion));
        assertThrows(RouteCodecException.class, () -> RouteCodec.decode(null));
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // 멈추면 FAIL. 같은 스레드 방식은 바쁜 루프를 못 끊음(변이 M3에서 확인)
    void 헤더가_상한초과_점개수를_주장하면_본문을_읽기_전에_거절() {
        // magic, v1, flags 0, digits 6, pointCount 50001(varint), mask 1, partial 0
        byte[] forged = {'W', 'T', 'R', '1', 1, 0, 6, (byte) 0xD1, (byte) 0x86, 0x03, 1, 0, 0};
        RouteCodecException e = assertThrows(RouteCodecException.class, () -> RouteCodec.decode(forged));
        // 본문이 짧아서 "잘림"으로 거절되는 것과 구분한다(변이 M7: 상한 검사를 지워도 잘림으로 통과했음).
        assertTrue(e.getMessage().contains("상한"), e.getMessage());
        RouteCodecException e2 = assertThrows(RouteCodecException.class, () -> RouteCodec.pointCount(forged));
        assertTrue(e2.getMessage().contains("상한"), e2.getMessage());
    }

    @Test
    void 뒤에_덧붙은_바이트_거절() {
        // 변이 M6: 남은 바이트 검사를 지워도 기존 시험이 통과했음 → 덧붙인 입력을 명시적으로 시험.
        for (RouteCodec.Compression c : RouteCodec.Compression.values()) {
            byte[] good = RouteCodec.encode(RouteFixtures.realistic(300, 6L), 6, c);
            byte[] padded = Arrays.copyOf(good, good.length + 1);
            assertThrows(RouteCodecException.class, () -> RouteCodec.decode(padded), "mode=" + c);
        }
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // 멈추면 FAIL. 같은 스레드 방식은 바쁜 루프를 못 끊음(변이 M3에서 확인)
    void 잘린_데이터는_모든_길이에서_RouteCodecException() {
        for (RouteCodec.Compression c : RouteCodec.Compression.values()) {
            byte[] good = RouteCodec.encode(RouteFixtures.realistic(300, 6L), 6, c);
            for (int len = 0; len < good.length; len++) {
                byte[] cut = Arrays.copyOf(good, len);
                assertThrows(RouteCodecException.class, () -> RouteCodec.decode(cut), "len=" + len + " mode=" + c);
            }
        }
    }

    @Test
    @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // 멈추면 FAIL. 같은 스레드 방식은 바쁜 루프를 못 끊음(변이 M3에서 확인)
    void 무작위_손상은_RouteCodecException_아니면_정상디코딩_다른예외_없음() {
        Random rnd = new Random(2026);
        int rejected = 0;
        for (RouteCodec.Compression c : RouteCodec.Compression.values()) {
            byte[] good = RouteCodec.encode(RouteFixtures.realistic(500, 12L), 6, c);
            for (int t = 0; t < 3000; t++) {
                byte[] bad = good.clone();
                int flips = 1 + rnd.nextInt(4);
                for (int f = 0; f < flips; f++) bad[rnd.nextInt(bad.length)] ^= (byte) (1 << rnd.nextInt(8));
                try {
                    RouteCodec.decode(bad);
                } catch (RouteCodecException e) {
                    rejected++;
                }
            }
        }
        assertTrue(rejected > 0, "손상 입력이 하나도 거절되지 않음 — 시험이 비어 있음");
    }

    // ------------------------------------------------------------ 도우미

    static void assertRoundTrip(List<RoutePointData> in, int digits) {
        for (RouteCodec.Compression c : RouteCodec.Compression.values()) {
            byte[] data = RouteCodec.encode(in, digits, c);
            assertEquals(in.size(), RouteCodec.pointCount(data));
            List<RoutePointData> out = RouteCodec.decode(data);
            assertEquals(in.size(), out.size());
            double coordTol = 0.5 / Math.pow(10, digits) + 1e-12;
            for (int i = 0; i < in.size(); i++) {
                RoutePointData a = in.get(i), b = out.get(i);
                String at = "i=" + i + " mode=" + c;
                assertEquals(a.sequence(), b.sequence(), at);
                assertEquals(a.latitude(), b.latitude(), coordTol, at);
                assertEquals(a.longitude(), b.longitude(), coordTol, at);
                assertEquals(a.timestampSeconds(), b.timestampSeconds(), at);
                assertEquals(a.heartRate(), b.heartRate(), at);
                assertEquals(a.paceSeconds(), b.paceSeconds(), at);
                assertEquals(a.cumulativeDistanceMeters(), b.cumulativeDistanceMeters(), at);
                if (a.altitude() == null) {
                    assertNull(b.altitude(), at);
                } else {
                    assertNotNull(b.altitude(), at);
                    assertEquals(a.altitude(), b.altitude(), 0.05 + 1e-9, at);
                }
            }
        }
    }

    private static List<RoutePointData> renumber(List<RoutePointData> pts, int start) {
        List<RoutePointData> r = new ArrayList<>();
        for (int i = 0; i < pts.size(); i++) r.add(withSeq(pts.get(i), start + i));
        return r;
    }

    private static RoutePointData withSeq(RoutePointData p, int seq) {
        return new RoutePointData(seq, p.latitude(), p.longitude(), p.timestampSeconds(), p.heartRate(),
                p.paceSeconds(), p.altitude(), p.cumulativeDistanceMeters());
    }
}
