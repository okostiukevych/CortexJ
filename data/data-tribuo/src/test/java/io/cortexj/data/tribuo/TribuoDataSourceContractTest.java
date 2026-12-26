package io.cortexj.data.tribuo;

import io.cortexj.data.Frame;
import org.tribuo.MutableDataset;
import org.tribuo.test.MockDataSource;
import org.tribuo.test.MockOutput;
import org.tribuo.impl.ArrayExample;
import io.cortexj.data.tck.DataSourceContract;
import io.cortexj.tck.TrackContractRunner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class TribuoDataSourceContractTest implements DataSourceContract.Adapter {

    @Test
    void registeredAdapters(@TempDir Path root) throws Exception {
        TrackContractRunner.verifyAll(DataSourceContract.Adapter.class,
                adapter -> DataSourceContract.verify(adapter, Files.createTempDirectory(root, "fixture")));
    }

    private final java.util.Map<Path, MutableDataset<MockOutput>> datasets = new java.util.HashMap<>();

    public String id(int value) { return Double.toString(value); }

    public void write(Path path, List<List<String>> rows) {
        var source = new MockDataSource(1);
        MutableDataset<MockOutput> dataset = new MutableDataset<>(source.getProvenance(), source.getOutputFactory());
        for (var row : rows) {
            dataset.add(new ArrayExample<>(new MockOutput(row.get(1)), new String[]{"id"},
                    new double[]{Double.parseDouble(row.get(0))}));
        }
        datasets.put(path, dataset);
    }

    public Frame read(Path path) throws IOException {
        try {
            return TribuoFrame.read(datasets.get(path), "text");
        } catch (IllegalArgumentException ex) {
            throw new IOException(ex);
        }
    }

    /** Tribuo has mandatory labels. Missing data is represented by an absent sparse feature. */
    @Override
    public void verifyMissing(Path path) {
        var source = new MockDataSource(1);
        MutableDataset<MockOutput> dataset = new MutableDataset<>(source.getProvenance(), source.getOutputFactory());
        dataset.add(new ArrayExample<>(new MockOutput("zero"), new String[]{"x"}, new double[]{0}));
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                dataset.add(new ArrayExample<>(new MockOutput("nan"), new String[]{"y"}, new double[]{Double.NaN})));
        dataset.add(new ArrayExample<>(new MockOutput("valid"), new String[]{"y"}, new double[]{1}));
        Frame frame = TribuoFrame.read(dataset);
        org.junit.jupiter.api.Assertions.assertNull(frame.column("x").get(1));
        org.junit.jupiter.api.Assertions.assertEquals(0d, frame.column("x").get(0));
        org.junit.jupiter.api.Assertions.assertEquals(1d, frame.column("y").get(1));
    }
}
