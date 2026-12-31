package io.cortexj.lab;

import jdk.jshell.ExpressionSnippet;
import jdk.jshell.JShell;
import jdk.jshell.SnippetEvent;
import jdk.jshell.VarSnippet;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** JShell's remote execution channel clips long formatted values, sometimes retaining both quotes. */
final class InlineDisplay {
    private static final int CHUNK = 16_000;
    private static final int MAX_TOKEN = 1_400_000;

    private InlineDisplay() {}

    static String read(JShell shell, SnippetEvent event, AtomicBoolean cancelled) {
        String value = event.value();
        if (!value.startsWith("\"" + Displayable.WIRE_PREFIX) || value.length() <= CHUNK) return value;

        // Read the already evaluated string. Never repeat user code or advance JShell's $n counter.
        String name;
        if (event.snippet() instanceof VarSnippet variable) name = variable.name();
        else if (event.snippet() instanceof ExpressionSnippet expression) name = expression.name();
        else throw new IllegalArgumentException("Truncated display has no backing variable");
        String scratch = "cortexjChunk" + UUID.randomUUID().toString().replace("-", "");
        StringBuilder result = new StringBuilder("\"");
        String source = "((String)" + name + ")";
        for (int offset = 0; offset < MAX_TOKEN && !cancelled.get(); offset += CHUNK) {
            String code = "String " + scratch + " = " + source + ".substring(" + offset
                    + ", Math.min(" + (offset + CHUNK) + ", " + source + ".length()));";
            SnippetEvent part = shell.eval(code).get(0);
            if (!part.status().isActive()) throw new IllegalArgumentException("Cannot recover inline display");
            try {
                String quoted = part.value();
                if (quoted == null || quoted.length() < 2 || !quoted.endsWith("\"")) {
                    throw new IllegalArgumentException("Incomplete inline display");
                }
                result.append(quoted, 1, quoted.length() - 1);
                if (quoted.length() < CHUNK + 2) {
                    String full = result.append('"').toString();
                    if (Displayable.fromWireToken(full) == null) throw new IllegalArgumentException("Invalid inline display");
                    return full;
                }
            } finally {
                shell.drop(part.snippet());
            }
        }
        throw new IllegalArgumentException("Inline display interrupted or too large");
    }
}
