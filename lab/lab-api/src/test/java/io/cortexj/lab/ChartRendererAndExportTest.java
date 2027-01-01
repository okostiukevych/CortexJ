package io.cortexj.lab;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies pure-JVM SVG/HTML chart & heatmap renderers (#202), versioned
 * environment manifests, and notebook-to-Maven project export compilation (#205).
 */
class ChartRendererAndExportTest {

    @Test
    void rendersBarLineMetricsAndMatrixHeatmapSvgAndHtml() {
        Displayable bar = ChartRenderer.barChartSvg("Loss", List.of("e1", "e2", "e3"), new double[]{1.2, 0.8, 0.4});
        assertEquals("image/svg+xml", bar.mimeType());
        assertTrue(bar.content().startsWith("<svg "));
        assertTrue(bar.content().contains("Loss"));

        Displayable line = ChartRenderer.lineChartSvg("Accuracy", new double[]{1, 2, 3}, new double[]{0.5, 0.75, 0.92});
        assertEquals("image/svg+xml", line.mimeType());
        assertTrue(line.content().contains("<polyline"));

        Map<String, Double> metrics = new LinkedHashMap<>();
        metrics.put("train_loss", 0.42);
        metrics.put("val_loss", 0.48);
        Displayable metricsChart = ChartRenderer.metricsChartSvg("Run-1", metrics);
        assertEquals("image/svg+xml", metricsChart.mimeType());
        assertTrue(metricsChart.content().contains("train_loss"));

        Displayable heatmap = ChartRenderer.matrixHeatmapSvg("Weights", new double[][]{{0.1, 0.9}, {0.5, 0.2}});
        assertEquals("image/svg+xml", heatmap.mimeType());
        assertTrue(heatmap.content().contains("Weights"));

        Displayable card = ChartRenderer.htmlCard("Summary", heatmap);
        assertEquals("text/html", card.mimeType());
        assertTrue(card.content().contains("cortexj-card"));
        assertTrue(card.content().contains("<svg "));

        // Wire token round-trip (including JShell-style surrounding quotes)
        String token = bar.toWireToken();
        Displayable decoded = Displayable.fromWireToken("\"" + token + "\"");
        assertNotNull(decoded);
        assertEquals(bar.mimeType(), decoded.mimeType());
        assertEquals(bar.content(), decoded.content());
    }

    @Test
    void environmentManifestAndExportProjectCompileSmoke(@TempDir Path tempDir) throws Exception {
        try (LabSession session = LabSession.create()) {
            EnvironmentManifest manifest = session.captureManifest(
                    Map.of("data", "1.0.0", "experiments", "1.0.0"),
                    Map.of("timeout_ms", "5000"));
            assertEquals(EnvironmentManifest.CURRENT_SCHEMA_VERSION, manifest.schemaVersion());
            String json = manifest.toJson();
            assertTrue(json.contains("\"schemaVersion\": 1"));
            assertTrue(json.contains("\"data\": \"1.0.0\""));
            assertTrue(json.contains("\"protocol\": \"jupyter-5.3\""));

            Path projectDir = tempDir.resolve("exported-demo");
            assertTrue(manifest.trackVersions().containsKey("lab"));
            assertEquals(manifest.environment().timestampMillis(), session.captureManifest().environment().timestampMillis());
            assertTrue(!session.eval("// example\nimport java.util.List;").hasErrors());
            assertTrue(!session.eval("int a=1,b=2; Thread.sleep(1);").hasErrors());
            assertTrue(!session.eval("int count = List.of(a,b).size(); count + 2").hasErrors());
            assertTrue(!session.eval("count + 2; // answer").hasErrors());
            assertTrue(!session.eval("null").hasErrors());
            assertTrue(!session.eval("char[] letters = null; letters").hasErrors());
            session.exportProjectSkeleton(Path.of("target", "export-smoke"), "export-smoke");
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                    () -> session.exportProjectSkeleton(projectDir, "test", "<invalid>", List.of()));
            session.exportProjectSkeleton(projectDir, "demo-lab", "1.0.3",
                    Arrays.asList("int x = 2 + 2", "System.out.println(x)"));

            assertTrue(Files.isRegularFile(projectDir.resolve("pom.xml")));
            assertTrue(Files.isRegularFile(projectDir.resolve("environment-manifest.json")));
            assertTrue(Files.isRegularFile(projectDir.resolve("src/main/java/mylab/Main.java")));
            assertTrue(Files.isRegularFile(projectDir.resolve("src/test/java/mylab/MainSmokeTest.java")));

            String pom = Files.readString(projectDir.resolve("pom.xml"));
            assertTrue(pom.contains("<version>1.0.3</version>"));
            assertTrue(pom.contains("cortexj-starter-java17"));

            // Compile exported Java sources directly with the JDK compiler to prove valid codegen
            JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
            assertNotNull(compiler, "JDK compiler must be available");
            Path outDir = tempDir.resolve("classes");
            Files.createDirectories(outDir);
            int rc = compiler.run(null, null, null,
                    "-classpath", System.getProperty("java.class.path"), "-d", outDir.toString(),
                    projectDir.resolve("src/main/java/mylab/Main.java").toString(),
                    projectDir.resolve("src/test/java/mylab/MainSmokeTest.java").toString());
            assertEquals(0, rc, "Exported notebook project must compile cleanly");
        }
    }

    @Test
    void capturesRunManifestAndRendersPersistedMetrics(@TempDir Path root) throws Exception {
        var store = new io.cortexj.experiments.local.LocalExperimentStore(root);
        String id;
        try (var run = store.start("training", 7L, "fp", io.cortexj.meta.ModelIdentity.of("model", "rev"), "cpu");
             LabSession session = LabSession.create(run)) {
            id = run.id();
            run.metric("accuracy", "0.91");
            run.metric("label", "pass");
            assertTrue(session.captureManifest().toJson().contains("cortexj-experiments-api"));
        }
        var record = store.get(id);
        assertTrue(record.provenance().checksums().containsKey("environment-manifest.json"));
        assertTrue(Files.readString(Path.of(record.artifacts().get(0))).contains("jdk-jshell"));
        assertTrue(ChartRenderer.experimentChartSvg(record).content().contains("accuracy"));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                ChartRenderer.metricsChartSvg("missing", java.util.Collections.singletonMap("metric", null)));
    }
}
