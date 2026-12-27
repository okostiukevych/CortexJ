# ADR-034 — Babylon and HAT feasibility for Tensor

**Status** — Exploratory. [Issue #273](https://github.com/okostiukevych/CortexJ/issues/273) remains open.

## Decision

Keep HAT outside the default reactor. The [OpenJDK HAT build instructions](https://github.com/openjdk/babylon/tree/code-reflection/hat#quick-start)
require a Babylon JDK with code reflection and a separate HAT build. A
Java 25 version check cannot establish those capabilities. No target JDK
release or speedup is assumed. The JDK 8–25 matrix needs no new toolchain.

## Integration boundary

A future experimental provider can implement [ADR-025](ADR-025-tensor-backend-spi.md)
without exposing accelerator types in the SPI. It must report supported
dtype/device combinations, validate shapes before dispatch and finish
synchronizing results before returning from the eager API. Explicit GPU
requests must fail if the requested device is unavailable.

For [ADR-024](ADR-024-tensor-memory-ownership.md), a root allocation must
keep its FFM arena alive until the last view and the last in-flight dispatch
release it. Use bounded segments for contiguous views. Closing a handle
must invalidate that handle immediately. A confined arena would require
every access and the final release on its owner thread. If dispatch crosses
threads, use a shared arena with explicit lifetime coordination. Keep the
first prototype copy-based to avoid exposing unmanaged segment lifetimes.

## Experiment required before adoption

1. Pin a Babylon revision and record the JDK build, HAT backend, device and
   driver. Build HAT with the upstream instructions. Keep the provider in a
   separate opt-in build.
2. Dispatch F32 add, multiply and matrix multiplication through HAT. Compare
   the [shared fixtures](../../tck/tensor/src/main/resources/io/cortexj/tensor/tck/golden-v1.tsv)
   for same-shape operands, the identity matrix and the 5×3 by 3×17 tail.
   Record whether HAT ran on a CPU fallback or an accelerator.
3. Benchmark cold compilation, transfers, steady-state execution and
   end-to-end latency separately against CPU and Vector with the same
   shapes, including larger square matrices. Report the environment,
   warm-up, repetitions and dispersion.
4. Require full conformance and lifetime checks before registering a provider.
   Require reproducible end-to-end gains on the intended workloads before
   recommending an accelerator.

The review environment has standard JDKs through 25. No HAT kernel was
compiled or measured here. CPU and Vector conformance covers the reference
results only. The prototype and performance comparison remain part of #273.
