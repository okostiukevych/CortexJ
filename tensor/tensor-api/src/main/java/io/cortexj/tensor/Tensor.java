package io.cortexj.tensor;

/**
 * One tensor value (ADR-024): owns its storage unless it is a view.
 * Metadata (shape/dtype/device) is immutable; close() is idempotent
 * and a closed tensor fails typed on use.
 */
public interface Tensor extends AutoCloseable {

    Shape shape();

    DType dtype();

    Device device();

    /**
     * Reads the element at the given multi-index (row-major).
     */
    double get(long... index);

    /**
     * Independent row-major copy of the visible elements. Write through {@link #setAll}.
     */
    double[] toArray();

    /**
     * True when this tensor shares storage with a parent (a view).
     */
    boolean isView();

    /**
     * Explicit device transfer; unsupported combinations fail typed,
     * never silently degrade to CPU. Close the returned handle independently.
     * On CPU and Vector, CPU and AUTO return views of the same range.
     */
    Tensor to(Device device);

    /**
     * Writes flat row-major values into the storage in place (state-dict
     * loading). Metadata (shape/dtype/device) stays immutable; a closed
     * tensor fails typed.
     */
    void setAll(double[] values);

    /**
     * Nonnegative revision shared by all views of the same storage.
     * A change in values must advance it, including writes through aliases.
     * Return -1 if writes cannot be tracked. Autograd then checks a snapshot.
     * Data access on a closed handle fails as for {@link #toArray()}.
     * Callers must serialize writes and differentiation.
     */
    default long mutationVersion() {
        return -1;
    }

    @Override
    void close();
}
