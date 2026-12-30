package io.cortexj.data.json;

import io.cortexj.data.ColType;
import io.cortexj.data.Fingerprint;
import io.cortexj.data.Frame;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonLinesFrameTest {

    private static Path reviews() throws Exception {
        Path file = Files.createTempFile("reviews", ".jsonl");
        Files.writeString(file, "{\"id\": 1, \"stars\": 5, \"text\": \"loved it\"}\n"
                + "{\"id\": 2, \"stars\": 1, \"verified\": false, \"text\": \"hated, \\\"it\\\"\"}\n"
                + "{\"id\": 3, \"stars\": 4, \"verified\": null}\n", StandardCharsets.UTF_8);
        return file;
    }

    @Test
    void readsFlatObjectsWithEscapes() throws Exception {
        Path file = reviews();
        try {
            Frame frame = JsonLinesFrame.read(file);
            assertEquals(Arrays.asList("id", "stars", "text", "verified"),
                    frame.schema().names());
            assertEquals(Arrays.asList(ColType.LONG, ColType.LONG, ColType.STRING,
                    ColType.BOOLEAN), frame.schema().types());
            assertEquals(3, frame.rowCount());
            assertEquals("hated, \"it\"", frame.column("text").get(1));
            assertNull(frame.column("text").get(2));
            assertNull(frame.column("verified").get(0));
            assertEquals(Fingerprint.ofFrame(frame), Fingerprint.ofFrame(JsonLinesFrame.read(file)));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    void nestedValuesFailTyped() throws Exception {
        Path file = Files.createTempFile("nested", ".jsonl");
        try {
            Files.writeString(file, "{\"id\": 1, \"tags\": [\"a\", \"b\"]}\n",
                    StandardCharsets.UTF_8);
            assertThrows(java.io.IOException.class, () -> JsonLinesFrame.read(file));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    void garbageLinesFailTyped() throws Exception {
        Path file = Files.createTempFile("garbage", ".jsonl");
        try {
            Files.writeString(file, "not json at all\n", StandardCharsets.UTF_8);
            java.io.IOException failure = assertThrows(java.io.IOException.class,
                    () -> JsonLinesFrame.read(file));
            assertTrue(failure.getMessage() != null);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    @Test
    void emptyObjectsKeepTheirPositions(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path json = dir.resolve("empty.jsonl");
        Frame empty = JsonLinesFrame.read(Files.writeString(json, "{}\n\n{}\n"));
        assertEquals(2, empty.rowCount());
        assertEquals(2, JsonLinesFrame.readText(json).rows().size());
        assertEquals(0, empty.schema().size());
        Frame mixed = JsonLinesFrame.read(Files.writeString(json, "{}\n{\"v\":1}\n{}"));
        assertEquals(3, mixed.rowCount());
        assertNull(mixed.column("v").get(0));
        assertEquals(1L, mixed.column("v").get(1));
        assertNull(mixed.column("v").get(2));
    }

    @Test
    void inferencePreservesIntegersBeyondExactDoubleRange(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path path = dir.resolve("numbers");
        for (String[] pair : List.of(new String[]{"9223372036854775808", "9223372036854775809"},
                new String[]{"-9223372036854775809", "-9223372036854775810"},
                new String[]{"9007199254740993", "0.5"}, new String[]{"-9007199254740993", "0.5"})) {
            for (int i = 0; i <= 1; i++) {
                String first = pair[i];
                String second = pair[1 - i];
                Frame frame = JsonLinesFrame.read(Files.writeString(path, "{\"v\":" + first + "}\n{\"v\":" + second + "}\n"));
                assertEquals(ColType.STRING, frame.schema().types().get(0));
                assertEquals(first, frame.column("v").get(0));
                assertEquals(second, frame.column("v").get(1));
            }
        }
        String first = "9007199254740993";
        String second = "9223372036854775807";
        Frame longs = JsonLinesFrame.read(Files.writeString(path, "{\"v\":" + first + "}\n{\"v\":" + second + "}\n"));
        assertEquals(ColType.LONG, longs.schema().types().get(0));
        assertEquals(Long.MAX_VALUE, longs.column("v").get(1));
    }
}
