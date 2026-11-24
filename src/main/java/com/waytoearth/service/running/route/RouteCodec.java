package com.waytoearth.service.running.route;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;
import java.util.zip.DataFormatException;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * 러닝 경로 전체를 바이트 배열 하나로 인코딩한다 (running_route_blob.data, 설계 문서 06 §5.5 형식 v1).
 *
 * <pre>
 * [헤더, 압축 안 함]
 *   magic "WTR1"(4B) | formatVersion(1B)=1 | flags(1B: bit0=본문 deflate) | coordDigits(1B: 5~7)
 *   pointCount(varint) | fieldMask(1B) | partialMask(1B) | crc32(4B, big-endian)
 *   crc32 = CRC-32(IEEE)(헤더의 crc32 앞부분 전체 + 압축 전 본문) — 조용한 손상 방지(07 C18)
 * [본문, flags bit0이면 deflate]
 *   firstSequence(zigzag varint)
 *   필드마다(비트 순서): [partialMask에 있으면 존재 비트맵 ceil(n/8)B] + 값 있는 점의 "이전 값과의 차이"(zigzag varint)
 *   위도·경도는 한 필드로, 점마다 위도 차이·경도 차이를 교차로 쓴다.
 * </pre>
 *
 * 결정 근거(07 §2 C1~C17):
 * <ul>
 *   <li>sequence는 "첫 값 + 순번"이면 저장하지 않고, 아니면(빈 번호·중복 — 레거시 E6) 필드로 저장 → 무손실(C3)</li>
 *   <li>점마다 null이 섞인 필드는 존재 비트맵으로 표시 → null과 0을 구분(C4)</li>
 *   <li>본문 deflate는 더 작아질 때만 켠다(D24) — 짧은 경로는 deflate 헤더 때문에 오히려 커짐</li>
 *   <li>좌표 자릿수를 헤더에 기록 → D4(1e5 vs 1e6)가 바뀌어도 형식 버전을 올리지 않음(C7)</li>
 * </ul>
 * 이 클래스는 상태가 없고 스레드 안전하다.
 */
public final class RouteCodec {

    public static final int FORMAT_VERSION = 1;
    /** 06 §5.7: 1초 간격 약 14시간. 디코더도 같은 상한으로 할당 폭탄을 막는다. */
    public static final int MAX_POINTS = 50_000;
    public static final int DEFAULT_COORD_DIGITS = 6;
    /** deflate 레벨(07 §2 C17에서 실측으로 결정). */
    static final int DEFLATE_LEVEL = 6;
    /** 고도는 0.1m 단위로 정수화(06 §5.5). */
    static final int ALTITUDE_SCALE = 10;

    private static final byte[] MAGIC = "WTR1".getBytes(StandardCharsets.US_ASCII);
    private static final int FLAG_DEFLATE = 1;

    static final int F_LATLON = 1;
    static final int F_TIME = 1 << 1;
    static final int F_HEART = 1 << 2;
    static final int F_PACE = 1 << 3;
    static final int F_ALT = 1 << 4;
    static final int F_DIST = 1 << 5;
    static final int F_SEQ = 1 << 6;
    private static final int KNOWN_FIELDS = 0x7F;

    /** 압축 해제 상한: 점 하나에 필드 7개 × varint 최대 10B + 비트맵. 넘으면 손상으로 본다. */
    private static final int MAX_BODY_BYTES = MAX_POINTS * 7 * 10 + MAX_POINTS;

    public enum Compression { AUTO, NEVER, ALWAYS }

    private RouteCodec() {
    }

    public static byte[] encode(List<RoutePointData> points) {
        return encode(points, DEFAULT_COORD_DIGITS, Compression.AUTO);
    }

    public static byte[] encode(List<RoutePointData> points, int coordDigits, Compression compression) {
        return encode(points, coordDigits, compression, DEFLATE_LEVEL);
    }

    /** deflate 레벨을 바꿔 실측하기 위한 진입점(시험 전용). 형식에는 레벨이 기록되지 않는다(디코딩 무관). */
    static byte[] encode(List<RoutePointData> points, int coordDigits, Compression compression, int deflateLevel) {
        if (points == null) {
            throw new RouteCodecException("points가 null");
        }
        if (points.size() > MAX_POINTS) {
            throw new RouteCodecException("점 개수 상한 초과: " + points.size() + " > " + MAX_POINTS);
        }
        if (coordDigits < 5 || coordDigits > 7) {
            throw new RouteCodecException("coordDigits는 5~7: " + coordDigits);
        }
        int n = points.size();
        long coordScale = pow10(coordDigits);

        long[] lat = new long[n];
        long[] lon = new long[n];
        for (int i = 0; i < n; i++) {
            RoutePointData p = points.get(i);
            lat[i] = scale(p.latitude(), coordScale, "latitude", i);
            lon[i] = scale(p.longitude(), coordScale, "longitude", i);
        }
        Long[] time = column(points, p -> toLong(p.timestampSeconds()));
        Long[] heart = column(points, p -> toLong(p.heartRate()));
        Long[] pace = column(points, p -> toLong(p.paceSeconds()));
        Long[] alt = new Long[n];
        for (int i = 0; i < n; i++) {
            Double a = points.get(i).altitude();
            alt[i] = a == null ? null : scale(a, ALTITUDE_SCALE, "altitude", i);
        }
        Long[] dist = column(points, p -> toLong(p.cumulativeDistanceMeters()));

        long firstSeq = n == 0 ? 0 : points.get(0).sequence();
        boolean contiguous = true;
        for (int i = 0; i < n; i++) {
            if (points.get(i).sequence() != firstSeq + i) {
                contiguous = false;
                break;
            }
        }
        Long[] seq = contiguous ? null : column(points, p -> (long) p.sequence());

        int fieldMask = n == 0 ? 0 : F_LATLON;
        int partialMask = 0;
        Long[][] optional = {time, heart, pace, alt, dist, seq};
        int[] bits = {F_TIME, F_HEART, F_PACE, F_ALT, F_DIST, F_SEQ};
        for (int k = 0; k < optional.length; k++) {
            Long[] col = optional[k];
            if (col == null) continue;
            int present = countPresent(col);
            if (present == 0) continue;
            fieldMask |= bits[k];
            if (present < n) partialMask |= bits[k];
        }

        Buf body = new Buf(Math.max(16, n * 8));
        body.zigzag(firstSeq);
        if ((fieldMask & F_LATLON) != 0) {
            long pLat = 0, pLon = 0;
            for (int i = 0; i < n; i++) {
                body.zigzag(lat[i] - pLat);
                body.zigzag(lon[i] - pLon);
                pLat = lat[i];
                pLon = lon[i];
            }
        }
        for (int k = 0; k < optional.length; k++) {
            if ((fieldMask & bits[k]) != 0) {
                writeColumn(body, optional[k], (partialMask & bits[k]) != 0);
            }
        }
        byte[] raw = body.toByteArray();

        byte[] payload = raw;
        boolean deflated = false;
        if (compression != Compression.NEVER) {
            byte[] packed = deflate(raw, deflateLevel);
            if (compression == Compression.ALWAYS || packed.length < raw.length) {
                payload = packed;
                deflated = true;
            }
        }

        Buf head = new Buf(16);
        head.bytes(MAGIC);
        head.raw(FORMAT_VERSION);
        head.raw(deflated ? FLAG_DEFLATE : 0);
        head.raw(coordDigits);
        head.varint(n);
        head.raw(fieldMask);
        head.raw(partialMask);
        byte[] headBytes = head.toByteArray();
        long crc = crc32(headBytes, raw);

        Buf out = new Buf(headBytes.length + 4 + payload.length);
        out.bytes(headBytes);
        out.raw((int) (crc >>> 24));
        out.raw((int) (crc >>> 16));
        out.raw((int) (crc >>> 8));
        out.raw((int) crc);
        out.bytes(payload);
        return out.toByteArray();
    }

    /** 헤더의 필드 마스크(시험·진단용). */
    static int fieldMask(byte[] data) {
        Reader r = new Reader(data);
        readHeader(r);
        return r.headerFieldMask;
    }

    /** 헤더만 읽어 점 개수를 돌려준다(본문 해제 없음). */
    public static int pointCount(byte[] data) {
        Reader r = new Reader(data);
        readHeader(r);
        return r.headerPointCount;
    }

    public static List<RoutePointData> decode(byte[] data) {
        Reader r = new Reader(data);
        int flags = readHeader(r);
        int coordDigits = r.headerCoordDigits;
        int n = r.headerPointCount;
        int fieldMask = r.headerFieldMask;
        int partialMask = r.headerPartialMask;

        int headEnd = r.pos;
        long storedCrc = ((long) r.u8() << 24) | ((long) r.u8() << 16) | ((long) r.u8() << 8) | r.u8();
        byte[] rest = Arrays.copyOfRange(data, r.pos, data.length);
        byte[] bodyBytes = (flags & FLAG_DEFLATE) != 0 ? inflate(rest) : rest;
        if (crc32(Arrays.copyOf(data, headEnd), bodyBytes) != storedCrc) {
            throw new RouteCodecException("CRC32 불일치(손상)");
        }
        Reader b = new Reader(bodyBytes);

        long firstSeq = b.zigzag();
        long[] lat = new long[n];
        long[] lon = new long[n];
        if ((fieldMask & F_LATLON) != 0) {
            long pLat = 0, pLon = 0;
            for (int i = 0; i < n; i++) {
                pLat += b.zigzag();
                pLon += b.zigzag();
                lat[i] = pLat;
                lon[i] = pLon;
            }
        } else if (n > 0) {
            throw new RouteCodecException("점이 있는데 위경도 필드가 없음");
        }
        int[] bits = {F_TIME, F_HEART, F_PACE, F_ALT, F_DIST, F_SEQ};
        Long[][] cols = new Long[bits.length][];
        for (int k = 0; k < bits.length; k++) {
            if ((fieldMask & bits[k]) != 0) {
                cols[k] = readColumn(b, n, (partialMask & bits[k]) != 0);
            }
        }
        if (b.pos != bodyBytes.length) {
            throw new RouteCodecException("본문 뒤에 남은 바이트: " + (bodyBytes.length - b.pos));
        }

        double coordScale = pow10(coordDigits);
        List<RoutePointData> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Long altRaw = at(cols[3], i);
            Long seqRaw = at(cols[5], i);
            out.add(new RoutePointData(
                    toIntExact(seqRaw != null ? seqRaw : firstSeq + i, "sequence"),
                    lat[i] / coordScale,
                    lon[i] / coordScale,
                    toInt(at(cols[0], i)),
                    toInt(at(cols[1], i)),
                    toInt(at(cols[2], i)),
                    altRaw == null ? null : altRaw / (double) ALTITUDE_SCALE,
                    toInt(at(cols[4], i))
            ));
        }
        return out;
    }

    // ---------------------------------------------------------------- 내부

    private static int readHeader(Reader r) {
        for (byte m : MAGIC) {
            if (r.u8() != (m & 0xFF)) throw new RouteCodecException("magic 불일치(WTR1 아님)");
        }
        int version = r.u8();
        if (version != FORMAT_VERSION) throw new RouteCodecException("지원하지 않는 형식 버전: " + version);
        int flags = r.u8();
        if ((flags & ~FLAG_DEFLATE) != 0) throw new RouteCodecException("알 수 없는 flags: " + flags);
        int digits = r.u8();
        if (digits < 5 || digits > 7) throw new RouteCodecException("coordDigits 범위 밖: " + digits);
        long n = r.varint();
        if (n < 0 || n > MAX_POINTS) throw new RouteCodecException("점 개수 상한 초과: " + n);
        int fieldMask = r.u8();
        int partialMask = r.u8();
        if ((fieldMask & ~KNOWN_FIELDS) != 0 || (partialMask & ~fieldMask) != 0 || (partialMask & F_LATLON) != 0) {
            throw new RouteCodecException("필드 마스크 손상: field=" + fieldMask + " partial=" + partialMask);
        }
        r.headerCoordDigits = digits;
        r.headerPointCount = (int) n;
        r.headerFieldMask = fieldMask;
        r.headerPartialMask = partialMask;
        return flags;
    }

    private static void writeColumn(Buf body, Long[] col, boolean partial) {
        int n = col.length;
        if (partial) {
            byte[] bitmap = new byte[(n + 7) / 8];
            for (int i = 0; i < n; i++) {
                if (col[i] != null) bitmap[i >> 3] |= (byte) (1 << (i & 7));
            }
            body.bytes(bitmap);
        }
        long prev = 0;
        for (Long v : col) {
            if (v == null) continue;
            body.zigzag(v - prev);
            prev = v;
        }
    }

    private static Long[] readColumn(Reader b, int n, boolean partial) {
        Long[] col = new Long[n];
        byte[] bitmap = partial ? b.take((n + 7) / 8) : null;
        long prev = 0;
        for (int i = 0; i < n; i++) {
            if (bitmap != null && (bitmap[i >> 3] & (1 << (i & 7))) == 0) continue;
            prev += b.zigzag();
            col[i] = prev;
        }
        return col;
    }

    private static Long[] column(List<RoutePointData> points, Function<RoutePointData, Long> f) {
        Long[] col = new Long[points.size()];
        for (int i = 0; i < col.length; i++) col[i] = f.apply(points.get(i));
        return col;
    }

    private static int countPresent(Long[] col) {
        int c = 0;
        for (Long v : col) if (v != null) c++;
        return c;
    }

    private static long scale(double v, long factor, String field, int index) {
        if (!Double.isFinite(v)) {
            throw new RouteCodecException(field + "가 유한한 수가 아님: index=" + index + " value=" + v);
        }
        double scaled = v * factor;
        if (Math.abs(scaled) > 1e15) {
            throw new RouteCodecException(field + " 범위 초과: index=" + index + " value=" + v);
        }
        return Math.round(scaled);
    }

    private static long pow10(int digits) {
        long r = 1;
        for (int i = 0; i < digits; i++) r *= 10;
        return r;
    }

    private static Long toLong(Integer v) {
        return v == null ? null : v.longValue();
    }

    private static Long at(Long[] col, int i) {
        return col == null ? null : col[i];
    }

    private static Integer toInt(Long v) {
        return v == null ? null : toIntExact(v, "필드");
    }

    private static int toIntExact(long v, String field) {
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw new RouteCodecException(field + " 값이 int 범위 밖: " + v);
        }
        return (int) v;
    }

    private static long crc32(byte[] head, byte[] body) {
        CRC32 c = new CRC32();
        c.update(head);
        c.update(body);
        return c.getValue();
    }

    private static byte[] deflate(byte[] raw, int level) {
        Deflater d = new Deflater(level, true);
        try {
            d.setInput(raw);
            d.finish();
            ByteArrayOutputStream bos = new ByteArrayOutputStream(raw.length / 2 + 16);
            byte[] buf = new byte[8192];
            while (!d.finished()) {
                int len = d.deflate(buf);
                bos.write(buf, 0, len);
            }
            return bos.toByteArray();
        } finally {
            d.end();
        }
    }

    private static byte[] inflate(byte[] packed) {
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(packed);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(packed.length * 3 + 16);
            byte[] buf = new byte[8192];
            while (!inf.finished()) {
                int len = inf.inflate(buf);
                if (len == 0 && (inf.needsInput() || inf.needsDictionary())) {
                    throw new RouteCodecException("압축 본문이 잘림");
                }
                bos.write(buf, 0, len);
                if (bos.size() > MAX_BODY_BYTES) {
                    throw new RouteCodecException("압축 해제 크기 상한 초과");
                }
            }
            if (inf.getRemaining() != 0) {
                throw new RouteCodecException("압축 본문 뒤에 남은 바이트");
            }
            return bos.toByteArray();
        } catch (DataFormatException e) {
            throw new RouteCodecException("압축 본문 손상", e);
        } finally {
            inf.end();
        }
    }

    private static final class Buf {
        private byte[] a;
        private int len;

        Buf(int cap) {
            a = new byte[cap];
        }

        void raw(int b) {
            ensure(1);
            a[len++] = (byte) b;
        }

        void bytes(byte[] b) {
            ensure(b.length);
            System.arraycopy(b, 0, a, len, b.length);
            len += b.length;
        }

        void varint(long v) {
            while ((v & ~0x7FL) != 0) {
                raw((int) ((v & 0x7F) | 0x80));
                v >>>= 7;
            }
            raw((int) v);
        }

        void zigzag(long v) {
            varint((v << 1) ^ (v >> 63));
        }

        private void ensure(int extra) {
            if (len + extra > a.length) a = Arrays.copyOf(a, Math.max(a.length * 2, len + extra));
        }

        byte[] toByteArray() {
            return Arrays.copyOf(a, len);
        }
    }

    private static final class Reader {
        private final byte[] a;
        int pos;
        int headerCoordDigits;
        int headerPointCount;
        int headerFieldMask;
        int headerPartialMask;

        Reader(byte[] a) {
            if (a == null) throw new RouteCodecException("data가 null");
            this.a = a;
        }

        int u8() {
            if (pos >= a.length) throw new RouteCodecException("데이터가 잘림(offset " + pos + ")");
            return a[pos++] & 0xFF;
        }

        byte[] take(int k) {
            if (pos + k > a.length) throw new RouteCodecException("데이터가 잘림(offset " + pos + ")");
            byte[] r = Arrays.copyOfRange(a, pos, pos + k);
            pos += k;
            return r;
        }

        long varint() {
            long result = 0;
            for (int shift = 0; shift < 64; shift += 7) {
                int b = u8();
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) return result;
            }
            throw new RouteCodecException("varint가 너무 김");
        }

        long zigzag() {
            long v = varint();
            return (v >>> 1) ^ -(v & 1);
        }
    }
}
