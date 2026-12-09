package io.cortexj.data.csv;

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

class CsvDataSourceContractTest extends DataSourceContract {

    private static Path samplePath() throws Exception {
        URL resource = CsvDataSourceContractTest.class.getResource("/reviews.csv");
        return Paths.get(resource.toURI());
    }

    @Override
    protected DataSource<List<String>> sampleSource() throws Exception {
        Path p = samplePath();
        return () -> new FrameDataset(CsvFrame.read(p));
    }

    @Override
    protected Frame sampleFrame() throws Exception {
        return CsvFrame.read(samplePath());
    }

    @Override
    protected Frame emptyFrame() throws Exception {
        Path tmp = Files.createTempFile("cortexj-csv-empty-", ".csv");
        try {
            Files.writeString(tmp, "id,text\n", StandardCharsets.UTF_8);
            return CsvFrame.read(tmp);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        return CsvFrame.read(missingPath);
    }
}
