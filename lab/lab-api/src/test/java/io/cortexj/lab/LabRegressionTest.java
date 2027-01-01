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
    void pagesReadOnlyRequestedCellsEvenAtIntegerLimit() {
        List<Integer> reads = new ArrayList<>();
        Frame enormous = new Frame() {
            public Schema schema() { return new Schema(List.of("<id>"), List.of(ColType.LONG)); }
            public int rowCount() { return Integer.MAX_VALUE; }
            public Column<?> column(String name) {
                return new Column<Long>() {
                    public String name() { return name; }
                    public Class<Long> type() { return Long.class; }
                    public int size() { return Integer.MAX_VALUE; }
                    public Long get(int i) { reads.add(i); return (long) i; }
                };
            }
            public List<List<String>> rows() { throw new AssertionError("materialized the entire frame"); }
            public Frame head(int n) { throw new AssertionError("copied a prefix"); }
            public Frame select(String... names) { throw new AssertionError("copied columns"); }
        };
        var middle = Displayable.table(enormous, 100_000_000, 2);
        assertEquals(List.of(100_000_000, 100_000_001), reads);
        assertTrue(middle.content().contains("previous offset 99999998 · next offset 100000002"));
        assertTrue(middle.htmlAlternative().contains("<th>&lt;id&gt;</th>"));
        reads.clear();
        var last = Displayable.table(enormous, Integer.MAX_VALUE - 1, 1000);
        assertEquals(List.of(Integer.MAX_VALUE - 1), reads);
        assertTrue(last.content().contains("Rows 2147483647–2147483647 of 2147483647"));
        assertFalse(last.content().contains("next offset"));
        reads.clear();
        assertTrue(Displayable.table(enormous, Integer.MAX_VALUE, 1).content().startsWith("Rows 0 of"));
        assertTrue(reads.isEmpty());
        assertThrows(IllegalArgumentException.class, () -> Displayable.table(enormous, -1, 2));
        assertThrows(IllegalArgumentException.class, () -> Displayable.table(enormous, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> Displayable.table(enormous, 0, 1001));
    }

    @Test
    void pagesEnforceCombinedUtf8AndEscapedSizeBeforeEncoding() {
        var frame = new SimpleFrame(new Schema(List.of("x"), List.of(ColType.STRING)),
                List.of(new SimpleColumn<>("x", String.class,
                        List.of("Ω".repeat(270_000), "&".repeat(180_000), "ok"))));
        assertThrows(IllegalArgumentException.class, () -> Displayable.table(frame, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> Displayable.table(frame, 1, 1));
        assertTrue(Displayable.table(frame, 2, 1).content().endsWith("ok\n"));
        assertEquals("Rows 0 of 0 (offset 0)\nx\n", Displayable.table(frame.head(0), 0, 2).content());
    }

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
