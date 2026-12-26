package io.cortexj.observability.otel;

import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.cortexj.observability.PlatformEvent;
import io.cortexj.observability.PlatformEventListener;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import java.util.concurrent.ConcurrentHashMap;

public final class OtelEventListener implements PlatformEventListener {

    private static final AttributeKey<String> EVENT_TYPE = AttributeKey.stringKey("cortexj.event.type");
    private static final AttributeKey<String> EVENT_LEVEL = AttributeKey.stringKey("cortexj.event.level");
    private static final AttributeKey<String> RUNTIME = AttributeKey.stringKey("cortexj.runtime");
    private static final AttributeKey<String> MODEL = AttributeKey.stringKey("cortexj.model");

    // OpenTelemetry GenAI Semantic Conventions (#271)
    public static final AttributeKey<String> GEN_AI_SYSTEM = AttributeKey.stringKey("gen_ai.system");
    public static final AttributeKey<String> GEN_AI_OPERATION_NAME = AttributeKey.stringKey("gen_ai.operation.name");
    public static final AttributeKey<String> GEN_AI_REQUEST_MODEL = AttributeKey.stringKey("gen_ai.request.model");
    public static final AttributeKey<Long> GEN_AI_USAGE_INPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.input_tokens");
    public static final AttributeKey<Long> GEN_AI_USAGE_OUTPUT_TOKENS = AttributeKey.longKey("gen_ai.usage.output_tokens");
    public static final AttributeKey<java.util.List<String>> GEN_AI_RESPONSE_FINISH_REASONS = AttributeKey.stringArrayKey("gen_ai.response.finish_reasons");
    public static final AttributeKey<String> GEN_AI_TOOL_NAME = AttributeKey.stringKey("gen_ai.tool.name");
    public static final AttributeKey<String> GEN_AI_TOOL_CALL_ID = AttributeKey.stringKey("gen_ai.tool.call.id");
    public static final AttributeKey<String> GEN_AI_TOKEN_TYPE = AttributeKey.stringKey("gen_ai.token.type");
    public static final AttributeKey<String> GEN_AI_PROMPT = AttributeKey.stringKey("gen_ai.prompt");
    public static final AttributeKey<String> GEN_AI_COMPLETION = AttributeKey.stringKey("gen_ai.completion");
    public static final AttributeKey<String> CORTEXJ_EXPERIMENT_RUN_ID = AttributeKey.stringKey("cortexj.experiment.run_id");
    public static final AttributeKey<String> CORTEXJ_EVAL_CASE_ID = AttributeKey.stringKey("cortexj.eval.case_id");

    private static final AttributeKey<String> PROVIDER = AttributeKey.stringKey("gen_ai.provider.name");
    private static final AttributeKey<String> DEVICE = AttributeKey.stringKey("cortexj.device.type");
    private final io.opentelemetry.api.metrics.DoubleHistogram genAiFirstChunk;
    private final boolean recordContent;
    private final Meter meter;
    private final Tracer tracer;
    private final LongCounter eventCounter;
    private final LongCounter inferenceCounter;
    private final LongCounter downloadCounter;
    private final LongCounter downloadFailureCounter;
    private final LongCounter modelLoadedCounter;
    private final LongCounter bytesDownloadedCounter;
    private final io.opentelemetry.api.metrics.DoubleHistogram inferenceHistogram;
    // audit 2026-10-07 (#148): first-token latency gets its own histogram -
    // mixing it into the duration histogram made p95-first-token unbuildable
    private final io.opentelemetry.api.metrics.DoubleHistogram firstTokenHistogram;
    private final io.opentelemetry.api.metrics.LongHistogram genAiTokenUsageHistogram;
    private final io.opentelemetry.api.metrics.DoubleHistogram genAiOperationDurationHistogram;
    // audit 2026-10-07 (#148): a per-key span *stack* instead of a single
    // slot - concurrent loads of the same model:artifact used to collapse
    // onto one span (losers discarded unclosed pre-#101, then attributed to
    // the winner). LIFO end matches the common nested case; every started
    // span is ended exactly once either way.
    // audit 2026-10-10: frames carry start times so orphaned spans (a load
    // that dies without any terminal event) are swept instead of leaking
    // one map entry per distinct model:artifact forever.
    private final Map<String, java.util.Deque<SpanFrame>> spansByModel =
            new ConcurrentHashMap<String, java.util.Deque<SpanFrame>>();
    private static final int MAX_SPAN_KEYS = 1024;
    private static final long STALE_SPAN_MILLIS = 60L * 60L * 1000L;

    private static final class SpanFrame {
        final Span span;
        final long startedMillis;

        SpanFrame(Span span, long startedMillis) {
            this.span = span;
            this.startedMillis = startedMillis;
        }
    }

    public OtelEventListener() {
        this(io.opentelemetry.api.GlobalOpenTelemetry.get(), false);
    }

    public OtelEventListener(OpenTelemetry telemetry) {
        this(telemetry, false);
    }

    /**
     * @param telemetry     OpenTelemetry SDK / API instance
     * @param recordContent whether to record prompt/completion bodies on GenAI
     *                      spans (disabled by default to protect PII/secrets)
     */
    public OtelEventListener(OpenTelemetry telemetry, boolean recordContent) {
        this.recordContent = recordContent;
        this.meter = telemetry.getMeter("io.cortexj");
        this.tracer = telemetry.getTracer("io.cortexj");
        this.eventCounter = meter.counterBuilder("cortexj.platform.events")
                .setDescription("Platform lifecycle and orchestration events")
                .build();
        this.inferenceCounter = meter.counterBuilder("cortexj.inference.completed")
                .setDescription("Completed inference calls")
                .build();
        this.downloadCounter = meter.counterBuilder("cortexj.artifact.downloads")
                .setDescription("Completed artifact downloads")
                .build();
        this.downloadFailureCounter = meter.counterBuilder("cortexj.artifact.download.failures")
                .setDescription("Failed artifact downloads")
                .build();
        this.modelLoadedCounter = meter.counterBuilder("cortexj.model.loaded")
                .setDescription("Models loaded into runtimes")
                .build();
        this.bytesDownloadedCounter = meter.counterBuilder("cortexj.artifact.downloaded.bytes")
                .setDescription("Bytes downloaded into the cache")
                .build();
        this.inferenceHistogram = meter.histogramBuilder("cortexj.operation.duration")
                .setDescription("Duration of timed platform operations (planning, downloads, inference)")
                .setUnit("ms")
                .build();
        this.firstTokenHistogram = meter.histogramBuilder("cortexj.inference.first_token")
                .setDescription("Time to first token for streaming inference")
                .setUnit("ms")
                .build();
        this.genAiTokenUsageHistogram = meter.histogramBuilder("gen_ai.client.token.usage")
                .ofLongs()
                .setDescription("Measures number of input and output tokens used")
                .setUnit("{token}")
                .build();
        this.genAiFirstChunk = meter.histogramBuilder("gen_ai.client.operation.time_to_first_chunk")
                .setUnit("s").build();
        this.genAiOperationDurationHistogram = meter.histogramBuilder("gen_ai.client.operation.duration")
                .setDescription("GenAI operation duration")
                .setUnit("s")
                .build();
    }

    @Override
    public void onEvent(PlatformEvent event) {
        Attributes attributes = attributes(event);
        eventCounter.add(1, attributes);
        // audit 2026-10-08: each metric parses independently - one malformed
        // value must not drop the event counter, the sibling histogram, the
        // type-switched counters below, or the span lifecycle
        recordLong(event.attributes().get("durationMillis"), inferenceHistogram, attributes);
        Map<String, String> attrs = event.attributes();
        if (!"true".equals(attrs.get("firstTokenReported"))) {
            recordLong(attrs.get("firstTokenMillis"), firstTokenHistogram, attributes);
            if (event.type() == PlatformEvent.Type.INFERENCE_FIRST_TOKEN
                    || event.type() == PlatformEvent.Type.INFERENCE_COMPLETED) {
                recordSeconds(attrs.get("firstTokenMillis"), genAiFirstChunk, dimensions(attrs));
            }
        }
        switch (event.type()) {
            case MODEL_RESOLUTION_STARTED:
                startSpan(event, "cortexj.model.resolution");
                break;
            case MODEL_RESOLUTION_COMPLETED:
                endSpan(event);
                break;
            case DOWNLOAD_STARTED:
                startSpan(event, "cortexj.artifact.download");
                break;
            case MODEL_LOADED:
                modelLoadedCounter.add(1, attributes);
                // audit #101: a successful load always ends the resolution span;
                // MODEL_RESOLUTION_COMPLETED only fires on the trust-warn path
                endSpan(event);
                break;
            case DOWNLOAD_COMPLETED:
                downloadCounter.add(1, attributes);
                recordBytes(event);
                endSpan(event);
                break;
            case DOWNLOAD_FAILED:
                downloadFailureCounter.add(1, attributes);
                endSpan(event);
                break;
            case FALLBACK_APPLIED:
                endSpan(event);
                break;
            case INFERENCE_COMPLETED:
                if (attrs.containsKey("queueWaitMillis") && !attrs.containsKey("durationMillis")) break;
                inferenceCounter.add(1, attributes);
                recordGenAiInference(event);
                break;
            default:
                break;
        }
    }

    private void startSpan(PlatformEvent event, String name) {
        if (spansByModel.size() >= MAX_SPAN_KEYS) {
            sweepStaleSpans();
        }
        final String key = spanKey(event);
        final SpanFrame frame = new SpanFrame(tracer.spanBuilder(name)
                .setAttribute(MODEL, event.attributes().getOrDefault("model", "unknown"))
                .startSpan(), System.currentTimeMillis());
        spansByModel.compute(key, new java.util.function.BiFunction<String, java.util.Deque<SpanFrame>, java.util.Deque<SpanFrame>>() {
            @Override
            public java.util.Deque<SpanFrame> apply(String k, java.util.Deque<SpanFrame> existing) {
                java.util.Deque<SpanFrame> stack = existing != null
                        ? existing
                        : new java.util.ArrayDeque<SpanFrame>();
                stack.push(frame);
                return stack;
            }
        });
    }

    private static void recordLong(String raw,
                                   io.opentelemetry.api.metrics.DoubleHistogram histogram,
                                   Attributes attributes) {
        if (raw == null) {
            return;
        }
        try {
            double value = Double.parseDouble(raw);
            if (Double.isFinite(value) && value >= 0.0d) {
                histogram.record(value, attributes);
            }
        } catch (NumberFormatException ignored) {
            // malformed values never fail the event pipeline
        }
    }

    private void recordBytes(PlatformEvent event) {
        String bytes = event.attributes().get("bytes");
        if (bytes != null) {
            try {
                // audit 2026-10-10: the byte count is the measurement, not
                // an attribute - keying series by exact size (plus model and
                // artifact, see attributes()) explodes metric cardinality
                long parsed = Long.parseLong(bytes);
                if (parsed > 0L) {
                    bytesDownloadedCounter.add(parsed, runtimeAttributes(event));
                }
            } catch (NumberFormatException ignored) {
                return;
            }
        }
    }

    private void endSpan(PlatformEvent event) {
        final String key = spanKey(event);
        final SpanFrame[] popped = new SpanFrame[1];
        spansByModel.computeIfPresent(key, new java.util.function.BiFunction<String, java.util.Deque<SpanFrame>, java.util.Deque<SpanFrame>>() {
            @Override
            public java.util.Deque<SpanFrame> apply(String k, java.util.Deque<SpanFrame> stack) {
                popped[0] = stack.poll();
                return stack.isEmpty() ? null : stack;
            }
        });
        if (popped[0] != null) {
            endFrame(popped[0], event);
        }
    }

    private static void endFrame(SpanFrame frame, PlatformEvent event) {
        if (frame == null || frame.span == null) {
            return;
        }
        if (event != null && event.level() == PlatformEvent.Level.ERROR) {
            frame.span.setAttribute("cortexj.error", event.message());
            frame.span.setStatus(StatusCode.ERROR, event.message());
        }
        frame.span.end();
    }

    private void sweepStaleSpans() {
        final long cutoff = System.currentTimeMillis() - STALE_SPAN_MILLIS;
        for (String key : spansByModel.keySet()) {
            final java.util.List<SpanFrame> evicted = new java.util.ArrayList<SpanFrame>();
            spansByModel.computeIfPresent(key, new java.util.function.BiFunction<String, java.util.Deque<SpanFrame>, java.util.Deque<SpanFrame>>() {
                @Override
                public java.util.Deque<SpanFrame> apply(String k, java.util.Deque<SpanFrame> stack) {
                    java.util.Iterator<SpanFrame> it = stack.iterator();
                    while (it.hasNext()) {
                        SpanFrame frame = it.next();
                        if (frame == null || frame.startedMillis < cutoff) {
                            if (frame != null) {
                                evicted.add(frame);
                            }
                            it.remove();
                        }
                    }
                    return stack.isEmpty() ? null : stack;
                }
            });
            for (SpanFrame frame : evicted) {
                endFrame(frame, null);
            }
        }
    }

    private static String spanKey(PlatformEvent event) {
        String model = event.attributes().getOrDefault("model", "");
        String artifact = event.attributes().getOrDefault("artifact", "");
        return model + ":" + artifact;
    }

    private static Attributes attributes(PlatformEvent event) {
        // audit 2026-10-10: metric attributes stay low-cardinality
        // (type/level/runtime). Model, artifact and exact byte counts used
        // to ride every counter and histogram point, creating one series
        // per distinct value - they remain on spans, where cardinality is
        // expected, and byte counts travel as measurements.
        AttributesBuilder builder = Attributes.builder()
                .put(EVENT_TYPE, event.type().name())
                .put(EVENT_LEVEL, event.level().name());
        String runtime = event.attributes().get("runtime");
        if (runtime != null) {
            builder.put(RUNTIME, runtime);
        }
        return builder.build();
    }

    private static Attributes dimensions(Map<String, String> attrs) {
        String runtime = attrs.getOrDefault("runtime", "cortexj");
        AttributesBuilder builder = Attributes.builder().put(GEN_AI_SYSTEM, runtime)
                .put(PROVIDER, runtime).put(RUNTIME, runtime)
                .put(GEN_AI_OPERATION_NAME, attrs.getOrDefault("operation", "chat"));
        if (attrs.get("device") != null) builder.put(DEVICE, attrs.get("device"));
        return builder.build();
    }

    private static double recordSeconds(String raw, io.opentelemetry.api.metrics.DoubleHistogram histogram,
                                        Attributes dimensions) {
        if (raw != null) {
            try {
                double ms = Double.parseDouble(raw);
                if (Double.isFinite(ms) && ms >= 0) {
                    histogram.record(ms / 1000d, dimensions);
                    return ms;
                }
            } catch (NumberFormatException ignored) {
                // Other measurements are still useful.
            }
        }
        return 0d;
    }

    private void recordGenAiInference(PlatformEvent event) {
        Map<String, String> attrs = event.attributes();
        Attributes labels = dimensions(attrs);
        String operation = attrs.getOrDefault("operation", "chat");
        String model = attrs.getOrDefault("model", "unknown");
        double ms = recordSeconds(attrs.get("durationMillis"), genAiOperationDurationHistogram, labels);
        long end = TimeUnit.MILLISECONDS.toNanos(event.epochMillis() > 0
                ? event.epochMillis() : System.currentTimeMillis());
        long start = Math.max(1L, end - (long) (ms * 1_000_000d));
        Span span = tracer.spanBuilder(operation + " " + model)
                .setSpanKind(SpanKind.CLIENT).setStartTimestamp(start, TimeUnit.NANOSECONDS)
                .setAllAttributes(labels).setAttribute(GEN_AI_REQUEST_MODEL, model).startSpan();
        try {
            recordTokens(span, labels, GEN_AI_USAGE_INPUT_TOKENS, "input", attrs.get("inputTokens"));
            recordTokens(span, labels, GEN_AI_USAGE_OUTPUT_TOKENS, "output", attrs.get("outputTokens"));
            String reason = attrs.get("finishReason");
            if (reason != null && !reason.isEmpty()) {
                span.setAttribute(GEN_AI_RESPONSE_FINISH_REASONS, java.util.Collections.singletonList(reason));
            }
            setOptionalAttr(span, CORTEXJ_EXPERIMENT_RUN_ID, attrs.get("experimentRunId"));
            setOptionalAttr(span, CORTEXJ_EVAL_CASE_ID, attrs.get("evalCaseId"));
            if (recordContent) {
                setOptionalAttr(span, GEN_AI_PROMPT, attrs.get("prompt"));
                setOptionalAttr(span, GEN_AI_COMPLETION, attrs.get("completion"));
            }
            if (event.level() == PlatformEvent.Level.ERROR) span.setStatus(StatusCode.ERROR);
            if (attrs.get("toolName") != null) {
                toolSpan(span, "execute_tool", attrs.get("toolName"), attrs.get("toolCallId"), end);
            }
            for (int i = 0; attrs.get("toolName." + i) != null; i++) {
                toolSpan(span, "tool_call", attrs.get("toolName." + i), attrs.get("toolCallId." + i), end);
            }
        } finally {
            span.end(end, TimeUnit.NANOSECONDS);
        }
    }

    private void recordTokens(Span span, Attributes labels, AttributeKey<Long> key, String type, String raw) {
        Long value = parseNonNegativeLong(raw);
        if (value != null) {
            span.setAttribute(key, value);
            genAiTokenUsageHistogram.record(value, labels.toBuilder().put(GEN_AI_TOKEN_TYPE, type).build());
        }
    }

    private void toolSpan(Span parent, String operation, String name, String id, long timestamp) {
        if (name.isEmpty()) return;
        Span child = tracer.spanBuilder(operation + " " + name)
                .setParent(Context.current().with(parent))
                .setStartTimestamp(timestamp, TimeUnit.NANOSECONDS)
                .setAttribute(GEN_AI_OPERATION_NAME, operation)
                .setAttribute(GEN_AI_TOOL_NAME, name).startSpan();
        try {
            setOptionalAttr(child, GEN_AI_TOOL_CALL_ID, id);
        } finally {
            child.end(timestamp, TimeUnit.NANOSECONDS);
        }
    }

    private static void setOptionalAttr(Span span, AttributeKey<String> key, String value) {
        if (value != null && !value.isEmpty()) {
            span.setAttribute(key, value);
        }
    }

    private static Long parseNonNegativeLong(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return null;
        }
        try {
            long v = Long.parseLong(raw.trim());
            return v >= 0L ? Long.valueOf(v) : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Attributes runtimeAttributes(PlatformEvent event) {
        AttributesBuilder builder = Attributes.builder();
        String runtime = event.attributes().get("runtime");
        if (runtime != null) {
            builder.put(RUNTIME, runtime);
        }
        return builder.build();
    }
}
