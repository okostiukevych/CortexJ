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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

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
}
