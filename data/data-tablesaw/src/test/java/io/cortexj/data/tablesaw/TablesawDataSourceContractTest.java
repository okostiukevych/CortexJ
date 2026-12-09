package io.cortexj.data.tablesaw;

import io.cortexj.data.DataSource;
import io.cortexj.data.Frame;
import io.cortexj.data.FrameDataset;
import io.cortexj.data.tck.DataSourceContract;

import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

class TablesawDataSourceContractTest extends DataSourceContract {

    private static Path samplePath() throws Exception {
        URL resource = TablesawDataSourceContractTest.class.getResource("/reviews.csv");
        return Paths.get(resource.toURI());
    }

    @Override
    protected DataSource<List<String>> sampleSource() throws Exception {
        Path p = samplePath();
        return () -> new FrameDataset(TablesawFrame.readCsv(p));
    }

    @Override
    protected Frame sampleFrame() throws Exception {
        return TablesawFrame.readCsv(samplePath());
    }

    @Override
    protected Frame emptyFrame() throws Exception {
        Path tmp = Files.createTempFile("cortexj-ts-empty-", ".csv");
        try {
            Files.writeString(tmp, "id,text\n", StandardCharsets.UTF_8);
            return TablesawFrame.readCsv(tmp);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        try {
            return TablesawFrame.readCsv(missingPath);
        } catch (RuntimeException e) {
            throw new IOException("Tablesaw read failed: " + e.getMessage(), e);
        }
    }
}
