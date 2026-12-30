package io.cortexj.data.csv;

import io.cortexj.data.ColType;
import io.cortexj.data.Fingerprint;
import io.cortexj.data.Frame;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvFrameTest {

    private static Frame reviews() throws Exception {
        URL resource = CsvFrameTest.class.getResource("/reviews.csv");
        return CsvFrame.read(Paths.get(resource.toURI()));
    }

    @Test
    void readsTypedCsv() throws Exception {
        Frame frame = reviews();
        assertEquals(Arrays.asList("id", "stars", "verified", "text"), frame.schema().names());
        assertEquals(Arrays.asList(ColType.LONG, ColType.LONG, ColType.BOOLEAN, ColType.STRING),
                frame.schema().types());
        assertEquals(3, frame.rowCount());
        assertEquals(Long.valueOf(1L), frame.column("id").get(0));
        assertEquals("loved it, works great", frame.column("text").get(0));
        assertNull(frame.column("verified").get(2));
        assertEquals(2, frame.head(2).rowCount());
    }

    @Test
    void fingerprintIsStableAcrossReads() throws Exception {
        assertEquals(Fingerprint.ofFrame(reviews()), Fingerprint.ofFrame(reviews()));
    }

    @Test
    void quotedEmptyAndMissingRecordsSurvive(@TempDir Path dir) throws Exception {
        Path csv = dir.resolve("values.csv");
        Frame single = CsvFrame.read(Files.writeString(csv, "v\r\n\"\"\r\n\r\n"));
        assertEquals(2, single.rowCount());
        assertEquals("", single.column("v").get(0));
        assertNull(single.column("v").get(1));
        Frame pairs = CsvFrame.read(Files.writeString(csv, "id,v\n,\n1,7\n2,\"\"\n3,\n,"));
        assertEquals(5, pairs.rowCount());
        assertEquals(ColType.STRING, pairs.schema().types().get(1));
        assertEquals("7", pairs.column("v").get(1));
        assertEquals("", pairs.column("v").get(2));
        assertNull(pairs.column("v").get(3));
        assertEquals(Arrays.asList(null, null), pairs.rows().get(4));
    }

    @Test
    void rejectBrokenQuotesWithRecordNumber(@TempDir Path dir) throws Exception {
        Path csv = dir.resolve("quotes.csv");
        for (String malformed : List.of("\"open\n", "mid\"word", "\"closed\"tail")) {
            Files.writeString(csv, "v\n\"line\nbreak\"\n" + malformed);
            IOException failure = assertThrows(IOException.class, () -> CsvFrame.read(csv));
            assertTrue(failure.getMessage().contains("record 3"), failure.getMessage());
        }
        assertEquals("a\"b\nc", CsvFrame.read(Files.writeString(csv, "v\n\"a\"\"b\nc\"")).column("v").get(0));
    }

    @Test
    void inferencePreservesIntegersBeyondExactDoubleRange(@TempDir Path dir) throws Exception {
        Path path = dir.resolve("numbers");
        for (String[] pair : List.of(new String[]{"9223372036854775808", "9223372036854775809"},
                new String[]{"-9223372036854775809", "-9223372036854775810"},
                new String[]{"9007199254740993", "0.5"}, new String[]{"-9007199254740993", "0.5"})) {
            for (int i = 0; i <= 1; i++) {
                String first = pair[i];
                String second = pair[1 - i];
                Frame frame = CsvFrame.read(Files.writeString(path, "v\n" + first + "\n" + second + "\n"));
                assertEquals(ColType.STRING, frame.schema().types().get(0));
                assertEquals(first, frame.column("v").get(0));
                assertEquals(second, frame.column("v").get(1));
            }
        }
        String first = "9007199254740993";
        String second = "9223372036854775807";
        Frame longs = CsvFrame.read(Files.writeString(path, "v\n" + first + "\n" + second + "\n"));
        assertEquals(ColType.LONG, longs.schema().types().get(0));
        assertEquals(Long.MAX_VALUE, longs.column("v").get(1));
    }
}
