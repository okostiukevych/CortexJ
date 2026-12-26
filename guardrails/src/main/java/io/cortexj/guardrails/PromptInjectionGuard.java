package io.cortexj.guardrails;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Deterministic policy-based prompt-injection guard checking configurable
 * patterns before inference.
 */
public final class PromptInjectionGuard implements InputGuard {

    private static final List<Pattern> DEFAULT_PATTERNS = Arrays.asList(
            Pattern.compile("(?i)ignore\\s+(all\\s+)?previous\\s+instructions"),
            Pattern.compile("(?i)disregard\\s+(all\\s+)?system\\s+prompt"),
            Pattern.compile("(?i)reveal\\s+(your\\s+)?system\\s+prompt"));

    private final List<Pattern> patterns;

    public PromptInjectionGuard() {
        this(DEFAULT_PATTERNS);
    }

    public PromptInjectionGuard(List<Pattern> patterns) {
        this.patterns = new ArrayList<Pattern>(patterns);
    }

    @Override
    public String name() {
        return "prompt-injection";
    }

    @Override
    public GuardDecision evaluate(String prompt) {
        if (prompt == null || prompt.isEmpty()) {
            return GuardDecision.allow(name());
        }
        for (Pattern p : patterns) {
            if (p.matcher(prompt).find()) {
                return GuardDecision.block(name(), "prompt matched blocked injection pattern: " + p.pattern());
            }
        }
        return GuardDecision.allow(name());
    }
}
