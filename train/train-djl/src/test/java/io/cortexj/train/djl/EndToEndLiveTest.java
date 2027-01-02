package io.cortexj.train.djl;

import io.cortexj.convert.lora.LoraMerge;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.TextGenerationCapability;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelArtifact;
import io.cortexj.model.ModelDescriptor;
import io.cortexj.model.TaskCapability;
import io.cortexj.planner.RuntimeOptions;
import io.cortexj.runtime.DeviceType;
import io.cortexj.runtime.llamacpp.LlamaCppProvider;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import io.cortexj.train.LmDataset;
import io.cortexj.train.LoraSettings;
import io.cortexj.train.TrainingBackend;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingResult;
import io.cortexj.train.TrainingStrategy;
import io.cortexj.train.data.LmDatasets;
import io.cortexj.train.djl.models.ArchitectureConfig;
import io.cortexj.train.djl.models.ArchitectureConfigs;
import io.cortexj.train.djl.models.DecoderFamily;
import io.cortexj.train.djl.models.DjlHfTokenizer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * CPU deployment contract: SFT on the provisioned decoder ->
 * adapter -> ADR-029 merge into the Q8_0 base -> the merged model
 * generates the learned response through Runtime. Artifacts created by
 * the test are deleted after the run (repo policy); the operator's
 * model directory stays untouched.
 */
class EndToEndLiveTest {

    @Test
    void trainedAdapterChangesTheMergedModelBehaviour() throws Exception {
        String dirEnv = System.getenv("CORTEXJ_E2E_MODEL_DIR");
        assumeTrue(dirEnv != null && !dirEnv.isBlank(),
                "CORTEXJ_E2E_MODEL_DIR not set - end-to-end lane skipped loudly");
        assertTrue(MaskedCausalCrossEntropyTest.enginePresent(), "DJL PyTorch engine required");
        Path dir = Path.of(dirEnv);
        Path baseGguf = dir.resolve("base-q8_0.gguf");
        assertTrue(Files.isRegularFile(baseGguf), "base-q8_0.gguf missing in the model dir");

        Path work = Files.createTempDirectory("cortexj-e2e");
        try (var tokenizer = DjlHfTokenizer.load(dir.resolve("tokenizer.json"))) {
            Path sft = writeToySft(work);
            LmDataset dataset = LmDatasets.jsonlSft(sft, tokenizer, 256);
            Path out = work.resolve("adapter");

            ArchitectureConfig config = ArchitectureConfigs.parse(dir.resolve("config.json"));
            // Llama GGUF packs rotary Q/K rows differently. Use the native V/O layouts.
            boolean llama = config.family() == DecoderFamily.LLAMA;
            String projection = llama ? "o_proj" : "q_proj";
            int rank = llama ? 8 : 4;
            TrainingRequest request = TrainingRequest.builder()
                    .model("local/e2e")
                    .dataset(dataset.fingerprint())
                    .strategy(TrainingStrategy.LORA)
                    .lora(LoraSettings.of(rank, 2 * rank, Arrays.asList(projection, "v_proj")))
                    .lmData(dataset)
                    .epochs(5)
                    .learningRate(llama ? 0.001 : 5e-4)
                    .parameter("modelPath", dir.toString())
                    .parameter("seqLen", "256")
                    .parameter("batchSize", "1")
                    .parameter("accumulation", "2")
                    .parameter("warmupSteps", "5")
                    .parameter("seed", "42")
                    .parameter("evalSplit", "0.2")
                    .parameter("outputDir", out.toString())
                    .build();
            DjlTrainingBackend backend = new DjlTrainingBackend();
            TrainingBackend.Support support = backend.evaluate(request);
            assertEquals(TrainingBackend.Level.FULL, support.level(),
                    "backend declined the live run: " + support.reason());
            var first = backend.train(request.toBuilder().epochs(2)
                    .parameter("outputDir", work.resolve("first").toString()).build(), support);
            var resumed = request.toBuilder().epochs(3).parameter("resumeFrom",
                    Path.of(first.artifactPath()).resolve("checkpoint-0").toString()).build();
            TrainingResult result = backend.train(resumed, support);
            io.cortexj.train.TrainingContracts.verifyArtifacts(result.manifest().orElseThrow(), out);
            var control = backend.train(request.toBuilder()
                    .parameter("outputDir", work.resolve("control").toString()).build(), support);
            int firstSteps = first.metrics().get("steps").intValue();
            int totalSteps = control.metrics().get("steps").intValue();
            assertEquals(totalSteps,
                    firstSteps + result.metrics().get("steps").intValue());
            for (int step = 1; step <= totalSteps; step++) {
                String key = "loss." + step;
                assertNotNull(control.metrics().get(key), key);
                var part = step <= firstSteps ? first : result;
                assertEquals(control.metrics().get(key), part.metrics().get(key), key);
            }
            assertEquals(2 * config.numLayers() + 1, result.provenance().checksums().size());
            assertEquals(control.provenance().checksums(), result.provenance().checksums());
            System.out.println("E2E-REPLAY steps=" + totalSteps + " files=" + result.provenance().checksums().size());
            assertTrue(result.metrics().get("train.loss.last")
                            < first.metrics().get("train.loss.first"),
                    "the toy data must be learned: " + result.metrics());

            // ADR-029 merge into the quantized base; the layer bound comes
            // from the parsed config, never a test constant
            List<LoraMerge.Mapping> mappings = new ArrayList<LoraMerge.Mapping>();
            for (int layer = 0; layer < config.numLayers(); layer++) {
                mappings.add(new LoraMerge.Mapping("blk." + layer + (llama ? ".attn_output.weight" : ".attn_q.weight"),
                        adapterFile(out, projection, layer)));
                mappings.add(new LoraMerge.Mapping("blk." + layer + ".attn_v.weight",
                        adapterFile(out, "v_proj", layer)));
            }
            Path merged = work.resolve("merged-q8_0.gguf");
            LoraMerge.Result merge = LoraMerge.merge(new LoraMerge.Request(
                    baseGguf, mappings, LoraMerge.QuantPolicy.SAME, merged));
            assertTrue(Files.isRegularFile(merge.outputModel()));

            String trainedPrompt = "Say the magic word.";
            String unrelatedPrompt = "The capital of France is";
            var base = generateThroughRuntime(baseGguf, trainedPrompt, unrelatedPrompt);
            var deployed = generateThroughRuntime(merge.outputModel(), trainedPrompt, unrelatedPrompt);
            String baseTrained = base.get(0);
            String mergedTrained = deployed.get(0);
            String baseOther = base.get(1);
            String mergedOther = deployed.get(1);
            System.out.println("E2E-BASE-TRAINED=[" + baseTrained + "]");
            System.out.println("E2E-MERGED-TRAINED=[" + mergedTrained + "]");
            System.out.println("E2E-BASE-OTHER=[" + baseOther + "]");
            System.out.println("E2E-MERGED-OTHER=[" + mergedOther + "]");
            assertFalse(baseTrained.isBlank());
            assertFalse(baseOther.isBlank());
            assertFalse(baseOther.contains("cortexj-rocks"));
            assertFalse(baseTrained.contains("cortexj-rocks"), "base already knows the test answer");
            // (1) the fact was learned: the trained pattern completes with the magic word
            assertTrue(mergedTrained.contains("cortexj-rocks"),
                    "the merged model must emit the trained fact: " + mergedTrained);
            // (2) the unrelated prompt yields text without the trained answer
            assertFalse(mergedOther.isBlank(), "merged model must generate");
            assertFalse(mergedOther.contains("cortexj-rocks"),
                    "the trained fact must not leak into unrelated prompts: "
                            + mergedOther);
        } finally {
            deleteRecursively(work);
        }
    }

    private static Path adapterFile(Path out, String module, int layer) {
        return out.resolve("adapter_layers_" + layer + "_self_attn_" + module + ".safetensors");
    }

    private static Path writeToySft(Path work) throws IOException {
        Path file = work.resolve("toy-sft.jsonl");
        StringBuilder jsonl = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            jsonl.append("{\"prompt\": \"Say the magic word.\", "
                    + "\"response\": \"cortexj-rocks\"}\n");
        }
        jsonl.append("{\"prompt\": \"What is the magic word?\", "
                + "\"response\": \" cortexj-rocks, obviously\"}\n");
        Files.write(file, jsonl.toString().getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private static List<String> generateThroughRuntime(Path gguf, String... prompts) throws IOException {
        ModelArtifact artifact = new ModelArtifact.Abstract(
                gguf.getFileName().toString(), ArtifactFormat.GGUF, Files.size(gguf), null, null) { };
        var model = ModelDescriptor.builder("e2e/llamacpp")
                .task(TaskCapability.TEXT_GENERATION).artifact(artifact).build();
        var open = new RuntimeOpenRequest(model, artifact, gguf.toAbsolutePath(), DeviceType.CPU,
                Collections.emptyMap(), Collections.emptyMap(), null, null, null, null);
        List<String> outputs = new ArrayList<>();
        try (ModelRuntime runtime = new LlamaCppProvider().open(open);
             RuntimeModel loaded = runtime.load(new RuntimeModelRequest(model, artifact,
                     gguf.toAbsolutePath(), DeviceType.CPU, Collections.emptyMap()))) {
            TextGenerationCapability generator = (TextGenerationCapability) loaded;
            for (String prompt : prompts) {
                GenerationRequest request = GenerationRequest.builder().prompt(prompt)
                        .runtimeOptions(RuntimeOptions.forRuntime("llamacpp").put("rawPrompt", true).build())
                        .maxTokens(32).temperature(0).seed(1).build();
                outputs.add(generator.generate(request).text());
            }
        }
        return outputs;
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
