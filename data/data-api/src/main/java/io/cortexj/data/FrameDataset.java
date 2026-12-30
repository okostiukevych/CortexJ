package io.cortexj.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * A {@link Frame} viewed as a row dataset (rows are string-cell lists,
 * null for missing values). Split shuffles row indices with the given
 * seed, so the same frame and seed always split identically.
 */
public final class FrameDataset implements Dataset<List<String>> {

    private final Frame frame;

    public FrameDataset(Frame frame) {
        if (frame == null) {
            throw new IllegalArgumentException("frame must not be null");
        }
        this.frame = frame;
    }

    public Frame frame() {
        return frame;
    }

    @Override
    public Iterator<List<String>> iterator() {
        return frame.rows().iterator();
    }

    @Override
    public long count() {
        return frame.rowCount();
    }

    @Override
    public String fingerprint() {
        return Fingerprint.ofFrame(frame);
    }

    @Override
    public List<Dataset<List<String>>> batches(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batch size must be positive");
        }
        List<List<String>> rows = frame.rows();
        List<Dataset<List<String>>> pages = new ArrayList<Dataset<List<String>>>();
        for (int from = 0; from < rows.size(); from += batchSize) {
            int to = Math.min(from + batchSize, rows.size());
            pages.add(withRows(rows.subList(from, to)));
        }
        return pages;
    }

    @Override
    public Split<Dataset<List<String>>, Dataset<List<String>>> split(double trainFraction, long seed) {
        if (!Double.isFinite(trainFraction) || trainFraction < 0 || trainFraction > 1) {
            throw new IllegalArgumentException("train fraction must sit in [0, 1]");
        }
        List<List<String>> rows = new ArrayList<List<String>>(frame.rows());
        Collections.shuffle(rows, new Random(seed));
        int cut = (int) Math.round(rows.size() * trainFraction);
        return new Split<Dataset<List<String>>, Dataset<List<String>>>(
                withRows(rows.subList(0, cut)),
                withRows(rows.subList(cut, rows.size())));
    }

    FrameDataset withRows(List<List<String>> rows) {
        if (frame.schema().size() == 0) return new FrameDataset(SimpleFrame.emptyRows(rows.size()));
        List<Column<?>> columns = new ArrayList<Column<?>>(frame.schema().size());
        for (int c = 0; c < frame.schema().size(); c++) {
            columns.add(columnFor(c, rows));
        }
        return new FrameDataset(new SimpleFrame(frame.schema(), columns));
    }

    private Column<?> columnFor(int index, List<List<String>> rows) {
        String name = frame.schema().names().get(index);
        switch (frame.schema().types().get(index)) {
            case LONG: {
                List<Long> values = new ArrayList<Long>(rows.size());
                for (List<String> row : rows) {
                    String cell = row.get(index);
                    values.add(cell == null ? null : Long.valueOf(cell));
                }
                return new SimpleColumn<Long>(name, Long.class, values);
            }
            case DOUBLE: {
                List<Double> values = new ArrayList<Double>(rows.size());
                for (List<String> row : rows) {
                    String cell = row.get(index);
                    values.add(cell == null ? null : Double.valueOf(cell));
                }
                return new SimpleColumn<Double>(name, Double.class, values);
            }
            case BOOLEAN: {
                List<Boolean> values = new ArrayList<Boolean>(rows.size());
                for (List<String> row : rows) {
                    String cell = row.get(index);
                    if (cell != null && !"true".equalsIgnoreCase(cell) && !"false".equalsIgnoreCase(cell)) {
                        throw new IllegalArgumentException("Invalid boolean in column " + name);
                    }
                    values.add(cell == null ? null : Boolean.valueOf(cell));
                }
                return new SimpleColumn<Boolean>(name, Boolean.class, values);
            }
            case STRING:
            default: {
                List<String> values = new ArrayList<String>(rows.size());
                for (List<String> row : rows) {
                    values.add(row.get(index));
                }
                return new SimpleColumn<String>(name, String.class, values);
            }
        }
    }
}
