package io.cortexj.research;

import io.cortexj.meta.ModelIdentity;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * Filesystem implementation of {@link CardStore} (#225) storing versioned
 * {@code .properties} descriptors under {@code models/} and {@code datasets/}.
 */
public final class FileCardStore implements CardStore {

    private final Path root;

    public FileCardStore(Path root) {
        if (root == null) {
            throw new IllegalArgumentException("root must not be null");
        }
        this.root = root;
    }

    @Override
    public void saveModelCard(String id, Cards.ModelCard card) throws IOException {
        validateId(id);
        if (card == null) {
            throw new IllegalArgumentException("card must not be null");
        }
        Properties p = new Properties();
        p.setProperty("schemaVersion", Integer.toString(SCHEMA_VERSION));
        p.setProperty("modelId", card.identity().id());
        p.setProperty("modelRevision", card.identity().revision() == null ? "" : card.identity().revision());
        p.setProperty("intendedUse", card.intendedUse());
        p.setProperty("limitations", card.limitations());
        p.setProperty("license", card.license());
        writeCitation(p, card.citation());
        writeProps(root.resolve("models").resolve(id + ".properties"), p);
    }

    @Override
    public Optional<Cards.ModelCard> findModelCard(String id) throws IOException {
        validateId(id);
        Path file = root.resolve("models").resolve(id + ".properties");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        Properties p = readProps(file);
        Cards.ModelCard card = new Cards.ModelCard(
                ModelIdentity.of(p.getProperty("modelId", id), p.getProperty("modelRevision", "main")),
                p.getProperty("intendedUse", ""),
                p.getProperty("limitations", ""),
                p.getProperty("license", ""),
                readCitation(p));
        return Optional.of(card);
    }

    @Override
    public List<String> listModelCardIds() throws IOException {
        return listIds(root.resolve("models"));
    }

    @Override
    public void saveDatasetCard(String id, Cards.DatasetCard card) throws IOException {
        validateId(id);
        if (card == null) {
            throw new IllegalArgumentException("card must not be null");
        }
        Properties p = new Properties();
        p.setProperty("schemaVersion", Integer.toString(SCHEMA_VERSION));
        p.setProperty("fingerprint", card.fingerprint());
        p.setProperty("source", card.source());
        p.setProperty("rows", Long.toString(card.rows()));
        p.setProperty("license", card.license());
        writeCitation(p, card.citation());
        writeProps(root.resolve("datasets").resolve(id + ".properties"), p);
    }

    @Override
    public Optional<Cards.DatasetCard> findDatasetCard(String id) throws IOException {
        validateId(id);
        Path file = root.resolve("datasets").resolve(id + ".properties");
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        Properties p = readProps(file);
        Cards.DatasetCard card = new Cards.DatasetCard(
                p.getProperty("fingerprint", ""),
                p.getProperty("source", ""),
                Long.parseLong(p.getProperty("rows", "0")),
                p.getProperty("license", ""),
                readCitation(p));
        return Optional.of(card);
    }

    @Override
    public List<String> listDatasetCardIds() throws IOException {
        return listIds(root.resolve("datasets"));
    }

    private static void writeCitation(Properties p, Cards.Citation c) {
        if (c == null) {
            return;
        }
        p.setProperty("citation.title", c.title());
        p.setProperty("citation.year", Integer.toString(c.year()));
        p.setProperty("citation.venue", c.venue());
        p.setProperty("citation.identifier", c.identifier());
        p.setProperty("citation.authors", String.join("|", c.authors()));
    }

    private static Cards.Citation readCitation(Properties p) {
        String title = p.getProperty("citation.title");
        if (title == null || title.isEmpty()) {
            return null;
        }
        String authorsRaw = p.getProperty("citation.authors", "");
        List<String> authors = authorsRaw.isEmpty()
                ? Collections.emptyList()
                : Arrays.asList(authorsRaw.split("\\|"));
        int year = Integer.parseInt(p.getProperty("citation.year", "0"));
        return new Cards.Citation(authors, title, year,
                p.getProperty("citation.venue", ""),
                p.getProperty("citation.identifier", ""));
    }

    private static void writeProps(Path file, Properties p) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (OutputStream out = Files.newOutputStream(file)) {
            p.store(out, "CortexJ Research Card v" + SCHEMA_VERSION);
        }
    }

    private static Properties readProps(Path file) throws IOException {
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        }
        return p;
    }

    private static List<String> listIds(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) {
            return Collections.emptyList();
        }
        List<String> ids = new ArrayList<>();
        try (Stream<Path> stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile).forEach(path -> {
                Path fn = path.getFileName();
                if (fn != null) {
                    String name = fn.toString();
                    if (name.endsWith(".properties")) {
                        ids.add(name.substring(0, name.length() - ".properties".length()));
                    }
                }
            });
        }
        Collections.sort(ids);
        return Collections.unmodifiableList(ids);
    }

    private static void validateId(String id) {
        if (id == null || id.trim().isEmpty() || !id.matches("[A-Za-z0-9._-]+")) {
            throw new IllegalArgumentException("card id must match [A-Za-z0-9._-]+: " + id);
        }
    }
}
