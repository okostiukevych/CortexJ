package io.cortexj.data.arrow;

import io.cortexj.data.*;
import io.cortexj.data.tck.DataSourceContract;
import io.cortexj.tck.TrackContractRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class ArrowDataSourceContractTest implements DataSourceContract.Adapter {

    @Test
    void registeredAdapters(@TempDir Path root) throws Exception {
        TrackContractRunner.verifyAll(DataSourceContract.Adapter.class,
                adapter -> DataSourceContract.verify(adapter, Files.createTempDirectory(root, "fixture")));
    }

    public void write(Path path, List<List<String>> rows) throws IOException {
        Schema schema = new Schema(List.of("id", "text"), List.of(ColType.LONG, ColType.STRING));
        ArrowFrame.write(new SimpleFrame(schema, List.of(
                new SimpleColumn<>("id", Long.class, rows.stream().map(r -> Long.valueOf(r.get(0))).toList()),
                new SimpleColumn<>("text", String.class, rows.stream().map(r -> r.get(1)).toList()))), path);
    }

    public Frame read(Path path) throws IOException {
        return ArrowFrame.read(path);
    }
}
