package io.cortexj.tensor;

/**
 * SPI for tensor engines (ADR-025). A backend reports capability and
 * creates tensors; the operation families are the shared contract.
 *
 * <p>Evaluation is eager: every op executes immediately and returns an
 * owning result tensor (or a shared view for {@link #slice} and {@link #reshape}).
 * Execution is never deferred.</p>
 */
public interface TensorBackend {

    String id();

    boolean supports(DType dtype, Device device);

    /**
     * Creates a tensor from flat row-major values. The value count must
     * match the shape size; a mismatch fails typed.
     */
    Tensor create(double[] values, Shape shape, DType dtype, Device device);

    /**
     * Creation family: zeros, filled and seeded-random tensors.
     */
    Tensor zeros(Shape shape, DType dtype, Device device);

    Tensor fill(Shape shape, double value, DType dtype, Device device);

    Tensor random(Shape shape, DType dtype, Device device, long seed);

    /**
     * Core math ops executed by the backend. Backends must produce
     * parity-equal results for the same op (the conformance suite
     * compares reference and accelerated backends).
     */
    Tensor matmul(Tensor left, Tensor right);

    Tensor add(Tensor left, Tensor right);

    Tensor mul(Tensor left, Tensor right);

    Tensor sum(Tensor tensor);

    Tensor mean(Tensor tensor);

    Tensor softmax(Tensor tensor);

    Tensor sigmoid(Tensor tensor);

    Tensor tanh(Tensor tensor);

    Tensor gelu(Tensor tensor);

    /**
     * Layer normalization over the last dimension: (x - mean) /
     * sqrt(variance + epsilon), with finite, strictly positive epsilon.
     */
    Tensor layerNorm(Tensor tensor, double epsilon);

    /**
     * Gathers rows from a 2D source by the given indices.
     */
    Tensor gather(Tensor source, long[] indices);

    /**
     * Scatters values into a 2D target at the given row indices
     * (target starts zeroed; repeated indices add).
     */
    Tensor scatter(long[] indices, Tensor values, Shape targetShape);

    Tensor relu(Tensor tensor);

    /** A row-major view with the same number of elements and independent close lifetime. */
    Tensor reshape(Tensor tensor, Shape shape);

    Tensor transpose(Tensor tensor);

    /**
     * Batched matmul: [batch, m, k] x [batch, k, n] -> [batch, m, n].
     * Both inputs must be rank 3 with matching batch and inner sizes.
     */
    Tensor batchMatmul(Tensor left, Tensor right);

    Tensor logSoftmax(Tensor tensor);

    /**
     * Row slice [from, to) of a 2D tensor: a VIEW sharing the parent
     * storage (closing the view never frees shared data).
     */
    Tensor slice(Tensor tensor, long from, long to);

    /**
     * Backend-specific escape hatch. CPU and Vector return a detached
     * double[] copy limited to the visible range, just like {@link Tensor#toArray()}.
     * Other providers must document ownership and mutability.
     */
    Object unwrap(Tensor tensor);

}
