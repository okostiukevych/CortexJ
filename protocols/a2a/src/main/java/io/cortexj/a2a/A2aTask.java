package io.cortexj.a2a;

/**
 * Snapshot of an A2A task's state and output payload (#268).
 */
public final class A2aTask {

    private final String id;
    private final A2aTaskState state;
    private final String output;

    public A2aTask(String id, A2aTaskState state, String output) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("task id must not be blank");
        }
        if (state == null) {
            throw new IllegalArgumentException("task state must not be null");
        }
        this.id = id.trim();
        this.state = state;
        this.output = output == null ? "" : output;
    }

    public String id() {
        return id;
    }

    public A2aTaskState state() {
        return state;
    }

    public String output() {
        return output;
    }
}
