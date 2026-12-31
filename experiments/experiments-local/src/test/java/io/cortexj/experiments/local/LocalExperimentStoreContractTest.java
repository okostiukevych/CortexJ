package io.cortexj.experiments.local;

import io.cortexj.experiments.Experiment;
import io.cortexj.experiments.ExperimentRecord;
import io.cortexj.experiments.ExperimentStore;
import io.cortexj.experiments.RetentionPolicy;
import io.cortexj.experiments.tck.ExperimentStoreContract;
import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.planner.ModelLockfile;
import java.util.Map;

class LocalExperimentStoreContractTest extends ExperimentStoreContract {

    @TempDir
    Path tempDir;

    @Override
    protected ExperimentStore newStore() throws Exception {
        return new LocalExperimentStore(Files.createTempDirectory(tempDir, "exp-store-"));
    }

    @Test
    void retentionPolicyPrunesOldestRunsSafely() throws Exception {
        LocalExperimentStore store = new LocalExperimentStore(Files.createTempDirectory(tempDir, "ret-store-"));
        ModelIdentity model = ModelIdentity.of("org/m", "r1");
        for (int i = 0; i < 4; i++) {
            try (Experiment e = store.start("run-" + i, (long) i, "sha256:" + i, model, "cpu")) {
                e.metric("step", String.valueOf(i));
            }
            Thread.sleep(5L);
        }
        assertEquals(4, store.list().size());
        int pruned = store.applyRetention(RetentionPolicy.keepLast(2));
        assertEquals(2, pruned);
        assertEquals(2, store.list().size());
    }

    @Test
    void legacyManifestWithoutSchemaVersionDefaultsToV1() throws Exception {
        Path storeRoot = Files.createTempDirectory(tempDir, "legacy-store-");
        Path runDir = storeRoot.resolve("run-legacy-1");
        Files.createDirectories(runDir.resolve("artifacts"));
        Files.writeString(runDir.resolve("manifest.properties"),
                "name=legacy\nmodel.id=org/m\nmodel.revision=r0\ncreatedAtMillis=1000\n",
                StandardCharsets.UTF_8);
        LocalExperimentStore store = new LocalExperimentStore(storeRoot);
        ExperimentRecord loaded = store.get("run-legacy-1");
        assertNotNull(loaded);
        assertEquals(1, loaded.schemaVersion());
        assertEquals("legacy", loaded.name());
    }

    @Test
    void retentionProtectsActivePinnedAndForeignFiles() throws Exception {
        LocalExperimentStore store = new LocalExperimentStore(tempDir);
        Path marker = Files.writeString(Files.createDirectory(tempDir.resolve("other")).resolve("keep"), "x");
        ModelIdentity model = ModelIdentity.of("m", "r");
        try (Experiment active = store.start("active", 1L, "data", model, "cpu")) {
            String pinned;
            try (Experiment run = store.start("pinned", 2L, "data", model, "cpu")) {
                pinned = run.id();
                run.parameter("retention.keep", "true");
                run.artifact(marker);
            }
            try (Experiment old = store.start("old", 3L, "data", model, "cpu")) {
                old.metric("x", "3");
            }
            assertEquals(0, store.applyRetention(RetentionPolicy.defaultPolicy()));
            Thread.sleep(20);
            assertEquals(1, store.applyRetention(new RetentionPolicy(0, java.time.Duration.ofMillis(1))));
            assertThrows(IllegalStateException.class, () -> store.delete(pinned));
            assertEquals("x", Files.readString(marker));
            assertEquals("sha256:2d711642b726b04401627ca9fbac32f5c8530fb1903cc4db02258717921a4881",
                    store.get(pinned).provenance().checksums().get("keep"));
            assertNull(store.get(active.id()));
        }
        assertEquals(2, store.list().size());
    }

    @Test
    void unknownMetadataAndVersionsNeverTriggerDeletion() throws Exception {
        LocalExperimentStore store = new LocalExperimentStore(tempDir);
        String id;
        try (Experiment run = store.start("saved", 1L, "data", ModelIdentity.of("m", "r"), "cpu")) {
            id = run.id();
        }
        Path marker = Files.writeString(tempDir.resolve(id).resolve("foreign"), "keep");
        assertThrows(IllegalStateException.class, () -> store.delete(id));
        assertTrue(Files.exists(marker));
        for (String version : new String[]{"", "-1", "0", "3", "broken"}) {
            Files.writeString(tempDir.resolve(id).resolve("manifest.properties"), "schemaVersion=" + version);
            assertThrows(IllegalArgumentException.class, () -> store.get(id));
            assertThrows(IllegalArgumentException.class, () -> store.applyRetention(RetentionPolicy.keepLast(1)));
        }
    }

    @Test
    void priorSchemaRestoresParametersSeedsAndHardware() throws Exception {
        Path dir = tempDir.resolve("run-v1");
        Files.createDirectories(dir.resolve("artifacts"));
        Files.writeString(dir.resolve("manifest.properties"),
                "schemaVersion=1\nmodel.id=m\nmodel.revision=abc\nseed.seed=99\nseed.shuffle=7\n"
                        + "hardware=cpu\nparameter.lr=0.2\ncreatedAtMillis=1\n");
        var p = new LocalExperimentStore(tempDir).get("run-v1").provenance();
        assertEquals("1", p.schemaVersion());
        assertEquals("cpu", p.hardware());
        assertEquals(Map.of("seed", 99L, "shuffle", 7L), p.seeds());
        assertEquals("0.2", p.parameters().get("lr"));
    }

    @Test
    void lockedRunsMatchAfterExcludingRunTimeAndHardware() throws Exception {
        ExperimentStore store = newStore();
        ModelLockfile lock = ModelLockfile.builder("m").revision("rev1").runtimeId("local")
                .runtimeVersion("7").platformVersion("locked-platform").build();
        var first = ExperimentAutoCapture.captureLocked(store, "training", 17L, "fp", lock,
                "gpu-1", "tok1", "processor1", null, Map.of("epochs", "4"), Map.of());
        var second = ExperimentAutoCapture.captureLocked(store, "training", 17L, "fp", lock,
                "gpu-2", "tok1", "processor1", null, Map.of("epochs", "4"), Map.of());
        var a = first.provenance();
        var b = second.provenance();
        assertEquals("2", a.schemaVersion());
        assertFalse(a.platformVersion().isBlank());
        assertFalse(a.platformVersion().contains("$"));
        assertEquals(a.platformVersion(), b.platformVersion());
        assertEquals(lock.platformVersion(), a.parameters().get("cortexj.lockfile.platform"));
        assertEquals(lock.runtimeVersion(), a.parameters().get("cortexj.runtime.version"));
        assertEquals("tok1", a.parameters().get("cortexj.tokenizer"));
        assertEquals("processor1", a.parameters().get("cortexj.processor"));
        assertEquals(a.model(), b.model());
        assertEquals(a.datasetFingerprint(), b.datasetFingerprint());
        assertEquals(a.backend(), b.backend());
        assertEquals(a.seeds(), b.seeds());
        assertEquals(a.jdk(), b.jdk());
        assertEquals(a.osArch(), b.osArch());
        assertNotEquals(a.hardware(), b.hardware());
        var normalized = new java.util.TreeMap<>(a.parameters());
        normalized.put("cortexj.accelerator", b.hardware());
        assertEquals(normalized, b.parameters());
        assertFalse(a.parameters().containsKey("cortexj.git"));
        var optedIn = ExperimentAutoCapture.captureLocked(store, "training", 17L, "fp", lock,
                "cpu", "tok1", "processor1", "commit", Map.of(), Map.of());
        assertEquals("commit", optedIn.parameters().get("cortexj.git"));
        assertThrows(IllegalArgumentException.class, () -> ExperimentAutoCapture.captureLocked(store,
                "training", 17L, "fp", lock, "cpu", null, "processor1", null, Map.of(), Map.of()));
        assertEquals(3, store.list().size());
    }

    @Test
    void cleanupRefusesUntrackedArtifactsAndIgnoresLinks() throws Exception {
        LocalExperimentStore store = new LocalExperimentStore(tempDir);
        String id;
        try (Experiment run = store.start("kept", 1L, "fp", ModelIdentity.of("m", "r"), "cpu")) {
            id = run.id();
        }
        Path marker = Files.writeString(tempDir.resolve(id).resolve("artifacts").resolve("extra"), "keep");
        assertThrows(IllegalStateException.class, () -> store.delete(id));
        assertEquals("keep", Files.readString(marker));
        assertThrows(IllegalStateException.class, store::list);
        Files.delete(marker);
        assertNotNull(store.get(id));
        if (!System.getProperty("os.name").startsWith("Windows")) {
            Files.createSymbolicLink(tempDir.resolve("run-alias"), tempDir.resolve(id));
            assertNull(store.get("run-alias"));
            assertFalse(store.delete("run-alias"));
            assertEquals(1, store.list().size());
        }
    }
}
