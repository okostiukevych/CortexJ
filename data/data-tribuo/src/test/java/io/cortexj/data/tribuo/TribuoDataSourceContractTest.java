package io.cortexj.data.tribuo;

import io.cortexj.data.ColType;
import io.cortexj.data.Column;
import io.cortexj.data.DataSource;
import io.cortexj.data.Frame;
import io.cortexj.data.FrameDataset;
import io.cortexj.data.Schema;
import io.cortexj.data.SimpleColumn;
import io.cortexj.data.SimpleFrame;
import io.cortexj.data.tck.DataSourceContract;
import org.tribuo.MutableDataset;
import org.tribuo.test.MockDataSource;
import org.tribuo.test.MockOutput;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

class TribuoDataSourceContractTest extends DataSourceContract {

    private final MutableDataset<MockOutput> dataset = new MutableDataset<>(new MockDataSource(4));

    @Override
    protected DataSource<List<String>> sampleSource() {
        return () -> new FrameDataset(TribuoFrame.read(dataset));
    }

    @Override
    protected Frame sampleFrame() {
        return TribuoFrame.read(dataset);
    }

    @Override
    protected Frame emptyFrame() {
        Schema s = new Schema(Collections.singletonList("output"), Collections.singletonList(ColType.STRING));
        return new SimpleFrame(s, Collections.<Column<?>>singletonList(
                new SimpleColumn<String>("output", String.class, Collections.<String>emptyList())));
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        if (!Files.exists(missingPath)) {
            throw new IOException("Missing path: " + missingPath);
        }
        return sampleFrame();
    }
}
