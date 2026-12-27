package io.cortexj.train.djl;

import io.cortexj.train.LmDataset;
import io.cortexj.train.LmExample;
import io.cortexj.train.LoraSettings;
import io.cortexj.train.TrainingBackend;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;
import io.cortexj.train.TrainingStrategy;
import io.cortexj.train.djl.models.MiniModelFixture;
import io.cortexj.train.peft.LoRAAdapter;
import io.cortexj.train.peft.LoRASafetensors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class BackendLlmLiveTest {

    @TempDir
    Path temp;

    @Test
    void trainRunsEndToEndOnTheMiniModelAndResumes() throws IOException {
        assumeTrue(MaskedCausalCrossEntropyTest.enginePresent(),
                "no DJL PyTorch engine - backend LLM contract skipped loudly");
        MiniModelFixture fixture = new MiniModelFixture(temp);
        Path out = temp.resolve("adapter-out");

        TrainingRequest request = TrainingRequest.builder()
                .model("local/mini")
                .dataset("sha256:test")
                .strategy(TrainingStrategy.LORA)
                .lora(LoraSettings.of(4, 8, Collections.singletonList("q_proj")))
                .lmData(toyDataset())
                .epochs(2)
                .learningRate(0.05)
                .parameter("modelPath", fixture.directory().toString())
                .parameter("seqLen", "16")
                .parameter("batchSize", "2")
                .parameter("accumulation", "2")
                .parameter("seed", "42")
                .parameter("evalSplit", "0.25")
                .parameter("outputDir", out.toString())
                .build();

        DjlTrainingBackend backend = new DjlTrainingBackend();
        TrainingBackend.Support support = backend.evaluate(request);
        assertEquals(TrainingBackend.Level.FULL, support.level(), support.reason());

        TrainingResult result = backend.train(request, support);
        assertTrue(Files.isDirectory(Path.of(result.artifactPath())));
        assertTrue(result.provenance().checksums().size() >= 2,
                "one checksum per trained wrapper file");
        assertTrue(result.metrics().containsKey("train.loss.last"));
        assertTrue(result.metrics().get("train.loss.last")
                < result.metrics().get("train.loss.first"), "loss must decrease");

        LoRAAdapter adapter = LoRASafetensors.read(
                Path.of(result.artifactPath()).resolve("adapter_layers_0_self_attn_q_proj.safetensors"));
        assertEquals("q_proj", adapter.moduleName());

        Path checkpoint = Path.of(result.artifactPath()).resolve("checkpoint-0");
        assertTrue(Files.isRegularFile(checkpoint.resolve("manifest.properties")));

        var jobs = new io.cortexj.train.TrainingJobs(List.of(backend));
        TrainingRequest resumed = request.toBuilder().parameter("resumeFrom", checkpoint.toString())
                .parameter("outputDir", temp.resolve("adapter-resumed").toString()).build();
        TrainingResult resumedResult = jobs.start(resumed);
        TrainingResult continuous = jobs.start(request.toBuilder().epochs(4)
                .parameter("outputDir", temp.resolve("control").toString()).build());
        assertEquals(continuous.provenance().checksums(), resumedResult.provenance().checksums());
        assertEquals(continuous.metrics().get("train.loss.last"), resumedResult.metrics().get("train.loss.last"));
        assertEquals(4.0, resumedResult.metrics().get("steps"));
        for (int step = 5; step <= 8; step++) {
            assertEquals(continuous.metrics().get("loss." + step), resumedResult.metrics().get("loss." + step));
        }
        var manifest = resumedResult.manifest().orElseThrow();
        io.cortexj.train.TrainingContracts.requireManifest(manifest);
        assertEquals("4", manifest.parameters().get("startStep"));
        assertEquals("2", manifest.parameters().get("startEpoch"));
        assertEquals("2", manifest.parameters().get("accumulation"));
        assertEquals("0.25", manifest.parameters().get("evalSplit"));
        assertEquals("10", manifest.parameters().get("warmupSteps"));
        assertEquals(List.of("sha256:" + io.cortexj.train.TrainingContracts.sha256(
                checkpoint.resolve("manifest.properties"))), manifest.parentArtifacts());
        for (String field : List.of("revision", "warmupSteps", "accumulation", "seed")) {
            var changed = resumed.toBuilder().parameter(field, "3").build();
            var failure = org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.CortexJException.class,
                    () -> jobs.start(changed));
            assertEquals("CORTEXJ-TRAIN-0111", failure.code());
        }
        for (String key : List.of("batchSize", "seqLen", "accumulation")) {
            assertEquals(TrainingBackend.Level.UNSUPPORTED,
                    backend.evaluate(request.toBuilder().parameter(key, "0").build()).level());
        }
        assertEquals(TrainingBackend.Level.UNSUPPORTED,
                backend.evaluate(request.toBuilder().strategy(TrainingStrategy.FULL).build()).level());

        deleteRecursively(Path.of(result.artifactPath()));
        deleteRecursively(Path.of(resumedResult.artifactPath()));
    }

    private LmDataset toyDataset() {
        return new LmDataset() {
            @Override
            public List<LmExample> examples() {
                List<LmExample> examples = new ArrayList<LmExample>();
                for (int i = 0; i < 8; i++) {
                    examples.add(LmExample.of(
                            new int[]{1, 2, 3, 4, 5, 6, 7, 8},
                            new int[]{1, 1, 1, 1, 1, 1, 1, 1}));
                }
                return examples;
            }

            @Override
            public int vocabSize() {
                return 64;
            }

            @Override
            public String fingerprint() {
                return "sha256:test";
            }
        };
    }

    private static void deleteRecursively(Path path) throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (var stream = Files.walk(path)) {
            stream.sorted(Comparator.reverseOrder())
                    .forEach(p -> p.toFile().delete());
        }
    }
}
