package io.cortexj.research;

import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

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
}
