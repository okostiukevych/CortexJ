package io.cortexj.a2a;

/**
 * Lifecycle state of an A2A task (#268).
 */
public enum A2aTaskState {
    SUBMITTED,
    WORKING,
    COMPLETED,
    CANCELED,
    FAILED
}
