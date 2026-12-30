package io.cortexj.data;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * Immutable-by-default dataset transformations: deterministic shuffle, sample,
 * sliding windows, and seeded train/validation/test splits (#231).
 */
public final class DatasetTransforms {

    private DatasetTransforms() {
    }

    public static <T> Dataset<T> shuffle(Dataset<T> source, long seed) {
        List<T> items = materialize(source);
        Collections.shuffle(items, new Random(seed));
        return derived(source, items);
    }

    public static <T> Dataset<T> sample(Dataset<T> source, int count, long seed) {
        if (count < 0) {
            throw new IllegalArgumentException("sample count must be >= 0");
        }
        List<T> items = materialize(source);
        Collections.shuffle(items, new Random(seed));
        int take = Math.min(count, items.size());
        return derived(source, new ArrayList<T>(items.subList(0, take)));
    }

    public static <T> List<List<T>> window(Dataset<T> source, int windowSize, int step) {
        if (windowSize <= 0 || step <= 0) {
            throw new IllegalArgumentException("windowSize and step must be positive");
        }
        List<T> items = materialize(source);
        List<List<T>> windows = new ArrayList<List<T>>();
        for (int i = 0; i <= items.size() - windowSize;) {
            windows.add(Collections.unmodifiableList(new ArrayList<T>(items.subList(i, i + windowSize))));
            if (step > items.size() - i) break;
            i += step;
        }
        return Collections.unmodifiableList(windows);
    }

    public static <T> ThreeWaySplit<Dataset<T>> trainValTestSplit(
            Dataset<T> source, double trainFraction, double valFraction, long seed) {
        if (!Double.isFinite(trainFraction) || !Double.isFinite(valFraction)
                || trainFraction < 0.0 || valFraction < 0.0 || trainFraction + valFraction > 1.0) {
            throw new IllegalArgumentException("trainFraction + valFraction must be in [0.0, 1.0]");
        }
        List<T> items = materialize(source);
        Collections.shuffle(items, new Random(seed));
        int n = items.size();
        int trainEnd = (int) Math.round(n * trainFraction);
        int valEnd = Math.min(n, trainEnd + (int) Math.round(n * valFraction));
        return new ThreeWaySplit<Dataset<T>>(
                derived(source, new ArrayList<T>(items.subList(0, trainEnd))),
                derived(source, new ArrayList<T>(items.subList(trainEnd, valEnd))),
                derived(source, new ArrayList<T>(items.subList(valEnd, n))));
    }

    public static <T> Dataset<T> filter(Dataset<T> source, java.util.function.Predicate<? super T> predicate) {
        List<T> out = new ArrayList<>();
        for (T item : source) if (predicate.test(item)) out.add(item);
        return derived(source, out);
    }

    public static <T, K> Split<Dataset<T>, Dataset<T>> stratifiedSplit(
            Dataset<T> source, java.util.function.Function<? super T, K> label, double fraction, long seed) {
        if (!Double.isFinite(fraction) || fraction < 0 || fraction > 1) {
            throw new IllegalArgumentException("Invalid fraction");
        }
        java.util.Map<K, List<T>> groups = new java.util.LinkedHashMap<>();
        for (T item : source) groups.computeIfAbsent(label.apply(item), key -> new ArrayList<>()).add(item);
        Random random = new Random(seed);
        List<T> train = new ArrayList<>();
        List<T> test = new ArrayList<>();
        for (List<T> group : groups.values()) {
            Collections.shuffle(group, random);
            int cut = (int) Math.round(group.size() * fraction);
            train.addAll(group.subList(0, cut));
            test.addAll(group.subList(cut, group.size()));
        }
        return new Split<>(derived(source, train), derived(source, test));
    }

    // All transformations here only select or reorder source elements. FrameDataset
    // fixes T to List<String>, so the selected rows have its original schema.
    @SuppressWarnings("unchecked")
    private static <T> Dataset<T> derived(Dataset<T> source, List<T> items) {
        if (source instanceof FrameDataset frames) {
            return (Dataset<T>) frames.withRows((List<List<String>>) (List<?>) items);
        }
        return new ListDataset<>(items);
    }

    static <T> Dataset<T> snapshot(List<T> items) {
        return new ListDataset<>(new ArrayList<>(items));
    }

    private static <T> List<T> materialize(Dataset<T> source) {
        if (source == null) {
            throw new IllegalArgumentException("source dataset must not be null");
        }
        List<T> items = new ArrayList<T>();
        for (T item : source) {
            items.add(item);
        }
        return items;
    }

    private static final class ListDataset<T> implements Dataset<T> {
        private final List<T> items;
        private final String fp;

        ListDataset(List<T> items) {
            this.items = Collections.unmodifiableList(items);
            this.fp = computeFingerprint(this.items);
        }

        @Override
        public long count() {
            return items.size();
        }

        @Override
        public String fingerprint() {
            return fp;
        }

        @Override
        public List<Dataset<T>> batches(int batchSize) {
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize must be positive");
            }
            List<Dataset<T>> out = new ArrayList<Dataset<T>>();
            for (int i = 0; i < items.size(); i += batchSize) {
                int end = Math.min(items.size(), i + batchSize);
                out.add(new ListDataset<T>(new ArrayList<T>(items.subList(i, end))));
            }
            return Collections.unmodifiableList(out);
        }

        @Override
        public Split<Dataset<T>, Dataset<T>> split(double trainFraction, long seed) {
            if (!Double.isFinite(trainFraction) || trainFraction < 0.0 || trainFraction > 1.0) {
                throw new IllegalArgumentException("trainFraction must be in [0.0, 1.0]");
            }
            List<T> copy = new ArrayList<T>(items);
            Collections.shuffle(copy, new Random(seed));
            int cut = (int) Math.round(copy.size() * trainFraction);
            return new Split<Dataset<T>, Dataset<T>>(
                    new ListDataset<T>(new ArrayList<T>(copy.subList(0, cut))),
                    new ListDataset<T>(new ArrayList<T>(copy.subList(cut, copy.size()))));
        }

        @Override
        public Iterator<T> iterator() {
            return items.iterator();
        }

        private static void update(MessageDigest digest, Object item) {
            if (item == null) {
                digest.update((byte) 0);
            } else if (item instanceof List<?> row) {
                digest.update((byte) 1);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(row.size()).array());
                for (Object cell : row) update(digest, cell);
            } else {
                digest.update((byte) 2);
                byte[] bytes = (item.getClass().getName() + ":" + item).getBytes(StandardCharsets.UTF_8);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
        }

        private static <T> String computeFingerprint(List<T> list) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                for (T item : list) update(md, item);
                byte[] digest = md.digest();
                StringBuilder hex = new StringBuilder(digest.length * 2);
                for (byte b : digest) {
                    hex.append(String.format("%02x", Integer.valueOf(b & 0xff)));
                }
                return "sha256:" + hex;
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
