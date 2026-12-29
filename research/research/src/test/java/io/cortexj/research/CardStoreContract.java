package io.cortexj.research;

import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

abstract class CardStoreContract {
    abstract CardStore open(Path root);

    @Test
    void bothCardTypesPreserveLinksAndAuthors(@TempDir Path dir) throws Exception {
        var link = new Cards.RunLink("run-42", "rev", "sha256:data");
        var citation = new Cards.Citation(List.of("A|B", "λ", ""), "Test & results", 2026, "", "");
        CardStore store = open(dir);
        var model = new Cards.ModelCard(ModelIdentity.of("m", "rev"), "use", "", "MIT", citation, link);
        store.saveModelCard("m", model);
        store.saveDatasetCard("m", new Cards.DatasetCard("sha256:data", "csv", 4, "MIT", citation, link));
        store.saveModelCard("a", new Cards.ModelCard(ModelIdentity.of("a", null), "", "", "", null));
        var reopened = open(dir);
        assertTrue(reopened.findDatasetCard("missing").isEmpty());
        assertEquals(List.of("a", "m"), reopened.listModelCardIds());
        assertEquals(List.of("m"), reopened.listDatasetCardIds());
        assertEquals(link, reopened.findModelCard("m").orElseThrow().link());
        assertEquals(link, reopened.findDatasetCard("m").orElseThrow().link());
        assertEquals(citation.authors(), reopened.findModelCard("m").orElseThrow().citation().authors());
        assertNull(reopened.findModelCard("a").orElseThrow().identity().revision());
        assertArrayEquals(CardJson.render(model), CardJson.render(reopened.findModelCard("m").orElseThrow()));
        assertThrows(IllegalArgumentException.class, () -> store.saveModelCard("../model", model));
    }

    @Test
    void invalidModelIdPreservesExistingCard(@TempDir Path dir) throws Exception {
        var store = open(dir);
        var model = new Cards.ModelCard(ModelIdentity.of("ok", "1"), "demo", "", "MIT", null);
        store.saveModelCard("slot", model);
        for (String id : List.of("", "  ", "\t\n")) {
            assertThrows(IllegalArgumentException.class, () -> store.saveModelCard("slot",
                    new Cards.ModelCard(ModelIdentity.of(id, "1"), "", "", "", null)));
            assertArrayEquals(CardJson.render(model),
                    CardJson.render(open(dir).findModelCard("slot").orElseThrow()));
        }
    }

    @Test
    void nullCardPreservesAllNamespaces(@TempDir Path dir) throws Exception {
        var store = open(dir);
        var link = new Cards.RunLink("run", "r1", "fp");
        var experiment = new Cards.ExperimentCard(1, link, "test", "java", Map.of("result", "4"));
        var model = new Cards.ModelCard(ModelIdentity.of("test", "r1"), "", "", "", null, link);
        var data = new Cards.DatasetCard("fp", "local", 4, "", null, link);
        store.saveExperimentCard("slot", experiment);
        store.saveModelCard("slot", model);
        store.saveDatasetCard("slot", data);

        assertThrows(IllegalArgumentException.class, () -> store.saveExperimentCard("slot", null));
        assertThrows(IllegalArgumentException.class, () -> store.saveModelCard("slot", null));
        assertThrows(IllegalArgumentException.class, () -> store.saveDatasetCard("slot", null));
        var reopened = open(dir);
        assertEquals(experiment, reopened.findExperimentCard("slot").orElseThrow());
        assertArrayEquals(CardJson.render(model), CardJson.render(reopened.findModelCard("slot").orElseThrow()));
        assertArrayEquals(CardJson.render(data), CardJson.render(reopened.findDatasetCard("slot").orElseThrow()));
    }

    @Test
    void caseSensitiveIdsInAllNamespaces(@TempDir Path dir) throws Exception {
        var store = open(dir);
        var link = new Cards.RunLink("r", "v1", "fp");
        var ids = List.of("TestCase", "testcase");
        for (var id : ids) {
            store.saveModelCard(id, new Cards.ModelCard(ModelIdentity.of(id, "v1"), "", "", "", null, link));
            store.saveDatasetCard(id, new Cards.DatasetCard("fp", id, 1, "", null, link));
            store.saveExperimentCard(id, new Cards.ExperimentCard(1, link, id, "cpu", Map.of()));
        }
        var reopened = open(dir);
        assertEquals(ids, reopened.listModelCardIds());
        assertEquals(ids, reopened.listDatasetCardIds());
        assertEquals(ids, reopened.listExperimentCardIds());
        for (var id : ids) {
            assertEquals(id, reopened.findModelCard(id).orElseThrow().identity().id());
            assertEquals(id, reopened.findDatasetCard(id).orElseThrow().source());
            assertEquals(id, reopened.findExperimentCard(id).orElseThrow().modelId());
        }
        assertTrue(reopened.findExperimentCard("TESTCASE").isEmpty());
        assertThrows(IllegalArgumentException.class, () -> reopened.findExperimentCard("../escape"));
    }
}
