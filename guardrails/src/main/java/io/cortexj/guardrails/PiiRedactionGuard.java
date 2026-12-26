package io.cortexj.guardrails;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic regex-based PII and secret redaction guard usable as both an
 * {@link InputGuard} and an {@link OutputGuard}. Zero external network calls.
 */
public final class PiiRedactionGuard implements InputGuard, OutputGuard {

    private static final Pattern EMAIL = Pattern.compile("(?<![a-zA-Z0-9._%+-])[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(?:\\+?\\d{1,3}[\\s.-]?)?(?:\\(\\d{3}\\)|\\d{3})[\\s.-]?\\d{3}[\\s.-]?\\d{4}(?!\\d)");
    private static final Pattern API_KEY = Pattern.compile("\\b(?:sk-[A-Za-z0-9_-]{16,}|ghp_[A-Za-z0-9]{20,}|AKIA[0-9A-Z]{16})\\b");

    private final Map<String, Pattern> patterns;

    public PiiRedactionGuard() {
        this(defaultPatterns());
    }

    public PiiRedactionGuard(Map<String, Pattern> patterns) {
        this.patterns = new LinkedHashMap<String, Pattern>(patterns);
    }

    public static Map<String, Pattern> defaultPatterns() {
        Map<String, Pattern> map = new LinkedHashMap<String, Pattern>();
        map.put("EMAIL", EMAIL);
        map.put("API_KEY", API_KEY);
        map.put("PHONE", PHONE);
        return map;
    }

    @Override
    public String name() {
        return "pii-redaction";
    }

    @Override
    public GuardDecision evaluate(String text) {
        if (text == null || text.isEmpty()) {
            return GuardDecision.allow(name());
        }
        String current = text;
        StringBuilder matched = new StringBuilder();
        for (Map.Entry<String, Pattern> entry : patterns.entrySet()) {
            Matcher m = entry.getValue().matcher(current);
            if (m.find()) {
                if (matched.length() > 0) {
                    matched.append(',');
                }
                matched.append(entry.getKey());
                current = m.replaceAll(Matcher.quoteReplacement("[REDACTED:" + entry.getKey() + "]"));
            }
        }
        if (matched.length() == 0) {
            return GuardDecision.allow(name());
        }
        return GuardDecision.redact(name(), current, "redacted " + matched);
    }
}
