package io.cortexj.research;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import io.cortexj.meta.ModelIdentity;

import java.io.IOException;
import java.util.List;

/** Closed v1 data shapes. No class names or polymorphic types on the wire. */
public final class CardJson {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    static {
        JSON.coercionConfigFor(LogicalType.Integer)
                .setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        JSON.coercionConfigFor(LogicalType.Textual)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
    }

    private CardJson() {
    }

    private record Citation(List<String> authors, String title, int year, String venue, String identifier) {
        static Citation from(Cards.Citation citation) {
            return citation == null ? null : new Citation(citation.authors(), citation.title(),
                    citation.year(), citation.venue(), citation.identifier());
        }

        Cards.Citation card() {
            return new Cards.Citation(authors, title, year, venue, identifier);
        }
    }

    private record Model(int schemaVersion, String modelId, String revision, String intendedUse,
                         String limitations, String license, Citation citation, Cards.RunLink link) {
    }

    private record Dataset(int schemaVersion, String fingerprint, String source, long rows,
                           String license, Citation citation, Cards.RunLink link) {
    }

    static byte[] encode(Object value) throws IOException {
        return JSON.writeValueAsBytes(value);
    }

    static <T> T decode(byte[] bytes, Class<T> type) throws IOException {
        T value = JSON.readValue(bytes, type);
        if (value == null) {
            throw new IOException("null research record");
        }
        return value;
    }

    private static void requireCard(Object card) {
        if (card == null) {
            throw new IllegalArgumentException("card is required");
        }
    }

    public static byte[] render(Cards.ModelCard card) throws IOException {
        requireCard(card);
        return encode(new Model(CardStore.SCHEMA_VERSION, card.identity().id(), card.identity().revision(),
                card.intendedUse(), card.limitations(), card.license(), Citation.from(card.citation()), card.link()));
    }

    public static byte[] render(Cards.DatasetCard card) throws IOException {
        requireCard(card);
        return encode(new Dataset(CardStore.SCHEMA_VERSION, card.fingerprint(), card.source(), card.rows(),
                card.license(), Citation.from(card.citation()), card.link()));
    }

    public static byte[] render(Cards.ExperimentCard card) throws IOException {
        requireCard(card);
        return encode(card);
    }

    public static Cards.ExperimentCard readExperiment(byte[] bytes) throws IOException {
        return decode(bytes, Cards.ExperimentCard.class);
    }

    public static Cards.ModelCard readModel(byte[] bytes) throws IOException {
        Model m = decode(bytes, Model.class);
        if (m.schemaVersion() != CardStore.SCHEMA_VERSION || m.modelId() == null || m.modelId().isBlank()) {
            throw new IOException("invalid model card or unsupported schema");
        }
        try {
            return new Cards.ModelCard(ModelIdentity.of(m.modelId(), m.revision()), m.intendedUse(),
                    m.limitations(), m.license(), m.citation() == null ? null : m.citation().card(), m.link());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid model card", invalid);
        }
    }

    public static Cards.DatasetCard readDataset(byte[] bytes) throws IOException {
        Dataset d = decode(bytes, Dataset.class);
        if (d.schemaVersion() != CardStore.SCHEMA_VERSION) {
            throw new IOException("unsupported dataset card schema");
        }
        try {
            return new Cards.DatasetCard(d.fingerprint(), d.source(), d.rows(), d.license(),
                    d.citation() == null ? null : d.citation().card(), d.link());
        } catch (IllegalArgumentException invalid) {
            throw new IOException("invalid dataset card", invalid);
        }
    }
}
