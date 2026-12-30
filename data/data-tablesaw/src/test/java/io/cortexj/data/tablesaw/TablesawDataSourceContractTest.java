package io.cortexj.data.tablesaw;

import io.cortexj.data.Frame;
import io.cortexj.data.tck.DataSourceContract;
import io.cortexj.tck.TrackContractRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class TablesawDataSourceContractTest implements DataSourceContract.Adapter {

    @Test
    void registeredAdapters(@TempDir Path root) throws Exception {
        TrackContractRunner.verifyAll(DataSourceContract.Adapter.class,
                adapter -> DataSourceContract.verify(adapter, Files.createTempDirectory(root, "fixture")));
    }

    // Tablesaw's CSV reader treats empty text as its missing-value sentinel.
    @Override
    public boolean emptyTextIsMissing() { return true; }

    @Override
    public void write(Path path, List<List<String>> rows) throws IOException {
        StringBuilder csv = new StringBuilder("id,text\n");
        for (List<String> row : rows) {
            if (row.get(1) == null) {
                csv.append(row.get(0)).append(",\n");
                continue;
            }
            csv.append(row.get(0)).append(",\"").append(row.get(1).replace("\"", "\"\"")).append("\"\n");
        }
        Files.writeString(path, csv);
    }

    @Override
    public Frame read(Path path) throws IOException {
        return TablesawFrame.readCsv(path);
    }
}
