package io.cortexj.train;

import java.io.IOException;
import io.cortexj.meta.ModelIdentity;
import io.cortexj.provenance.ProvenanceManifest;
import java.util.Set;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Fail-fast combination validator (#223) and full provenance builder (#222, DoD §155.3).
 */
public final class TrainingContracts {

    private TrainingContracts() {
    }

    /**
     * Validates a {@link TrainingPlan} for unsupported or invalid combinations
     * before any training resources are allocated (#223).
     */
    public static void validatePlan(TrainingPlan plan) {
        if (plan == null) {
            throw new IllegalArgumentException("plan must not be null");
        }
        TrainingRequest req = plan.request();
        Device resolved = device(plan);
        if (req.strategy() == TrainingStrategy.QLORA && resolved != Device.GPU) {
            throw new UnsupportedOperationException("QLORA requires explicit GPU support. Use LORA on CPU.");
        }
        precision(plan);
        if (req.strategy() == TrainingStrategy.LORA && req.lora() != null) {
            if (req.lora().rank() <= 0 || req.lora().alpha() <= 0.0) {
                throw new IllegalArgumentException("LoRA rank and alpha must be positive");
            }
        }
    }

    public static Device device(TrainingPlan plan) {
        Device request = plan.request().device();
        if (request != Device.AUTO && plan.device() != Device.AUTO && request != plan.device()) {
            throw new IllegalArgumentException("device mismatch between plan and request");
        }
        return plan.device() == Device.AUTO ? request : plan.device();
    }

    public static MixedPrecisionNegotiator.NegotiatedPrecision precision(TrainingPlan plan) {
        var f32 = MixedPrecisionPolicy.Precision.F32;
        if (plan.mixedPrecision() == null) {
            return new MixedPrecisionNegotiator.NegotiatedPrecision(f32, false, "default F32");
        }
        return MixedPrecisionNegotiator.negotiate(plan.mixedPrecision(), Set.of(f32));
    }

    /** Validate the v2 inputs required to reproduce a training plan. */
    public static void requireManifest(ProvenanceManifest manifest) {
        if (manifest == null || !ProvenanceManifest.SCHEMA_VERSION.equals(manifest.schemaVersion())
                || manifest.model() == null || manifest.model().revision() == null
                || manifest.model().revision().isBlank() || manifest.datasetFingerprint() == null
                || manifest.datasetFingerprint().isBlank() || manifest.seeds().isEmpty()
                || manifest.backend() == null || manifest.backend().isBlank()
                || !manifest.parameters().keySet().containsAll(Set.of("learningRate", "epochs",
                        "precision", "requestedPrecision", "strategy"))) {
            throw new IllegalArgumentException("missing training manifest v2 inputs");
        }
        var p = manifest.parameters();
        double rate = Double.parseDouble(p.get("learningRate"));
        if (!(rate > 0 && rate <= 1) || Integer.parseInt(p.get("epochs")) < 1
                || !"F32".equals(p.get("precision")) || manifest.checksums().isEmpty()
                || !manifest.seeds().containsKey("training.0")
                || manifest.checksums().values().stream().anyMatch(v -> !v.matches("(sha256:)?[0-9a-f]{64}"))) {
            throw new IllegalArgumentException("Invalid training settings or artifact checksums");
        }
        TrainingStrategy.valueOf(p.get("strategy"));
        MixedPrecisionPolicy.Precision.valueOf(p.get("requestedPrecision"));
        if (!p.keySet().containsAll(Set.of("device", "optimizer", "loss"))
                || p.get("optimizer").isBlank() || p.get("loss").isBlank()) {
            throw new IllegalArgumentException("Missing effective training policies");
        }
        if ("decoder.v2".equals(p.get("checkpointFormat"))
                || "masked-causal-cross-entropy".equals(p.get("loss"))) {
            requireDecoderInputs(manifest);
        }
    }

    private static void requireDecoderInputs(ProvenanceManifest manifest) {
        var p = manifest.parameters();
        if (!"decoder.v2".equals(p.get("checkpointFormat"))
                || !"adamw".equals(p.get("optimizer")) || !"masked-causal-cross-entropy".equals(p.get("loss"))
                || !"CPU".equals(p.get("device")) || !"LORA".equals(p.get("strategy"))
                || !"F32".equals(p.get("requestedPrecision"))
                || !p.keySet().containsAll(Set.of("rank", "alpha", "targets", "accumulation", "evalSplit",
                "seqLen", "batchSize", "warmupSteps", "modelDigest", "dataDigest", "startStep",
                "startEpoch", "beta1", "beta2", "epsilon", "weightDecay"))) {
            throw new IllegalArgumentException("Incomplete decoder replay inputs");
        }
        for (String key : List.of("rank", "alpha", "batchSize", "accumulation", "seqLen", "warmupSteps")) {
            int minimum = switch (key) {
                case "seqLen" -> 2;
                case "warmupSteps" -> 0;
                default -> 1;
            };
            if (Integer.parseInt(p.get(key)) < minimum) {
                throw new IllegalArgumentException("Invalid decoder " + key);
            }
        }
        var targets = List.of(p.get("targets").split(",", -1));
        if (Set.copyOf(targets).size() != targets.size()
                || !Set.of("q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj")
                        .containsAll(targets)) {
            throw new IllegalArgumentException("Invalid decoder LoRA targets");
        }
        for (String key : List.of("evalSplit", "beta1", "beta2")) {
            double value = Double.parseDouble(p.get(key));
            if (!(value >= 0 && value < 1)) {
                throw new IllegalArgumentException("Invalid decoder " + key);
            }
        }
        double epsilon = Double.parseDouble(p.get("epsilon"));
        double decay = Double.parseDouble(p.get("weightDecay"));
        if (!Double.isFinite(epsilon) || epsilon <= 0 || !Double.isFinite(decay) || decay < 0
                || (float) Double.parseDouble(p.get("learningRate")) <= 0) {
            throw new IllegalArgumentException("Invalid decoder optimizer settings");
        }
        if (!p.get("modelDigest").matches("sha256:[0-9a-f]{64}")
                || !p.get("dataDigest").matches("sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid decoder model or data digest");
        }
        int epoch = Integer.parseInt(p.get("startEpoch"));
        long step = Long.parseLong(p.get("startStep"));
        var parents = manifest.parentArtifacts();
        // A checkpoint is written after a whole number of identical, nonempty epochs.
        if (epoch < 0 || epoch > Integer.MAX_VALUE - Integer.parseInt(p.get("epochs"))
                || step < epoch || step > (1L << 53)
                || (epoch == 0 ? step != 0 || !parents.isEmpty()
                    : step % epoch != 0 || parents.size() != 1 || !parents.get(0).matches("sha256:[0-9a-f]{64}"))) {
            throw new IllegalArgumentException("Inconsistent decoder counters or checkpoint lineage");
        }
    }

    /** Verify actual output bytes, including the sidecar, before passing them to a consumer. */
    public static void verifyArtifacts(ProvenanceManifest manifest, Path root) throws IOException {
        requireManifest(manifest);
        if (manifest.checksums().isEmpty()) {
            throw new IOException("Missing artifact checksums");
        }
        for (var entry : manifest.checksums().entrySet()) {
            Path path = root.resolve(entry.getKey()).normalize();
            if (!path.toAbsolutePath().startsWith(root.toAbsolutePath().normalize())
                    || !sha256(path).equals(entry.getValue().replaceFirst("^sha256:", ""))) {
                throw new IOException("Artifact mismatch: " + entry.getKey());
            }
        }
    }

    public static ProvenanceManifest manifest(TrainingRequest request, TrainingResult result) {
        var p = result.provenance();
        requireCompleteProvenance(p);
        String revision = request.parameters().get("revision");
        if (revision == null && result.model() != null) {
            revision = result.model().revision();
        }
        var builder = ProvenanceManifest.builder().producer("cortexj-train")
                .model(ModelIdentity.of(request.model(), revision))
                .jdk(System.getProperty("java.version", "unknown"))
                .osArch(System.getProperty("os.arch", "unknown"))
                .datasetFingerprint(p.datasetFingerprint()).backend(p.backend()).hardware(p.hardware())
                .parameter("strategy", request.strategy().name())
                .parameter("learningRate", Double.toString(request.learningRate()))
                .parameter("epochs", Integer.toString(request.epochs()))
                .parameter("precision", "F32")
                .parameter("requestedPrecision", request.parameters().getOrDefault("requestedPrecision", "F32"))
                .parameter("device", request.device().name());
        for (String key : List.of("batchSize", "seqLen", "units", "optimizer", "loss", "weightDecay",
                "adapterMode", "beta1", "beta2", "epsilon", "accumulation", "evalSplit",
                "warmupSteps", "modelDigest", "dataDigest", "checkpointFormat", "startEpoch", "startStep")) {
            String value = request.parameters().get(key);
            if (value != null) {
                builder.parameter(key, value);
            }
        }
        request.parameters().forEach((key, value) -> {
            if (key.startsWith("optimizer.")) {
                builder.parameter(key, value);
            }
        });
        if (request.parameters().containsKey("parentDigest")) {
            builder.parentArtifact(request.parameters().get("parentDigest"));
        }
        if (request.lora() != null) {
            builder.parameter("rank", Integer.toString(request.lora().rank()))
                    .parameter("alpha", Integer.toString(request.lora().alpha()))
                    .parameter("targets", String.join(",", request.lora().targetModules()));
        }
        List<Long> seeds = p.seeds();
        for (int i = 0; i < seeds.size(); i++) {
            builder.seed("training." + i, seeds.get(i));
        }
        p.checksums().forEach(builder::checksum);
        return builder.build();
    }

    /**
     * Captures a complete {@link TrainingResult.ProvenanceHolder} with SHA-256
     * artifact checksums (DoD §155.3, #222).
     */
    public static TrainingResult.ProvenanceHolder captureProvenance(String datasetFingerprint,
                                                                    List<Long> seeds,
                                                                    String backendId,
                                                                    String hardware,
                                                                    Map<String, Path> outputArtifacts) throws IOException {
        if (datasetFingerprint == null || datasetFingerprint.trim().isEmpty()) {
            throw new IllegalArgumentException("datasetFingerprint must not be blank");
        }
        if (seeds == null || seeds.isEmpty() || seeds.stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("at least one seed must be recorded for provenance");
        }
        if (backendId == null || backendId.trim().isEmpty()) {
            throw new IllegalArgumentException("backendId must not be blank");
        }
        Map<String, String> checksums = new LinkedHashMap<>();
        if (outputArtifacts != null) {
            for (Map.Entry<String, Path> e : outputArtifacts.entrySet()) {
                checksums.put(e.getKey(), sha256(e.getValue()));
            }
        }
        return new TrainingResult.ProvenanceHolder(
                datasetFingerprint.trim(),
                new ArrayList<>(seeds),
                backendId.trim(),
                hardware == null || hardware.isEmpty() ? detectHardwareSummary() : hardware,
                checksums);
    }

    /**
     * Asserts that a provenance record satisfies DoD §155.3 completeness.
     */
    public static void requireCompleteProvenance(TrainingResult.ProvenanceHolder provenance) {
        if (provenance == null) {
            throw new IllegalArgumentException("provenance must not be null");
        }
        if (provenance.datasetFingerprint().isBlank() || provenance.seeds().stream().anyMatch(java.util.Objects::isNull)
                || provenance.seeds().isEmpty()
                || provenance.backend().isBlank()
                || provenance.hardware().isBlank()) {
            throw new IllegalStateException("Incomplete training provenance: datasetFingerprint, seeds, "
                    + "backend, and hardware are all required");
        }
    }

    public static String sha256(Path file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (var in = Files.newInputStream(file)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    md.update(buffer, 0, count);
                }
            }
            byte[] digest = md.digest();
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static String detectHardwareSummary() {
        return System.getProperty("os.name", "unknown") + "/" + System.getProperty("os.arch", "unknown")
                + " (" + Runtime.getRuntime().availableProcessors() + " cores)";
    }
}
