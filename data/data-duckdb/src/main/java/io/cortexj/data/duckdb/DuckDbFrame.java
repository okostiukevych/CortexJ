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
        Properties props = new Properties();
        props.setProperty("allow_unsigned_extensions", "false");
        Connection conn = DriverManager.getConnection("jdbc:duckdb:", props);
        try (Statement st = conn.createStatement()) {
            st.execute("SET autoinstall_known_extensions = false");
            st.execute("SET autoload_known_extensions = false");
        } catch (SQLException ignored) {
            // older/newer DuckDB builds may omit one of the settings
        }
        return conn;
    }

    public static Frame query(String sql, Object... parameters) throws IOException {
        if (sql == null || sql.trim().isEmpty()) {
            throw new IllegalArgumentException("SQL query must not be empty");
        }
        try (Connection conn = openSafeInMemory()) {
            return JdbcFrame.read(conn, sql, parameters);
        } catch (SQLException e) {
            throw new IOException("DuckDB query failed: " + e.getMessage(), e);
        }
    }

    public static Frame readCsv(Path path) throws IOException {
        requireFile(path);
        return query("SELECT * FROM read_csv_auto(?, header=true)", path.toAbsolutePath().toString());
    }

    public static Frame readParquet(Path path) throws IOException {
        requireFile(path);
        return query("SELECT * FROM read_parquet(?)", path.toAbsolutePath().toString());
    }

    private static void requireFile(Path path) throws IOException {
        if (path == null || !Files.isRegularFile(path)) {
            throw new IOException("DuckDB input file does not exist: " + path);
        }
    }
}
