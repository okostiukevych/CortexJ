package io.cortexj.experiments.local;

import io.cortexj.experiments.Experiment;
import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.RetentionPolicy;
import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

class ExperimentIntegrityTest {
    @TempDir Path root;

    private Experiment start(LocalExperimentStore store) {
        return store.start("trial", 0L, "fp", ModelIdentity.of("m", "rev"), "cpu");
    }

    @Test
    void legacyRetentionRefusesEntireBatchBeforeDeletion() throws Exception {
        var store = new LocalExperimentStore(root);
        var first = start(store);
        first.close();
        Path firstManifest = root.resolve(first.id()).resolve("manifest.properties");
        Files.writeString(firstManifest, "\ncreatedAtMillis=1\n", java.nio.file.StandardOpenOption.APPEND);
        // Unmarked layout written by 1.0.3 for a null seed. No run.id or file inventory.
        String id = "run-17-1234abcd";
        Path legacy = root.resolve(id);
        Path copies = Files.createDirectories(legacy.resolve("artifacts"));
        Files.writeString(legacy.resolve("manifest.properties"), """
                name=legacy
                producer=cortexj-experiments
                model.id=m
                model.revision=r
                datasetFingerprint=old-hash
                backend=cpu
                seed.seed=0
                parameter.lr=0.1
                createdAtMillis=2
                """);
        Files.writeString(legacy.resolve("metrics.properties"), "acc=0.9\n");
        Files.writeString(copies.resolve("weights"), "v1");
        Path extra = Files.writeString(copies.resolve("extra"), "unrelated");
        var old = store.get(id);
        assertEquals(1, old.schemaVersion());
        assertEquals("0.1", old.parameters().get("lr"));
        assertEquals("0.9", old.metrics().get("acc"));
        assertEquals("old-hash", old.datasetFingerprint());
        assertEquals(0L, old.provenance().seeds().get("seed"));
        assertAll(
                () -> assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.rerunDescriptorOf(old)),
                () -> assertThrows(IllegalStateException.class, () -> store.applyRetention(
                        new RetentionPolicy(0, java.time.Duration.ofMillis(1)))),
                () -> assertThrows(IllegalStateException.class, () -> store.delete(id)));
        assertNotNull(store.get(first.id()));
        assertEquals("unrelated", Files.readString(extra));
        assertEquals("v1", Files.readString(copies.resolve("weights")));
    }

    @Test
    void sameNameCopiesKeepDistinctBytesAndDigests() throws Exception {
        var store = new LocalExperimentStore(root);
        Path a = Files.writeString(Files.createDirectory(root.resolve("a")).resolve("result.txt"), "one");
        Path b = Files.writeString(Files.createDirectory(root.resolve("b")).resolve("result.txt"), "two");
        Path c = Files.writeString(root.resolve("2-result.txt"), "three");
        var run = start(store);
        try (run) {
            run.artifact(a);
            run.artifact(c);
            run.artifact(b);
        }
        var saved = new LocalExperimentStore(root).get(run.id());
        assertEquals(3, saved.artifacts().size());
        var contents = new HashSet<String>();
        for (String file : saved.artifacts()) {
            Path copy = Path.of(file);
            contents.add(Files.readString(copy));
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(copy)));
            assertEquals("sha256:" + digest, saved.provenance().checksums().get(copy.getFileName().toString()));
        }
        assertEquals(java.util.Set.of("one", "two", "three"), contents);
        assertTrue(store.delete(run.id()));
        assertEquals("one", Files.readString(a));
        assertEquals("two", Files.readString(b));
        assertEquals("three", Files.readString(c));
    }

    @Test
    void readsAndDeletionRejectChangedMissingExtraOrRenamedCopies() throws Exception {
        var store = new LocalExperimentStore(root);
        var run = start(store);
        try (run) {
            run.artifact(Files.writeString(root.resolve("model"), "original"));
        }
        var saved = store.get(run.id());
        Path copy = Path.of(saved.artifacts().get(0));
        Path extra = copy.resolveSibling("extra");
        Files.writeString(copy, "modified");
        assertDamaged(store, run.id());
        Files.delete(copy);
        assertDamaged(store, run.id());
        Files.writeString(extra, "original");
        assertDamaged(store, run.id());
        Files.writeString(copy, "original");
        assertDamaged(store, run.id());
        Files.delete(extra);
        assertEquals(saved.provenance().checksums(), store.get(run.id()).provenance().checksums());
    }

    private static void assertDamaged(LocalExperimentStore store, String id) {
        assertThrows(IllegalStateException.class, () -> store.get(id));
        assertThrows(IllegalStateException.class, store::list);
        assertThrows(IllegalStateException.class, () -> store.delete(id));
    }

    @Test
    void failedWriteAbortAndFailedCommitCannotPublish() throws Exception {
        var store = new LocalExperimentStore(root);
        var failed = start(store);
        assertThrows(IllegalArgumentException.class, () -> {
            try (failed) {
                failed.artifact(null);
            }
        });
        assertNull(store.get(failed.id()));
        var aborted = start(store);
        aborted.abort();
        aborted.abort();
        aborted.close();
        assertNull(store.get(aborted.id()));
        assertThrows(IllegalStateException.class, () -> aborted.parameter("x", "y"));
        var broken = start(store);
        Files.createDirectory(root.resolve(".pending-" + broken.id()).resolve("metrics.properties"));
        assertThrows(UncheckedIOException.class, broken::close);
        broken.close();
        broken.abort();
        assertTrue(store.list().isEmpty());
        try (var entries = Files.list(root)) {
            assertEquals(0, entries.count());
        }
    }
}
