package com.waytoearth.service.running.route.backfill;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.waytoearth.service.running.route.RouteCodec;
import com.waytoearth.service.running.route.RoutePointData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 기존 완료 기록의 running_route → running_route_blob 백필 (06 §8.1 순서 2, 결정 장부 07 §17).
 *
 * <p>{@code backfill} 프로필에서만 뜨고, 끝나면 앱을 종료한다(BF3 — API로 노출하지 않음, 운영과 같은 RouteCodec 사용).
 * 원본 테이블은 읽기만 한다. 배치(기본 1,000건)마다:
 * 읽기(트랜잭션 없음) → 인코딩·왕복 확인(트랜잭션 밖, 커넥션 안 잡음) → blob INSERT만 짧은 트랜잭션 → 커밋 후 상세 캐시 삭제.
 *
 * <p>재실행 안전: blob이 이미 있는 기록은 대상에서 빠지고, 동시에 들어온 완료와 겹쳐도 {@code ON DUPLICATE KEY UPDATE} no-op로
 * 기존 행을 건드리지 않는다(INSERT IGNORE는 다른 오류까지 숨겨 쓰지 않음, 07 §8 결정 1 당시 기각 이유와 같음).
 *
 * <p>캐시: 레거시 기록의 상세 캐시(60일)는 running_route 전부를 담고 있을 수 있다. blob은 규칙상 점 수가 다를 수 있어
 * 새로 쓴 기록의 캐시 키를 지운다(BF4, decision-review-checklist d).
 */
@Slf4j
@Component
@Profile("backfill")
public class RouteBlobBackfillRunner implements ApplicationRunner {

    private static final String DETAIL_CACHE_KEY_PREFIX = "running:detail:"; // RunningServiceImpl과 같은 값
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final RedisTemplate<String, Object> redisTemplate;
    private final ConfigurableApplicationContext context;
    private final ObjectMapper objectMapper;
    private final int batchSize;
    private final String summaryPath;

    public RouteBlobBackfillRunner(JdbcTemplate jdbc,
                                   PlatformTransactionManager transactionManager,
                                   RedisTemplate<String, Object> redisTemplate,
                                   ConfigurableApplicationContext context,
                                   ObjectMapper objectMapper,
                                   @Value("${backfill.batch-size:1000}") int batchSize,
                                   @Value("${backfill.summary-path:}") String summaryPath) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactionManager);
        this.redisTemplate = redisTemplate;
        this.context = context;
        this.objectMapper = objectMapper;
        this.batchSize = batchSize;
        this.summaryPath = summaryPath;
    }

    private record Target(long id, LocalDateTime endedAt) {
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        long startedNanos = System.nanoTime();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String k : List.of("records_scanned", "blobs_inserted", "blobs_already_present", "encode_failed",
                "points_written", "late_suspect_points", "cache_keys_deleted", "cache_delete_failed", "batches")) {
            counts.put(k, 0L);
        }
        Map<RouteBackfillPolicy.Rule, Long> rules = new EnumMap<>(RouteBackfillPolicy.Rule.class);
        for (RouteBackfillPolicy.Rule r : RouteBackfillPolicy.Rule.values()) {
            rules.put(r, 0L);
        }
        List<Long> failedIds = new ArrayList<>();
        int exitCode = 0;

        try {
            long cursor = 0;
            while (true) {
                List<Target> targets = jdbc.query(
                        "SELECT rr.id, rr.ended_at FROM running_record rr "
                                + "WHERE rr.is_completed = 1 AND rr.id > ? "
                                + "AND NOT EXISTS (SELECT 1 FROM running_route_blob b WHERE b.running_record_id = rr.id) "
                                + "ORDER BY rr.id LIMIT ?",
                        (rs, i) -> new Target(rs.getLong(1),
                                rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toLocalDateTime()), // null이면 정책이 전부(bf-05)
                        cursor, batchSize);
                if (targets.isEmpty()) {
                    break;
                }
                cursor = targets.get(targets.size() - 1).id();
                counts.merge("batches", 1L, Long::sum);
                counts.merge("records_scanned", (long) targets.size(), Long::sum);

                Map<Long, List<RouteBackfillPolicy.StoredPoint>> rowsByRecord = loadPoints(targets);

                List<Object[]> inserts = new ArrayList<>();
                List<Long> insertIds = new ArrayList<>();
                // datetime(6)과 정확히 같게 비교하려고 마이크로초로 자름
                Timestamp now = Timestamp.valueOf(LocalDateTime.now(SEOUL).truncatedTo(ChronoUnit.MICROS));
                for (Target t : targets) {
                    var sel = RouteBackfillPolicy.select(
                            rowsByRecord.getOrDefault(t.id(), List.of()), t.endedAt());
                    rules.merge(sel.rule(), 1L, Long::sum);
                    if (sel.rule() == RouteBackfillPolicy.Rule.NO_POINTS) {
                        continue;
                    }
                    try {
                        byte[] encoded = RouteCodec.encode(sel.points());
                        if (RouteCodec.decode(encoded).size() != sel.points().size()) {
                            throw new IllegalStateException("왕복 점 수 불일치");
                        }
                        inserts.add(new Object[]{t.id(), now, encoded, RouteCodec.FORMAT_VERSION,
                                RouteCodec.pointCount(encoded)});
                        insertIds.add(t.id());
                        counts.merge("points_written", (long) sel.points().size(), Long::sum);
                        counts.merge("late_suspect_points", (long) sel.lateSuspects(), Long::sum);
                    } catch (RuntimeException e) {
                        // 그 기록만 건너뜀 → 폴백 조회 유지, 4단계(테이블 삭제) 전 'blob 없는 완료 기록 0' 검사에서 드러남(L5)
                        counts.merge("encode_failed", 1L, Long::sum);
                        failedIds.add(t.id());
                        log.warn("백필 인코딩 실패 — 건너뜀: runningRecordId={}, points={}, cause={}",
                                t.id(), sel.points().size(), e.toString());
                    }
                }

                if (!inserts.isEmpty()) {
                    tx.executeWithoutResult(status -> jdbc.batchUpdate(
                            "INSERT INTO running_route_blob "
                                    + "(running_record_id, created_at, data, format_version, point_count) "
                                    + "VALUES (?, ?, ?, ?, ?) "
                                    + "ON DUPLICATE KEY UPDATE running_record_id = running_record_id",
                            inserts));
                    // 영향 행 수는 드라이버 설정(found rows)에 따라 중복 no-op도 1이라 못 믿는다 →
                    // 이 배치만의 created_at 값으로 실제로 새로 들어간 행을 다시 센다.
                    String in = insertIds.stream().map(x -> "?").collect(Collectors.joining(","));
                    List<Object> params = new ArrayList<>(insertIds);
                    params.add(now);
                    List<Long> inserted = jdbc.queryForList(
                            "SELECT running_record_id FROM running_route_blob WHERE running_record_id IN (" + in
                                    + ") AND created_at = ?", Long.class, params.toArray());
                    counts.merge("blobs_inserted", (long) inserted.size(), Long::sum);
                    counts.merge("blobs_already_present", (long) (insertIds.size() - inserted.size()), Long::sum);
                    List<String> keys = inserted.stream().map(id -> DETAIL_CACHE_KEY_PREFIX + id).toList();
                    if (!keys.isEmpty()) {
                        // 실패해도 중단하지 않는다(검토 bf-06): 이 기록들은 이미 blob이 있어 재실행 대상에서 빠지므로
                        // 중단해도 캐시는 안 지워진다. 실패 건수를 남겨 4단계 전에 따로 지우게 한다. 낡은 캐시도 원본
                        // running_route 점이라 데이터 손상은 아니고 점 수만 다르다.
                        try {
                            Long deleted = redisTemplate.delete(keys);
                            counts.merge("cache_keys_deleted", deleted == null ? 0L : deleted, Long::sum);
                        } catch (RuntimeException e) {
                            counts.merge("cache_delete_failed", (long) keys.size(), Long::sum);
                            log.warn("백필 캐시 삭제 실패 — 계속 진행: keys={}, cause={}", keys.size(), e.toString());
                        }
                    }
                }
                log.info("백필 배치 {}: 커서 {}, 누적 {}", counts.get("batches"), cursor, counts);
            }
        } catch (RuntimeException e) {
            exitCode = 1;
            log.error("백필 중단", e);
        }

        Map<String, Object> summary = new LinkedHashMap<>(counts);
        rules.forEach((r, n) -> summary.put("rule_" + r.name().toLowerCase(), n));
        summary.put("failed_ids", failedIds.size() > 100 ? failedIds.subList(0, 100) : failedIds);
        summary.put("batch_size", batchSize);
        summary.put("elapsed_ms", (System.nanoTime() - startedNanos) / 1_000_000);
        summary.put("exit_code", exitCode);
        String json = objectMapper.writeValueAsString(summary);
        log.info("BACKFILL_SUMMARY {}", json);
        if (!summaryPath.isBlank()) {
            Files.writeString(Path.of(summaryPath), json + "\n");
        }

        int code = exitCode;
        System.exit(SpringApplication.exit(context, () -> code));
    }

    private Map<Long, List<RouteBackfillPolicy.StoredPoint>> loadPoints(List<Target> targets) {
        String in = targets.stream().map(t -> "?").collect(Collectors.joining(","));
        Object[] ids = targets.stream().map(Target::id).toArray();
        Map<Long, List<RouteBackfillPolicy.StoredPoint>> byRecord = new HashMap<>();
        jdbc.query(
                "SELECT running_record_id, sequence, latitude, longitude, timestamp_seconds, heart_rate, "
                        + "pace_seconds, altitude, cumulative_distance_meters, created_at "
                        + "FROM running_route WHERE running_record_id IN (" + in + ") "
                        + "ORDER BY running_record_id, id",
                rs -> {
                    long rid = rs.getLong(1);
                    var point = new RoutePointData(
                            rs.getInt(2),
                            rs.getDouble(3),
                            rs.getDouble(4),
                            (Integer) rs.getObject(5, Integer.class),
                            (Integer) rs.getObject(6, Integer.class),
                            (Integer) rs.getObject(7, Integer.class),
                            (Double) rs.getObject(8, Double.class),
                            (Integer) rs.getObject(9, Integer.class));
                    byRecord.computeIfAbsent(rid, k -> new ArrayList<>())
                            .add(new RouteBackfillPolicy.StoredPoint(point, rs.getTimestamp(10).toLocalDateTime()));
                },
                ids);
        byRecord.replaceAll((k, v) -> Collections.unmodifiableList(v));
        return byRecord;
    }
}
