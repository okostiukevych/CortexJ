package io.cortexj.lab;

import io.cortexj.data.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LabRegressionTest {
    @Test
    void exportFollowsRuntimeUpgradeButPreservesIndependentLabBom() {
        Properties lab = new Properties();
        lab.setProperty("bom", "1.0.4-RC7");
        lab.setProperty("runtime", "1.0.4-RC1");
        Properties api = new Properties();
        api.setProperty("version", "1.0.4");
        api.setProperty("bom", "1.0.4");
        assertEquals("1.0.4", LabComponents.selectBom(lab, "1.0.4", api));
        assertEquals("1.0.4-RC7", LabComponents.selectBom(lab, "1.0.4-RC1", api));
        assertThrows(IllegalStateException.class, () -> LabComponents.selectBom(lab, "1.0.5", api));
    }

    @Test
    void exportPreservesCommentedExpressions(@TempDir Path root) throws Exception {
        assertExportOutput(root, List.of("42", "43", "44", "//;/*literal*/", "24", "24"),
                "int $labValue = 21;", "int x = $labValue;",
                "x * 2 // answer", "x * 2 + 1; // answer", "x * 2 + 2; /* answer */",
                "\"//;/*literal*/\"; // comment", "x /* keep */ += 3; // once", "x");
    }

    @Test
    void exportPrintsNullLiteral(@TempDir Path root) throws Exception {
        assertExportOutput(root, List.of("null"), "null");
    }

    @Test
    void exportPrintsNullableCharacterArrays(@TempDir Path root) throws Exception {
        assertExportOutput(root, List.of("null", "ok"), "char[] letters = null;", "letters",
                "new char[] {'o', 'k'}");
    }

    private static void assertExportOutput(Path root, List<String> expected, String... cells) throws Exception {
        try (var session = LabSession.create()) {
            for (String cell : cells) {
                var result = session.eval(cell);
                assertFalse(result.hasErrors(), () -> cell + " " + result.errors());
            }
            session.exportProjectSkeleton(root, "demo");
        }
        Path log = root.resolve("output.txt");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--source", "17", root.resolve("src/main/java/mylab/Main.java").toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Exported Main timed out");
            var lines = Files.readAllLines(log);
            assertEquals(0, process.exitValue(), lines::toString);
            assertTrue(lines.contains("Hello from demo"), lines::toString);
            assertEquals(expected, lines.subList(lines.indexOf("Hello from demo") + 1, lines.size()));
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void exportRejectsDependencyOnFailedCell(@TempDir Path root) throws Exception {
        try (var session = LabSession.create()) {
            assertTrue(session.eval("int existing=42; 1/0").hasErrors());
            assertEquals("43", session.eval("existing+1").value());
            assertThrows(IllegalStateException.class, () -> session.exportProjectSkeleton(root, "bad"));
            assertFalse(Files.exists(root.resolve("pom.xml")));
        }
    }

    @Test
    void inlineHtmlPreservesContentOrReportsLimit() {
        try (var session = LabSession.create()) {
            var result = session.eval("io.cortexj.lab.Displayable.html(\"é\".repeat(50000)).toWireToken()");
            assertFalse(result.hasErrors(), result.errors()::toString);
            assertEquals("é".repeat(50000), Displayable.fromWireToken(result.value()).content());
            assertTrue(session.eval("io.cortexj.lab.Displayable.html(\"x\".repeat(1048577)).toWireToken()").hasErrors());
            assertEquals("42", session.eval("6*7").value());
        }
    }

    @Test
    void invalidManifestEntriesAreRejected() {
        try (var session = LabSession.create()) {
            for (Map<String, String> invalid : List.of(Collections.<String,String>singletonMap(null, "x"),
                    Collections.<String,String>singletonMap("k", null), Map.of(" ", "x"))) {
                assertThrows(IllegalArgumentException.class, () -> session.captureManifest(invalid, Map.of()));
                assertThrows(IllegalArgumentException.class, () -> session.captureManifest(Map.of(), invalid));
            }
            assertFalse(session.captureManifest().toJson().contains("cortexj-planner"));
        }
    }

    @Test
    void missingSamplesAreNeverPlottedAsZero() {
        Frame f = new SimpleFrame(new Schema(List.of("stars"), List.of(ColType.LONG)),
                List.<Column<?>>of(new SimpleColumn<Long>("stars", Long.class, Arrays.asList(5L, null))));
        assertThrows(IllegalArgumentException.class, () -> Displayable.chart(f, "stars"));
    }
}
