package io.cortexj.eval;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class EvalCase {

    private final String id;
    private final String prompt;
    private final String expected;
    private final List<String> expectedTools;
    private final Map<String, String> metadata;

    public EvalCase(String id, String prompt, String expected,
                    List<String> expectedTools, Map<String, String> metadata) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("EvalCase id must not be empty");
        }
        if (prompt == null) {
            throw new IllegalArgumentException("EvalCase prompt must not be null");
        }
        this.id = id.trim();
        this.prompt = prompt;
        this.expected = expected == null ? "" : expected;
        this.expectedTools = expectedTools == null
                ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<String>(expectedTools));
        this.metadata = metadata == null
                ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(new LinkedHashMap<String, String>(metadata));
    }

    public static EvalCase of(String id, String prompt, String expected) {
        return new EvalCase(id, prompt, expected, null, null);
    }

    public String id() {
        return id;
    }

    public String prompt() {
        return prompt;
    }

    public String expected() {
        return expected;
    }

    public List<String> expectedTools() {
        return new ArrayList<String>(expectedTools);
    }

    public Map<String, String> metadata() {
        return new LinkedHashMap<String, String>(metadata);
    }
}
