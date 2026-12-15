package io.cortexj.train;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
        if (req.strategy() == TrainingStrategy.QLORA && plan.device() == Device.CPU) {
            throw new UnsupportedOperationException(
                    "QLORA requires a GPU-capable device; CPU execution is unsupported");
        }
        if (plan.mixedPrecision() != null
                && plan.device() == Device.CPU
                && plan.mixedPrecision().requested() == MixedPrecisionPolicy.Precision.F16
                && !plan.mixedPrecision().fallbackAllowed()) {
            throw new UnsupportedOperationException(
                    "Strict F16 mixed precision without fallback is unsupported on CPU");
        }
        if (req.strategy() == TrainingStrategy.LORA && req.lora() != null) {
            if (req.lora().rank() <= 0 || req.lora().alpha() <= 0.0) {
                throw new IllegalArgumentException("LoRA rank and alpha must be positive");
            }
        }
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
        if (seeds == null || seeds.isEmpty()) {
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
        if (provenance.datasetFingerprint().isEmpty()
                || provenance.seeds().isEmpty()
                || provenance.backend().isEmpty()
                || provenance.hardware().isEmpty()) {
            throw new IllegalStateException("Incomplete training provenance: datasetFingerprint, seeds, "
                    + "backend, and hardware are all required");
        }
    }

    public static String sha256(Path file) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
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
