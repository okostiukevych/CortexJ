package io.cortexj.data;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FrameTest {

    private static Frame frame() {
        Schema schema = new Schema(
                Arrays.asList("id", "text"),
                Arrays.asList(ColType.LONG, ColType.STRING));
        List<Column<?>> columns = Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, Arrays.asList(1L, 2L, 3L)),
                new SimpleColumn<String>("text", String.class, Arrays.asList("a", null, "c")));
        return new SimpleFrame(schema, columns);
    }

    @Test
    void headSelectAndRows() {
        Frame frame = frame();
        assertEquals(3, frame.rowCount());
        assertEquals(2, frame.head(2).rowCount());
        Frame selected = frame.select("text");
        assertEquals(Arrays.asList("text"), selected.schema().names());
        List<List<String>> rows = frame.rows();
        assertEquals(Arrays.asList("1", "a"), rows.get(0));
        assertEquals(Arrays.asList(null, null).size(), rows.get(1).size());
    }

    @Test
    void raggedColumnsAreRejected() {
        Schema schema = new Schema(
                Arrays.asList("a", "b"),
                Arrays.asList(ColType.LONG, ColType.LONG));
        List<Column<?>> columns = Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("a", Long.class, Arrays.asList(1L)),
                new SimpleColumn<Long>("b", Long.class, Arrays.asList(1L, 2L)));
        assertThrows(IllegalArgumentException.class, () -> new SimpleFrame(schema, columns));
    }

    @Test
    void fingerprintIsStableAndSensitive() {
        assertEquals(Fingerprint.ofFrame(frame()), Fingerprint.ofFrame(frame()));
        Frame other = new SimpleFrame(frame().schema(), Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, Arrays.asList(9L, 2L, 3L)),
                new SimpleColumn<String>("text", String.class, Arrays.asList("a", null, "c"))));
        assertTrue(!Fingerprint.ofFrame(frame()).equals(Fingerprint.ofFrame(other)));

        // Null cell vs literal "<null>" string must produce distinct fingerprints
        Frame literalNull = new SimpleFrame(frame().schema(), Arrays.<Column<?>>asList(
                new SimpleColumn<Long>("id", Long.class, Arrays.asList(1L, 2L, 3L)),
                new SimpleColumn<String>("text", String.class, Arrays.asList("a", "<null>", "c"))));
        assertTrue(!Fingerprint.ofFrame(frame()).equals(Fingerprint.ofFrame(literalNull)));
    }

    @Test
    void splitIsDeterministicAndLossless() {
        FrameDataset dataset = new FrameDataset(frame());
        Split<Dataset<List<String>>, Dataset<List<String>>> first = dataset.split(0.6, 42L);
        Split<Dataset<List<String>>, Dataset<List<String>>> second = dataset.split(0.6, 42L);
        assertEquals(first.train().fingerprint(), second.train().fingerprint());
        assertEquals(3L, first.train().count() + first.test().count());
    }

    @Test
    void batchesPageInOrder() {
        List<Dataset<List<String>>> pages = new FrameDataset(frame()).batches(2);
        assertEquals(2, pages.size());
        assertEquals(2L, pages.get(0).count());
        assertEquals(1L, pages.get(1).count());
    }

    @Test
    void mismatchedColumnsFailBeforeBatching() {
        Schema flags = new Schema(List.of("flag"), List.of(ColType.BOOLEAN));
        assertThrows(IllegalArgumentException.class, () -> new SimpleFrame(flags,
                List.of(new SimpleColumn<>("flag", String.class, List.of("blue")))));
        assertThrows(IllegalArgumentException.class, () -> new SimpleFrame(flags,
                List.of(new SimpleColumn<>("flag", String.class, List.of()))));
    }

    @Test
    void emptyProjectionKeepsRowsThroughHeadBatchesAndSplit() {
        Frame projected = frame().select();
        assertEquals(List.of(List.of(), List.of(), List.of()), projected.rows());
        assertEquals(2, projected.head(2).rowCount());
        var dataset = new FrameDataset(projected);
        assertEquals(2, dataset.batches(2).get(0).count());
        var split = dataset.split(0.5, 7);
        assertEquals(3, split.train().count() + split.test().count());
        assertNotEquals(dataset.fingerprint(), new FrameDataset(projected.head(0)).fingerprint());
    }

    @Test
    void schemaBoundariesAreUnambiguousEvenWithoutRows() {
        Frame two = new SimpleFrame(new Schema(List.of("a", "b"), List.of(ColType.LONG, ColType.STRING)),
                List.of(new SimpleColumn<>("a", Long.class, List.of()), new SimpleColumn<>("b", String.class, List.of())));
        String name = "a:LONG\nb";
        Frame one = new SimpleFrame(new Schema(List.of(name), List.of(ColType.STRING)),
                List.of(new SimpleColumn<>(name, String.class, List.of())));
        assertNotEquals(Fingerprint.ofFrame(two), Fingerprint.ofFrame(one));
    }

    @Test
    void frameV2MatchesReferenceEncoding() {
        String key = "k:\n";
        Schema schema = new Schema(List.of(key), List.of(ColType.STRING));
        Frame tricky = new SimpleFrame(schema, List.of(
                new SimpleColumn<>(key, String.class, Arrays.asList(null, "", "λ\n🍎"))));
        assertEquals("5ae1ab1fc7765bf6d4b909ea9a99e428fbd5c8885821600f148242d398fe0be7",
                Fingerprint.ofFrame(tricky));
        Frame invalid = new SimpleFrame(schema, List.of(new SimpleColumn<>(key, String.class, List.of("\uD800"))));
        assertThrows(IllegalArgumentException.class, () -> Fingerprint.ofFrame(invalid));
    }
}
