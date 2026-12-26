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
        attrs.put("device", "CPU");
        attrs.put("firstTokenMillis", "50");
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
        assertEquals(2, spans.size());
        SpanData tool = spans.get(0);
        SpanData span = spans.get(1);
        assertEquals("execute_tool lookup_weather", tool.getName());
        assertEquals(span.getSpanId(), tool.getParentSpanId());
        assertEquals(250_000_000L, span.getEndEpochNanos() - span.getStartEpochNanos());
        assertEquals("CPU", span.getAttributes().get(
                io.opentelemetry.api.common.AttributeKey.stringKey("cortexj.device.type")));
        assertEquals("chat llama3.2", span.getName());
        assertEquals("ollama", span.getAttributes().get(OtelEventListener.GEN_AI_SYSTEM));
        assertEquals("chat", span.getAttributes().get(OtelEventListener.GEN_AI_OPERATION_NAME));
        assertEquals("llama3.2", span.getAttributes().get(OtelEventListener.GEN_AI_REQUEST_MODEL));
        assertEquals(Long.valueOf(42L), span.getAttributes().get(OtelEventListener.GEN_AI_USAGE_INPUT_TOKENS));
        assertEquals(Long.valueOf(18L), span.getAttributes().get(OtelEventListener.GEN_AI_USAGE_OUTPUT_TOKENS));
        assertEquals(java.util.Collections.singletonList("stop"), span.getAttributes().get(OtelEventListener.GEN_AI_RESPONSE_FINISH_REASONS));
        assertEquals("lookup_weather", tool.getAttributes().get(OtelEventListener.GEN_AI_TOOL_NAME));
        assertEquals("call_1", tool.getAttributes().get(OtelEventListener.GEN_AI_TOOL_CALL_ID));
        assertEquals("run-99", span.getAttributes().get(OtelEventListener.CORTEXJ_EXPERIMENT_RUN_ID));
        assertEquals("case-7", span.getAttributes().get(OtelEventListener.CORTEXJ_EVAL_CASE_ID));
        // Privacy default: prompt/completion MUST NOT be recorded
        assertNull(span.getAttributes().get(OtelEventListener.GEN_AI_PROMPT));
        assertNull(span.getAttributes().get(OtelEventListener.GEN_AI_COMPLETION));

        MetricData tokenMetric = findMetric(metricReader, "gen_ai.client.token.usage");
        MetricData durationMetric = findMetric(metricReader, "gen_ai.client.operation.duration");
        assertNotNull(tokenMetric);
        assertNotNull(durationMetric);
        assertEquals("s", durationMetric.getUnit());
        assertEquals(0.25d, durationMetric.getHistogramData().getPoints().iterator().next().getSum());
        MetricData ttft = findMetric(metricReader, "gen_ai.client.operation.time_to_first_chunk");
        assertEquals(0.05d, ttft.getHistogramData().getPoints().iterator().next().getSum());
        assertEquals("{token}", tokenMetric.getUnit());
        Map<String, Double> totals = new LinkedHashMap<>();
        tokenMetric.getHistogramData().getPoints().forEach(point -> {
            assertNull(point.getAttributes().get(OtelEventListener.CORTEXJ_EXPERIMENT_RUN_ID));
            totals.put(point.getAttributes().get(OtelEventListener.GEN_AI_TOKEN_TYPE), point.getSum());
        });
        assertEquals(42d, totals.get("input").doubleValue());
        assertEquals(18d, totals.get("output").doubleValue());
        sdk.close();
    }

    @Test
    void excludesQueueAndPolicyEventsAndCountsFirstChunkOnce() {
        InMemorySpanExporter exporter = InMemorySpanExporter.create();
        InMemoryMetricReader reader = InMemoryMetricReader.create();
        try (OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(exporter)).build())
                .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build()) {
            OtelEventListener listener = new OtelEventListener(sdk);
            Map<String, String> attrs = new LinkedHashMap<>();
            attrs.put("queueWaitMillis", "12");
            listener.onEvent(new PlatformEvent(PlatformEvent.Type.INFERENCE_COMPLETED,
                    PlatformEvent.Level.INFO, "queued", attrs, 0L));
            listener.onEvent(new PlatformEvent(PlatformEvent.Type.GUARDRAIL_DECISION,
                    PlatformEvent.Level.WARNING, "blocked", attrs, 0L));
            attrs.clear();
            attrs.put("firstTokenMillis", "80");
            listener.onEvent(new PlatformEvent(PlatformEvent.Type.INFERENCE_FIRST_TOKEN,
                    PlatformEvent.Level.INFO, "first", attrs, 0L));
            attrs.put("firstTokenReported", "true");
            attrs.put("durationMillis", "150");
            attrs.put("toolName.0", "find");
            attrs.put("toolCallId.0", "one");
            attrs.put("toolName.1", "sort");
            attrs.put("toolCallId.1", "two");
            listener.onEvent(new PlatformEvent(PlatformEvent.Type.INFERENCE_COMPLETED,
                    PlatformEvent.Level.ERROR, "private error body", attrs, 0L));
            List<SpanData> spans = exporter.getFinishedSpanItems();
            assertEquals(3, spans.size());
            assertEquals("tool_call find", spans.get(0).getName());
            assertEquals("tool_call sort", spans.get(1).getName());
            assertEquals(spans.get(2).getSpanId(), spans.get(1).getParentSpanId());
            assertEquals("", spans.get(2).getStatus().getDescription());
            assertEquals(1L, findMetric(reader, "cortexj.inference.completed")
                    .getLongSumData().getPoints().iterator().next().getValue());
            assertEquals(1L, findMetric(reader, "gen_ai.client.operation.time_to_first_chunk")
                    .getHistogramData().getPoints().iterator().next().getCount());
        }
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
        sdk.close();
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
