package io.cortexj.data.duckdb;

import io.cortexj.data.Frame;
import io.cortexj.data.jdbc.JdbcFrame;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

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
        CSV("read_csv_auto(?, header=true, allow_quoted_nulls=false)"),
        JSONL("read_json_auto(?, format='newline_delimited')"),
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
        try (Connection connection = open(file)) {
            return JdbcFrame.read(connection, "SELECT * FROM " + format.reader, file.toString());
        } catch (SQLException e) {
            throw new IOException("Cannot read " + format, e);
        }
    }

    /** Consume the native Arrow C stream within the callback. Neither reader nor vectors may escape. */
    public static void arrow(Path path, Format format, ArrowConsumer consumer) throws IOException {
        Path file = local(path);
        try (Connection connection = open(file);
             var statement = connection.prepareStatement("SELECT * FROM " + format.reader)) {
            statement.setString(1, file.toString());
            try (var result = statement.executeQuery();
                 var allocator = new org.apache.arrow.memory.RootAllocator(Long.MAX_VALUE);
                 var reader = (org.apache.arrow.vector.ipc.ArrowReader)
                         result.unwrap(org.duckdb.DuckDBResultSet.class).arrowExportStream(allocator, 2048)) {
                consumer.accept(reader);
            }
        } catch (SQLException e) {
            throw new IOException("Cannot export DuckDB Arrow batches", e);
        }
    }

    @FunctionalInterface
    public interface ArrowConsumer {
        void accept(org.apache.arrow.vector.ipc.ArrowReader reader) throws IOException;
    }

    public static Frame readCsv(Path path) throws IOException { return read(path, Format.CSV); }
    public static Frame readJsonLines(Path path) throws IOException { return read(path, Format.JSONL); }
    public static Frame readParquet(Path path) throws IOException { return read(path, Format.PARQUET); }
}
