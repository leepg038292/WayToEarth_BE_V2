package com.waytoearth.service.ai;

import com.waytoearth.entity.running.RunningRecord;
import com.waytoearth.repository.running.RunningRecordRepository;
import com.waytoearth.repository.running.RunningFeedbackRepository;
import com.waytoearth.repository.running.RunningRouteBlobRepository;
import com.waytoearth.repository.user.UserRepository;
import com.waytoearth.service.ratelimit.AIAnalysisRateLimiter;
import com.waytoearth.service.running.route.RouteCodec;
import com.waytoearth.service.running.route.RoutePointData;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 구간 페이스 분석의 경로 출처 (07 §18 결정 R3-2): 완료 API가 blob만 쓰게 된 뒤에도 분석 결과가 이전(running_route)과 같아야 한다.
 * - 같은 점을 blob으로 읽든 running_route로 읽든 결과 문자열이 같다
 * - running_route에 섞인 update 샘플(pace null)은 결과에 영향이 없다
 * - blob이 있으면 running_route를 무시한다(새 기록), 없으면 running_route로 폴백(레거시)
 */
class RunningAnalysisSegmentPaceTest {

    private final RunningRouteBlobRepository blobRepository = mock(RunningRouteBlobRepository.class);
    private final RunningAnalysisService service = new RunningAnalysisService(
            mock(OpenAIService.class), mock(RunningRecordRepository.class), mock(RunningFeedbackRepository.class),
            mock(UserRepository.class), mock(AIAnalysisRateLimiter.class), blobRepository);

    /** 3km, 점 1개당 10m, km마다 페이스가 다름(300 → 330 → 360). */
    private static List<RoutePointData> points() {
        List<RoutePointData> out = new ArrayList<>();
        for (int s = 1; s <= 300; s++) {
            int dist = s * 10;
            int pace = 300 + (dist / 1000) * 30 + (s % 3);
            out.add(new RoutePointData(s, 37.5 + s * 1e-5, 127.0 + s * 1e-5, s, 150, pace, 30.0, dist));
        }
        return out;
    }

    private static RunningRecord record(long id) {
        RunningRecord r = RunningRecord.builder().build();
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    private static void addLegacy(RunningRecord r, List<RoutePointData> pts) {
        for (RoutePointData p : pts) {
            r.addRoutePoint(p.latitude(), p.longitude(), p.sequence(), p.timestampSeconds(), p.heartRate(),
                    p.paceSeconds(), p.altitude(), 5.0, p.cumulativeDistanceMeters());
        }
    }

    private String analyze(RunningRecord r) {
        return ReflectionTestUtils.invokeMethod(service, "analyzeSegmentPace", r);
    }

    @Test
    void blob과_running_route가_같은_점이면_결과가_같다() {
        RunningRecord legacy = record(1L);
        addLegacy(legacy, points());
        when(blobRepository.findDataByRunningRecordId(1L)).thenReturn(Optional.empty());

        RunningRecord blobOnly = record(2L);
        when(blobRepository.findDataByRunningRecordId(2L)).thenReturn(Optional.of(RouteCodec.encode(points())));

        String fromLegacy = analyze(legacy);
        assertThat(fromLegacy).contains("1km").contains("3km");   // 공허 통과 방지: 실제로 구간 분석이 나왔는지
        assertThat(analyze(blobOnly)).isEqualTo(fromLegacy);
    }

    @Test
    void update_샘플은_pace가_없어_결과에_영향이_없다() {
        RunningRecord clean = record(1L);
        addLegacy(clean, points());
        RunningRecord withSamples = record(3L);
        for (int s = 1; s <= 20; s++) withSamples.addRoutePoint(37.6, 127.1, s);   // update 샘플(pace·거리 null)
        addLegacy(withSamples, points());
        when(blobRepository.findDataByRunningRecordId(1L)).thenReturn(Optional.empty());
        when(blobRepository.findDataByRunningRecordId(3L)).thenReturn(Optional.empty());

        assertThat(analyze(withSamples)).isEqualTo(analyze(clean));
    }

    @Test
    void blob이_있으면_running_route를_읽지_않는다() {
        RunningRecord r = record(4L);
        addLegacy(r, List.of(new RoutePointData(1, 37.5, 127.0, 1, 150, 999, 30.0, 0),
                new RoutePointData(2, 37.5, 127.0, 2, 150, 999, 30.0, 5000)));   // 다른 값 — 섞이면 결과가 바뀜
        when(blobRepository.findDataByRunningRecordId(4L)).thenReturn(Optional.of(RouteCodec.encode(points())));

        RunningRecord expected = record(2L);
        when(blobRepository.findDataByRunningRecordId(2L)).thenReturn(Optional.of(RouteCodec.encode(points())));
        assertThat(analyze(r)).isEqualTo(analyze(expected));
    }

    @Test
    void blob_디코딩이_실패하면_running_route로_폴백한다() {   // 검토 d7-08: catch 분기 시험 없었음
        RunningRecord r = record(6L);
        addLegacy(r, points());
        byte[] broken = RouteCodec.encode(points());
        broken[broken.length - 1] ^= 0x5A;   // 본문 손상 → CRC 불일치로 RouteCodecException
        when(blobRepository.findDataByRunningRecordId(6L)).thenReturn(Optional.of(broken));

        RunningRecord legacy = record(1L);
        addLegacy(legacy, points());
        when(blobRepository.findDataByRunningRecordId(1L)).thenReturn(Optional.empty());
        assertThat(analyze(r)).isNotEmpty().isEqualTo(analyze(legacy));
    }

    @Test
    void 경로가_어디에도_없으면_빈_문자열() {
        when(blobRepository.findDataByRunningRecordId(5L)).thenReturn(Optional.empty());
        assertThat(analyze(record(5L))).isEmpty();
    }
}
