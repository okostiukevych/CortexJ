package io.cortexj.data.arrow;

import io.cortexj.data.ColType;
import io.cortexj.data.Column;
import io.cortexj.data.DataSource;
import io.cortexj.data.Frame;
import io.cortexj.data.FrameDataset;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;
import io.cortexj.data.tck.DataSourceContract;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

class ArrowDataSourceContractTest extends DataSourceContract {

    private static Path sampleFile;
    private static Path emptyFile;

    @BeforeAll
    static void init() throws IOException {
        sampleFile = Files.createTempFile("cortexj-arrow-sample-", ".arrows");
        emptyFile = Files.createTempFile("cortexj-arrow-empty-", ".arrows");
        Schema schema = new Schema(Arrays.asList("id", "text"), Arrays.asList(ColType.LONG, ColType.STRING));
        Frame sample = new SimpleFrame(schema, Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, Arrays.asList(1L, 2L, 3L)),
                new SimpleColumn<String>("text", String.class, Arrays.asList("a", "b", "c"))));
        Frame empty = new SimpleFrame(schema, Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, Collections.<Long>emptyList()),
                new SimpleColumn<String>("text", String.class, Collections.<String>emptyList())));
        try (OutputStream out = Files.newOutputStream(sampleFile)) {
            ArrowFrame.writeStream(sample, out);
        }
        try (OutputStream out = Files.newOutputStream(emptyFile)) {
            ArrowFrame.writeStream(empty, out);
        }
    }

    @AfterAll
    static void cleanup() throws IOException {
        Files.deleteIfExists(sampleFile);
        Files.deleteIfExists(emptyFile);
    }

    @Override
    protected DataSource<List<String>> sampleSource() {
        return () -> new FrameDataset(sampleFrame());
    }

    @Override
    protected Frame sampleFrame() throws IOException {
        try (var in = Files.newInputStream(sampleFile)) {
            return ArrowFrame.readStream(in);
        }
    }

    @Override
    protected Frame emptyFrame() throws Exception {
        try (var in = Files.newInputStream(emptyFile)) {
            return ArrowFrame.readStream(in);
        }
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        try (var in = Files.newInputStream(missingPath)) {
            return ArrowFrame.readStream(in);
        }
    }
}
