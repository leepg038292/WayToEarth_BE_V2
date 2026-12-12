package com.waytoearth.config.web;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import io.sentry.Sentry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/**
 * 트레이스를 DB에 저장했다가 이어받는다.
 * 요청과 @Async는 자동으로 이어지지만, outbox처럼 저장한 뒤 나중에 꺼내는 흐름은 직접 이어야 한다.
 */
@Component
@RequiredArgsConstructor
public class Traces {

    public static final String SENTRY_TAG = "traceId";
    private static final String TRACEPARENT = "traceparent";

    private final Tracer tracer;
    private final Propagator propagator;

    /** 지금 트레이스를 W3C traceparent 글로 돌려준다. 없으면 null. */
    public String current() {
        TraceContext context = tracer.currentTraceContext().context();
        if (context == null) {
            return null;
        }
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(context, carrier, Map::put);
        return carrier.get(TRACEPARENT);
    }

    /** 저장한 트레이스의 새 스팬에서 작업을 실행한다. 저장한 값이 없으면 그대로 실행한다. */
    public void continued(String traceparent, String spanName, Runnable work) {
        if (traceparent == null) {
            work.run();
            return;
        }
        Span span = propagator.extract(Map.of(TRACEPARENT, traceparent), Map::get).name(spanName).start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            Sentry.withScope(scope -> {
                scope.setTag(SENTRY_TAG, span.context().traceId());
                work.run();
            });
        } catch (RuntimeException e) {
            span.error(e);
            throw e;
        } finally {
            span.end();
        }
    }
}
