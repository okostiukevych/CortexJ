package io.cortexj.research;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Exports and verifies self-contained research experiment bundles (§146/§149, #232)
 * with SHA-256 integrity manifests.
 */
public final class ExperimentBundleExporter {

    private ExperimentBundleExporter() {
    }

    /**
     * Writes {@code manifest.txt}, {@code model-card.md}, {@code dataset-card.md},
     * {@code citations.bib}, and {@code checksums.sha256} into {@code outputDir}.
     */
    public static Path export(Cards.ExperimentBundle bundle, Path outputDir) throws IOException {
        if (bundle == null || outputDir == null) {
            throw new IllegalArgumentException("bundle and outputDir must not be null");
        }
        Files.createDirectories(outputDir);
        Map<String, String> hashes = new LinkedHashMap<>();

        Path manifestFile = outputDir.resolve("manifest.txt");
        Files.writeString(manifestFile, bundle.manifest().toString(), StandardCharsets.UTF_8);
        hashes.put("manifest.txt", sha256(manifestFile));

        StringBuilder bib = new StringBuilder();
        if (bundle.modelCard() != null) {
            Path modelFile = outputDir.resolve("model-card.md");
            Files.writeString(modelFile, BibTeXRenderer.toMarkdown(bundle.modelCard()), StandardCharsets.UTF_8);
            hashes.put("model-card.md", sha256(modelFile));
            if (bundle.modelCard().citation() != null) {
                bib.append(BibTeXRenderer.toBibTeX("model", bundle.modelCard().citation())).append('\n');
            }
        }
        if (bundle.datasetCard() != null) {
            Path dsFile = outputDir.resolve("dataset-card.md");
            Files.writeString(dsFile, BibTeXRenderer.toMarkdown(bundle.datasetCard()), StandardCharsets.UTF_8);
            hashes.put("dataset-card.md", sha256(dsFile));
            if (bundle.datasetCard().citation() != null) {
                bib.append(BibTeXRenderer.toBibTeX("dataset", bundle.datasetCard().citation())).append('\n');
            }
        }
        if (bib.length() > 0) {
            Path bibFile = outputDir.resolve("citations.bib");
            Files.writeString(bibFile, bib.toString(), StandardCharsets.UTF_8);
            hashes.put("citations.bib", sha256(bibFile));
        }

        StringBuilder checksums = new StringBuilder();
        for (Map.Entry<String, String> e : hashes.entrySet()) {
            checksums.append(e.getValue()).append("  ").append(e.getKey()).append('\n');
        }
        Files.writeString(outputDir.resolve("checksums.sha256"), checksums.toString(), StandardCharsets.UTF_8);
        return outputDir;
    }

    /**
     * Verifies every file listed in {@code checksums.sha256} inside {@code bundleDir}.
     * Returns {@code true} only if all listed files exist and match their SHA-256 digests.
     */
    public static boolean verify(Path bundleDir) throws IOException {
        if (bundleDir == null) {
            return false;
        }
        Path checksumFile = bundleDir.resolve("checksums.sha256");
        if (!Files.isRegularFile(checksumFile)) {
            return false;
        }
        List<String> lines = Files.readAllLines(checksumFile, StandardCharsets.UTF_8);
        int checked = 0;
        for (String line : lines) {
            if (line.trim().isEmpty()) {
                continue;
            }
            int sep = line.indexOf("  ");
            if (sep <= 0) {
                return false;
            }
            String expectedHash = line.substring(0, sep).trim();
            String fileName = line.substring(sep + 2).trim();
            if (fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
                return false;
            }
            Path target = bundleDir.resolve(fileName);
            if (!Files.isRegularFile(target)) {
                return false;
            }
            if (!expectedHash.equals(sha256(target))) {
                return false;
            }
            checked++;
        }
        return checked > 0;
    }

    private static String sha256(Path file) throws IOException {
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
}
