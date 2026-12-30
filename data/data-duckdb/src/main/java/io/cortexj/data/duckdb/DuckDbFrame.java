package io.cortexj.data.duckdb;

import io.cortexj.data.ColType;
import io.cortexj.data.Frame;
import io.cortexj.data.arrow.ArrowFrame;
import io.cortexj.data.csv.CsvFrame;
import io.cortexj.data.json.JsonLinesFrame;
import io.cortexj.data.jdbc.JdbcFrame;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.ipc.ArrowStreamReader;

/**
 * Embedded DuckDB analytical SQL adapter for local Parquet, CSV, JSONL, and
 * in-memory SQL dataset curation (#270).
 *
 * <p>Opens connections in safe default mode (disables unsigned/autoinstall
 * external extensions) so untrusted queries cannot silently fetch remote
 * binaries.</p>
 */
public final class DuckDbFrame {

    private DuckDbFrame() {
    }

    public static Connection openSafeInMemory() throws SQLException {
        return open(null);
    }

    private static Connection open(Path approvedFile) throws SQLException {
        Properties props = new Properties();
        props.setProperty("allow_unsigned_extensions", "false");
        Connection connection = DriverManager.getConnection("jdbc:duckdb:", props);
        try (Statement st = connection.createStatement()) {
            st.execute("SET autoinstall_known_extensions = false");
            st.execute("SET autoload_known_extensions = false");
            st.execute("SET allow_community_extensions = false");
            if (approvedFile != null) {
                // Only the fixed file readers can grant this exception. Never accept a URL or glob.
                try (var allow = connection.prepareStatement("SET allowed_paths = [?]")) {
                    allow.setString(1, approvedFile.toString());
                    allow.execute();
                }
            }
            st.execute("SET enable_external_access = false");
            st.execute("SET lock_configuration = true");
            return connection;
        } catch (SQLException | RuntimeException failure) {
            try {
                connection.close();
            } catch (SQLException close) {
                failure.addSuppressed(close);
            }
            throw failure;
        }
    }

    public static Frame query(String sql, Object... parameters) throws IOException {
        if (sql == null || sql.isBlank()) throw new IllegalArgumentException("SQL query must not be empty");
        try (Connection conn = openSafeInMemory()) {
            return JdbcFrame.read(conn, sql, parameters);
        } catch (SQLException e) {
            throw new IOException("DuckDB query failed", e);
        }
    }

    public enum Format {
        CSV("read_csv_auto(?, header=true, allow_quoted_nulls=false, sample_size=-1)"),
        JSONL("read_json_auto(?, format='newline_delimited', sample_size=-1)"),
        PARQUET("read_parquet(?)");

        private final String reader;
        Format(String reader) { this.reader = reader; }
    }

    /** Query execution and file IO are deferred to read(). The resulting frame is materialized. */
    public static io.cortexj.data.DataSource<java.util.List<String>> source(Path path, Format format) {
        return () -> new io.cortexj.data.FrameDataset(read(path, format));
    }

    private static Path local(Path path) throws IOException {
        if (path == null || path.getFileSystem() != java.nio.file.FileSystems.getDefault()
                || !Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Expected a regular local input file");
        }
        return path.toRealPath();
    }

    private static Frame read(Path path, Format format) throws IOException {
        Path file = local(path);
        try (Connection connection = open(file);
             var statement = connection.prepareStatement("SELECT * FROM " + format.reader)) {
            statement.setString(1, file.toString());
            try (var result = statement.executeQuery()) {
                if (mapInsteadOfRecords(format, result.getMetaData())) return JsonLinesFrame.read(file);
                Frame frame = JdbcFrame.read(result);
                return format != Format.PARQUET && needsExactText(frame) ? exactText(file, format) : frame;
            }
        } catch (SQLException e) {
            throw new IOException("Cannot read " + format, e);
        }
    }

    // DuckDB exposes a synthetic MAP named "json" for a file of empty objects.
    // Let the flat reader check the source instead of dropping a real column by name.
    private static boolean mapInsteadOfRecords(Format format, ResultSetMetaData meta) throws SQLException {
        return format == Format.JSONL && meta.getColumnCount() == 1
                && "json".equals(meta.getColumnLabel(1)) && meta.getColumnTypeName(1).startsWith("MAP(");
    }

    private static boolean needsExactText(Frame frame) {
        for (int i = 0; i < frame.schema().size(); i++) {
            if (frame.schema().types().get(i) != ColType.DOUBLE) continue;
            var column = frame.column(frame.schema().names().get(i));
            for (int row = 0; row < frame.rowCount(); row++) {
                Double value = (Double) column.get(row);
                if (value != null && Math.abs(value) >= 0x1.0p53) return true;
            }
        }
        return false;
    }

    private static Frame exactText(Path file, Format format) throws IOException {
        return format == Format.CSV ? CsvFrame.read(file) : JsonLinesFrame.read(file);
    }

    /** Consume the Arrow stream within the callback. Neither reader nor vectors may escape. */
    public static void arrow(Path path, Format format, ArrowConsumer consumer) throws IOException {
        Path file = local(path);
        try (Connection connection = open(file);
             var statement = connection.prepareStatement("SELECT * FROM " + format.reader)) {
            statement.setString(1, file.toString());
            try (var allocator = new RootAllocator(Long.MAX_VALUE)) {
                try (var result = statement.executeQuery()) {
                    var meta = result.getMetaData();
                    if (mapInsteadOfRecords(format, meta)) {
                        deliverFrame(JsonLinesFrame.read(file), allocator, consumer);
                        return;
                    }
                    int[] doubles = format == Format.PARQUET ? new int[0] : doubleColumns(meta);
                    if (doubles.length == 0) {
                        export(result, allocator, consumer);
                        return;
                    }
                    if (needsExactText(result, doubles)) {
                        deliverFrame(exactText(file, format), allocator, consumer);
                        return;
                    }
                }
                // The range check consumed the cursor. Export a fresh native stream in bounded batches.
                try (var result = statement.executeQuery()) {
                    export(result, allocator, consumer);
                }
            }
        } catch (SQLException e) {
            throw new IOException("Cannot export DuckDB Arrow batches", e);
        }
    }

    private static int[] doubleColumns(ResultSetMetaData meta) throws SQLException {
        int[] doubles = new int[meta.getColumnCount()];
        int count = 0;
        for (int c = 1; c <= doubles.length; c++) {
            if (meta.getColumnType(c) == java.sql.Types.DOUBLE) doubles[count++] = c;
        }
        return java.util.Arrays.copyOf(doubles, count);
    }

    // No batch may reach the consumer until the type of the whole column is known.
    private static boolean needsExactText(ResultSet rows, int[] doubles) throws SQLException {
        while (rows.next()) {
            for (int column : doubles) {
                if (Math.abs(rows.getDouble(column)) >= 0x1.0p53) return true;
            }
        }
        return false;
    }

    private static void export(ResultSet result, BufferAllocator allocator, ArrowConsumer consumer)
            throws SQLException, IOException {
        try (var reader = (ArrowReader) result.unwrap(org.duckdb.DuckDBResultSet.class)
                .arrowExportStream(allocator, 2048)) {
            consumer.accept(reader);
        }
    }

    private static void deliverFrame(Frame frame, BufferAllocator allocator,
                                     ArrowConsumer consumer) throws IOException {
        var bytes = new ByteArrayOutputStream();
        ArrowFrame.writeStream(frame, bytes);
        try (var reader = new ArrowStreamReader(
                new ByteArrayInputStream(bytes.toByteArray()), allocator)) {
            consumer.accept(reader);
        }
    }

    @FunctionalInterface
    public interface ArrowConsumer {
        void accept(ArrowReader reader) throws IOException;
    }

    public static Frame readCsv(Path path) throws IOException { return read(path, Format.CSV); }
    public static Frame readJsonLines(Path path) throws IOException { return read(path, Format.JSONL); }
    public static Frame readParquet(Path path) throws IOException { return read(path, Format.PARQUET); }
}
