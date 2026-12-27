package io.cortexj.tensor.cpu;

import io.cortexj.error.CortexJException;
import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.Tensor;
import io.cortexj.tensor.TensorBackend;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Scalar reference tensor backend (ADR-025): simple loops, correctness
 * first. Results own their storage; views share the parent storage and
 * closing a view never frees shared data (ADR-024).
 */
public class CpuBackend implements TensorBackend {

    private static final String BACKEND_ID = "cpu";

    @Override
    public String id() {
        return BACKEND_ID;
    }

    @Override
    public boolean supports(DType dtype, Device device) {
        return dtype == DType.F32 && (device == Device.CPU || device == Device.AUTO);
    }

    @Override
    public Tensor create(double[] values, Shape shape, DType dtype, Device device) {
        requireSupported(dtype, device);
        if (values == null || values.length != shape.size()) {
            throw new IllegalArgumentException("value count " + (values == null ? 0 : values.length)
                    + " does not match shape size " + shape.size());
        }
        return new CpuTensor(shape, dtype, values.clone());
    }

    @Override
    public Tensor matmul(Tensor left, Tensor right) {
        CpuTensor a = checked(left);
        CpuTensor b = checked(right);
        long[] aShape = a.shape().dimensions();
        long[] bShape = b.shape().dimensions();
        if (aShape.length != 2 || bShape.length != 2 || aShape[1] != bShape[0]) {
            throw new IllegalArgumentException("matmul needs 2D tensors with matching inner dimension");
        }
        int rows = checkedIntSize(aShape[0], "matmul");
        int inner = checkedIntSize(aShape[1], "matmul");
        int columns = checkedIntSize(bShape[1], "matmul");
        int resultSize = checkedIntSize((long) rows * columns, "matmul");
        double[] result = new double[resultSize];
        double[] bData = b.toArray();
        for (int r = 0; r < rows; r++) {
            for (int k = 0; k < inner; k++) {
                double aValue = a.get(r, k);
                for (int c = 0; c < columns; c++) {
                    result[r * columns + c] += aValue * bData[k * columns + c];
                }
            }
        }
        return new CpuTensor(Shape.of(rows, columns), a.dtype(), result);
    }

    @Override
    public Tensor add(Tensor left, Tensor right) {
        return elementwise(checked(left), checked(right), Double::sum);
    }

    @Override
    public Tensor mul(Tensor left, Tensor right) {
        return elementwise(checked(left), checked(right), (x, y) -> x * y);
    }

    @Override
    public Tensor sum(Tensor tensor) {
        CpuTensor value = checked(tensor);
        double total = 0;
        for (double element : value.toArray()) {
            total += element;
        }
        return new CpuTensor(Shape.of(1), value.dtype(), new double[]{total});
    }

    @Override
    public Tensor mean(Tensor tensor) {
        CpuTensor value = checked(tensor);
        try (Tensor total = sum(value)) {
            return new CpuTensor(Shape.of(1), value.dtype(),
                    new double[]{total.get(0) / value.shape().size()});
        }
    }

    @Override
    public Tensor softmax(Tensor tensor) {
        CpuTensor value = checked(tensor);
        long[] dims = value.shape().dimensions();
        int cols = (int) dims[dims.length - 1];
        double[] data = value.toArray();
        double[] result = new double[data.length];
        int rows = data.length / cols;
        for (int r = 0; r < rows; r++) {
            int rowOffset = r * cols;
            double max = Double.NEGATIVE_INFINITY;
            for (int c = 0; c < cols; c++) {
                max = Math.max(max, data[rowOffset + c]);
            }
            double total = 0;
            for (int c = 0; c < cols; c++) {
                result[rowOffset + c] = Math.exp(data[rowOffset + c] - max);
                total += result[rowOffset + c];
            }
            for (int c = 0; c < cols; c++) {
                result[rowOffset + c] /= total;
            }
        }
        return new CpuTensor(value.shape(), value.dtype(), result);
    }

    @Override
    public Tensor sigmoid(Tensor tensor) {
        CpuTensor value = checked(tensor);
        double[] data = value.toArray();
        double[] result = new double[data.length];
        for (int i = 0; i < data.length; i++) {
            result[i] = 1.0 / (1.0 + Math.exp(-data[i]));
        }
        return new CpuTensor(value.shape(), value.dtype(), result);
    }

    @Override
    public Tensor tanh(Tensor tensor) {
        CpuTensor value = checked(tensor);
        double[] data = value.toArray();
        double[] result = new double[data.length];
        for (int i = 0; i < data.length; i++) {
            result[i] = Math.tanh(data[i]);
        }
        return new CpuTensor(value.shape(), value.dtype(), result);
    }

    @Override
    public Tensor gelu(Tensor tensor) {
        CpuTensor value = checked(tensor);
        double[] data = value.toArray();
        double[] result = new double[data.length];
        for (int i = 0; i < data.length; i++) {
            double x = data[i];
            result[i] = 0.5 * x * (1.0 + Math.tanh(Math.sqrt(2.0 / Math.PI)
                    * (x + 0.044715 * x * x * x)));
        }
        return new CpuTensor(value.shape(), value.dtype(), result);
    }

    @Override
    public Tensor layerNorm(Tensor tensor, double epsilon) {
        CpuTensor value = checked(tensor);
        long[] shape = value.shape().dimensions();
        if (!Double.isFinite(epsilon) || epsilon <= 0) {
            throw new IllegalArgumentException("layerNorm needs finite positive epsilon");
        }
        long lastDimension = shape[shape.length - 1];
        double[] data = value.toArray();
        double[] result = new double[data.length];
        int rows = (int) (data.length / lastDimension);
        for (int row = 0; row < rows; row++) {
            int offset = (int) (row * lastDimension);
            double mean = 0;
            for (int c = 0; c < lastDimension; c++) {
                mean += data[offset + c];
            }
            mean /= lastDimension;
            double variance = 0;
            for (int c = 0; c < lastDimension; c++) {
                variance += (data[offset + c] - mean) * (data[offset + c] - mean);
            }
            variance /= lastDimension;
            double scale = 1.0 / Math.sqrt(variance + epsilon);
            for (int c = 0; c < lastDimension; c++) {
                result[offset + c] = (data[offset + c] - mean) * scale;
            }
        }
        return new CpuTensor(value.shape(), value.dtype(), result);
    }

    @Override
    public Tensor gather(Tensor source, long[] indices) {
        CpuTensor value = checked(source);
        long[] shape = value.shape().dimensions();
        if (shape.length != 2 || indices == null || indices.length == 0) {
            throw new IllegalArgumentException("gather needs a 2D source and indices");
        }
        for (long index : indices) {
            if (index < 0 || index >= shape[0]) {
                throw new IndexOutOfBoundsException("gather index " + index
                        + " outside " + shape[0]);
            }
        }
        int columns = (int) shape[1];
        if ((long) indices.length * columns > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("gather result is too large for this backend");
        }
        double[] result = new double[indices.length * columns];
        for (int i = 0; i < indices.length; i++) {
            for (int c = 0; c < columns; c++) {
                result[i * columns + c] = value.get(indices[i], c);
            }
        }
        return new CpuTensor(Shape.of(indices.length, columns), value.dtype(), result);
    }

    @Override
    public Tensor scatter(long[] indices, Tensor values, Shape targetShape) {
        CpuTensor value = checked(values);
        long[] shape = value.shape().dimensions();
        if (shape.length != 2 || indices == null || indices.length == 0
                || indices.length != shape[0]) {
            throw new IllegalArgumentException("scatter needs row indices matching the values");
        }
        long[] target = targetShape.dimensions();
        if (target.length != 2 || target[1] != shape[1]) {
            throw new IllegalArgumentException("target shape must be 2D with matching columns");
        }
        for (long index : indices) {
            if (index < 0 || index >= target[0]) {
                throw new IndexOutOfBoundsException("scatter index " + index
                        + " outside " + target[0]);
            }
        }
        int columns = checkedIntSize(shape[1], "scatter");
        double[] data = value.toArray();
        double[] result = new double[checkedIntSize(targetShape.size(), "scatter")];
        for (int i = 0; i < indices.length; i++) {
            int row = (int) indices[i];
            for (int c = 0; c < columns; c++) {
                // repeated indices add (scatter-add semantics)
                result[row * columns + c] += data[i * columns + c];
            }
        }
        return new CpuTensor(targetShape, value.dtype(), result);
    }

    @Override
    public Tensor relu(Tensor tensor) {
        return elementwise(checked(tensor), null, Math::max);
    }

    private Tensor elementwise(CpuTensor left, CpuTensor right,
                               java.util.function.DoubleBinaryOperator op) {
        if (right == null) {
            double[] a = left.toArray();
            double[] result = new double[a.length];
            for (int i = 0; i < a.length; i++) {
                result[i] = op.applyAsDouble(a[i], 0.0);
            }
            return new CpuTensor(left.shape(), left.dtype(), result);
        }
        long[] outShape = broadcastShape(left.shape(), right.shape());
        Shape shape = Shape.of(outShape);
        int totalSize = checkedIntSize(shape.size(), "elementwise");
        double[] a = left.toArray();
        double[] b = right.toArray();
        double[] result = new double[totalSize];
        long[] aDims = left.shape().dimensions();
        long[] bDims = right.shape().dimensions();
        long[] outStrides = stridesOf(outShape);
        long[] aStrides = stridesOf(aDims);
        long[] bStrides = stridesOf(bDims);
        for (long flat = 0; flat < totalSize; flat++) {
            result[(int) flat] = op.applyAsDouble(
                    a[(int) broadcastOffset(flat, outShape, outStrides, aDims, aStrides)],
                    b[(int) broadcastOffset(flat, outShape, outStrides, bDims, bStrides)]);
        }
        return new CpuTensor(shape, left.dtype(), result);
    }

    /**
     * NumPy-style broadcasting, documented and tested: shapes align on
     * the right, dimension 1 stretches, anything else fails typed.
     */
    static long[] broadcastShape(Shape left, Shape right) {
        long[] a = left.dimensions();
        long[] b = right.dimensions();
        int rank = Math.max(a.length, b.length);
        long[] out = new long[rank];
        for (int i = 0; i < rank; i++) {
            long da = i < rank - a.length ? 1 : a[i - (rank - a.length)];
            long db = i < rank - b.length ? 1 : b[i - (rank - b.length)];
            if (da != db && da != 1 && db != 1) {
                throw new IllegalArgumentException("shapes " + left + " and " + right
                        + " do not broadcast");
            }
            out[i] = Math.max(da, db);
        }
        return out;
    }

    private static long[] stridesOf(long[] dims) {
        long[] strides = new long[dims.length];
        long stride = 1;
        for (int i = dims.length - 1; i >= 0; i--) {
            strides[i] = stride;
            stride *= dims[i];
        }
        return strides;
    }

    private static long broadcastOffset(long flat, long[] outShape, long[] outStrides,
                                        long[] inShape, long[] inStrides) {
        long offset = 0;
        int shift = outShape.length - inShape.length;
        for (int i = inShape.length - 1; i >= 0; i--) {
            int outAxis = i + shift;
            long coordinate = (flat / outStrides[outAxis]) % outShape[outAxis];
            long inCoordinate = inShape[i] == 1 ? 0 : coordinate;
            offset += inCoordinate * inStrides[i];
        }
        return offset;
    }

    @Override
    public Tensor reshape(Tensor tensor, Shape shape) {
        CpuTensor value = checked(tensor);
        if (value.shape().size() != shape.size()) {
            throw new IllegalArgumentException("reshape needs the same element count");
        }
        return value.view(shape, 0);
    }

    @Override
    public Tensor transpose(Tensor tensor) {
        CpuTensor value = checked(tensor);
        long[] shape = value.shape().dimensions();
        if (shape.length != 2) {
            throw new IllegalArgumentException("transpose needs a 2D tensor");
        }
        int rows = checkedIntSize(shape[0], "transpose");
        int columns = checkedIntSize(shape[1], "transpose");
        double[] result = new double[checkedIntSize((long) rows * columns, "transpose")];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < columns; c++) {
                result[c * rows + r] = value.get(r, c);
            }
        }
        return new CpuTensor(Shape.of(columns, rows), value.dtype(), result);
    }

    @Override
    public Tensor zeros(Shape shape, DType dtype, Device device) {
        requireSupported(dtype, device);
        return new CpuTensor(shape, dtype, new double[checkedIntSize(shape.size(), "zeros")]);
    }

    @Override
    public Tensor fill(Shape shape, double value, DType dtype, Device device) {
        requireSupported(dtype, device);
        double[] data = new double[checkedIntSize(shape.size(), "fill")];
        java.util.Arrays.fill(data, value);
        return new CpuTensor(shape, dtype, data);
    }

    @Override
    public Tensor random(Shape shape, DType dtype, Device device, long seed) {
        requireSupported(dtype, device);
        double[] data = new double[checkedIntSize(shape.size(), "random")];
        // audit 2026-10-10 (SpotBugs DMI_RANDOM): SplittableRandom is not a
        // java.util.Random, so the create-use-once heuristic does not fire;
        // seeded sequences stay deterministic for the conformance suite
        java.util.SplittableRandom random = new java.util.SplittableRandom(seed);
        for (int i = 0; i < data.length; i++) {
            data[i] = random.nextDouble() * 2 - 1;
        }
        return new CpuTensor(shape, dtype, data);
    }

    @Override
    public Tensor batchMatmul(Tensor left, Tensor right) {
        CpuTensor a = checked(left);
        CpuTensor b = checked(right);
        long[] aShape = a.shape().dimensions();
        long[] bShape = b.shape().dimensions();
        if (aShape.length != 3 || bShape.length != 3
                || aShape[0] != bShape[0] || aShape[2] != bShape[1]) {
            throw new IllegalArgumentException("batchMatmul needs [batch, m, k] x [batch, k, n]");
        }
        int batch = checkedIntSize(aShape[0], "batchMatmul");
        int rows = checkedIntSize(aShape[1], "batchMatmul");
        int inner = checkedIntSize(aShape[2], "batchMatmul");
        int columns = checkedIntSize(bShape[2], "batchMatmul");
        int resultSize = checkedIntSize(Math.multiplyExact((long) batch * rows, columns), "batchMatmul");
        double[] result = new double[resultSize];
        double[] aData = a.toArray();
        double[] bData = b.toArray();
        for (int bb = 0; bb < batch; bb++) {
            for (int r = 0; r < rows; r++) {
                for (int k = 0; k < inner; k++) {
                    double aValue = aData[(bb * rows + r) * inner + k];
                    for (int c = 0; c < columns; c++) {
                        result[(bb * rows + r) * columns + c] +=
                                aValue * bData[(bb * inner + k) * columns + c];
                    }
                }
            }
        }
        return new CpuTensor(Shape.of(batch, rows, columns), a.dtype(), result);
    }

    @Override
    public Tensor logSoftmax(Tensor tensor) {
        CpuTensor value = checked(tensor);
        long[] dims = value.shape().dimensions();
        int cols = (int) dims[dims.length - 1];
        double[] data = value.toArray();
        double[] result = new double[data.length];
        int rows = data.length / cols;
        for (int r = 0; r < rows; r++) {
            int rowOffset = r * cols;
            double max = Double.NEGATIVE_INFINITY;
            for (int c = 0; c < cols; c++) {
                max = Math.max(max, data[rowOffset + c]);
            }
            double total = 0;
            for (int c = 0; c < cols; c++) {
                total += Math.exp(data[rowOffset + c] - max);
            }
            double logTotal = Math.log(total);
            for (int c = 0; c < cols; c++) {
                result[rowOffset + c] = data[rowOffset + c] - max - logTotal;
            }
        }
        return new CpuTensor(value.shape(), value.dtype(), result);
    }

    @Override
    public Tensor slice(Tensor tensor, long from, long to) {
        CpuTensor value = checked(tensor);
        long[] shape = value.shape().dimensions();
        if (shape.length != 2 || from < 0 || to > shape[0] || from >= to) {
            throw new IllegalArgumentException("slice needs 0 <= from < to <= rows of a 2D tensor");
        }
        int columns = (int) shape[1];
        return value.view(Shape.of(to - from, columns), (int) (from * columns));
    }

    @Override
    public Object unwrap(Tensor tensor) {
        return checked(tensor).toArray();
    }

    private void requireSupported(DType dtype, Device device) {
        if (!supports(dtype, device)) {
            throw new IllegalArgumentException("cpu backend does not support dtype="
                    + dtype + ", device=" + device);
        }
    }

    private static int checkedIntSize(long size, String op) {
        if (size < 0 || size > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException(op + " size " + size
                    + " exceeds the reference backend limit");
        }
        return (int) size;
    }

    private CpuTensor checked(Tensor tensor) {
        if (!(tensor instanceof CpuTensor)) {
            throw new IllegalArgumentException("the cpu backend executes cpu tensors only");
        }
        CpuTensor value = (CpuTensor) tensor;
        value.requireOpen();
        return value;
    }

    /**
     * The reference tensor implementation (public so accelerated backends
     * share it behind the same API). Results own their storage; views
     * share the parent storage and closing a view never frees shared
     * data (ADR-024).
     */
    public static final class CpuTensor implements Tensor {

        private final Shape shape;
        private final DType dtype;
        private volatile double[] storage;
        private final int offset;
        private final int length;
        private final boolean view;
        // The counter must not retain the backing array after the last handle closes.
        private final AtomicLong revision;

        private CpuTensor(Shape shape, DType dtype, double[] owned) {
            this(shape, dtype, owned, 0, owned.length, false, new AtomicLong());
        }

        public CpuTensor(Shape shape, DType dtype, double[] storage, double[] sharedWith) {
            this(shape, dtype, storage, 0, (int) shape.size(), sharedWith);
        }

        public CpuTensor(Shape shape, DType dtype, double[] storage,
                         int offset, int length, double[] sharedWith) {
            // Public constructors accept externally mutable arrays. A private
            // counter could miss a write through the original array.
            this(shape, dtype, storage, offset, length, sharedWith != null, null);
        }

        private CpuTensor(Shape shape, DType dtype, double[] storage, int offset,
                          int length, boolean view, AtomicLong revision) {
            this.shape = shape;
            this.dtype = dtype;
            // audit 2026-10-10: NO defensive copies here - views intentionally
            // alias the parent storage (ADR-024, isView()); copying would
            // silently detach views from their parent. SpotBugs EI_EXPOSE_REP2
            // for this constructor is excluded with this justification.
            this.storage = storage;
            this.offset = offset;
            this.length = length;
            this.view = view;
            this.revision = revision;
        }

        private CpuTensor view(Shape shape, int start) {
            return new CpuTensor(shape, dtype, storage(), offset + start,
                    (int) shape.size(), true, revision);
        }

        @Override
        public long mutationVersion() {
            requireOpen();
            return revision == null ? -1 : revision.get();
        }

        @Override
        public Shape shape() {
            return shape;
        }

        @Override
        public DType dtype() {
            return dtype;
        }

        @Override
        public Device device() {
            return Device.CPU;
        }

        @Override
        public double get(long... index) {
            return storage()[offset + (int) shape.offsetOf(index)];
        }

        @Override
        public double[] toArray() {
            return Arrays.copyOfRange(storage(), offset, offset + length);
        }

        double[] storage() {
            double[] current = storage;
            if (current == null) {
                throw new CortexJException("CORTEXJ-TENSOR-0004",
                        "tensor is closed", "Recreate the tensor.");
            }
            return current;
        }

        @Override
        public boolean isView() {
            return view;
        }

        @Override
        public Tensor to(Device device) {
            requireOpen();
            if (device == Device.CPU || device == Device.AUTO) {
                return view(shape, 0);
            }
            CortexJException failure = new CortexJException("CORTEXJ-TENSOR-0003",
                    "the cpu reference backend cannot transfer to " + device,
                    "Add an accelerated backend module for " + device + ".");
            failure.detail("backend", BACKEND_ID);
            throw failure;
        }

        @Override
        public void setAll(double[] values) {
            requireOpen();
            if (values == null || values.length != length) {
                throw new IllegalArgumentException("value count "
                        + (values == null ? 0 : values.length)
                        + " does not match tensor size " + length);
            }
            double[] target = storage();
            // Re-loading identical shard weights between micro-batches is a no-op.
            if (!Arrays.equals(target, offset, offset + length, values, 0, length)) {
                System.arraycopy(values, 0, target, offset, length);
                if (revision != null) {
                    revision.incrementAndGet();
                }
            }
        }

        public void requireOpen() {
            storage();
        }
        @Override
        public void close() {
            // GC-managed storage: close releases the reference; a view's
            // close never frees the shared parent data (ADR-024)
            storage = null;
        }
    }
}
