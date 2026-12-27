package io.cortexj.data;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Deterministic filesystem text corpus {@link DataSource} reading UTF-8 lines
 * from sorted files under a directory or single file (#231).
 */
public final class FilesystemCorpusDataSource implements DataSource<String> {

    private final Path root;
    private final String suffix;

    public FilesystemCorpusDataSource(Path root, String suffix) {
        if (root == null) {
            throw new IllegalArgumentException("root must not be null");
        }
        this.root = root;
        this.suffix = suffix == null ? "" : suffix;
    }

    /** Caller closes the stream, including on short-circuit. At most one file is open for reading. */
    public Stream<String> lines() throws IOException {
        if (Files.isRegularFile(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return Files.lines(root, StandardCharsets.UTF_8);
        }
        if (!Files.isDirectory(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Invalid corpus root: " + root);
        }
        List<Path> files;
        try (Stream<Path> walk = Files.walk(root)) {
            files = walk.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> suffix.isEmpty() || p.getFileName().toString().endsWith(suffix))
                    .sorted().toList();
        }
        return files.stream().flatMap(path -> {
            try {
                return Files.lines(path, StandardCharsets.UTF_8);
            } catch (IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        });
    }

    @Override
    public Dataset<String> read() throws IOException {
        try (Stream<String> stream = lines()) {
            return DatasetTransforms.snapshot(stream.toList());
        } catch (java.io.UncheckedIOException ex) {
            throw ex.getCause();
        }
    }
}
