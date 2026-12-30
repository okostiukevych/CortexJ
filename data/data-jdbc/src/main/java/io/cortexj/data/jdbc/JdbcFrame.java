package io.cortexj.data.jdbc;

import io.cortexj.data.ColType;
import io.cortexj.data.Column;
import io.cortexj.data.Frame;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * JDBC adapter (ADR-019): reads a query result as a CortexJ frame.
 * Types map from JDBC metadata: BIGINT/INTEGER → LONG, DOUBLE/FLOAT/REAL
 * → DOUBLE, BOOLEAN → BOOLEAN, DECIMAL/NUMERIC → exact plain text.
 * Binary data maps to lowercase hex, BIT to its bit string. Zero
 * third-party dependencies.
 */
public final class JdbcFrame {

    private JdbcFrame() {
    }

    public static Frame read(Connection connection, String query, Object... parameters)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (ResultSet resultSet = statement.executeQuery()) {
                return read(resultSet);
            }
        }
    }

    public static Frame read(ResultSet resultSet) throws SQLException {
        ResultSetMetaData metadata = resultSet.getMetaData();
        int width = metadata.getColumnCount();
        List<String> names = new ArrayList<String>(width);
        List<ColType> types = new ArrayList<ColType>(width);
        int[] jdbcTypes = new int[width];
        for (int c = 1; c <= width; c++) {
            names.add(metadata.getColumnLabel(c));
            int type = metadata.getColumnType(c);
            jdbcTypes[c - 1] = type;
            types.add(columnType(type));
        }
        List<List<Object>> columns = new ArrayList<List<Object>>(width);
        for (int c = 0; c < width; c++) {
            columns.add(new ArrayList<Object>());
        }
        while (resultSet.next()) {
            for (int c = 1; c <= width; c++) {
                columns.get(c - 1).add(cell(resultSet, c, jdbcTypes[c - 1]));
            }
        }
        List<Column<?>> frameColumns = new ArrayList<Column<?>>(width);
        for (int c = 0; c < width; c++) {
            frameColumns.add(typedColumn(names.get(c), types.get(c), columns.get(c)));
        }
        return new SimpleFrame(new Schema(names, types), frameColumns);
    }

    private static Object cell(ResultSet result, int column, int type) throws SQLException {
        return switch (type) {
            case Types.DECIMAL, Types.NUMERIC -> {
                BigDecimal value = result.getBigDecimal(column);
                yield value == null ? null : value.toPlainString();
            }
            case Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> {
                byte[] bytes = result.getBytes(column);
                yield bytes == null ? null : HexFormat.of().formatHex(bytes);
            }
            case Types.BIT -> {
                String bits = result.getString(column);
                if (bits == null || bits.matches("[01]+")) yield bits;
                if ("true".equalsIgnoreCase(bits)) yield "1";
                if ("false".equalsIgnoreCase(bits)) yield "0";
                throw new SQLException("Cannot decode JDBC BIT column " + column);
            }
            case Types.BOOLEAN -> {
                boolean value = result.getBoolean(column);
                yield result.wasNull() ? null : value;
            }
            default -> result.getObject(column);
        };
    }

    private static ColType columnType(int jdbcType) {
        return switch (jdbcType) {
            case Types.BIGINT, Types.INTEGER,
                 Types.SMALLINT, Types.TINYINT -> ColType.LONG;
            case Types.DOUBLE, Types.FLOAT,
                 Types.REAL -> ColType.DOUBLE;
            case Types.BOOLEAN -> ColType.BOOLEAN;
            default -> ColType.STRING;
        };
    }

    private static Column<?> typedColumn(String name, ColType type, List<Object> values) {
        switch (type) {
            case LONG: {
                List<Long> typed = new ArrayList<Long>(values.size());
                for (Object value : values) {
                    typed.add(value == null ? null : ((Number) value).longValue());
                }
                return new SimpleColumn<Long>(name, Long.class, typed);
            }
            case DOUBLE: {
                List<Double> typed = new ArrayList<Double>(values.size());
                for (Object value : values) {
                    typed.add(value == null ? null : ((Number) value).doubleValue());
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
                    typed.add(value == null ? null : String.valueOf(value));
                }
                return new SimpleColumn<String>(name, String.class, typed);
            }
        }
    }
}
