package io.cortexj.data;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DatasetTransformsTest {

    private static Frame sampleFrame() {
        Schema schema = new Schema(Arrays.asList("id", "text"), Arrays.asList(ColType.LONG, ColType.STRING));
        Column<Long> ids = new SimpleColumn<Long>("id", Long.class, Arrays.asList(1L, 2L, 3L, 4L, 5L, 6L));
        Column<String> texts = new SimpleColumn<String>("text", String.class, Arrays.asList("a", "", null, "d", "e", "f"));
        return new SimpleFrame(schema, Arrays.<Column<?>>asList(ids, texts));
    }

    @Test
    void shuffleSampleWindowAndThreeWaySplitAreDeterministic() {
        Dataset<List<String>> base = new FrameDataset(sampleFrame());
        assertEquals(
                DatasetTransforms.shuffle(base, 42L).fingerprint(),
                DatasetTransforms.shuffle(base, 42L).fingerprint());
        assertEquals(3L, DatasetTransforms.sample(base, 3, 7L).count());
        assertEquals(
                DatasetTransforms.sample(base, 3, 7L).fingerprint(),
                DatasetTransforms.sample(base, 3, 7L).fingerprint());

        List<List<List<String>>> windows = DatasetTransforms.window(base, 3, 1);
        assertEquals(4, windows.size());
        assertEquals(3, windows.get(0).size());

        ThreeWaySplit<Dataset<List<String>>> split = DatasetTransforms.trainValTestSplit(base, 0.5, 0.25, 99L);
        assertEquals(6L, split.train().count() + split.validation().count() + split.test().count());
        ThreeWaySplit<Dataset<List<String>>> split2 = DatasetTransforms.trainValTestSplit(base, 0.5, 0.25, 99L);
        assertEquals(split.train().fingerprint(), split2.train().fingerprint());
        assertEquals(split.validation().fingerprint(), split2.validation().fingerprint());
        assertEquals(split.test().fingerprint(), split2.test().fingerprint());
    }

    @Test
    void nullEmptyAndZeroHaveDistinctSemanticsAndFingerprints() {
        Schema s = new Schema(Collections.singletonList("v"), Collections.singletonList(ColType.STRING));
        Frame withNull = new SimpleFrame(s, Collections.<Column<?>>singletonList(
                new SimpleColumn<String>("v", String.class, Collections.<String>singletonList(null))));
        Frame withEmpty = new SimpleFrame(s, Collections.<Column<?>>singletonList(
                new SimpleColumn<String>("v", String.class, Collections.singletonList(""))));
        Frame withZero = new SimpleFrame(s, Collections.<Column<?>>singletonList(
                new SimpleColumn<String>("v", String.class, Collections.singletonList("0"))));

        assertNull(withNull.column("v").get(0));
        assertEquals("", withEmpty.column("v").get(0));
        assertNotEquals(Fingerprint.ofFrame(withEmpty), Fingerprint.ofFrame(withZero));
    }

    @Test
    void filesystemCorpusReadsSortedUtf8FilesDeterministically() throws Exception {
        Path dir = Files.createTempDirectory("cortexj-corpus-");
        try {
            Files.writeString(dir.resolve("a.txt"), "line1\nline2\n", StandardCharsets.UTF_8);
            Files.writeString(dir.resolve("b.txt"), "line3\n", StandardCharsets.UTF_8);
            FilesystemCorpusDataSource src = new FilesystemCorpusDataSource(dir, ".txt");
            Dataset<String> ds1 = src.read();
            Dataset<String> ds2 = src.read();
            assertEquals(3L, ds1.count());
            assertEquals(ds1.fingerprint(), ds2.fingerprint());
        } finally {
            Files.deleteIfExists(dir.resolve("a.txt"));
            Files.deleteIfExists(dir.resolve("b.txt"));
            Files.deleteIfExists(dir);
        }
    }

    @Test
    void lazyCorpusOrdersFilesAndDefersUnconsumedReads(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("b.txt"), "third");
        Files.writeString(dir.resolve("a.txt"), "first\nsecond");
        Files.writeString(dir.resolve("skip.csv"), "other");
        Files.write(dir.resolve("z.txt"), new byte[] {(byte) 0xff});
        FilesystemCorpusDataSource source = new FilesystemCorpusDataSource(dir, ".txt");
        try (var lines = source.lines()) {
            assertEquals(List.of("first", "second", "third"), lines.limit(3).toList());
        }
        org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException.class, source::read);
    }

    @Test
    void transformBoundsAndIdentity() {
        var source = new FrameDataset(sampleFrame());
        assertEquals(1, DatasetTransforms.window(source, 2, Integer.MAX_VALUE).size());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> DatasetTransforms.trainValTestSplit(source, Double.NaN, 0, 1));
        assertEquals(5L, DatasetTransforms.filter(source, row -> row.get(1) != null).count());
        var split = DatasetTransforms.stratifiedSplit(source, row -> Integer.parseInt(row.get(0)) % 2, 0.5, 8);
        assertEquals(4L, split.train().count());
        assertEquals(2L, split.test().count());
        assertNotEquals(DatasetTransforms.snapshot(List.of(List.of("a, b"))).fingerprint(),
                DatasetTransforms.snapshot(List.of(List.of("a", "b"))).fingerprint());
    }
}
