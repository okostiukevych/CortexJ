package io.cortexj.research;

import io.cortexj.meta.ModelIdentity;
import io.cortexj.provenance.ProvenanceManifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Covers Research 1.0 contracts: CardStore SPI/TCK (#225), BibTeX & Markdown
 * rendering (#226), exportable experiment bundle + tamper detection (#232),
 * and ADR-028 container isolation profiles (#180, #232).
 */
class ResearchTrackContractTest {

    @Test
    void fileCardStoreRoundTripAndListing(@TempDir Path tempDir) throws Exception {
        CardStore store = new FileCardStore(tempDir);
        Cards.Citation cite = new Cards.Citation(
                List.of("A. Author", "B. Researcher"), "CortexJ Benchmarks", 2026, "NeurIPS", "10.1234/cortexj");
        Cards.ModelCard mc = new Cards.ModelCard(
                ModelIdentity.of("cortexj-mini", "1.0"), "Evaluation", "CPU-only", "Apache-2.0", cite);
        Cards.DatasetCard dc = new Cards.DatasetCard(
                "sha256:deadbeef", "local-csv", 1024, "CC-BY-4.0", cite);

        store.saveModelCard("mini-v1", mc);
        store.saveDatasetCard("ds-v1", dc);

        assertEquals(List.of("mini-v1"), store.listModelCardIds());
        assertEquals(List.of("ds-v1"), store.listDatasetCardIds());

        Cards.ModelCard loadedMc = store.findModelCard("mini-v1").orElseThrow();
        assertEquals("cortexj-mini", loadedMc.identity().id());
        assertEquals("Apache-2.0", loadedMc.license());
        assertEquals(2026, loadedMc.citation().year());

        Cards.DatasetCard loadedDc = store.findDatasetCard("ds-v1").orElseThrow();
        assertEquals(1024L, loadedDc.rows());
        assertEquals("sha256:deadbeef", loadedDc.fingerprint());

        assertThrows(IllegalArgumentException.class, () -> store.findModelCard("../escape"));
    }

    @Test
    void bibtexMarkdownAndExperimentBundleExportVerifyAndTamperDetection(@TempDir Path tempDir) throws Exception {
        Cards.Citation cite = new Cards.Citation(
                List.of("O. Kostiukevych"), "CortexJ Platform", 2026, "GitHub", "10.5555/cj2026");
        var link = new Cards.RunLink("test", "main", "sha256:cafe1234");
        Cards.ModelCard mc = new Cards.ModelCard(
                ModelIdentity.of("llama-3.2-1b", "main"), "Local QA", "Small context", "Apache-2.0", cite, link);
        Cards.DatasetCard dc = new Cards.DatasetCard(
                "sha256:cafe1234", "synthetic-qa", 500, "MIT", cite, link);

        String bib = BibTeXRenderer.toBibTeX("cj2026", cite);
        assertTrue(bib.contains("@misc{cj2026,"));
        assertTrue(bib.contains("doi = {10.5555/cj2026}"));

        ProvenanceManifest manifest = ProvenanceManifest.builder()
                .model(ModelIdentity.of("llama-3.2-1b", "main"))
                .datasetFingerprint("sha256:cafe1234").backend("reference").jdk("21").osArch("arm64")
                .build();
        var record = new io.cortexj.experiments.ExperimentRecord("test", "demo", Map.of(), Map.of(),
                List.of(), manifest.datasetFingerprint(), manifest.jdk(), manifest.osArch(), manifest.backend(),
                manifest.hardware(), manifest);
        var bundle = Cards.ExperimentBundle.recorded(record, mc, dc);

        Path bundleDir = tempDir.resolve("bundle");
        ExperimentBundleExporter.export(bundle, bundleDir);
        assertTrue(ExperimentBundleExporter.verify(bundleDir), "Freshly exported bundle must verify");

        // Tampering with model-card.md must fail verification
        try (var zip = java.nio.file.FileSystems.newFileSystem(bundleDir)) {
            Files.writeString(zip.getPath("/model-card.md"), "TAMPERED", StandardCharsets.UTF_8);
        }
        assertFalse(ExperimentBundleExporter.verify(bundleDir), "Tampered bundle must fail SHA-256 verification");
    }

    @Test
    void adr028ContainerIsolationProfilesEnforceLeastPrivilege() {
        ContainerIsolationProfile strict = ContainerIsolationProfile.strict();
        List<String> args = strict.toDockerArgs("eclipse-temurin:21-jre", List.of("java", "-version"));
        assertTrue(args.contains("--cap-drop=ALL"));
        assertTrue(args.contains("--security-opt=no-new-privileges:true"));
        assertTrue(args.contains("--network=none"));
        assertTrue(args.contains("--read-only"));
        assertTrue(args.contains("--user=65534:65534"));
        assertTrue(args.contains("--pids-limit=128"));

        // Root execution must be rejected
        assertThrows(IllegalArgumentException.class, () ->
                new ContainerIsolationProfile(ContainerIsolationProfile.Tier.STRICT,
                        true, true, "root", 512, 1.0, 64));
        assertThrows(IllegalArgumentException.class, () ->
                new ContainerIsolationProfile(ContainerIsolationProfile.Tier.STRICT,
                        true, true, "0:0", 512, 1.0, 64));
    }
}
