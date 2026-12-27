# ADR-018: Notebook/kernel integration strategy

Date: 2026-10-08. Status: accepted (0.x slice).

## Context

Lab needs interactive Java execution with rich display. Writing a
Jupyter wire-protocol kernel from scratch is months of work and
directly contradicts adapter-first (,).

## Decision

Two-step, in this order:

1. **0.x: `LabSession` over `jdk.jshell.JShell`** (JDK-built-in, zero
 new dependencies). Covers eval, display contracts, environment
 descriptor and project-skeleton export. Proves the API shape real
 kernels will implement.
2. **Implemented: `cortexj-notebook`** — a minimal Jupyter wire-protocol
 kernel over ZeroMQ (jeromq): HMAC-signed envelopes, heartbeat,
 shell (kernel_info, execute_request), iopub (status, execute_result)
 with the `LabSession` behind execute. Live in-process contract test
 green (kernel_info reply + execute `1 + 2` -> `3` over real sockets).
 Frontend wiring (connection files, jupyter console) and the stdin
 socket are declared follow-ups.

Scope-gate answers: problem = JVM-first interactive AI without a
Python kernel; existing libs insufficient alone only at the CortexJ
display/provenance layer (plain JShell has no plan/metric rendering);
minimal solution = this slice; acceptance = DoD Lab items 1–9
except kernel-dependent item re-scoped to JShell; Runtime impact =
none (new modules only); native cost = none.

## Consequences

- `lab-api` exposes `LabSession` as a class so the future kernel
 adapter is a new implementation, not a rewrite.
- Jupyter-specific work is tracked, not silently dropped.

## Phase 3 update

The Java 17 kernel now supports the [documented Jupyter 5.3 subset](../../lab/README.md),
including signed control messages and rich display. Managed sessions can
attach a versioned environment manifest via the Experiments API. The generated
Maven project runs a JUnit test on all three host operating systems in CI.
Interactive stdin and frontend installation remain separate work.
