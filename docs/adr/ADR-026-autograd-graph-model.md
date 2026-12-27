# ADR-026: Autograd graph model

Date: 2026-10-08. Status: accepted (0.x).

## Context

Differentiable computation on the JVM needs gradient tracking with
correctness first; performance optimization is secondary until the
differential suite passes against a trusted reference.

## Decision

- `cortexj-autograd` (depends on tensor-api, never on Runtime):
 - `Variable` — tensor + `requiresGradient` + accumulated `.grad`;
 - tape-based graph: gradient-tracked ops (`add`, `mul`, `matmul`,
 `sum`, `mean`, `softmax`, `relu`, `sigmoid`) append nodes at
 forward time;
 - `backward` — seed with ones for a scalar loss, walk the tape in
 reverse, accumulate gradients into leaf variables;
 - `detach`, no-grad scope (`noGrad(Supplier)`), custom backward
 rules (explicit op registration), gradient hooks.
- Retention policy: the tape holds only what backward needs;
 `noGrad` skips recording; intermediate tensors referenced by the
 tape stay alive until `backward` completes or the tape is
 discarded.
- Correctness: the differential suite compares autograd gradients
 against finite-difference references within declared tolerance per
 op (trusted reference first).

## Backward and mutation checks (#217)

A scalar leaf participates in ordinary gradient accumulation and hook
notification. A computed scalar starts each replay with a fresh seed of
one. Only its reachable intermediate gradients are reset.

Tape nodes save the inputs and output with the revision or value snapshot
defined in [ADR-024](ADR-024-tensor-memory-ownership.md). Before writing
gradients, validate every reachable node. A mismatch raises
`CORTEXJ-TENSOR-0006`. This check also covers constants and weights loaded
through views. Unrelated graphs can still be replayed.

Checkpointing records external inputs seen by Autograd during the initial
no-grad pass and merges them with explicit inputs. The checkpoint node
does not retain the internal tape. Custom rules must declare every external
tensor they read, including direct accesses inside a checkpoint. No writes
are allowed during backward, including from hooks. Validation before a rule
can detect a later change, but a failing hook does not roll back earlier
gradient updates.

## Consequences

- Ops outside the tracked set either declare custom backward rules or
 run under no-grad; no silent non-differentiable path.
- Memory policies (graph retention, release of intermediates) are
 explicit API, not hidden GC behavior.
