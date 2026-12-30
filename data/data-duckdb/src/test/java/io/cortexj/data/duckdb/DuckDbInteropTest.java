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

    @Test
    void unsignedArrowMatchesDuckDbAtEveryWidth(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("unsigned.parquet");
        try (var db = java.sql.DriverManager.getConnection("jdbc:duckdb:"); var stmt = db.createStatement()) {
            stmt.execute("COPY (SELECT a::UTINYINT AS u8, b::USMALLINT AS u16, "
                    + "c::UINTEGER AS u32, d::UBIGINT AS u64 FROM (VALUES "
                    + "(255,65535,4294967295,18446744073709551615), (0,0,0,0), "
                    + "(128,32768,2147483648,9223372036854775808), (NULL,NULL,NULL,NULL)) t(a,b,c,d)) "
                    + "TO '" + path.toString().replace("'", "''") + "' (FORMAT PARQUET)");
        }
        Frame expected = DuckDbFrame.readParquet(path);
        assertEquals(List.of(ColType.LONG, ColType.LONG, ColType.LONG, ColType.STRING), expected.schema().types());
        assertEquals(List.of("255", "65535", "4294967295", "18446744073709551615"), expected.rows().get(0));
        assertEquals(Arrays.asList(null, null, null, null), expected.rows().get(3));
        assertArrowMatches(path, DuckDbFrame.Format.PARQUET, expected);
    }

    private static void assertArrowMatches(Path path, DuckDbFrame.Format format, Frame expected) throws IOException {
        DuckDbFrame.arrow(path, format, reader -> {
            Frame actual = ArrowFrame.readBatches(reader);
            assertEquals(expected.rows(), actual.rows());
            assertEquals(Fingerprint.ofFrame(expected), Fingerprint.ofFrame(actual));
        });
    }

    @Test
    void blobAndBitPreserveContentsAndLeadingZeros() throws Exception {
        Frame frame = DuckDbFrame.query("SELECT a::BLOB AS bytes, b::BIT AS bits, c::BOOLEAN AS flag "
                + "FROM (VALUES ('abc','001',true),('xyz','110',false),(NULL,NULL,NULL)) t(a,b,c)");
        assertEquals(List.of(ColType.STRING, ColType.STRING, ColType.BOOLEAN), frame.schema().types());
        assertEquals(List.of("616263", "001", "true"), frame.rows().get(0));
        assertEquals(List.of("78797a", "110", "false"), frame.rows().get(1));
        assertEquals(Arrays.asList(null, null, null), frame.rows().get(2));
        for (String[] pair : List.of(new String[]{"'abc'::BLOB", "'xyz'::BLOB"},
                new String[]{"'0'::BIT", "'1'::BIT"}, new String[]{"'101'::BIT", "'110'::BIT"})) {
            assertNotEquals(Fingerprint.ofFrame(DuckDbFrame.query("SELECT " + pair[0] + " AS v")),
                    Fingerprint.ofFrame(DuckDbFrame.query("SELECT " + pair[1] + " AS v")));
        }
    }

    @Test
    void emptyObjectsDoNotInventAJsonColumn(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("objects.jsonl");
        for (String data : List.of("{}\n{ }\n{}\n", "{\"json\":\"{}\"}\n{}\n", "{}\n{\"json\":7}\n")) {
            Frame expected = JsonLinesFrame.read(Files.writeString(path, data));
            Frame actual = DuckDbFrame.readJsonLines(path);
            assertEquals(expected.schema().names(), actual.schema().names());
            assertEquals(expected.rows(), actual.rows());
            assertEquals(Fingerprint.ofFrame(expected), DuckDbFrame.source(path, DuckDbFrame.Format.JSONL)
                    .read().fingerprint());
            assertArrowMatches(path, DuckDbFrame.Format.JSONL, expected);
        }
    }

    @Test
    void nativeTextReadersKeepLargeIntegersInMixedColumns(@TempDir Path dir) throws Exception {
        Path csv = dir.resolve("large.csv");
        Path json = dir.resolve("large.jsonl");
        for (String value : List.of("9007199254740993", "-9007199254740993", "9223372036854775809")) {
            Frame fromCsv = CsvFrame.read(Files.writeString(csv, "v\n0.5\n" + value + "\n"));
            Frame fromJson = JsonLinesFrame.read(Files.writeString(json, "{\"v\":0.5}\n{\"v\":" + value + "}\n"));
            for (Frame frame : List.of(DuckDbFrame.readCsv(csv), DuckDbFrame.readJsonLines(json))) {
                assertEquals(value, frame.column("v").get(1));
                assertEquals(Fingerprint.ofFrame(fromCsv), Fingerprint.ofFrame(frame));
            }
            assertArrowMatches(csv, DuckDbFrame.Format.CSV, fromCsv);
            assertArrowMatches(json, DuckDbFrame.Format.JSONL, fromJson);
        }
    }

    @Test
    void ordinaryFloatingPointCsvStillUsesNativeBatches(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("measurements.csv");
        Files.writeString(path, "v\n" + "0.5\n1.5\n".repeat(2500));
        DuckDbFrame.arrow(path, DuckDbFrame.Format.CSV, reader -> {
            int rows = 0;
            int batches = 0;
            while (reader.loadNextBatch()) {
                rows += reader.getVectorSchemaRoot().getRowCount();
                batches++;
            }
            assertEquals(5000, rows);
            assertTrue(batches > 1);
        });
    }
}
