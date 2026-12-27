package io.cortexj.tensor;

/**
 * Memory layout. The portable contract supports dense row-major storage.
 * The layout is explicit in the contract so future layouts fail
 * typed instead of silently reinterpreting data.
 */
public enum Layout {
    ROW_MAJOR
}
