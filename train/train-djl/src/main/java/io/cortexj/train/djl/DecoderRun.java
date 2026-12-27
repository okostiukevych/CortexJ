package io.cortexj.train.djl;

import io.cortexj.train.Device;
import io.cortexj.train.LmExample;
import io.cortexj.train.TrainingContracts;
import io.cortexj.train.TrainingRequest;
import io.cortexj.train.TrainingStrategy;
import io.cortexj.train.djl.models.LoadedWeights;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;

/** The same options drive preflight, the decoder, checkpoint identity and provenance. */
record DecoderRun(int batch, int sequence, int accumulation, int warmup, double evalSplit, long seed) {
    static DecoderRun parse(TrainingRequest request) {
        var p = request.parameters();
        if (p.getOrDefault("revision", "unresolved").isBlank()
                || p.containsKey("parentDigest") || p.containsKey("adapterMode")
                || !"F32".equals(p.getOrDefault("requestedPrecision", "F32"))
                || request.strategy() != TrainingStrategy.LORA || request.data() != null
                || request.device() == Device.GPU || (float) request.learningRate() <= 0
                || !"F32".equals(p.getOrDefault("precision", "F32"))
                || !"adamw".equals(p.getOrDefault("optimizer", "adamw"))
                || !"masked-causal-cross-entropy".equals(p.getOrDefault("loss", "masked-causal-cross-entropy"))) {
            throw new IllegalArgumentException("Use CPU F32 LORA with AdamW and masked causal cross entropy");
        }
        var targets = request.lora().targetModules();
        if (new HashSet<>(targets).size() != targets.size()) {
            throw new IllegalArgumentException("Specify each LoRA target once");
        }
        try {
            return new DecoderRun(Integer.parseInt(p.getOrDefault("batchSize", "1")),
                    Integer.parseInt(p.getOrDefault("seqLen", "512")),
                    Integer.parseInt(p.getOrDefault("accumulation", "4")),
                    Integer.parseInt(p.getOrDefault("warmupSteps", "10")),
                    Double.parseDouble(p.getOrDefault("evalSplit", "0.1")),
                    Long.parseLong(p.getOrDefault("seed", "42")));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("Invalid numeric training option: " + invalid.getMessage(), invalid);
        }
    }

    DecoderRun {
        if (batch < 1 || sequence < 2 || accumulation < 1 || warmup < 0
                || !(evalSplit >= 0 && evalSplit < 1)) {
            throw new IllegalArgumentException("Require batchSize and accumulation >= 1, seqLen >= 2, "
                    + "warmupSteps >= 0 and evalSplit in [0,1)");
        }
    }

    void validateExamples(List<LmExample> examples, int vocab) {
        if (examples.isEmpty()) {
            throw new IllegalArgumentException("Provide a non-empty decoder dataset");
        }
        for (LmExample example : examples) {
            int[] tokens = example.tokens();
            int[] mask = example.lossMask();
            boolean supervised = false;
            for (int i = 0; i < tokens.length; i++) {
                if (tokens[i] < 0 || tokens[i] >= vocab) {
                    throw new IllegalArgumentException("Token outside model vocabulary. Check the tokenizer.");
                }
                supervised |= i > 0 && i < sequence && mask[i] != 0;
            }
            if (!supervised) {
                throw new IllegalArgumentException("No supervised next token. Increase seqLen or fix loss masks.");
            }
        }
    }

    TrainingRequest effective(TrainingRequest request, Path config, LoadedWeights weights, List<LmExample> examples) {
        String model = digest(out -> {
            out.writeUTF(TrainingContracts.sha256(config));
            for (String key : new TreeSet<>(weights.names())) {
                out.writeUTF(key);
                float[] values = weights.tensor(key);
                out.writeInt(values.length);
                for (float value : values) {
                    out.writeFloat(value);
                }
            }
        });
        String data = io.cortexj.train.data.LmDatasets.fingerprint(examples);
        return request.toBuilder().device(Device.CPU).dataset(request.lmData().fingerprint())
                .learningRate((float) request.learningRate())
                .parameter("revision", request.parameters().getOrDefault("revision", model))
                .parameter("modelDigest", model).parameter("dataDigest", data)
                .parameter("optimizer", "adamw").parameter("loss", "masked-causal-cross-entropy")
                .parameter("beta1", "0.9").parameter("beta2", "0.999").parameter("epsilon", "1e-8")
                .parameter("weightDecay", Double.toString((double) 0.01f))
                .parameter("batchSize", Integer.toString(batch)).parameter("seqLen", Integer.toString(sequence))
                .parameter("accumulation", Integer.toString(accumulation)).parameter("seed", Long.toString(seed))
                .parameter("warmupSteps", Integer.toString(warmup)).parameter("evalSplit", Double.toString(evalSplit))
                .parameter("checkpointFormat", "decoder.v2").build();
    }

    static byte[] binding(TrainingRequest request) {
        String hash = digest(out -> {
            out.writeUTF(request.model());
            out.writeUTF(request.dataset());
            out.writeDouble(request.learningRate());
            out.writeInt(request.lora().rank());
            out.writeInt(request.lora().alpha());
            for (String key : List.of("checkpointFormat", "revision", "modelDigest", "dataDigest", "seed",
                    "batchSize", "seqLen", "accumulation", "warmupSteps", "evalSplit",
                    "beta1", "beta2", "epsilon", "weightDecay", "requestedPrecision")) {
                out.writeUTF(request.parameters().getOrDefault(key, "F32"));
            }
            for (String target : request.lora().targetModules()) {
                out.writeUTF(target);
            }
        });
        return HexFormat.of().parseHex(hash.substring(7));
    }

    private interface Input {
        void write(DataOutputStream out) throws IOException;
    }

    private static String digest(Input input) {
        try {
            var hash = MessageDigest.getInstance("SHA-256");
            try (var out = new DataOutputStream(new java.io.BufferedOutputStream(
                    new DigestOutputStream(OutputStream.nullOutputStream(), hash)))) {
                input.write(out);
            }
            return "sha256:" + HexFormat.of().formatHex(hash.digest());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
