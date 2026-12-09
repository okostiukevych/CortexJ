package io.cortexj.observability.otel.test;

import io.cortexj.observability.PlatformEvent;
import io.cortexj.observability.otel.OtelEventListener;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class OtelGenAiSemanticsTest {

    @Test
    void emitsGenAiSemanticAttributesAndMetricsWithPrivacyByDefault() {
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        InMemoryMetricReader metricReader = InMemoryMetricReader.create();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(spanExporter)).build())
                .setMeterProvider(SdkMeterProvider.builder()
                        .registerMetricReader(metricReader).build())
                .build();

        OtelEventListener listener = new OtelEventListener(sdk);
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.put("runtime", "ollama");
        attrs.put("operation", "chat");
        attrs.put("model", "llama3.2");
        attrs.put("inputTokens", "42");
        attrs.put("outputTokens", "18");
        attrs.put("durationMillis", "250");
        attrs.put("finishReason", "stop");
        attrs.put("toolName", "lookup_weather");
        attrs.put("toolCallId", "call_1");
        attrs.put("experimentRunId", "run-99");
        attrs.put("evalCaseId", "case-7");
        attrs.put("prompt", "secret prompt");
        attrs.put("completion", "secret completion");

        listener.onEvent(new PlatformEvent(
                PlatformEvent.Type.INFERENCE_COMPLETED, PlatformEvent.Level.INFO, "ok", attrs, 0L));

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertEquals(1, spans.size());
        SpanData span = spans.get(0);
        assertEquals("chat llama3.2", span.getName());
        assertEquals("ollama", span.getAttributes().get(OtelEventListener.GEN_AI_SYSTEM));
        assertEquals("chat", span.getAttributes().get(OtelEventListener.GEN_AI_OPERATION_NAME));
        assertEquals("llama3.2", span.getAttributes().get(OtelEventListener.GEN_AI_REQUEST_MODEL));
        assertEquals(Long.valueOf(42L), span.getAttributes().get(OtelEventListener.GEN_AI_USAGE_INPUT_TOKENS));
        assertEquals(Long.valueOf(18L), span.getAttributes().get(OtelEventListener.GEN_AI_USAGE_OUTPUT_TOKENS));
        assertEquals("stop", span.getAttributes().get(OtelEventListener.GEN_AI_RESPONSE_FINISH_REASONS));
        assertEquals("lookup_weather", span.getAttributes().get(OtelEventListener.GEN_AI_TOOL_NAME));
        assertEquals("call_1", span.getAttributes().get(OtelEventListener.GEN_AI_TOOL_CALL_ID));
        assertEquals("run-99", span.getAttributes().get(OtelEventListener.CORTEXJ_EXPERIMENT_RUN_ID));
        assertEquals("case-7", span.getAttributes().get(OtelEventListener.CORTEXJ_EVAL_CASE_ID));
        // Privacy default: prompt/completion MUST NOT be recorded
        assertNull(span.getAttributes().get(OtelEventListener.GEN_AI_PROMPT));
        assertNull(span.getAttributes().get(OtelEventListener.GEN_AI_COMPLETION));

        MetricData tokenMetric = findMetric(metricReader, "gen_ai.client.token.usage");
        MetricData durationMetric = findMetric(metricReader, "gen_ai.client.operation.duration");
        assertNotNull(tokenMetric);
        assertNotNull(durationMetric);
    }

    @Test
    void recordsContentOnlyWhenExplicitlyEnabled() {
        InMemorySpanExporter spanExporter = InMemorySpanExporter.create();
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(spanExporter)).build())
                .build();

        OtelEventListener listener = new OtelEventListener(sdk, true);
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.put("model", "qwen3");
        attrs.put("prompt", "hello");
        attrs.put("completion", "world");

        listener.onEvent(new PlatformEvent(
                PlatformEvent.Type.INFERENCE_COMPLETED, PlatformEvent.Level.INFO, "ok", attrs, 0L));

        SpanData span = spanExporter.getFinishedSpanItems().get(0);
        assertEquals("hello", span.getAttributes().get(OtelEventListener.GEN_AI_PROMPT));
        assertEquals("world", span.getAttributes().get(OtelEventListener.GEN_AI_COMPLETION));
    }

    private static MetricData findMetric(InMemoryMetricReader reader, String name) {
        for (MetricData m : reader.collectAllMetrics()) {
            if (name.equals(m.getName())) {
                return m;
            }
        }
        return null;
    }
}
