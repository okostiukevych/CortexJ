package io.cortexj.guardrails;

import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.observability.PlatformEvent;
import io.cortexj.observability.PlatformEventListener;
import io.cortexj.stream.TokenStream;
import io.cortexj.stream.TokenStreams;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.model.ChatMessage;
import io.cortexj.model.ToolCall;
import java.util.function.BiConsumer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Decorator wrapping any {@link TextGenerationCapability} with composable
 * {@link InputGuard}s, {@link OutputGuard}s, bounded repair retries for
 * retryable output guards (such as {@link JsonSchemaOutputGuard}), and
 * {@link PlatformEventListener} audit reporting.
 */
public final class GuardedTextGeneration implements TextGenerationCapability {

    private final TextGenerationCapability delegate;
    private final List<InputGuard> inputGuards;
    private final List<OutputGuard> outputGuards;
    private final int maxRepairRetries;
    private final PlatformEventListener eventListener;

    private final List<BiConsumer<String, String>> recorders;
    private final String auditPrefix = "guardrail." + java.util.UUID.randomUUID() + ".";
    private final java.util.concurrent.atomic.AtomicLong sequence = new java.util.concurrent.atomic.AtomicLong();

    private GuardedTextGeneration(Builder builder) {
        this.delegate = builder.delegate;
        this.recorders = new ArrayList<>(builder.recorders);
        this.inputGuards = new ArrayList<InputGuard>(builder.inputGuards);
        this.outputGuards = new ArrayList<OutputGuard>(builder.outputGuards);
        this.maxRepairRetries = builder.maxRepairRetries;
        this.eventListener = builder.eventListener == null ? PlatformEventListener.NOOP : builder.eventListener;
    }

    public static Builder wrap(TextGenerationCapability delegate) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate must not be null");
        }
        return new Builder(delegate);
    }

    @Override
    public GenerationResponse generate(GenerationRequest request) {
        GenerationRequest effective = applyInputGuards(request);
        for (int attempt = 0; ; attempt++) {
            GenerationResponse response = delegate.generate(effective);
            try {
                String text = checkOutput(response.text());
                List<ToolCall> calls = new ArrayList<>();
                boolean changed = !text.equals(response.text());
                for (ToolCall call : response.toolCalls()) {
                    String args = checkOutput(call.arguments());
                    changed |= !args.equals(call.arguments());
                    calls.add(new ToolCall(call.id(), call.name(), args));
                }
                return changed ? new GenerationResponse(text, response.finishReason(), response.usage(),
                        response.metadata(), calls) : response;
            } catch (RepairRequired failure) {
                if (attempt >= maxRepairRetries) {
                    throw blocked(failure.decision);
                }
                audit("output", GuardDecision.retry(failure.decision.guardName()));
                // Never reflect raw output, parser exceptions or custom reasons to the provider.
                String hint = "Return only a valid response matching the required schema.";
                GenerationRequest.Builder repair = copyOptions(request).prompt(request.prompt());
                for (ChatMessage message : request.messages()) {
                    repair.message(message);
                }
                if (request.isChat()) {
                    repair.message(ChatMessage.user(hint));
                } else {
                    repair.prompt(request.prompt() + "\n\n" + hint);
                }
                effective = applyInputGuards(repair.build());
            }
        }
    }

    private static final class RepairRequired extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient GuardDecision decision;

        RepairRequired(GuardDecision decision) {
            this.decision = decision;
        }
    }

    private String checkOutput(String text) {
        for (OutputGuard guard : outputGuards) {
            GuardDecision decision = guard.evaluate(text);
            audit("output", decision);
            if (decision.action() == GuardDecision.Action.BLOCK && guard.retryable()) {
                throw new RepairRequired(decision);
            }
            text = apply(text, decision);
        }
        return text;
    }

    private static String apply(String text, GuardDecision decision) {
        if (decision.action() == GuardDecision.Action.ALLOW) {
            return text;
        }
        if (decision.action() == GuardDecision.Action.REDACT && decision.rewrittenText() != null) {
            return decision.rewrittenText();
        }
        throw blocked(decision);
    }

    private static GuardrailViolationException blocked(GuardDecision decision) {
        return new GuardrailViolationException(decision.guardName(),
                "Content blocked by guardrail " + decision.guardName(),
                "Review the input, output contract or policy.");
    }

    /** Whole-response policies cannot release partial content before validation. */
    @Override
    public TokenStream stream(GenerationRequest request) {
        if (outputGuards.isEmpty()) {
            return delegate.stream(applyInputGuards(request));
        }
        GenerationResponse response = generate(request);
        return TokenStreams.single(response.text(), response.toolCalls(),
                new StreamCompletion(response.finishReason(), response.usage()));
    }

    private String checkInput(InputGuard guard, String text) {
        GuardDecision decision = guard.evaluate(text);
        audit("input", decision);
        return apply(text, decision);
    }

    private GenerationRequest applyInputGuards(GenerationRequest request) {
        for (InputGuard guard : inputGuards) {
            if (guard instanceof TokenBudgetGuard && request.isChat()) {
                StringBuilder full = new StringBuilder(request.prompt());
                for (ChatMessage message : request.messages()) {
                    full.append('\n').append(message.content());
                    for (ToolCall call : message.toolCalls()) {
                        full.append('\n').append(call.arguments());
                    }
                }
                checkInput(guard, full.toString());
                continue;
            }
            GenerationRequest.Builder next = copyOptions(request);
            if (!request.prompt().isEmpty()) {
                next.prompt(checkInput(guard, request.prompt()));
            }
            for (ChatMessage message : request.messages()) {
                String content = checkInput(guard, message.content());
                if (!message.toolCalls().isEmpty()) {
                    List<ToolCall> calls = new ArrayList<>();
                    for (ToolCall call : message.toolCalls()) {
                        calls.add(new ToolCall(call.id(), call.name(), checkInput(guard, call.arguments())));
                    }
                    next.message(ChatMessage.assistantToolCalls(calls, content));
                } else if (!message.toolCallId().isEmpty()) {
                    next.message(ChatMessage.tool(message.toolCallId(), content));
                } else {
                    next.message(ChatMessage.of(message.role(), content));
                }
            }
            request = next.build();
        }
        return request;
    }

    private static GenerationRequest.Builder copyOptions(GenerationRequest original) {
        GenerationRequest.Builder b = GenerationRequest.builder().tools(original.tools())
                .runtimeOptions(original.runtimeOptions())
                .experimentRunId(original.experimentRunId()).evalCaseId(original.evalCaseId());
        for (String stop : original.stopSequences()) {
            b.stopSequence(stop);
        }
        if (original.temperature() != null) {
            b.temperature(original.temperature().doubleValue());
        }
        if (original.maxTokens() != null) {
            b.maxTokens(original.maxTokens().intValue());
        }
        if (original.topP() != null) {
            b.topP(original.topP().doubleValue());
        }
        if (original.topK() != null) {
            b.topK(original.topK().intValue());
        }
        if (original.seed() != null) {
            b.seed(original.seed().longValue());
        }
        return b;
    }

    private void audit(String direction, GuardDecision decision) {
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.put("guard", decision.guardName());
        attrs.put("direction", direction);
        attrs.put("action", decision.action().name());
        String key = auditPrefix + sequence.incrementAndGet();
        for (BiConsumer<String, String> recorder : recorders) {
            recorder.accept(key, direction + "/" + decision.guardName() + "/" + decision.action().name());
        }
        PlatformEvent.Level level = decision.action() == GuardDecision.Action.BLOCK
                ? PlatformEvent.Level.WARNING
                : PlatformEvent.Level.INFO;
        eventListener.onEvent(new PlatformEvent(
                PlatformEvent.Type.GUARDRAIL_DECISION,
                level,
                "guardrail " + decision.action().name().toLowerCase(java.util.Locale.ROOT)
                        + " (" + decision.guardName() + ")",
                attrs,
                System.currentTimeMillis()));
    }

    public static final class Builder {
        private final TextGenerationCapability delegate;
        private final List<InputGuard> inputGuards = new ArrayList<InputGuard>();
        private final List<OutputGuard> outputGuards = new ArrayList<OutputGuard>();
        private final List<BiConsumer<String, String>> recorders = new ArrayList<>();

        /** Attach Experiment::parameter or ProvenanceManifest.Builder::parameter without track dependencies. */
        public Builder auditParameters(BiConsumer<String, String> recorder) {
            recorders.add(java.util.Objects.requireNonNull(recorder));
            return this;
        }

        private int maxRepairRetries = 2;
        private PlatformEventListener eventListener = PlatformEventListener.NOOP;

        private Builder(TextGenerationCapability delegate) {
            this.delegate = delegate;
        }

        public Builder inputGuard(InputGuard guard) {
            inputGuards.add(java.util.Objects.requireNonNull(guard, "inputGuard"));
            return this;
        }

        public Builder outputGuard(OutputGuard guard) {
            outputGuards.add(java.util.Objects.requireNonNull(guard, "outputGuard"));
            return this;
        }

        public Builder maxRepairRetries(int retries) {
            if (retries < 0) {
                throw new IllegalArgumentException("retries must be >= 0");
            }
            this.maxRepairRetries = retries;
            return this;
        }

        public Builder eventListener(PlatformEventListener listener) {
            this.eventListener = listener;
            return this;
        }

        public GuardedTextGeneration build() {
            return new GuardedTextGeneration(this);
        }
    }
}
