package io.cortexj.research;

import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class CardSchemaTest {
    private static byte[] fixture(String file) throws IOException {
        try (var input = CardSchemaTest.class.getResourceAsStream("/cards/" + file)) {
            assertNotNull(input, file);
            return input.readAllBytes();
        }
    }

    @Test
    void stableWireAndMarkdown() throws Exception {
        var model = new Cards.ModelCard(ModelIdentity.of("Δ", "v1"), "a_b", "CPU", "MIT", null);
        var data = new Cards.DatasetCard("fp", "α", 4, "MIT", null);
        var experiment = new Cards.ExperimentCard(1, new Cards.RunLink("r", "v1", "fp"),
                "Δ", "cpu", Map.of("result", "4", "elapsed.ns", "7"));
        assertArrayEquals(fixture("model.json"), CardJson.render(model));
        assertArrayEquals(fixture("dataset.json"), CardJson.render(data));
        assertArrayEquals(fixture("experiment.json"), CardJson.render(experiment));
        assertEquals(experiment, CardJson.readExperiment(fixture("experiment.json")));
        assertEquals("v1", CardJson.readModel(fixture("model.json")).identity().revision());
        assertEquals(4, CardJson.readDataset(fixture("dataset.json")).rows());
        assertArrayEquals(fixture("model.md"), BibTeXRenderer.toMarkdown(model).getBytes(UTF_8));
        assertArrayEquals(fixture("dataset.md"), BibTeXRenderer.toMarkdown(data).getBytes(UTF_8));
        assertArrayEquals(fixture("experiment.md"), BibTeXRenderer.toMarkdown(experiment).getBytes(UTF_8));
    }

    @Test
    void rejectsCoercionAndInvalidMetadata() throws Exception {
        String data = new String(fixture("dataset.json"), UTF_8);
        for (String bad : new String[]{"4.75", "-0.5", "\"4\"", "null", "true", "-1", "1e0"}) {
            assertThrows(IOException.class, () -> CardJson.readDataset(data.replace(":4,", ":" + bad + ",").getBytes(UTF_8)));
        }
        assertThrows(IOException.class, () -> CardJson.readDataset(data.replace(":1,", ":1.5,").getBytes(UTF_8)));
        String experiment = new String(fixture("experiment.json"), UTF_8);
        for (String bad : new String[]{experiment.replace(":1,", ":2,"),
                experiment.replace("\"4\"", "4"), experiment.replace("\"cpu\"", "null"),
                experiment.replace("\"r\"", "\"\""), experiment.replace("\"r\"", "true")}) {
            assertThrows(IOException.class, () -> CardJson.readExperiment(bad.getBytes(UTF_8)));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new Cards.Citation(Arrays.asList("A", null), "title", 2026, "", ""));
        assertThrows(IllegalArgumentException.class, () -> new Cards.Citation(null, " ", 0, "", ""));
    }

    @Test
    void migrationKeepsExactLegacySpelling(@TempDir Path root) throws Exception {
        var dir = Files.createDirectory(root.resolve("datasets"));
        var file = Files.write(dir.resolve("TestCase.json"), fixture("dataset.json"));
        var store = new FileCardStore(root);
        assertTrue(store.findDatasetCard("testcase").isEmpty());
        store.saveDatasetCard("testcase", new Cards.DatasetCard("fp", "new", 5, "", null));
        assertEquals(4, store.findDatasetCard("TestCase").orElseThrow().rows());
        store.saveDatasetCard("TestCase", new Cards.DatasetCard("fp", "updated", 6, "", null));
        var reopened = new FileCardStore(root);
        assertEquals(6, reopened.findDatasetCard("TestCase").orElseThrow().rows());
        assertEquals(5, reopened.findDatasetCard("testcase").orElseThrow().rows());
        assertEquals(java.util.List.of("TestCase", "testcase"), reopened.listDatasetCardIds());
        assertArrayEquals(fixture("dataset.json"), Files.readAllBytes(file));
    }
}
