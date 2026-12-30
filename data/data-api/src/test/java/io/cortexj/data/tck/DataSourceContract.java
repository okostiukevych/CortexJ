package io.cortexj.data.tck;

import io.cortexj.data.DataSource;
import io.cortexj.data.Dataset;
import io.cortexj.data.Fingerprint;
import io.cortexj.data.Frame;
import io.cortexj.data.FrameDataset;
import io.cortexj.data.Split;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Behavioural TCK contract for all CortexJ Data adapters (G0-3 / #192).
 *
 * <p>Covers repeated-read fingerprint stability, non-empty schema/row reading,
 * empty-dataset handling, deterministic batching and seeded train/test splits,
 * and typed IO error surfacing for missing files.</p>
 */
public abstract class DataSourceContract {

    /** Test-scope service. Production DataSource is read-only, so the fixture supplies the writer. */
    public interface Adapter {
        void write(Path path, List<List<String>> rows) throws IOException;
        Frame read(Path path) throws IOException;
        /** Override only when an adapter explicitly maps empty text to missing. */
        default boolean emptyTextIsMissing() { return false; }

        default String id(int value) { return Integer.toString(value); }

        default void verifyMissing(Path path) throws IOException {
            List<List<String>> rows = List.of(List.of(id(1), "text"),
                    java.util.Arrays.asList(id(2), null), List.of(id(3), "0"));
            write(path, rows);
            assertEquals(rows, read(path).rows());
        }
    }

    public static void verify(Adapter adapter, Path directory) throws Exception {
        Path sample = directory.resolve("sample");
        Path empty = directory.resolve("empty");
        List<List<String>> rows = List.of(List.of(adapter.id(1), "alpha"), List.of(adapter.id(2), "beta"),
                List.of(adapter.id(3), "gamma"));
        adapter.write(sample, rows);
        adapter.write(empty, List.of());
        assertEquals(List.of("id", "text"), adapter.read(sample).schema().names());
        assertEquals(rows, adapter.read(sample).rows());
        DataSourceContract contract = new DataSourceContract() {
            protected DataSource<List<String>> sampleSource() {
                return () -> new FrameDataset(adapter.read(sample));
            }
            protected Frame sampleFrame() throws IOException { return adapter.read(sample); }
            protected Frame emptyFrame() throws IOException { return adapter.read(empty); }
            protected Frame readMissingPath(Path path) throws IOException { return adapter.read(path); }
        };
        contract.readsSchemaAndRowsDeterministically();
        contract.fingerprintIsStableAcrossRepeatedReads();
        contract.emptyFrameIsHandledWithoutCrashing();
        contract.batchingAndSeededSplitAreDeterministic();
        contract.missingPathThrowsIoException();
        adapter.verifyMissing(directory.resolve("missing-value"));
        // Literal NaN in a text column is data. It must not turn into a numeric zero.
        for (int seed = 0; seed < 3; seed++) {
            Path edges = directory.resolve("edges-" + seed);
            List<List<String>> values = new java.util.ArrayList<>();
            for (String text : List.of("alpha", "NaN", "0", "")) {
                values.add(List.of(adapter.id(values.size() + 1), text));
            }
            java.util.Collections.shuffle(values, new java.util.Random(seed));
            for (int i = 0; i < values.size(); i++) values.set(i, List.of(adapter.id(i + 1), values.get(i).get(1)));
            adapter.write(edges, values);
            Frame actual = adapter.read(edges);
            for (int i = 0; i < values.size(); i++) {
                String expected = values.get(i).get(1);
                String observed = actual.rows().get(i).get(1);
                assertEquals(expected.isEmpty() && adapter.emptyTextIsMissing() ? null : expected, observed);
            }
        }
        Dataset<List<String>> source = contract.sampleSource().read();
        for (long seed : new long[]{0, 1, -1, Long.MAX_VALUE}) {
            var shuffled = io.cortexj.data.DatasetTransforms.shuffle(source, seed);
            var split = io.cortexj.data.DatasetTransforms.trainValTestSplit(source, 0.34, 0.33, seed);
            java.util.List<List<String>> joined = new java.util.ArrayList<>();
            split.train().forEach(joined::add);
            split.validation().forEach(joined::add);
            split.test().forEach(joined::add);
            java.util.List<List<String>> expected = new java.util.ArrayList<>();
            shuffled.forEach(expected::add);
            assertEquals(expected, joined);
            assertEquals(expected.get(0), io.cortexj.data.DatasetTransforms.sample(source, 1, seed).iterator().next());
            assertEquals(List.of(rows.subList(0, 2), rows.subList(1, 3)),
                    io.cortexj.data.DatasetTransforms.window(source, 2, 1));
        }
    }

    protected abstract DataSource<List<String>> sampleSource() throws Exception;

    protected abstract Frame sampleFrame() throws Exception;

    protected abstract Frame emptyFrame() throws Exception;

    protected abstract Frame readMissingPath(Path missingPath) throws IOException;

    @Test
    void readsSchemaAndRowsDeterministically() throws Exception {
        Frame first = sampleFrame();
        Frame second = sampleFrame();
        assertNotNull(first.schema());
        assertFalse(first.schema().names().isEmpty(), "sample frame must have at least one column");
        assertTrue(first.rowCount() > 0, "sample frame must contain rows");
        assertEquals(first.rowCount(), second.rowCount());
        assertEquals(first.schema().names(), second.schema().names());
        assertEquals(first.schema().types(), second.schema().types());
        assertEquals(first.rows(), second.rows());
    }

    @Test
    void fingerprintIsStableAcrossRepeatedReads() throws Exception {
        String fp1 = Fingerprint.ofFrame(sampleFrame());
        String fp2 = Fingerprint.ofFrame(sampleFrame());
        assertNotNull(fp1);
        assertFalse(fp1.isEmpty());
        assertEquals(fp1, fp2);

        Dataset<List<String>> ds1 = sampleSource().read();
        Dataset<List<String>> ds2 = sampleSource().read();
        assertEquals(ds1.fingerprint(), ds2.fingerprint());
        assertEquals(ds1.count(), ds2.count());
    }

    @Test
    void emptyFrameIsHandledWithoutCrashing() throws Exception {
        Frame empty = emptyFrame();
        assertNotNull(empty);
        assertEquals(0, empty.rowCount());
        assertNotNull(Fingerprint.ofFrame(empty));
    }

    @Test
    void batchingAndSeededSplitAreDeterministic() throws Exception {
        Dataset<List<String>> ds1 = sampleSource().read();
        Dataset<List<String>> ds2 = sampleSource().read();

        List<Dataset<List<String>>> batches1 = ds1.batches(2);
        List<Dataset<List<String>>> batches2 = ds2.batches(2);
        assertEquals(batches1.size(), batches2.size());
        java.util.ArrayList<List<String>> combined = new java.util.ArrayList<>();
        long total = 0;
        for (int i = 0; i < batches1.size(); i++) {
            assertEquals(batches1.get(i).fingerprint(), batches2.get(i).fingerprint());
            assertTrue(batches1.get(i).count() > 0 && batches1.get(i).count() <= 2);
            batches1.get(i).forEach(combined::add);
            total += batches1.get(i).count();
        }
        assertEquals(ds1.count(), total);
        assertEquals(sampleFrame().rows(), combined);

        Split<Dataset<List<String>>, Dataset<List<String>>> s1 = ds1.split(0.67, 42L);
        Split<Dataset<List<String>>, Dataset<List<String>>> s2 = ds2.split(0.67, 42L);
        assertEquals(s1.train().fingerprint(), s2.train().fingerprint());
        assertEquals(s1.test().fingerprint(), s2.test().fingerprint());
        assertEquals(ds1.count(), s1.train().count() + s1.test().count());
    }

    @Test
    void missingPathThrowsIoException() {
        Path missing = java.nio.file.Paths.get("definitely-missing-" + System.nanoTime() + ".data");
        assertThrows(IOException.class, () -> readMissingPath(missing));
    }
}
