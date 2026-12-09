package io.cortexj.data;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

    @Override
    public Dataset<String> read() throws IOException {
        if (!Files.exists(root)) {
            throw new IOException("Corpus path does not exist: " + root);
        }
        List<Path> files = new ArrayList<Path>();
        if (Files.isRegularFile(root)) {
            files.add(root);
        } else {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> suffix.isEmpty() || p.getFileName().toString().endsWith(suffix))
                        .sorted()
                        .forEach(files::add);
            }
        }
        List<String> lines = new ArrayList<String>();
        for (Path f : files) {
            lines.addAll(Files.readAllLines(f, StandardCharsets.UTF_8));
        }
        return DatasetTransforms.shuffle(new SimpleStringDataset(lines), 0L);
    }

    private static final class SimpleStringDataset implements Dataset<String> {
        private final List<String> lines;

        SimpleStringDataset(List<String> lines) {
            this.lines = lines;
        }

        @Override
        public long count() {
            return lines.size();
        }

        @Override
        public String fingerprint() {
            return DatasetTransforms.sample(this, lines.size(), 0L).fingerprint();
        }

        @Override
        public List<Dataset<String>> batches(int batchSize) {
            return DatasetTransforms.sample(this, lines.size(), 0L).batches(batchSize);
        }

        @Override
        public Split<Dataset<String>, Dataset<String>> split(double trainFraction, long seed) {
            return DatasetTransforms.sample(this, lines.size(), 0L).split(trainFraction, seed);
        }

        @Override
        public java.util.Iterator<String> iterator() {
            return lines.iterator();
        }
    }
}
