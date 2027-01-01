package io.cortexj.lab;

import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CellStreamsTest {
    @Test
    void cellStreamsKeepUtf8BoundariesAndBoundBacklog() {
        CellStreams streams = new CellStreams();
        streams.begin();
        var bytes = "🌐".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        streams.write(false, bytes, 0, 2);
        assertTrue(streams.drain().isEmpty());
        streams.write(true, bytes, 0, bytes.length);
        streams.write(false, bytes, 2, 2);
        assertEquals(List.of(new CellStreams.Chunk("stderr", "🌐"), new CellStreams.Chunk("stdout", "🌐")),
                streams.drain());
        for (int i = 0; i < 500; i++) streams.write(i % 2 == 0, bytes, 0, bytes.length);
        streams.finish();
        var pending = streams.drain();
        assertEquals(130, pending.size());
        assertEquals(2, pending.stream().filter(c -> c.text().equals("[output truncated]")).count());
        assertTrue(streams.drain().isEmpty());
        assertThrows(IllegalStateException.class, streams::begin);
    }

    @Test
    void remoteShellPreservesUnicodeOnBothChannels() {
        try (var session = LabSession.create()) {
            var streams = new CellStreams();
            var result = session.eval("System.out.print(\"Ω🌐\"); System.err.print(\"雪β\");",
                    true, () -> false, streams);
            assertFalse(result.hasErrors(), result.errors()::toString);
            assertEquals("Ω🌐", result.stdout());
            assertEquals("雪β", result.stderr());
            var chunks = streams.drain();
            for (String name : List.of("stdout", "stderr")) {
                String text = chunks.stream().filter(chunk -> chunk.name().equals(name))
                        .map(CellStreams.Chunk::text).collect(java.util.stream.Collectors.joining());
                assertEquals(name.equals("stdout") ? result.stdout() : result.stderr(), text);
            }
        }
    }

    @Test
    void ordinaryCaptureSurvivesStreamingAndLimitsEachChannel() {
        try (var session = LabSession.create()) {
            var streams = new CellStreams();
            var result = session.eval("System.out.print(\"a\".repeat(1048575) + \"Ω\");", true, () -> false, streams);
            assertFalse(result.hasErrors(), result.errors()::toString);
            String joined = streams.drain().stream().map(CellStreams.Chunk::text)
                    .collect(java.util.stream.Collectors.joining());
            assertEquals(1048575 + "[output truncated]".length(), joined.length());
            assertTrue(joined.endsWith("a[output truncated]"));
            assertTrue(result.stdout().endsWith("[output truncated]"));
            assertEquals("next", session.eval("System.out.print(\"next\");").stdout());
            assertTrue(streams.drain().isEmpty());
        }
    }
}
