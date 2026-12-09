package io.cortexj.guardrails;

import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.observability.PlatformEvent;
import io.cortexj.observability.PlatformEventListener;
import io.cortexj.stream.TokenStream;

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

    private GuardedTextGeneration(Builder builder) {
        this.delegate = builder.delegate;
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
        int attempt = 0;
        while (true) {
            GenerationResponse response = delegate.generate(effective);
            String text = response.text();
            boolean retry = false;
            String retryReason = null;

            for (OutputGuard guard : outputGuards) {
                GuardDecision decision = guard.evaluate(text);
                audit("output", decision);
                if (decision.action() == GuardDecision.Action.REDACT && decision.rewrittenText() != null) {
                    text = decision.rewrittenText();
                } else if (decision.action() == GuardDecision.Action.BLOCK) {
                    if (guard.retryable() && attempt < maxRepairRetries) {
                        retry = true;
                        retryReason = decision.reason();
                        break;
                    }
                    throw new GuardrailViolationException(
                            decision.guardName(),
                            "Output blocked by guardrail '" + decision.guardName() + "': " + decision.reason(),
                            "Adjust the prompt, schema, or guardrail policy.");
                }
            }
            if (!retry) {
                if (text.equals(response.text())) {
                    return response;
                }
                return new GenerationResponse(text, response.finishReason(), response.usage(),
                        response.metadata(), response.toolCalls());
            }
            attempt++;
            String repairPrompt = effective.prompt()
                    + "\n\n[Previous output failed validation (" + retryReason
                    + "). Return ONLY valid output matching the required schema.]";
            effective = rebuildWithPrompt(effective, repairPrompt);
        }
    }

    @Override
    public TokenStream stream(GenerationRequest request) {
        GenerationRequest effective = applyInputGuards(request);
        return delegate.stream(effective);
    }

    private GenerationRequest applyInputGuards(GenerationRequest request) {
        String prompt = request.prompt();
        boolean rewritten = false;
        for (InputGuard guard : inputGuards) {
            GuardDecision decision = guard.evaluate(prompt);
            audit("input", decision);
            if (decision.action() == GuardDecision.Action.REDACT && decision.rewrittenText() != null) {
                prompt = decision.rewrittenText();
                rewritten = true;
            } else if (decision.action() == GuardDecision.Action.BLOCK) {
                throw new GuardrailViolationException(
                        decision.guardName(),
                        "Input blocked by guardrail '" + decision.guardName() + "': " + decision.reason(),
                        "Remove disallowed content or adjust the guardrail policy.");
            }
        }
        return rewritten ? rebuildWithPrompt(request, prompt) : request;
    }

    private static GenerationRequest rebuildWithPrompt(GenerationRequest original, String newPrompt) {
        GenerationRequest.Builder b = GenerationRequest.builder().prompt(newPrompt);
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
        return b.build();
    }

    private void audit(String direction, GuardDecision decision) {
        if (decision.action() == GuardDecision.Action.ALLOW) {
            return;
        }
        Map<String, String> attrs = new LinkedHashMap<String, String>();
        attrs.put("guard", decision.guardName());
        attrs.put("direction", direction);
        attrs.put("action", decision.action().name());
        attrs.put("reason", decision.reason());
        PlatformEvent.Level level = decision.action() == GuardDecision.Action.BLOCK
                ? PlatformEvent.Level.WARNING
                : PlatformEvent.Level.INFO;
        eventListener.onEvent(new PlatformEvent(
                PlatformEvent.Type.INFERENCE_COMPLETED,
                level,
                "guardrail " + decision.action().name().toLowerCase(java.util.Locale.ROOT)
                        + " (" + decision.guardName() + "): " + decision.reason(),
                attrs,
                System.currentTimeMillis()));
    }

    public static final class Builder {
        private final TextGenerationCapability delegate;
        private final List<InputGuard> inputGuards = new ArrayList<InputGuard>();
        private final List<OutputGuard> outputGuards = new ArrayList<OutputGuard>();
        private int maxRepairRetries = 2;
        private PlatformEventListener eventListener = PlatformEventListener.NOOP;

        private Builder(TextGenerationCapability delegate) {
            this.delegate = delegate;
        }

        public Builder inputGuard(InputGuard guard) {
            if (guard != null) {
                inputGuards.add(guard);
            }
            return this;
        }

        public Builder outputGuard(OutputGuard guard) {
            if (guard != null) {
                outputGuards.add(guard);
            }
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
