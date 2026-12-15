package io.cortexj.research;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * SPI for persisting and querying versioned {@link Cards.ModelCard} and
 * {@link Cards.DatasetCard} metadata (#225).
 */
public interface CardStore {

    int SCHEMA_VERSION = 1;

    void saveModelCard(String id, Cards.ModelCard card) throws IOException;

    Optional<Cards.ModelCard> findModelCard(String id) throws IOException;

    List<String> listModelCardIds() throws IOException;

    void saveDatasetCard(String id, Cards.DatasetCard card) throws IOException;

    Optional<Cards.DatasetCard> findDatasetCard(String id) throws IOException;

    List<String> listDatasetCardIds() throws IOException;
}
