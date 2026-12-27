# ADR-035 — Tensor and Autograd promotion contract

**Accepted on 2026-12-27.** The maintainer approved the CPU, Vector and
Autograd contract for [#217](https://github.com/okostiukevych/CortexJ/issues/217).
Follow the [ADR-031 release sequence](ADR-031-graduation-runbook.md).
Evidence applies to [main at 4410f03](https://github.com/okostiukevych/CortexJ/commit/4410f03fd23c62e1490e729cee3b1f0ef111dfdc)
after [#287](https://github.com/okostiukevych/CortexJ/pull/287). [ADR-034](ADR-034-babylon-hat-gpu-kernel-spike.md)
covers the HAT experiment.

## Decision for the first stable contract

Freeze a portable **JDK 21+ F32 CPU** contract with a scalar reference
implementation and an opt-in Vector implementation. The five core artifacts
are `cortexj-tensor-api`, `cortexj-tensor-cpu`, `cortexj-tensor-vector`,
`cortexj-autograd` and the test-scoped `cortexj-tensor-tck`. The release
planner also selects `cortexj-tensor-libtorch`. Keep its experimental
status visible even when the six artifacts share a version.

| Surface | Guarantee |
| --- | --- |
| [Tensor API](../../tensor/tensor-api/src/main/java/io/cortexj/tensor) | `Tensor`, `Shape`, `Layout.ROW_MAJOR`, `DType`, `Device` and `StateDictCodec`. Positive dimensions, checked products and scalar shape `[1]`. F32 on CPU, with AUTO resolving to CPU. F64 and GPU enum values do not imply provider support. |
| [Backend SPI](ADR-025-tensor-backend-spi.md) | `TensorBackend` operations covered by the shared TCK. `CpuBackend` and `VectorBackend` are the stable providers. Vector uses SIMD for matmul and sum. Results must meet the stated tolerances. Throughput is workload-dependent. |
| [Memory ownership](ADR-024-tensor-memory-ownership.md) | Ordinary results own storage. Slices, reshapes and same-device transfers share the selected range with independent close lifetimes. A detached variable borrows the same handle. CPU and Vector return copies from `toArray` and `unwrap`. Closed data access raises `CORTEXJ-TENSOR-0004`. |
| [Autograd](ADR-026-autograd-graph-model.md) | `Autograd`, `Variable`, gradient hooks, checkpoint boundaries and custom backward rules. Scalar leaves accumulate on every call. Replay clears reachable intermediate gradients. A stale forward value raises `CORTEXJ-TENSOR-0006` before gradient writes. Concurrent writes and updates inside hooks are unsupported. |
| [Persistence](../../tensor/README.md#cjtensor-state-dictionary-v1) | CJTENSOR v1, deterministic key order, explicit shape and logical dtype, big-endian binary64 payload and atomic replacement. Incompatible format changes require a new version and explicit reader support. Callers close tensors returned by load. |

The public `TensorStorage`
interface has no in-tree implementation or separate conformance suite.
It remains outside the stable provider contract. Provider-specific
raw constructors and native handles have no portable semantics. The NN module
used by the demo belongs to Research. Its maturity is tracked in
[#227](https://github.com/okostiukevych/CortexJ/issues/227).

## Evidence against §156

| Criterion | Evidence and disposition |
| --- | --- |
| 1. Stable API | **Approved.** No `experimental.*` packages or deprecated declarations found in Tensor, Autograd or the TCK. See [API stability](https://okostiukevych.github.io/CortexJ-site/docs/reference/api-stability/) for the track boundary. |
| 2. Reference CPU | **Pass.** [CPU provider suite](../../tensor/tensor-cpu/src/test/java/io/cortexj/tensor/cpu/CpuBackendContractTest.java) passed 16 tests on JDK 21 and 25. |
| 3. Accelerated provider | **Pass for Vector.** [Vector provider suite](../../tensor/tensor-vector/src/test/java/io/cortexj/tensor/vector/VectorBackendContractTest.java) passed 15 tests on both JDKs. Compilation, execution and Javadoc require `--add-modules jdk.incubator.vector` in the provider. The [provider POM](../../tensor/tensor-vector/pom.xml) supplies the doclet options. The staged Javadoc contains `VectorBackend.html`. |
| 4. Core operations | **Pass for the declared matrix.** [TensorBackendContract](../../tck/tensor/src/main/java/io/cortexj/tensor/tck/TensorBackendContract.java) exercises [41 fixtures](../../tck/tensor/src/main/resources/io/cortexj/tensor/tck/golden-v1.tsv) across 21 primitive and five composed operations. Random repeatability is tested separately. See [numerical tolerances](../../tensor/README.md#reference-data). |
| 5. Shapes and broadcasting | **Pass.** [Property tests](../../tck/tensor/src/main/java/io/cortexj/tensor/tck/TensorProperties.java) check 220 seeded pairs per provider, ranks 1–4, including incompatible shapes. [Rules](../../tensor/README.md#shapes-numerical-policy-and-ownership) specify right alignment and singleton expansion. |
| 6. Lifetime | **Pass for CPU and Vector.** The shared suite covers 2,000 parent/view pairs, nested views, independent transfers and idempotent close. [Ownership guide](../../tensor/README.md#which-objects-must-i-close) documents the RC1 transfer change. Shared revisions cover writes through aliases. Unversioned storage uses a value snapshot and cannot detect writes restored before validation. |
| 7. Gradients | **Pass for tested operations.** [Finite differences](../../tensor/autograd/src/test/java/io/cortexj/autograd/AutogradNnOpsGradientSuiteTest.java) use step 1e-3 and error bound 1e-3 + 1e-2 × absolute numerical derivative. All seven [mutation regressions](../../tensor/autograd/src/test/java/io/cortexj/autograd/AutogradMutationTest.java) passed, including checkpoint inputs and scalar hooks. [Sharded linear parity](../../research/nn/src/test/java/io/cortexj/nn/LinearGradientContractTest.java) passed. |
| 8. Custom module | **Pass.** The [two-layer demo](../../tensor/README.md#two-layer-classifier) gave 8/8 correct, loss 1.444436 → 0.004715 and identical restored logits. [The test](../../examples/java21/src/test/java/io/cortexj/examples/java21/TwoLayerMlpDemoTest.java) requires the final loss below 20% of the initial value and deterministic replay. |
| 9. Serialization | **Pass.** [Codec tests](../../tensor/tensor-api/src/test/java/io/cortexj/tensor/StateDictCodecTest.java) verify malformed input, deterministic saves and preservation after failed writes. The TCK checks round trips and Vector reads a CPU checkpoint. |
| 10. Runtime isolation | **Pass.** All three [architecture checks](../../cli/src/test/java/io/cortexj/cli/ArchitectureGuardTest.java) passed. The non-optional, non-test Maven dependency closure of core, starters and runtime providers contains no Tensor or Autograd module. Examples and benchmarks opt in. |

## Scope report under §159

1. **User problem.** JVM users need reproducible gradients and reloadable
   model state when moving between CPU implementations.
2. **Integration limits.** A single engine binding exposes its own tensor
   lifetime and checkpoint rules. Consumers need the same rules across
   providers and an independent way to verify them.
3. **Minimal implementation.** Use a scalar reference and delegate Vector
   operations to it except for the two SIMD kernels. Keep provider-specific
   code behind the SPI. Add adapters before considering further engines.
4. **Acceptance.** Require the entire documented fixture set, gradient bounds,
   lifecycle tests, checkpoint replay and MLP thresholds above. Report
   performance separately with the workload, JDK and hardware.
5. **Runtime impact.** Preserve the dependency direction in
   [ADR-016](ADR-016-track-boundaries.md). Runtime consumers opt in explicitly.
6. **Support cost.** Test two Java providers on JDK 21 and 25 and maintain
   Vector flags and Javadoc on each. The stable contract needs no native
   library. LibTorch adds JDK 25, an ABI shim and OS-specific testing.
7. **Exit.** Require maintainer acceptance, a verified independent release,
   binary compatibility enforcement and matching public documentation.
   Record the result in [#189](https://github.com/okostiukevych/CortexJ/issues/189) and #217.

## Release evidence and ADR-031 gates

The campaign's `1.0.0` means first stable contract. Those coordinates already
exist for Tensor API and Autograd. Follow [ADR-030](ADR-030-per-track-versioning.md)
for independent versioning. We released **1.0.4** as
[tensor-1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/tensor-1.0.4).
The parent and detached BOM use `1.0.4-RC2` because they also reference
ungraduated tracks at `1.0.4-RC1`. Pin the Tensor version explicitly when
using the existing Runtime BOM.

The isolated release rehearsal used Tensor 1.0.4 and parent and BOM
1.0.4-RC2 only in a local copy of [the Maven repository](https://github.com/okostiukevych/CortexJ-maven/commit/fcc5899e5ee11e8a018e01d840832658bcf0efc3).
All eight selected modules built. The consumer passed the original,
mixed-version and restored BOM scenarios. All 7,005 pre-existing versioned
files were byte-identical. The planner rejected a second deployment.
The rehearsal created no public versions. Of 85 tests in the eight-module
build, 84 passed and the native LibTorch test was skipped. The existing
site built successfully with `mkdocs build --strict` before any label changes.

### Verify the published baseline

The [Maven publication](https://github.com/okostiukevych/CortexJ-maven/commit/a2990b490a02fe5463f4439543a15380096320ac)
contains six Tensor artifacts, the parent and the BOM. All 123 downloaded
files matched the staged bytes. The 33 payloads matched the
[release manifest](https://github.com/okostiukevych/CortexJ/releases/download/tensor-1.0.4/SHA256SUMS),
including sources, Javadoc and SBOMs. A clean Maven consumer resolved all
six JARs and passed both the mixed-track test and CPU/Vector gradient and
mutation checks.

From the project root on JDK 25, use the independent Tensor baseline in
the parent and select the Runtime baseline explicitly.

```sh
mvn -B clean verify -Pcoverage,compat \
  -Dcortexj.api.baseline=1.0.3 -Dcortexj.compat.skip=false
python3 -B .github/scripts/check-tensor.py
bash .github/scripts/test-track-compat.sh
```

The [negative control](../../.github/scripts/test-track-compat.sh) renames
`isView()` in a disposable copy and requires the exact japicmp diagnosis
`io.cortexj.tensor.Tensor.isView():METHOD_REMOVED`. A compilation or
download error cannot establish that the compatibility check works.

### Promotion checklist

| Gate | Decision and verification |
| --- | --- |
| 1. API | The maintainer approved the contract above, excluding `TensorStorage`. |
| 2. SPI and TCK | CPU and Vector pass. LibTorch remains experimental under [#288](https://github.com/okostiukevych/CortexJ/issues/288). |
| 3. Release | Published and verified the tag, parent, BOM and all selected modules. Unchanged tracks retain their versions. |
| 4. Compatibility | All six comparisons passed against both 1.0.4-RC1 and 1.0.4. The 49-module compatibility build and the Runtime, Data and Tensor removal tests passed locally. The default Tensor baseline is now 1.0.4. |
| 5. Smoke | Passed on JDK 21 and 25. [CI guard](../../.github/scripts/check-tensor.py) requires successful Surefire entries. |
| 6. Documentation | Updated the READMEs, API tiers, [site and landing page](https://github.com/okostiukevych/CortexJ-site/commit/e84de8190b001229ac82527ae43730e87bf4ec45). The label audit and strict site build passed. The published JARs ran the JDK 21 example and printed `4.0`. |
| 7. ADR | Accepted for #217. Follow-ups are listed below. |
| 8. Scope report | Approved for the declared scope. Keep the maturity claim limited to the tested matrix. |

## Deferred work

- [#288](https://github.com/okostiukevych/CortexJ/issues/288) tracks native conformance and additional operations.
  [#181](https://github.com/okostiukevych/CortexJ/issues/181) delivered the bridge. The
  [live test](../../tensor/tensor-libtorch/src/test/java/io/cortexj/tensor/libtorch/LibTorchLiveTest.java)
  covers four operations and was skipped without `CORTEXJ_LIBTORCH_SHIM`.
  Native support requires separate qualification.
- [#273](https://github.com/okostiukevych/CortexJ/issues/273) covers Babylon/HAT research independently.
  No GPU guarantee is part of this decision.
