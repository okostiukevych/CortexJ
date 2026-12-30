package io.cortexj.data.duckdb;

import io.cortexj.data.*;
import io.cortexj.data.csv.CsvFrame;
import io.cortexj.data.parquet.ParquetFrame;
import io.cortexj.data.parquet.ParquetDataSourceContractTest;
import io.cortexj.data.json.JsonLinesFrame;
import io.cortexj.data.arrow.ArrowFrame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class DuckDbInteropTest {
    @Test
    void lockedDefaultsAndPreparedValues(@TempDir Path root) throws Exception {
        Path path = Files.writeString(root.resolve("private.csv"), "id\n1\n");
        try (var db = DuckDbFrame.openSafeInMemory(); var st = db.createStatement()) {
            try (var rs = st.executeQuery("""
                    SELECT current_setting('enable_external_access'),
                           current_setting('autoinstall_known_extensions'),
                           current_setting('autoload_known_extensions'),
                           current_setting('allow_unsigned_extensions'),
                           current_setting('allow_community_extensions')
                    """)) {
                assertTrue(rs.next());
                for (int column = 1; column <= 5; column++) {
                    assertFalse(rs.getBoolean(column), rs.getMetaData().getColumnLabel(column));
                    assertFalse(rs.wasNull());
                }
            }
            assertThrows(java.sql.SQLException.class, () -> st.execute("SET enable_external_access=true"));
        }
        assertThrows(IOException.class, () -> DuckDbFrame.query("SELECT * FROM read_csv_auto(?)", path.toString()));
        assertEquals("abc", DuckDbFrame.query("SELECT CAST(? AS VARCHAR) AS v", "abc").column("v").get(0));
    }

    @Test
    void realFilesShareContentAndPartitionIdentity(@TempDir Path root) throws Exception {
        Path csv = root.resolve("dataset's rows.csv");
        Path json = root.resolve("rows.jsonl");
        Path parquet = root.resolve("rows.parquet");
        var source = DuckDbFrame.source(parquet, DuckDbFrame.Format.PARQUET);
        assertThrows(IOException.class, source::read);
        for (int seed = 0; seed < 4; seed++) {
            List<String> cells = new ArrayList<>(Arrays.asList(null, "alpha", "0", "NaN", "beta"));
            Collections.shuffle(cells, new Random(seed));
            List<List<String>> rows = new ArrayList<>();
            StringBuilder lines = new StringBuilder();
            for (String cell : cells) {
                int id = rows.size() + 1;
                rows.add(Arrays.asList(Integer.toString(id), cell));
                lines.append("{\"id\":").append(id).append(",\"text\":")
                        .append(cell == null ? "null" : "\"" + cell + "\"").append("}\n");
            }
            Files.writeString(json, lines);
            new DuckDbDataSourceContractTest().write(csv, rows);
            new ParquetDataSourceContractTest().write(parquet, rows);
            Frame expected = CsvFrame.read(csv);
            assertEquals(rows, expected.rows());
            String fp = Fingerprint.ofFrame(expected);
            assertEquals(fp, source.read().fingerprint());
            for (Frame frame : List.of(ParquetFrame.read(parquet), DuckDbFrame.readParquet(parquet),
                    DuckDbFrame.readCsv(csv), DuckDbFrame.readJsonLines(json), JsonLinesFrame.read(json))) {
                assertEquals(rows, frame.rows());
                assertEquals(fp, Fingerprint.ofFrame(frame));
                assertEquals(new FrameDataset(expected).split(0.6, seed).train().fingerprint(),
                        new FrameDataset(frame).split(0.6, seed).train().fingerprint());
            }
        }
        DuckDbFrame.arrow(parquet, DuckDbFrame.Format.PARQUET, reader ->
                assertEquals(Fingerprint.ofFrame(ParquetFrame.read(parquet)),
                        Fingerprint.ofFrame(ArrowFrame.readBatches(reader))));
    }

    @Test
    void decimalColumnsMatchAcrossNativeAndParquetReaders(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("amounts.parquet");
        try (var db = java.sql.DriverManager.getConnection("jdbc:duckdb:"); var stmt = db.createStatement()) {
            stmt.execute("COPY (SELECT 12.34::DECIMAL(9,2) AS amount, "
                    + "9007199254740993::DECIMAL(20,0) AS id) TO '"
                    + path.toString().replace("'", "''") + "' (FORMAT PARQUET)");
        }
        Frame nativeFrame = DuckDbFrame.readParquet(path);
        Frame parquet = ParquetFrame.read(path);
        assertEquals(List.of(List.of("12.34", "9007199254740993")), nativeFrame.rows());
        assertEquals(nativeFrame.rows(), parquet.rows());
        assertEquals(Fingerprint.ofFrame(nativeFrame), Fingerprint.ofFrame(parquet));
    }
}
