package io.cortexj.data.duckdb;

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

class DuckDbDataSourceContractTest extends DataSourceContract {

    private static Path sampleCsv;
    private static Path emptyCsv;

    @BeforeAll
    static void init() throws IOException {
        sampleCsv = Files.createTempFile("cortexj-duckdb-sample-", ".csv");
        emptyCsv = Files.createTempFile("cortexj-duckdb-empty-", ".csv");
        Files.writeString(sampleCsv, "id,text\n1,alpha\n2,beta\n3,gamma\n", StandardCharsets.UTF_8);
        Files.writeString(emptyCsv, "id,text\n", StandardCharsets.UTF_8);
    }

    @AfterAll
    static void cleanup() throws IOException {
        Files.deleteIfExists(sampleCsv);
        Files.deleteIfExists(emptyCsv);
    }

    @Override
    protected DataSource<List<String>> sampleSource() {
        return () -> new FrameDataset(DuckDbFrame.readCsv(sampleCsv));
    }

    @Override
    protected Frame sampleFrame() throws Exception {
        return DuckDbFrame.readCsv(sampleCsv);
    }

    @Override
    protected Frame emptyFrame() throws Exception {
        return DuckDbFrame.readCsv(emptyCsv);
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        return DuckDbFrame.readCsv(missingPath);
    }

    @Test
    void sqlFilterAndCrossAdapterFingerprintDeterminism() throws Exception {
        Frame filtered = DuckDbFrame.query(
                "SELECT CAST(id AS BIGINT) AS id, text FROM (VALUES (1, 'alpha'), (2, 'beta'), (3, 'gamma')) t(id, text) ORDER BY id");
        Schema schema = new Schema(Arrays.asList("id", "text"), Arrays.asList(ColType.LONG, ColType.STRING));
        Frame canonical = new SimpleFrame(schema, Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, Arrays.asList(1L, 2L, 3L)),
                new SimpleColumn<String>("text", String.class, Arrays.asList("alpha", "beta", "gamma"))));
        assertEquals(Fingerprint.ofFrame(canonical), Fingerprint.ofFrame(filtered));
    }
}
