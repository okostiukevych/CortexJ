package io.cortexj.data.json;

import io.cortexj.data.ColType;
import io.cortexj.data.Column;
import io.cortexj.data.DataSource;
import io.cortexj.data.Fingerprint;
import io.cortexj.data.Frame;
import io.cortexj.data.FrameDataset;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;
import io.cortexj.data.tck.DataSourceContract;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class JsonLinesDataSourceContractTest extends DataSourceContract {

    private static Path sampleFile;
    private static Path emptyFile;

    @BeforeAll
    static void init() throws IOException {
        sampleFile = Files.createTempFile("cortexj-jsonl-sample-", ".jsonl");
        emptyFile = Files.createTempFile("cortexj-jsonl-empty-", ".jsonl");
        Files.writeString(sampleFile,
                "{\"id\":1,\"text\":\"alpha\"}\n{\"id\":2,\"text\":\"beta\"}\n{\"id\":3,\"text\":\"gamma\"}\n",
                StandardCharsets.UTF_8);
        Files.writeString(emptyFile, "", StandardCharsets.UTF_8);
    }

    @AfterAll
    static void cleanup() throws IOException {
        Files.deleteIfExists(sampleFile);
        Files.deleteIfExists(emptyFile);
    }

    @Override
    protected DataSource<List<String>> sampleSource() {
        return () -> new FrameDataset(JsonLinesFrame.read(sampleFile));
    }

    @Override
    protected Frame sampleFrame() throws Exception {
        return JsonLinesFrame.read(sampleFile);
    }

    @Override
    protected Frame emptyFrame() throws Exception {
        // JSONL has no schema header; empty files fail explicitly with IOException
        org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> JsonLinesFrame.read(emptyFile));
        Schema schema = new Schema(Arrays.asList("id", "text"), Arrays.asList(ColType.LONG, ColType.STRING));
        return new SimpleFrame(schema, Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, java.util.Collections.<Long>emptyList()),
                new SimpleColumn<String>("text", String.class, java.util.Collections.<String>emptyList())));
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        return JsonLinesFrame.read(missingPath);
    }

    @Test
    void crossAdapterFingerprintMatchesCanonicalFrame() throws Exception {
        Schema schema = new Schema(Arrays.asList("id", "text"), Arrays.asList(ColType.LONG, ColType.STRING));
        Frame canonical = new SimpleFrame(schema, Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, Arrays.asList(1L, 2L, 3L)),
                new SimpleColumn<String>("text", String.class, Arrays.asList("alpha", "beta", "gamma"))));
        assertEquals(Fingerprint.ofFrame(canonical), Fingerprint.ofFrame(sampleFrame()));
    }
}
