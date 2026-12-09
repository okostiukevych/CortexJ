package io.cortexj.data.jdbc;

import io.cortexj.data.DataSource;
import io.cortexj.data.Frame;
import io.cortexj.data.FrameDataset;
import io.cortexj.data.tck.DataSourceContract;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

class JdbcDataSourceContractTest extends DataSourceContract {

    private static Connection connection;

    @BeforeAll
    static void init() throws SQLException {
        connection = DriverManager.getConnection("jdbc:h2:mem:tck_jdbc;MODE=Legacy");
        try (Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE \"items\" (\"id\" BIGINT, \"text\" VARCHAR(64))");
            st.execute("INSERT INTO \"items\" VALUES (1, 'a'), (2, 'b'), (3, 'c')");
            st.execute("CREATE TABLE \"empty_items\" (\"id\" BIGINT, \"text\" VARCHAR(64))");
        }
    }

    @AfterAll
    static void cleanup() throws SQLException {
        if (connection != null) {
            connection.close();
        }
    }

    @Override
    protected DataSource<List<String>> sampleSource() {
        return () -> new FrameDataset(sampleFrame());
    }

    @Override
    protected Frame sampleFrame() throws IOException {
        try {
            return JdbcFrame.read(connection, "SELECT \"id\", \"text\" FROM \"items\" ORDER BY \"id\"");
        } catch (SQLException e) {
            throw new IOException(e);
        }
    }

    @Override
    protected Frame emptyFrame() throws Exception {
        return JdbcFrame.read(connection, "SELECT \"id\", \"text\" FROM \"empty_items\"");
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        try {
            return JdbcFrame.read(connection, "SELECT * FROM \"no_such_table_xyz\"");
        } catch (SQLException e) {
            throw new IOException("JDBC query failed: " + e.getMessage(), e);
        }
    }
}
