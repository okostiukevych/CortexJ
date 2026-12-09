package io.cortexj.data.parquet;

import io.cortexj.data.DataSource;
import io.cortexj.data.Frame;
import io.cortexj.data.FrameDataset;
import io.cortexj.data.tck.DataSourceContract;
import org.apache.parquet.example.data.Group;
import org.apache.parquet.example.data.simple.SimpleGroupFactory;
import org.apache.parquet.hadoop.example.ExampleParquetWriter;
import org.apache.parquet.io.OutputFile;
import org.apache.parquet.io.PositionOutputStream;
import org.apache.parquet.schema.MessageType;
import org.apache.parquet.schema.MessageTypeParser;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

class ParquetDataSourceContractTest extends DataSourceContract {

    private static final MessageType SCHEMA = MessageTypeParser.parseMessageType(
            "message review { required int64 id; required binary text (UTF8); }");

    private static Path sampleParquet;
    private static Path emptyParquet;

    @BeforeAll
    static void writeFixtures() throws IOException {
        sampleParquet = Files.createTempFile("cortexj-parquet-sample-", ".parquet");
        emptyParquet = Files.createTempFile("cortexj-parquet-empty-", ".parquet");
        writeRows(sampleParquet, new long[]{1L, 2L, 3L}, new String[]{"alpha", "beta", "gamma"});
        writeRows(emptyParquet, new long[]{}, new String[]{});
    }

    @AfterAll
    static void cleanup() throws IOException {
        if (sampleParquet != null) {
            Files.deleteIfExists(sampleParquet);
        }
        if (emptyParquet != null) {
            Files.deleteIfExists(emptyParquet);
        }
    }

    private static void writeRows(Path target, long[] ids, String[] texts) throws IOException {
        SimpleGroupFactory factory = new SimpleGroupFactory(SCHEMA);
        try (var writer = ExampleParquetWriter.builder(new NioOutputFile(target)).withType(SCHEMA).build()) {
            for (int i = 0; i < ids.length; i++) {
                Group group = factory.newGroup();
                group.append("id", ids[i]);
                group.append("text", texts[i]);
                writer.write(group);
            }
        }
    }

    @Override
    protected DataSource<List<String>> sampleSource() {
        return () -> new FrameDataset(ParquetFrame.read(sampleParquet));
    }

    @Override
    protected Frame sampleFrame() throws Exception {
        return ParquetFrame.read(sampleParquet);
    }

    @Override
    protected Frame emptyFrame() throws Exception {
        return ParquetFrame.read(emptyParquet);
    }

    @Override
    protected Frame readMissingPath(Path missingPath) throws IOException {
        return ParquetFrame.read(missingPath);
    }

    private static final class NioOutputFile implements OutputFile {
        private final Path path;

        private NioOutputFile(Path path) {
            this.path = path;
        }

        @Override
        public PositionOutputStream create(long blockSizeHint) throws IOException {
            return createOrOverwrite(blockSizeHint);
        }

        @Override
        public PositionOutputStream createOrOverwrite(long blockSizeHint) throws IOException {
            OutputStream out = Files.newOutputStream(path,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return new PositionOutputStream() {
                private long pos;

                @Override
                public long getPos() {
                    return pos;
                }

                @Override
                public void write(int b) throws IOException {
                    out.write(b);
                    pos++;
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    out.write(b, off, len);
                    pos += len;
                }

                @Override
                public void flush() throws IOException {
                    out.flush();
                }

                @Override
                public void close() throws IOException {
                    out.close();
                }
            };
        }

        @Override
        public boolean supportsBlockSize() {
            return false;
        }

        @Override
        public long defaultBlockSize() {
            return 0L;
        }

        @Override
        public String getPath() {
            return path.toString();
        }
    }
}
