package io.cortexj.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class SimpleFrame implements Frame {

    private final Schema schema;
    private final List<Column<?>> columns;
    private final int rowCount;

    /** A projection with no columns still has one empty tuple per input row. */
    public static SimpleFrame emptyRows(int count) {
        if (count < 0) throw new IllegalArgumentException("negative row count");
        return new SimpleFrame(count);
    }

    private SimpleFrame(int count) {
        this.schema = new Schema(List.of(), List.of());
        this.columns = List.of();
        this.rowCount = count;
    }

    public SimpleFrame(Schema schema, List<Column<?>> columns) {
        if (schema == null || columns == null) {
            throw new IllegalArgumentException("schema and columns must not be null");
        }
        if (schema.size() != columns.size()) {
            throw new IllegalArgumentException("schema and columns disagree on width");
        }
        int rows = -1;
        for (int i = 0; i < columns.size(); i++) {
            Column<?> column = columns.get(i);
            if (column == null || !schema.names().get(i).equals(column.name())) {
                throw new IllegalArgumentException("column order must follow the schema");
            }
            Class<?> expected = switch (schema.types().get(i)) {
                case BOOLEAN -> Boolean.class;
                case LONG -> Long.class;
                case DOUBLE -> Double.class;
                case STRING -> String.class;
            };
            if (column.type() != expected) {
                throw new IllegalArgumentException("Column " + column.name() + " requires " + expected.getSimpleName());
            }
            if (column.size() < 0) throw new IllegalArgumentException("negative column size");
            if (rows < 0) {
                rows = column.size();
            } else if (rows != column.size()) {
                throw new IllegalArgumentException("ragged columns are not frames");
            }
        }
        this.rowCount = Math.max(0, rows);
        this.schema = schema;
        this.columns = Collections.unmodifiableList(new ArrayList<Column<?>>(columns));
    }

    @Override
    public Schema schema() {
        return schema;
    }

    @Override
    public int rowCount() {
        return rowCount;
    }

    @Override
    public Column<?> column(String name) {
        return columns.get(schema.indexOf(name));
    }

    @Override
    public Frame head(int rows) {
        return slice(0, Math.max(0, Math.min(rows, rowCount())));
    }

    @Override
    public Frame select(String... names) {
        if (names.length == 0) return emptyRows(rowCount);
        List<String> selected = new ArrayList<String>();
        List<ColType> types = new ArrayList<ColType>();
        List<Column<?>> kept = new ArrayList<Column<?>>();
        for (String name : names) {
            int index = schema.indexOf(name);
            selected.add(name);
            types.add(schema.types().get(index));
            kept.add(columns.get(index));
        }
        return new SimpleFrame(new Schema(selected, types), kept);
    }

    @Override
    public List<List<String>> rows() {
        List<List<String>> rows = new ArrayList<List<String>>(rowCount());
        for (int r = 0; r < rowCount(); r++) {
            List<String> row = new ArrayList<String>(columns.size());
            for (Column<?> column : columns) {
                Object value = column.get(r);
                row.add(value == null ? null : String.valueOf(value));
            }
            rows.add(Collections.unmodifiableList(row));
        }
        return Collections.unmodifiableList(rows);
    }

    private Frame slice(int from, int to) {
        if (columns.isEmpty()) return emptyRows(to - from);
        List<Column<?>> sliced = new ArrayList<Column<?>>(columns.size());
        for (Column<?> column : columns) {
            sliced.add(sliceColumn(column, from, to));
        }
        return new SimpleFrame(schema, sliced);
    }

    private static <T> Column<T> sliceColumn(Column<T> column, int from, int to) {
        List<T> values = new ArrayList<T>(to - from);
        for (int i = from; i < to; i++) {
            values.add(column.get(i));
        }
        return new SimpleColumn<T>(column.name(), column.type(), values);
    }
}
