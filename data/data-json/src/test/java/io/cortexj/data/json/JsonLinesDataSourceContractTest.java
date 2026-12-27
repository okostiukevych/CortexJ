package io.cortexj.data.json;

import io.cortexj.data.Frame;
import io.cortexj.data.tck.DataSourceContract;
import io.cortexj.tck.TrackContractRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class JsonLinesDataSourceContractTest implements DataSourceContract.Adapter {

    @Test
    void registeredAdapters(@TempDir Path root) throws Exception {
        TrackContractRunner.verifyAll(DataSourceContract.Adapter.class,
                adapter -> DataSourceContract.verify(adapter, Files.createTempDirectory(root, "fixture")));
    }

    public void write(Path path, List<List<String>> rows) throws IOException {
        List<String> lines = rows.stream().map(row -> "{\"id\":" + row.get(0) + ",\"text\":"
                + (row.get(1) == null ? "null" : "\"" + row.get(1) + "\"") + "}").toList();
        Files.write(path, lines);
    }

    public Frame read(Path path) throws IOException {
        return JsonLinesFrame.read(path, new io.cortexj.data.Schema(List.of("id", "text"),
                List.of(io.cortexj.data.ColType.LONG, io.cortexj.data.ColType.STRING)));
    }
}
