package io.cortexj.data.parquet;

import io.cortexj.data.ColType;
import io.cortexj.data.Column;
import io.cortexj.data.Frame;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.hadoop.ParquetFileReader;
import org.apache.parquet.hadoop.ParquetReader;
import org.apache.parquet.hadoop.example.GroupReadSupport;
import org.apache.parquet.hadoop.metadata.ParquetMetadata;
import org.apache.parquet.schema.LogicalTypeAnnotation;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.PrimitiveType;
import org.apache.parquet.schema.Type;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

public final class ParquetFrame {

    private ParquetFrame() {
    }

    public static Frame read(Path path) throws IOException {
        org.apache.hadoop.fs.Path hadoopPath =
                new org.apache.hadoop.fs.Path(path.toUri());
        MessageType schema = readSchema(hadoopPath);
        List<String> names = new ArrayList<String>();
        List<ColType> types = new ArrayList<ColType>();
        List<PrimitiveType> primitives = new ArrayList<>();
        for (Type field : schema.getFields()) {
            names.add(field.getName());
            types.add(columnType(field));
            primitives.add(field.asPrimitiveType());
        }
        List<List<Object>> columns = new ArrayList<List<Object>>();
        for (int i = 0; i < names.size(); i++) {
            columns.add(new ArrayList<Object>());
        }
        ParquetReader.Builder<Group> builder =
                ParquetReader.builder(new GroupReadSupport(), hadoopPath);
        ParquetReader<Group> reader = builder.build();
        try {
            Group group;
            while ((group = reader.read()) != null) {
                for (int i = 0; i < names.size(); i++) {
                    columns.get(i).add(cell(group, primitives.get(i)));
                }
            }
        } finally {
            reader.close();
        }
        List<Column<?>> frameColumns = new ArrayList<Column<?>>(names.size());
        for (int i = 0; i < names.size(); i++) {
            frameColumns.add(typedColumn(names.get(i), types.get(i), columns.get(i)));
        }
        return new SimpleFrame(new Schema(names, types), frameColumns);
    }

    private static MessageType readSchema(org.apache.hadoop.fs.Path path) throws IOException {
        ParquetFileReader reader = ParquetFileReader.open(
                new org.apache.hadoop.conf.Configuration(), path);
        try {
            ParquetMetadata metadata = reader.getFooter();
            return metadata.getFileMetaData().getSchema();
        } finally {
            reader.close();
        }
    }

    private static ColType columnType(Type field) throws IOException {
        if (!field.isPrimitive()) {
            throw new IOException("nested Parquet field is not supported: " + field.getName());
        }
        if (field.isRepetition(Type.Repetition.REPEATED)) {
            throw new IOException("repeated Parquet field is not supported: " + field.getName());
        }
        var logical = field.getLogicalTypeAnnotation();
        if (logical instanceof LogicalTypeAnnotation.DecimalLogicalTypeAnnotation
                || logical instanceof LogicalTypeAnnotation.StringLogicalTypeAnnotation) {
            return ColType.STRING;
        }
        if (logical != null && !(logical instanceof LogicalTypeAnnotation.IntLogicalTypeAnnotation integer
                && integer.isSigned())) {
            throw new IOException("Unsupported logical type " + logical + " for column " + field.getName());
        }
        var primitive = field.asPrimitiveType().getPrimitiveTypeName();
        switch (primitive) {
            case INT32:
            case INT64:
                return ColType.LONG;
            case FLOAT:
            case DOUBLE:
                return ColType.DOUBLE;
            case BOOLEAN:
                return ColType.BOOLEAN;
            default:
                throw new IOException("unsupported Parquet type " + primitive + ": " + field.getName());
        }
    }

    private static Object cell(Group group, PrimitiveType field) throws IOException {
        String name = field.getName();
        if (group.getFieldRepetitionCount(name) == 0) return null;
        var primitive = field.getPrimitiveTypeName();
        if (field.getLogicalTypeAnnotation() instanceof LogicalTypeAnnotation.DecimalLogicalTypeAnnotation decimal) {
            BigInteger unscaled = switch (primitive) {
                case INT32 -> BigInteger.valueOf(group.getInteger(name, 0));
                case INT64 -> BigInteger.valueOf(group.getLong(name, 0));
                case BINARY, FIXED_LEN_BYTE_ARRAY -> new BigInteger(group.getBinary(name, 0).getBytes());
                default -> throw new IOException("Unsupported DECIMAL storage for column " + name);
            };
            BigDecimal value = new BigDecimal(unscaled, decimal.getScale());
            if (value.precision() > decimal.getPrecision()) {
                throw new IOException("DECIMAL exceeds declared precision for column " + name);
            }
            return value.toPlainString();
        }
        switch (primitive) {
            case INT32:
                return Long.valueOf(group.getInteger(name, 0));
            case INT64:
                return Long.valueOf(group.getLong(name, 0));
            case FLOAT:
                return Double.valueOf(group.getFloat(name, 0));
            case DOUBLE:
                return Double.valueOf(group.getDouble(name, 0));
            case BOOLEAN:
                return Boolean.valueOf(group.getBoolean(name, 0));
            case BINARY:
                return group.getString(name, 0);
            default:
                throw new IOException("unsupported Parquet type " + primitive + ": " + name);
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
