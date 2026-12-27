# ADR-024: Tensor memory ownership model

Date: 2026-10-08. Status: accepted (0.x).

## Context

The tensor API must have clear ownership/lifecycle for memory. The
reference CPU backend is GC-managed, but the contract must hold for
native backends (FFM) arriving later.

## Decision

- Tensors are `AutoCloseable`; `close` is idempotent. A closed tensor
 fails typed on use ("tensor is closed"), never segfaults.
- Ops produce results that OWN their storage (fresh allocation); views
 (`slice`, `reshape`) SHARE the parent storage with explicit bounds.
 Closing a view never frees shared data while the parent (or another
 view) is alive — the reference backend keeps a shared storage
 reference; native backends must refcount.
- Explicit dtype/device transfer only through named ops; implicit
 coercion is rejected typed.
- Metadata (shape/dtype/device) is immutable after creation.

## CPU and Vector clarification (#217)

- A same-device transfer to CPU or AUTO creates a separately closeable view,
  including when the source is already a slice. It shares the source range.
- `toArray` and the CPU and Vector implementation of `unwrap` copy the
  visible range. A detached variable borrows its source handle.
- A backend that implements `Tensor.mutationVersion()` must advance the
  same revision for all aliases on data changes. CPU and Vector count
  changes at buffer granularity. Independently closing a handle leaves
  sibling revisions unchanged.
- The default revision is -1. Autograd compares a snapshot of the visible
  values in this case, including tensors backed by external arrays.
  Snapshot comparison detects changed values at validation time and cannot
  detect an intervening write that was fully restored.

## Consequences

- The autograd graph holds references to tensors it needs; released
 intermediates are guarded by the retention policy (ADR-026).
- Native backends inherit the same close/view contract and add
 refcounting; no API change.
