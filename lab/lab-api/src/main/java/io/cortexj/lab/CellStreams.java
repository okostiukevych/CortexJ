package io.cortexj.lab;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Single-use output for one evaluation. A client may drain this object while
 * another thread calls {@link LabSession#eval(String, boolean, java.util.function.BooleanSupplier, CellStreams)}.
 * Output is ordered by arrival at the host. Draining consumes the pending
 * chunks. The regular SnippetResult still contains the captured streams.
 */
public final class CellStreams {
    /** One UTF-8 decoded portion of stdout or stderr. */
    public record Chunk(String name, String text) { }

    private static final int BLOCK = 8192;
    private static final int MAX_BLOCKS = 128;
    private final ArrayDeque<Block> pending = new ArrayDeque<>();
    private final Decoder stdout = new Decoder();
    private final Decoder stderr = new Decoder();
    private boolean started;
    private boolean finished;
    private boolean dropped;
    private boolean truncatedOut;
    private boolean truncatedErr;

    synchronized void begin() {
        if (started) throw new IllegalStateException("Use fresh CellStreams for each evaluation");
        started = true;
    }

    synchronized void write(boolean error, byte[] data, int offset, int length) {
        while (length > 0 && !dropped) {
            Block last = pending.peekLast();
            if (last == null || last.error != error || last.size() == BLOCK) {
                if (pending.size() == MAX_BLOCKS) {
                    dropped = true;
                    break;
                }
                last = new Block(error);
                pending.addLast(last);
            }
            int n = Math.min(length, BLOCK - last.size());
            last.write(data, offset, n);
            offset += n;
            length -= n;
        }
        if (length > 0) truncate(error);
    }

    synchronized void truncate(boolean error) {
        if (error) truncatedErr = true;
        else truncatedOut = true;
    }

    synchronized void finish() {
        finished = true;
    }

    /** Return newly available text, retaining incomplete UTF-8 sequences until the next drain. */
    public synchronized List<Chunk> drain() {
        List<Chunk> output = new ArrayList<>();
        while (!pending.isEmpty()) {
            Block part = pending.removeFirst();
            (part.error ? stderr : stdout).decode(part, output);
        }
        if (finished) {
            stdout.finish("stdout", truncatedOut, output);
            stderr.finish("stderr", truncatedErr, output);
            truncatedOut = truncatedErr = false;
        }
        return output;
    }

    private static final class Block extends ByteArrayOutputStream {
        final boolean error;
        Block(boolean error) { this.error = error; }
    }

    private static final class Decoder {
        private final ByteBuffer bytes = ByteBuffer.allocate(BLOCK + 4);
        private final java.nio.charset.CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPLACE);

        void decode(Block block, List<Chunk> output) {
            bytes.put(block.toByteArray()).flip();
            CharBuffer chars = CharBuffer.allocate(bytes.remaining());
            decoder.decode(bytes, chars, false);
            bytes.compact();
            if (chars.position() != 0) {
                output.add(new Chunk(block.error ? "stderr" : "stdout", chars.flip().toString()));
            }
        }

        void finish(String name, boolean truncated, List<Chunk> output) {
            if (truncated) output.add(new Chunk(name, "[output truncated]"));
            else if (bytes.position() > 0) output.add(new Chunk(name, "\uFFFD"));
            bytes.clear();
        }
    }
}
