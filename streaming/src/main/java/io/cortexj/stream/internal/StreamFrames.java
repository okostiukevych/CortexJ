package io.cortexj.stream.internal;

import java.io.IOException;
import java.io.Reader;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeUnit;

/** Bounded NDJSON/SSE line reader. Short socket polls must not discard a partial frame. */
public final class StreamFrames {
    private static final int MAX_CHARS = 1024 * 1024;
    private static final long IDLE_NANOS = TimeUnit.SECONDS.toNanos(120);

    private StreamFrames() {
    }

    public static String readLine(Reader reader) throws IOException {
        StringBuilder line = new StringBuilder();
        long idleSince = 0L;
        for (;;) {
            int ch;
            try {
                ch = reader.read();
                idleSince = 0L;
            } catch (SocketTimeoutException timeout) {
                long now = System.nanoTime();
                if (idleSince == 0L) {
                    idleSince = now;
                } else if (now - idleSince >= IDLE_NANOS) {
                    throw timeout;
                }
                continue;
            }
            if (ch < 0) {
                return line.length() == 0 ? null : line.toString();
            }
            if (ch == '\n' || ch == '\r') {
                return line.toString();
            }
            if (line.length() >= MAX_CHARS) {
                throw new IOException("Inference stream frame exceeds " + MAX_CHARS + " characters");
            }
            line.append((char) ch);
        }
    }
}
