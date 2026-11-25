package com.waytoearth.service.ai;

import com.waytoearth.entity.running.RunningRecord;
import com.waytoearth.repository.running.RunningFeedbackRepository;
import com.waytoearth.repository.running.RunningRecordRepository;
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
 * 구간 페이스 분석의 경로 출처 = running_route_blob (07 §18 결정 R3-2, 06 §8.1 순서 4에서 running_route 폴백 삭제 — 07 §19).
 * - blob 점으로 km 구간 페이스가 나온다(손 계산 값과 비교)
 * - pace 없는 점은 결과에 영향 없음(예전 running_route의 update 샘플과 같은 성질)
 * - blob 없음·손상이면 구간 절 없음(빈 문자열), 예외 없음
 */
class RunningAnalysisSegmentPaceTest {

    private final RunningRouteBlobRepository blobRepository = mock(RunningRouteBlobRepository.class);
    private final RunningAnalysisService service = new RunningAnalysisService(
            mock(OpenAIService.class), mock(RunningRecordRepository.class), mock(RunningFeedbackRepository.class),
            mock(UserRepository.class), mock(AIAnalysisRateLimiter.class), blobRepository);

    /** 3km, 점 1개당 10m, km마다 페이스가 정확히 300 → 330 → 360초. */
    private static List<RoutePointData> points() {
        List<RoutePointData> out = new ArrayList<>();
        for (int s = 1; s <= 299; s++) {
            int dist = s * 10;
            out.add(new RoutePointData(s, 37.5 + s * 1e-5, 127.0 + s * 1e-5, s, 150, 300 + (dist / 1000) * 30, 30.0, dist));
        }
        return out;
    }

    private static RunningRecord record(long id) {
        RunningRecord r = RunningRecord.builder().build();
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    private String analyze(long id, Optional<byte[]> blob) {
        when(blobRepository.findDataByRunningRecordId(id)).thenReturn(blob);
        return ReflectionTestUtils.invokeMethod(service, "analyzeSegmentPace", record(id));
    }

    @Test
    void blob_점으로_km_구간_페이스를_낸다() {
        String out = analyze(1L, Optional.of(RouteCodec.encode(points())));
        assertThat(out).contains("1km: 5:00").contains("2km: 5:30").contains("3km: 6:00");
    }

    @Test
    void pace_없는_점은_결과에_영향이_없다() {
        List<RoutePointData> withGaps = new ArrayList<>(points());
        for (int s = 1000; s < 1020; s++) withGaps.add(new RoutePointData(s, 37.6, 127.1, null, null, null, null, null));
        assertThat(analyze(2L, Optional.of(RouteCodec.encode(withGaps))))
                .isEqualTo(analyze(1L, Optional.of(RouteCodec.encode(points()))));
    }

    @Test
    void blob이_손상되면_빈_문자열_예외없음() {
        byte[] broken = RouteCodec.encode(points());
        broken[broken.length - 1] ^= 0x5A;   // 본문 손상 → CRC 불일치
        assertThat(analyze(3L, Optional.of(broken))).isEmpty();
    }

    @Test
    void blob이_없으면_빈_문자열() {
        assertThat(analyze(4L, Optional.empty())).isEmpty();
    }
}
