package io.cortexj.lab;

import io.cortexj.data.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LabRegressionTest {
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
