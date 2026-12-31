package io.cortexj.data.arrow;

import io.cortexj.data.ColType;
import io.cortexj.data.Column;
import io.cortexj.data.Frame;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BaseIntVector;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.BitVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.Float8Vector;
import org.apache.arrow.vector.FloatingPointVector;
import org.apache.arrow.vector.UInt8Vector;
import org.apache.arrow.vector.VarCharVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowFileReader;
import org.apache.arrow.vector.ipc.ArrowFileWriter;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.ipc.ArrowStreamReader;
import org.apache.arrow.vector.ipc.ArrowStreamWriter;
import org.apache.arrow.vector.ipc.SeekableReadChannel;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Arrow IPC file adapter (ADR-019): round-trip between Arrow files and
 * CortexJ frames. Read plain and dictionary-encoded integers, floating
 * point values, booleans and UTF-8 text. Write plain vectors.
 * The library never leaks into data-api signatures.
 */
public final class ArrowFrame {

    private ArrowFrame() {
    }

    public static Frame read(Path path) throws IOException {
        try (BufferAllocator allocator = new RootAllocator(Long.MAX_VALUE);
             FileInputStream input = new FileInputStream(path.toFile());
             ArrowFileReader reader = new ArrowFileReader(
                     new SeekableReadChannel(input.getChannel()), allocator)) {
            return readBatches(reader);
        }
    }

    /**
     * Writes the Arrow streaming format (record-batch stream): same
     * content contract as the file format, streamable framing.
     */
    public static void writeStream(Frame frame, java.io.OutputStream output) throws IOException {
        try (BufferAllocator allocator = new RootAllocator(Long.MAX_VALUE);
             VectorSchemaRoot root = VectorSchemaRoot.create(schemaFor(frame), allocator)) {
            fillRoot(frame, root);
            try (ArrowStreamWriter writer = new ArrowStreamWriter(
                    root, null, Channels.newChannel(output))) {
                writer.start();
                writer.writeBatch();
                writer.end();
            }
        }
    }

    /**
     * Reads the Arrow streaming format.
     */
    public static Frame readStream(java.io.InputStream input) throws IOException {
        try (BufferAllocator allocator = new RootAllocator(Long.MAX_VALUE);
             ArrowStreamReader reader = new ArrowStreamReader(input, allocator)) {
            return readBatches(reader);
        }
    }

    /** Materialize the remaining batches without closing the caller-owned reader. */
    public static Frame readBatches(ArrowReader reader)
            throws IOException {
        List<String> names = new ArrayList<String>();
        List<ColType> types = new ArrayList<ColType>();
        for (FieldVector vector : reader.getVectorSchemaRoot().getFieldVectors()) {
            names.add(vector.getName());
            types.add(columnType(valueVector(reader, vector).getField()));
        }
        List<List<Object>> columns = new ArrayList<List<Object>>();
        for (int i = 0; i < names.size(); i++) {
            columns.add(new ArrayList<Object>());
        }
        if (names.isEmpty()) {
            int rows = 0;
            while (reader.loadNextBatch()) {
                int batch = reader.getVectorSchemaRoot().getRowCount();
                if (batch < 0 || batch > Integer.MAX_VALUE - rows) {
                    throw new IOException("Arrow row count outside Frame range");
                }
                rows += batch;
            }
            return SimpleFrame.emptyRows(rows);
        }
        while (reader.loadNextBatch()) {
            VectorSchemaRoot root = reader.getVectorSchemaRoot();
            for (int c = 0; c < names.size(); c++) {
                readColumn(reader, root.getVector(c), root.getRowCount(), types.get(c), columns.get(c));
            }
        }
        List<Column<?>> frameColumns = new ArrayList<Column<?>>(names.size());
        for (int c = 0; c < names.size(); c++) {
            frameColumns.add(typedColumn(names.get(c), types.get(c), columns.get(c)));
        }
        return new SimpleFrame(new Schema(names, types), frameColumns);
    }

    public static void write(Frame frame, Path path) throws IOException {
        try (BufferAllocator allocator = new RootAllocator(Long.MAX_VALUE);
             VectorSchemaRoot root = VectorSchemaRoot.create(schemaFor(frame), allocator)) {
            fillRoot(frame, root);
            try (FileOutputStream output = new FileOutputStream(path.toFile());
                 ArrowFileWriter writer = new ArrowFileWriter(
                         root, null, Channels.newChannel(output))) {
                writer.start();
                writer.writeBatch();
                writer.end();
            }
        }
    }


    private static org.apache.arrow.vector.types.pojo.Schema schemaFor(Frame frame) {
        List<String> names = frame.schema().names();
        List<ColType> types = frame.schema().types();
        List<Field> fields = new ArrayList<Field>(names.size());
        for (int c = 0; c < names.size(); c++) {
            fields.add(new Field(names.get(c),
                    new FieldType(true, arrowType(types.get(c)), null), null));
        }
        return new org.apache.arrow.vector.types.pojo.Schema(fields, null);
    }

    private static void fillRoot(Frame frame, VectorSchemaRoot root) {
        List<String> names = frame.schema().names();
        List<ColType> types = frame.schema().types();
        for (int c = 0; c < names.size(); c++) {
            writeColumn(root, c, types.get(c), frame.column(names.get(c)));
        }
        root.setRowCount(frame.rowCount());
    }

    private static ArrowType arrowType(ColType type) {
        switch (type) {
            case LONG:
                return new ArrowType.Int(64, true);
            case DOUBLE:
                return new ArrowType.FloatingPoint(org.apache.arrow.vector.types.FloatingPointPrecision.DOUBLE);
            case BOOLEAN:
                return new ArrowType.Bool();
            case STRING:
            default:
                return new ArrowType.Utf8();
        }
    }

    private static ColType columnType(Field field) throws IOException {
        ArrowType type = field.getType();
        if (type instanceof ArrowType.Int integer) {
            // Use one type for the entire column, including empty batches and small values.
            if (!integer.getIsSigned() && integer.getBitWidth() == 64) return ColType.STRING;
            return ColType.LONG;
        }
        if (type instanceof ArrowType.FloatingPoint) {
            return ColType.DOUBLE;
        }
        if (type instanceof ArrowType.Bool) {
            return ColType.BOOLEAN;
        }
        if (type instanceof ArrowType.Utf8) {
            return ColType.STRING;
        }
        throw new IOException("unsupported Arrow type " + type + ": " + field.getName());
    }

    // The reader owns both vectors. Only the indices live in the record batch.
    private static FieldVector valueVector(ArrowReader reader, FieldVector vector) throws IOException {
        var encoding = vector.getField().getDictionary();
        if (encoding == null) return vector;
        var dictionary = reader.lookup(encoding.getId());
        if (dictionary == null || !(vector instanceof BaseIntVector)) {
            throw new IOException("Invalid Arrow dictionary " + encoding.getId() + " for " + vector.getName());
        }
        return dictionary.getVector();
    }

    private static void readColumn(ArrowReader reader, FieldVector vector, int rows, ColType type,
                                   List<Object> values) throws IOException {
        // A stream can replace a dictionary between batches. Copy the logical values now.
        FieldVector data = valueVector(reader, vector);
        if (data == vector) {
            for (int row = 0; row < rows; row++) values.add(cell(data, type, row));
            return;
        }
        BaseIntVector indices = (BaseIntVector) vector;
        for (int row = 0; row < rows; row++) {
            if (indices.isNull(row)) {
                values.add(null);
                continue;
            }
            long key = indices.getValueAsLong(row);
            if (key < 0 || key >= data.getValueCount()) {
                throw new IOException("Invalid dictionary index " + key + " for " + vector.getName());
            }
            values.add(cell(data, type, (int) key));
        }
    }

    private static Object cell(FieldVector data, ColType type, int row) {
        if (data.isNull(row)) return null;
        return switch (type) {
            case LONG -> ((BaseIntVector) data).getValueAsLong(row);
            // Float2Vector.getObject returns the raw binary16 bits as a Short.
            case DOUBLE -> ((FloatingPointVector) data).getValueAsDouble(row);
            case BOOLEAN -> ((BitVector) data).get(row) == 1;
            case STRING -> data instanceof UInt8Vector unsigned
                    ? Long.toUnsignedString(unsigned.get(row))
                    : new String(((VarCharVector) data).get(row), StandardCharsets.UTF_8);
        };
    }

    private static void writeColumn(VectorSchemaRoot root, int index, ColType type,
                                    Column<?> column) {
        switch (type) {
            case LONG: {
                BigIntVector vector = (BigIntVector) root.getVector(index);
                vector.allocateNew(column.size());
                for (int r = 0; r < column.size(); r++) {
                    Long value = (Long) column.get(r);
                    if (value == null) {
                        vector.setNull(r);
                    } else {
                        vector.setSafe(r, value.longValue());
                    }
                }
                vector.setValueCount(column.size());
                break;
            }
            case DOUBLE: {
                Float8Vector vector = (Float8Vector) root.getVector(index);
                vector.allocateNew(column.size());
                for (int r = 0; r < column.size(); r++) {
                    Double value = (Double) column.get(r);
                    if (value == null) {
                        vector.setNull(r);
                    } else {
                        vector.setSafe(r, value.doubleValue());
                    }
                }
                vector.setValueCount(column.size());
                break;
            }
            case BOOLEAN: {
                BitVector vector = (BitVector) root.getVector(index);
                vector.allocateNew(column.size());
                for (int r = 0; r < column.size(); r++) {
                    Boolean value = (Boolean) column.get(r);
                    if (value == null) {
                        vector.setNull(r);
                    } else {
                        vector.setSafe(r, value.booleanValue() ? 1 : 0);
                    }
                }
                vector.setValueCount(column.size());
                break;
            }
            case STRING:
            default: {
                VarCharVector vector = (VarCharVector) root.getVector(index);
                vector.allocateNew();
                for (int r = 0; r < column.size(); r++) {
                    String value = (String) column.get(r);
                    if (value == null) {
                        vector.setNull(r);
                    } else {
                        vector.setSafe(r, value.getBytes(StandardCharsets.UTF_8));
                    }
                }
                vector.setValueCount(column.size());
                break;
            }
        }
    }

    private static Column<?> typedColumn(String name, ColType type, List<Object> values) {
        switch (type) {
            case LONG: {
                List<Long> typed = new ArrayList<Long>(values.size());
                for (Object value : values) {
                    typed.add((Long) value);
                }
                return new SimpleColumn<Long>(name, Long.class, typed);
            }
            case DOUBLE: {
                List<Double> typed = new ArrayList<Double>(values.size());
                for (Object value : values) {
                    typed.add((Double) value);
                }
                return new SimpleColumn<Double>(name, Double.class, typed);
            }
            case BOOLEAN: {
                List<Boolean> typed = new ArrayList<Boolean>(values.size());
                for (Object value : values) {
                    typed.add((Boolean) value);
                }
                return new SimpleColumn<Boolean>(name, Boolean.class, typed);
            }
            case STRING:
            default: {
                List<String> typed = new ArrayList<String>(values.size());
                for (Object value : values) {
                    typed.add((String) value);
                }
                return new SimpleColumn<String>(name, String.class, typed);
            }
        }
    }
}
