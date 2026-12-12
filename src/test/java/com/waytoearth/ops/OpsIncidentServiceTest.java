package com.waytoearth.ops;

import com.waytoearth.entity.crew.CrewStatUpdateOutbox;
import com.waytoearth.entity.crew.CrewStatUpdateOutbox.OutboxStatus;
import com.waytoearth.exception.InvalidParameterException;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OpsIncidentServiceTest {

    private static final String FROM = "2026-12-01T00:00:00";
    private static final String TO = "2026-12-02T00:00:00";

    private final OpsIncidentRepository repository = mock(OpsIncidentRepository.class);
    private final OpsIncidentService service = new OpsIncidentService(repository);

    @Test
    void 처리_대기가_있으면_0건이_아니라_UNKNOWN() {
        when(repository.findIds(eq(OutboxStatus.PENDING), any(), any())).thenReturn(List.of(1L));

        assertThat(service.affected("LOST", FROM, TO).status()).isEqualTo("UNKNOWN");
        assertThat(service.verify("LOST", FROM, TO).remaining()).isNull();
    }

    @Test
    void dryRun은_바꾸지_않는다() {
        when(repository.lock(anyList(), eq(OutboxStatus.FAILED), any(), any()))
                .thenReturn(List.of(CrewStatUpdateOutbox.builder().id(7L).build()));

        var result = service.recover(request(true, List.of("7", "8")));

        assertThat(result.ids()).containsExactly("7");
        verify(repository, never()).requeue(anyList(), any(), any());
    }

    @Test
    void 대상이_없으면_갱신하지_않는다() {
        var result = service.recover(request(false, List.of("7")));

        assertThat(result.count()).isZero();
        verify(repository, never()).requeue(anyList(), any(), any());
    }

    @Test
    void 잘못된_입력은_거절한다() {
        assertThatThrownBy(() -> service.affected("LOST", TO, FROM)).isInstanceOf(InvalidParameterException.class);
        assertThatThrownBy(() -> service.affected("OTHER", FROM, TO)).isInstanceOf(InvalidParameterException.class);
        assertThatThrownBy(() -> service.recover(request(false, List.of("abc")))).isInstanceOf(InvalidParameterException.class);
    }

    private static OpsRecoverRequest request(boolean dryRun, List<String> ids) {
        return new OpsRecoverRequest("LOST", new OpsRecoverRequest.Conditions(FROM, TO), ids, dryRun, "req-1");
    }
}
