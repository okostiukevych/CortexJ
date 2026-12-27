package io.cortexj.research;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Optional;

/** Local card store. The caller owns the root directory and its ancestors. */
public final class FileCardStore implements CardStore {
    private static final int LIMIT = 1024 * 1024;
    private static final String ID = "[A-Za-z0-9_-][A-Za-z0-9._-]{0,119}";
    private final Path root;

    public FileCardStore(Path root) {
        if (root == null) {
            throw new IllegalArgumentException("root is required");
        }
        this.root = root.toAbsolutePath().normalize();
    }

    private Path directory(String type) throws IOException {
        Path dir = root.resolve(type);
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(dir)) {
            throw new IOException("card directories cannot be links");
        }
        return dir;
    }

    private Path path(String type, String id) throws IOException {
        if (id == null || !id.matches(ID)) {
            throw new IllegalArgumentException("invalid card id");
        }
        Path path = directory(type).resolve(id + ".json");
        if (Files.isSymbolicLink(path)) {
            throw new IOException("card cannot be a link");
        }
        return path;
    }

    private static void save(Path path, byte[] bytes) throws IOException {
        if (bytes.length > LIMIT) {
            throw new IOException("card exceeds 1 MiB");
        }
        Path dir = path.getParent();
        if (dir == null) {
            throw new IOException("missing card directory");
        }
        Files.createDirectories(dir);
        Path tmp = Files.createTempFile(dir, "card-", ".tmp");
        try {
            Files.write(tmp, bytes);
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static byte[] read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("expected a regular card file");
        }
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(LIMIT + 1);
            if (bytes.length > LIMIT) {
                throw new IOException("oversized card");
            }
            return bytes;
        }
    }

    private List<String> list(String type) throws IOException {
        Path dir = directory(type);
        if (Files.notExists(dir)) {
            return List.of();
        }
        try (var paths = Files.list(dir)) {
            return paths.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .map(p -> String.valueOf(p.getFileName())).filter(n -> n.endsWith(".json"))
                    .map(n -> n.substring(0, n.length() - 5)).filter(n -> n.matches(ID)).sorted().toList();
        }
    }

    @Override
    public void saveModelCard(String id, Cards.ModelCard card) throws IOException {
        save(path("models", id), CardJson.render(card));
    }

    @Override
    public Optional<Cards.ModelCard> findModelCard(String id) throws IOException {
        Path file = path("models", id);
        return Files.notExists(file) ? Optional.empty() : Optional.of(CardJson.readModel(read(file)));
    }

    @Override
    public List<String> listModelCardIds() throws IOException {
        return list("models");
    }

    @Override
    public void saveDatasetCard(String id, Cards.DatasetCard card) throws IOException {
        save(path("datasets", id), CardJson.render(card));
    }

    @Override
    public Optional<Cards.DatasetCard> findDatasetCard(String id) throws IOException {
        Path file = path("datasets", id);
        return Files.notExists(file) ? Optional.empty() : Optional.of(CardJson.readDataset(read(file)));
    }

    @Override
    public List<String> listDatasetCardIds() throws IOException {
        return list("datasets");
    }
}
