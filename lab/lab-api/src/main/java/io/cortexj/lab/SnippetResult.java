package io.cortexj.lab;

import java.util.Collections;
import java.util.List;

/**
 * Result of one lab evaluation: the printed value (empty when the snippet
 * produces none) plus the collected errors (empty on success).
 */
public final class SnippetResult {

    private final String value;
    private final List<String> errors;

    private final String stdout;
    private final String stderr;
    private final boolean interrupted;

    public String stdout() { return stdout; }
    public String stderr() { return stderr; }
    public boolean interrupted() { return interrupted; }

    public SnippetResult(String value, List<String> errors) {
        this(value, errors, "", "", false);
    }

    SnippetResult(String value, List<String> errors, String stdout, String stderr, boolean interrupted) {
        this.stdout = stdout;
        this.stderr = stderr;
        this.interrupted = interrupted;
        this.value = value == null ? "" : value;
        this.errors = errors == null
                ? Collections.<String>emptyList() : List.copyOf(errors);
    }

    public String value() {
        return value;
    }

    public List<String> errors() {
        return List.copyOf(errors);
    }

    public boolean hasErrors() {
        return !errors.isEmpty();
    }
}
