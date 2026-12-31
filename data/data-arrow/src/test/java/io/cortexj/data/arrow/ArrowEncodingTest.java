package io.cortexj.data.arrow;

import io.cortexj.data.ColType;
import io.cortexj.data.Fingerprint;
import io.cortexj.data.Frame;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.Float2Vector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.ipc.ArrowFileWriter;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.ipc.ArrowWriter;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.DictionaryEncoding;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ArrowEncodingTest {

    @TempDir Path dir;

    private ArrowWriter writer(VectorSchemaRoot root, DictionaryProvider dictionaries, boolean stream)
            throws IOException {
        var out = Channels.newChannel(Files.newOutputStream(dir.resolve("input.arrow")));
        return stream ? new ArrowStreamWriter(root, dictionaries, out) : new ArrowFileWriter(root, dictionaries, out);
    }

    private Frame read(boolean stream) throws IOException {
        Path path = dir.resolve("input.arrow");
        if (!stream) return ArrowFrame.read(path);
        try (var input = Files.newInputStream(path)) {
            return ArrowFrame.readStream(input);
        }
    }

    @Test
    void dictionaryFilePreservesLogicalIdentity() throws IOException {
        checkColours(false);
    }

    @Test
    void dictionaryStreamPreservesLogicalIdentity() throws IOException {
        checkColours(true);
    }

    private void checkColours(boolean stream) throws IOException {
        writeColours(stream, "red", null, 0L, 1L, null, 2L);
        Frame red = read(stream);
        writeColours(stream, "green", null, 0L, 1L, null, 2L);
        Frame green = read(stream);
        assertNotEquals(Fingerprint.ofFrame(red), Fingerprint.ofFrame(green));
        assertColours(red, "red", "blue", null, null);
        assertColours(green, "green", "blue", null, null);
    }

    private static void assertColours(Frame frame, String... values) {
        Frame plain = new SimpleFrame(new Schema(List.of("colour"), List.of(ColType.STRING)),
                List.of(new SimpleColumn<>("colour", String.class, Arrays.asList(values))));
        assertEquals(plain.schema().types(), frame.schema().types());
        assertEquals(plain.rows(), frame.rows());
        assertEquals(Fingerprint.ofFrame(plain), Fingerprint.ofFrame(frame));
    }

    @Test
    void replacementDictionaryAppliesOnlyToLaterBatches() throws IOException {
        writeColours(true, "red", "green", 0L, 1L);
        assertColours(read(true), "red", "blue", "green", "blue");
    }

    @Test
    void emptyDictionaryBatchKeepsValueType() throws IOException {
        for (boolean stream : List.of(false, true)) {
            writeColours(stream, "red", null);
            assertColours(read(stream));
        }
    }

    @Test
    void invalidIndicesFailBeforeNarrowing() throws IOException {
        for (boolean stream : List.of(false, true)) {
            for (long invalid : new long[]{-1, 3, 1L << 32}) {
                writeColours(stream, "red", null, invalid);
                assertThrows(IOException.class, () -> read(stream));
            }
        }
    }

    private void writeColours(boolean stream, String first, String replacement, Long... keys) throws IOException {
        var indexType = new ArrowType.Int(64, true);
        var encoding = new DictionaryEncoding(7L, false, indexType);
        var field = new FieldType(true, indexType, encoding);
        try (var allocator = new RootAllocator();
             var colours = new VarCharVector("values", allocator);
             var root = VectorSchemaRoot.of(new BigIntVector("colour", field, allocator))) {
            colours.allocateNew();
            setColours(colours, first);
            var indices = (BigIntVector) root.getVector(0);
            indices.allocateNew();
            for (int i = 0; i < keys.length; i++) {
                if (keys[i] == null) indices.setNull(i);
                else indices.setSafe(i, keys[i]);
            }
            root.setRowCount(keys.length);
            var provider = new DictionaryProvider.MapDictionaryProvider(new Dictionary(colours, encoding));
            try (var writer = writer(root, provider, stream)) {
                writer.start();
                writer.writeBatch();
                if (replacement != null) {
                    setColours(colours, replacement);
                    writer.writeBatch();
                }
                writer.end();
            }
        }
    }

    private static void setColours(VarCharVector colours, String first) {
        colours.reset();
        colours.setSafe(0, first.getBytes(StandardCharsets.UTF_8));
        colours.setSafe(1, "blue".getBytes(StandardCharsets.UTF_8));
        colours.setNull(2);
        colours.setValueCount(3);
    }

    @Test
    void dictionaryHalfPrecisionUsesValuesAlongsidePlainColumns() throws IOException {
        var indexType = new ArrowType.Int(32, true);
        var encoding = new DictionaryEncoding(9L, false, indexType);
        var field = new FieldType(true, indexType, encoding);
        try (var allocator = new RootAllocator();
             var halves = new Float2Vector("values", allocator);
             var root = VectorSchemaRoot.of(new IntVector("id", allocator),
                     new IntVector("score", field, allocator))) {
            halves.allocateNew();
            halves.setSafe(0, (short) 0x3c00);
            halves.setSafe(1, (short) 0xc000);
            halves.setValueCount(2);
            root.allocateNew();
            var ids = (IntVector) root.getVector(0);
            var keys = (IntVector) root.getVector(1);
            ids.setSafe(0, 42);
            ids.setSafe(1, 43);
            keys.setSafe(0, 1);
            keys.setSafe(1, 0);
            root.setRowCount(2);
            var provider = new DictionaryProvider.MapDictionaryProvider(new Dictionary(halves, encoding));
            for (boolean stream : List.of(false, true)) {
                try (var writer = writer(root, provider, stream)) {
                    writer.start();
                    writer.writeBatch();
                    writer.end();
                }
                Frame result = read(stream);
                assertEquals(List.of(ColType.LONG, ColType.DOUBLE), result.schema().types());
                assertEquals(List.of(List.of("42", "-2.0"), List.of("43", "1.0")), result.rows());
            }
        }
    }

    @Test
    void halfPrecisionFilePreservesValues() throws IOException {
        checkHalf(false);
    }

    @Test
    void halfPrecisionStreamPreservesValues() throws IOException {
        checkHalf(true);
    }

    private void checkHalf(boolean stream) throws IOException {
        int[] bits = {0x3c00, 0xc000, 0x0000, 0x8000, 0x0001, 0x7bff, 0x7c00, 0xfc00, 0x7e00};
        List<Double> values = Arrays.asList(1.0, -2.0, 0.0, -0.0, 0x1.0p-24, 65504.0,
                Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, Double.NaN, null);
        try (var allocator = new RootAllocator();
             var root = VectorSchemaRoot.of(new Float2Vector("half", allocator))) {
            var half = (Float2Vector) root.getVector(0);
            half.allocateNew();
            for (int i = 0; i < bits.length; i++) half.setSafe(i, (short) bits[i]);
            half.setNull(bits.length);
            root.setRowCount(values.size());
            try (var writer = writer(root, null, stream)) {
                writer.start();
                writer.writeBatch();
                writer.end();
            }
        }
        Frame actual = read(stream);
        Frame expected = new SimpleFrame(new Schema(List.of("half"), List.of(ColType.DOUBLE)),
                List.of(new SimpleColumn<>("half", Double.class, values)));
        assertEquals(expected.schema().types(), actual.schema().types());
        assertEquals(expected.rows(), actual.rows());
        assertEquals(Fingerprint.ofFrame(expected), Fingerprint.ofFrame(actual));
    }
}
