# ADR-033: OpenJDK Project Babylon (Code Reflection) & HAT GPU Kernel Backend Spike

- **Status:** Research Spike (Proposed — Deferred to Post-GA JDK 25+ Incubator)
- **Date:** 2026-12-09
- **Related:** Issue `#273`, ADR-024 (Tensor Memory Ownership), ADR-025 (TensorBackend SPI)

## Context

CortexJ's tensor stack (`tensor/tensor-api`, `tensor/tensor-cpu`, `tensor/tensor-vector`, `tensor/tensor-libtorch`) currently provides:
1. A pure-Java scalar reference backend (`CpuBackend`).
2. A SIMD-accelerated backend over the JDK Vector API (`VectorBackend`, JDK 21+).
3. An optional native LibTorch bridge (`LibTorchBackend`).

In 2025–2026, **OpenJDK Project Babylon** (Code Reflection, `@CodeReflection` / `Quoted` IR) and **HAT** (Heterogeneous Accelerator Toolkit) emerged as the primary OpenJDK initiative for compiling pure Java compute kernels directly to **CUDA PTX, OpenCL, Metal, and SPIR-V** via the Foreign Function & Memory (FFM) API — eliminating hand-written C++/JNI kernel bridges.

## Evaluation Against CortexJ Architecture

### 1. SPI Fit (`TensorBackend`, ADR-025)
- `TensorBackend` is already eager, shape-explicit, and device-aware (`Device.CPU`, `Device.GPU`).
- A future `tensor/tensor-hat` module can implement `TensorBackend` without modifying `tensor-api` or `autograd`, isolated inside a `jdk25plus` / opt-in incubator profile just like `tensor/tensor-vector` isolates `jdk.incubator.vector`.
- Every HAT kernel (`matmul`, `batchMatmul`, `add`, `mul`, `softmax`, `layerNorm`, `gelu`) can be verified directly against `TensorBackendContract` (≥26 golden ops).

### 2. Memory Ownership Alignment (ADR-024)
- ADR-024 mandates explicit `AutoCloseable` ownership and typed failures after `close()`.
- HAT buffers are backed by FFM `MemorySegment` + `Arena` (`Arena.ofConfined()` / `Arena.ofShared()`), which maps 1:1 to CortexJ's `Tensor.close()` lifecycle and view semantics (`Tensor.isView()`).

### 3. Readiness & Risks (as of late 2026)
- **Blocker for GA today:** Project Babylon (`jdk.incubator.code`) and HAT are not yet shipped in standard GA Temurin/Oracle JDK 25 releases; they require custom Babylon early-access JDK builds.
- **CI impact:** Standard GitHub Actions `setup-java` runners cannot compile `--add-modules jdk.incubator.code` without custom EA toolchains.
- **Native fallback:** Until Babylon/HAT reaches JDK preview/GA status, GPU acceleration remains served by `tensor/tensor-libtorch` and the inference runtimes (`runtimes/llamacpp`, `runtimes/onnx`, `runtimes/mlx`, `runtimes/triton`).

## Decision & Go/No-Go Criteria

1. **Do not** add a hard dependency on Babylon EA JDKs in the main CortexJ reactor.
2. **Re-open implementation (`tensor/tensor-hat`)** once:
   - `jdk.incubator.code` (Code Reflection) ships in a standard OpenJDK feature release (preview or incubator in GA builds), AND
   - HAT artifacts are published to Maven Central with stable OpenCL/Metal/CUDA backend loaders.
3. **Contract requirement when implemented:** `tensor/tensor-hat` MUST pass `TensorBackendContract` (golden fixtures + ADR-024 lifecycle tests) with F32 parity tolerance `1e-4` against `CpuBackend`.
