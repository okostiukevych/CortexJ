package io.cortexj.tensor;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Versioned binary {@code state_dict} serializer/deserializer for CortexJ
 * tensors and module weights (DoD §156.9, #215).
 *
 * <p>Format v1:
 * <pre>
 *   magic      : 8 bytes ASCII "CJTENSOR"
 *   version    : int32 (1)
 *   entryCount : int32
 *   entries[entryCount]:
 *     nameLen  : int32 (UTF-8 byte length)
 *     name     : byte[nameLen]
 *     dtypeLen : int32 (UTF-8 byte length)
 *     dtype    : byte[dtypeLen] (DType enum name)
 *     rank     : int32
 *     dims     : int64[rank]
 *     values   : float64[product(dims)] (IEEE-754 big-endian)
 * </pre>
 */
public final class StateDictCodec {

    public static final int FORMAT_VERSION = 1;
    private static final byte[] MAGIC = "CJTENSOR".getBytes(StandardCharsets.US_ASCII);
    private static final int MAX_ENTRIES = 100_000;
    private static final int MAX_NAME_BYTES = 16_384;
    private static final int MAX_RANK = 32;
    private static final long MAX_ELEMENTS = 100_000_000L;

    private StateDictCodec() {
    }

    /**
     * One decoded state-dict entry (immutable metadata + copied values).
     */
    public static final class Entry {
        private final String name;
        private final DType dtype;
        private final Shape shape;
        private final double[] values;

        public Entry(String name, DType dtype, Shape shape, double[] values) {
            if (name == null || name.isEmpty() || dtype == null || shape == null || values == null) {
                throw new IllegalArgumentException("name, dtype, shape, and values must be non-null");
            }
            if (values.length != shape.size()) {
                throw new IllegalArgumentException("values length " + values.length
                        + " does not match shape size " + shape.size());
            }
            this.name = name;
            this.dtype = dtype;
            this.shape = shape;
            this.values = values.clone();
        }

        public String name() {
            return name;
        }

        public DType dtype() {
            return dtype;
        }

        public Shape shape() {
            return shape;
        }

        public double[] values() {
            return values.clone();
        }
    }

    /**
     * Saves a map of named {@link Tensor}s to {@code path}.
     */
    public static void save(Map<String, Tensor> tensors, Path path) throws IOException {
        if (tensors == null || path == null) {
            throw new IllegalArgumentException("tensors and path must not be null");
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (Map.Entry<String, Tensor> e : tensors.entrySet()) {
            Tensor t = e.getValue();
            if (t == null) {
                throw new IllegalArgumentException("null tensor for key: " + e.getKey());
            }
            entries.put(e.getKey(), new Entry(e.getKey(), t.dtype(), t.shape(), t.toArray()));
        }
        saveEntries(entries, path);
    }

    /**
     * Saves a map of named {@code double[]} arrays (e.g. from {@code TensorModule.stateDict()})
     * to {@code path}. Each array is stored as a 1D {@link DType#F32} entry when no explicit shape
     * map is provided.
     */
    public static void saveArrays(Map<String, double[]> arrays, Path path) throws IOException {
        if (arrays == null || path == null) {
            throw new IllegalArgumentException("arrays and path must not be null");
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        for (Map.Entry<String, double[]> e : arrays.entrySet()) {
            double[] vals = e.getValue();
            if (vals == null || vals.length == 0) {
                throw new IllegalArgumentException("array must be non-empty for key: " + e.getKey());
            }
            entries.put(e.getKey(), new Entry(e.getKey(), DType.F32, Shape.of(vals.length), vals));
        }
        saveEntries(entries, path);
    }

    public static void saveEntries(Map<String, Entry> entries, Path path) throws IOException {
        if (entries == null || path == null) {
            throw new IllegalArgumentException("entries and path must not be null");
        }
        if (entries.size() > MAX_ENTRIES) {
            throw new IOException("Too many state_dict entries");
        }
        Map<String, Entry> sorted = new TreeMap<>();
        long remaining = MAX_ELEMENTS;
        for (Map.Entry<String, Entry> item : entries.entrySet()) {
            Entry entry = item.getValue();
            if (entry == null || !entry.name.equals(item.getKey()) || sorted.put(entry.name, entry) != null) {
                throw new IOException("Invalid or duplicate state_dict key");
            }
            remaining -= entry.values.length;
            if (remaining < 0 || entry.shape.rank() > MAX_RANK || entry.name.length() > MAX_NAME_BYTES
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(entry.name)
                    || entry.name.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) {
                throw new IOException("Invalid state_dict entry size, rank or name");
            }
        }
        Path target = path.toAbsolutePath();
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("Missing state_dict filename");
        }
        Files.createDirectories(parent);
        Path temporary = Files.createTempFile(parent, ".cjtensor-", ".tmp");
        try {
            writeEntries(sorted, temporary);
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void writeEntries(Map<String, Entry> entries, Path path) throws IOException {
        try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(path)))) {
            out.write(MAGIC);
            out.writeInt(FORMAT_VERSION);
            out.writeInt(entries.size());
            for (Entry entry : entries.values()) {
                byte[] nameBytes = entry.name.getBytes(StandardCharsets.UTF_8);
                byte[] dtypeBytes = entry.dtype.name().getBytes(StandardCharsets.UTF_8);
                out.writeInt(nameBytes.length);
                out.write(nameBytes);
                out.writeInt(dtypeBytes.length);
                out.write(dtypeBytes);
                long[] dims = entry.shape.dimensions();
                out.writeInt(dims.length);
                for (long d : dims) {
                    out.writeLong(d);
                }
                for (double v : entry.values) {
                    out.writeDouble(v);
                }
            }
        }
    }

    /**
     * Reads all {@link Entry} records from {@code path}, validating magic,
     * version, and bounds.
     */
    public static Map<String, Entry> loadEntries(Path path) throws IOException {
        if (path == null) {
            throw new IllegalArgumentException("path must not be null");
        }
        try (var channel = Files.newByteChannel(path);
             DataInputStream in = new DataInputStream(
                     new BufferedInputStream(java.nio.channels.Channels.newInputStream(channel)))) {
            long remainingBytes = channel.size() - MAGIC.length - 2L * Integer.BYTES;
            long remainingElements = MAX_ELEMENTS;
            byte[] magic = new byte[MAGIC.length];
            in.readFully(magic);
            if (!Arrays.equals(MAGIC, magic)) {
                throw new IOException("Invalid state_dict magic header");
            }
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("Unsupported state_dict format version: " + version);
            }
            int count = in.readInt();
            if (count < 0 || count > MAX_ENTRIES) {
                throw new IOException("Invalid state_dict entry count: " + count);
            }
            Map<String, Entry> out = new LinkedHashMap<>();
            for (int i = 0; i < count; i++) {
                String name = readBoundedString(in, MAX_NAME_BYTES, "name");
                String dtypeName = readBoundedString(in, 64, "dtype");
                if (out.containsKey(name)) {
                    throw new IOException("Duplicate state_dict entry");
                }
                DType dtype;
                try {
                    dtype = DType.valueOf(dtypeName);
                } catch (IllegalArgumentException badDtype) {
                    throw new IOException("Unknown dtype in state_dict: " + dtypeName, badDtype);
                }
                int rank = in.readInt();
                if (rank < 1 || rank > MAX_RANK) {
                    throw new IOException("Invalid tensor rank in state_dict: " + rank);
                }
                long[] dims = new long[rank];
                for (int d = 0; d < rank; d++) {
                    dims[d] = in.readLong();
                }
                Shape shape = Shape.of(dims);
                long size = shape.size();
                remainingBytes -= 3L * Integer.BYTES + name.getBytes(StandardCharsets.UTF_8).length
                        + dtypeName.length() + (long) rank * Long.BYTES;
                if (size > remainingElements || size > remainingBytes / Double.BYTES) {
                    throw new IOException("Truncated or oversized tensor: " + size);
                }
                remainingElements -= size;
                remainingBytes -= size * Double.BYTES;
                double[] values = new double[(int) size];
                for (int v = 0; v < values.length; v++) {
                    values[v] = in.readDouble();
                }
                out.put(name, new Entry(name, dtype, shape, values));
            }
            if (in.read() != -1) {
                throw new IOException("Trailing data in state_dict file");
            }
            return Collections.unmodifiableMap(out);
        } catch (ArithmeticException | IllegalArgumentException invalid) {
            throw new IOException("Invalid state_dict shape", invalid);
        } catch (EOFException eof) {
            throw new IOException("Truncated state_dict file", eof);
        }
    }

    /**
     * Loads a {@code state_dict} directly into backend-owned {@link Tensor}s on {@link Device#CPU}.
     */
    public static Map<String, Tensor> load(Path path, TensorBackend backend) throws IOException {
        if (backend == null) {
            throw new IllegalArgumentException("backend must not be null");
        }
        Map<String, Entry> entries = loadEntries(path);
        Map<String, Tensor> tensors = new LinkedHashMap<>();
        try {
            for (Entry entry : entries.values()) {
                tensors.put(entry.name(), backend.create(entry.values(), entry.shape(), entry.dtype(), Device.CPU));
            }
        } catch (RuntimeException | Error failure) {
            for (Tensor tensor : tensors.values()) {
                try {
                    tensor.close();
                } catch (RuntimeException closeFailure) {
                    failure.addSuppressed(closeFailure);
                }
            }
            throw failure;
        }
        return Collections.unmodifiableMap(tensors);
    }

    /**
     * Loads a {@code state_dict} as raw {@code double[]} arrays suitable for {@code TensorModule.loadStateDict}.
     */
    public static Map<String, double[]> loadArrays(Path path) throws IOException {
        Map<String, Entry> entries = loadEntries(path);
        Map<String, double[]> arrays = new LinkedHashMap<>();
        for (Entry entry : entries.values()) {
            arrays.put(entry.name(), entry.values());
        }
        return Collections.unmodifiableMap(arrays);
    }

    private static String readBoundedString(DataInputStream in, int maxBytes, String label) throws IOException {
        int len = in.readInt();
        if (len <= 0 || len > maxBytes) {
            throw new IOException("Invalid " + label + " length: " + len);
        }
        byte[] buf = new byte[len];
        in.readFully(buf);
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(buf)).toString();
    }
}
