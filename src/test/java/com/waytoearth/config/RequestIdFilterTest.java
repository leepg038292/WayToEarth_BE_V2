package com.waytoearth.config;

import com.waytoearth.config.web.RequestIdFilter;
import com.waytoearth.config.web.RequestIds;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class RequestIdFilterTest {

    @Test
    void 요청_동안만_ID가_있고_응답_헤더로_돌려준다() throws Exception {
        var request = new MockHttpServletRequest();
        request.addHeader(RequestIdFilter.HEADER, "bad id\n");
        var response = new MockHttpServletResponse();
        var seen = new AtomicReference<String>();

        new RequestIdFilter().doFilter(request, response, (req, res) -> seen.set(RequestIds.current()));

        assertThat(seen.get()).hasSize(16).isEqualTo(response.getHeader(RequestIdFilter.HEADER));
        assertThat(RequestIds.current()).isNull();
    }

    @Test
    void 뒤에서_도는_작업은_저장한_ID를_이어받는다() {
        var seen = new AtomicReference<String>();

        RequestIds.run("req-12345678", () -> seen.set(RequestIds.current()));

        assertThat(seen.get()).isEqualTo("req-12345678");
        assertThat(RequestIds.current()).isNull();
    }
}
