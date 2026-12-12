package com.waytoearth.config;

import com.waytoearth.config.web.Traces;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TracesTest {

    private final io.opentelemetry.api.trace.Tracer otel = SdkTracerProvider.builder().build().get("test");
    private final Tracer tracer = new OtelTracer(otel, new OtelCurrentTraceContext(), event -> {
    });
    private final Traces traces = new Traces(tracer,
            new OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel));

    @Test
    void 저장한_트레이스를_나중에_새_스팬으로_이어받는다() {
        Span request = tracer.nextSpan().name("request").start();
        String saved;
        try (var ignored = tracer.withSpan(request)) {
            saved = traces.current();
        }
        request.end();
        assertThat(traces.current()).isNull();

        var seen = new AtomicReference<io.micrometer.tracing.TraceContext>();
        traces.continued(saved, "later", () -> seen.set(tracer.currentSpan().context()));

        assertThat(seen.get().traceId()).isEqualTo(request.context().traceId());
        assertThat(seen.get().spanId()).isNotEqualTo(request.context().spanId());
        assertThat(tracer.currentSpan()).isNull();
    }
}
