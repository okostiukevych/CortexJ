# Tensor and Autograd on JDK 21+

[Release 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/tensor-1.0.4)
stabilizes the CPU and Vector providers, Tensor API and Autograd under
[ADR-035](../docs/adr/ADR-035-tensor-autograd-promotion.md).

## Install

With the [CortexJ Maven repository](https://okostiukevych.github.io/CortexJ-maven/)
configured, use `io.cortexj:cortexj-tensor-cpu:1.0.4` for CPU tensors.
For gradients, add the following dependency. It includes the CPU provider.

```xml
<dependency>
  <groupId>io.cortexj</groupId>
  <artifactId>cortexj-autograd</artifactId>
  <version>1.0.4</version>
</dependency>
```

For Vector, add `io.cortexj:cortexj-tensor-vector:1.0.4` and enable
`--add-modules jdk.incubator.vector` at compile time and runtime.
The optional `cortexj-bom:1.0.4` manages Data, Tensor, Train and Research
at 1.0.4 and Experiments and Lab at 1.0.5.

## Providers and verification

CPU and Vector run the same F32 CPU contract. Vector uses
`jdk.incubator.vector` for matrix multiplication and sum. Other operations
delegate to the reference backend. [LibTorch](https://github.com/okostiukevych/CortexJ/issues/288)
and the [HAT proposal](https://github.com/okostiukevych/CortexJ/issues/273)
remain experimental.

Implementations can depend on `io.cortexj:cortexj-tensor-tck` in test
scope, supply JUnit Jupiter and extend `io.cortexj.tensor.tck.TensorBackendContract`
in a concrete test class. Override `protected TensorBackend backend()`.
The [CPU registration](tensor-cpu/src/test/java/io/cortexj/tensor/cpu/CpuBackendContractTest.java)
shows the pattern. CI checks the Surefire results for both providers and
the training suites on Linux JDK 21 and 25. Run from the repository root.

```sh
mvn -B -pl examples/java21,research/nn,tensor/autograd -am clean verify
python3 .github/scripts/check-tensor.py
```

## Shapes, numerical policy and ownership

* Dense row-major shapes have positive rank and strictly positive dimensions.
  Empty shapes and zero-length axes fail with `IllegalArgumentException`.
  A scalar reduction has shape `[1]`. Shape products use checked long
  multiplication. The reference backend also bounds array lengths.
* Align add/multiply operands from the right. Missing axes count as one.
  Equal sizes match and a size of one expands to the other size. Reject
  every other pair before copying either operand. For example, `[2,1,3]`
  and `[4,3]` yield `[2,4,3]`. Incompatible shapes fail with
  `IllegalArgumentException`. The property suite checks values and shapes
  for 220 pairs of ranks 1–4 with seed 20261209 on each provider.
* Matrix multiplication requires matching inner dimensions. Batched
  multiplication also requires identical batch counts. Softmax, log-softmax
  and layer normalization use the last axis. Layer normalization uses
  population variance and finite positive epsilon. Duplicate scatter
  indices add. Both backends reject F64 creation and unsupported transfers.

## Which objects must I close?

These rules apply to CPU and Vector starting with 1.0.4.
See [ADR-024](../docs/adr/ADR-024-tensor-memory-ownership.md).

| Operation | Storage and lifetime |
| --- | --- |
| `create` and ordinary math results | Fresh storage. Close the returned tensor. |
| `slice`, `reshape`, `to(CPU)`, `to(AUTO)` | A new view of the same storage, limited to the selected range. Close each handle independently. In RC1, same-device transfer returned the original handle. |
| `Variable.detach()` | A variable borrowing the very same tensor handle. Closing its data also closes the original. |
| `toArray()`, CPU and Vector `unwrap` | A detached copy of the visible elements. Write through `setAll` or `Variable.loadValues` to update shared storage. |

Close is idempotent. Shape, dtype and device remain readable. Reading or
writing data after close raises `CORTEXJ-TENSOR-0004`. The lifecycle suite
exercises 2,000 parent/view pairs and weak-reference probes on a JVM that
permits explicit collection.

## Gradients and changes to saved values

Each `backward(x)` on a trainable scalar leaf adds one to its gradient
and notifies its hooks. Replaying a computed loss clears reachable
intermediate gradients and accumulates contributions into leaves.
Call `zeroGrad()` to start a new accumulation window.

Keep forward inputs, constants and results open and unchanged until the
last backward pass. A change through **any** view of a CPU or Vector buffer
invalidates earlier uses of that buffer, even after restoring its contents.
Rewriting identical values is a no-op. Autograd checks only the subgraph
that produced the selected loss. A stale graph raises `CORTEXJ-TENSOR-0006`
before gradient changes or hook calls. Recompute the forward pass after a
weight update. Discard unused history with `clearTape()`.

```java
var ag = new Autograd(new CpuBackend());
var x = ag.variable(new double[]{2}, Shape.of(1));
try (var input = x.data()) {
    var y = ag.mul(x, x);
    try (var result = y.data()) {
        ag.backward(y);  // x.grad()[0] == 4
        ag.backward(x);  // x.grad()[0] == 5
        ag.clearTape();
    }
    x.zeroGrad();
    x.loadValues(new double[]{5});
    var next = ag.mul(x, x);
    try (var result = next.data()) {
        ag.backward(next);  // x.grad()[0] == 10
        ag.clearTape();
    }
}
```

Custom rules must declare all values they read. Checkpoint bodies must be
deterministic and list any inputs read outside recorded Autograd operations.
Do not write to tensors in hooks or run concurrent updates on a live graph.
See [ADR-026](../docs/adr/ADR-026-autograd-graph-model.md).

## Reference data

[Golden v1](../tck/tensor/src/main/resources/io/cortexj/tensor/tck/golden-v1.tsv)
contains 41 cases for 21 primitive operations and five composed operations
(square, mean squared error against zero, dot, Gram matrix, linear with ReLU).
Seeded random generation is tested separately for repeatability. Each TSV
row holds an ID, operation, logical dtype, shape and values of A, optional
shape and values of B, arguments, output shape, expected values and absolute
tolerance. Arrays and dimensions are comma-separated in row-major order.
Arguments encode fill value, epsilon, indices or slice bounds. Reshape and
scatter take their target shape from the output column.

The [generator](../tck/tensor/generate_fixtures.py) uses NumPy 2.4.6 with
fixed dyadic inputs and double-precision reference arithmetic. Shapes cover
ranks 1–4, including a 5×3 by 3×17 matrix product with a SIMD tail. Decimal
output uses 12 significant digits. To regenerate, use a Python environment
with NumPy 2.4.6 and run `python3 tck/tensor/generate_fixtures.py` from the
repository root. Review both resulting files. Maven reads the committed
data without Python.

| F32 check on CPU and Vector | Allowed error |
| --- | --- |
| Exact dyadic cases and NumPy linear gradients | Zero |
| Sigmoid, tanh, tanh-approximate GELU, softmax, log-softmax, normalization and MSE | Absolute 1e-6 |
| Random broadcast values in the seeded range | Absolute 2e-7, commutativity exact |
| Autograd central differences, step 1e-3 | 1e-3 + 1e-2 × absolute numerical derivative |

Vector matmul and sum accumulate in float. A step of 1e-3 limits cancellation
in numerical derivatives. The reference CPU stores values in double arrays.
The [linear fixture](../research/nn/src/test/resources/linear-v1.tsv) lists
W, X, b, upstream gradient G, output, dW, dX and db in that order. Two
micro-batches exercise dense and both sharded layouts on a shared tape.

## CJTENSOR state dictionary v1

All integers are signed and big-endian. The file starts with the eight ASCII
bytes `CJTENSOR`, a 32-bit version (1) and a 32-bit entry count (0–100,000).
Writers sort entries by Java string order and atomically replace a sibling
temporary file at the destination. The filesystem must support atomic moves.
Each entry contains, in order,

1. A 32-bit byte count followed by a unique non-empty UTF-8 name (up to 16,384 bytes).
2. A 32-bit byte count and UTF-8 dtype enum name (up to 64 bytes).
3. A 32-bit rank (1–32) followed by that many positive 64-bit dimensions.
4. One big-endian IEEE 754 binary64 value per element in row-major order.
   The dtype records the logical tensor type. Binary64 preserves the Java
   double values even for F32. Java canonicalizes NaNs on write.

The aggregate limit is 100 million elements. Readers reject malformed
metadata, overflow, truncation, extra bytes and unknown versions. Incompatible
layout or meaning changes require a new format version and explicit reader
support. A module's `saveArrays` uses a flat F32 entry per parameter.
Use `save` to preserve tensor shapes. The caller owns all handles returned
by `load`. CPU-written weights are tested on Vector.

## Two-layer classifier

[TwoLayerMlpDemo](../examples/java21/src/main/java/io/cortexj/examples/java21/TwoLayerMlpDemo.java)
trains a 2→8→2 network with tanh on eight fixed examples. Xavier seeds 42
and 43, 80 full-batch steps and learning rate 0.25 are fixed. The test
requires 8/8 training predictions, final cross-entropy below 20% of the
initial loss, identical logits after reload and identical repeated runs.
This tiny training fixture measures correctness only.

After the build above, run on macOS or Linux with the following command.

```sh
java -cp 'examples/java21/target/classes:research/nn/target/classes:tensor/autograd/target/classes:tensor/tensor-api/target/classes:tensor/tensor-cpu/target/classes:api/target/classes' io.cortexj.examples.java21.TwoLayerMlpDemo
```
