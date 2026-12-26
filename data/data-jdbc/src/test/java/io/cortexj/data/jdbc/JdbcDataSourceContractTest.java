package io.cortexj.data.jdbc;

import io.cortexj.data.Frame;
import io.cortexj.data.tck.DataSourceContract;
import io.cortexj.tck.TrackContractRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class JdbcDataSourceContractTest implements DataSourceContract.Adapter {

    @Test
    void registeredAdapters(@TempDir Path root) throws Exception {
        TrackContractRunner.verifyAll(DataSourceContract.Adapter.class,
                adapter -> DataSourceContract.verify(adapter, Files.createTempDirectory(root, "fixture")));
    }

    private final java.util.Map<Path, List<List<String>>> tables = new java.util.HashMap<>();

    public void write(Path path, List<List<String>> rows) {
        tables.put(path, rows);
    }

    public Frame read(Path path) throws IOException {
        try (var db = java.sql.DriverManager.getConnection("jdbc:h2:mem:")) {
            if (tables.containsKey(path)) {
                try (var statement = db.createStatement()) {
                    statement.execute("CREATE TABLE items (\"id\" BIGINT, \"text\" VARCHAR)");
                }
                try (var insert = db.prepareStatement("INSERT INTO items VALUES (?, ?)")) {
                    for (var row : tables.get(path)) {
                        insert.setLong(1, Long.parseLong(row.get(0)));
                        insert.setString(2, row.get(1));
                        insert.executeUpdate();
                    }
                }
            }
            return JdbcFrame.read(db, "SELECT * FROM items ORDER BY \"id\"");
        } catch (java.sql.SQLException e) {
            throw new IOException(e);
        }
    }
}
