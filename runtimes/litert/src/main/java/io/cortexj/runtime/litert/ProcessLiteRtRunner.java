package io.cortexj.runtime.litert;

import io.cortexj.inference.GenerationRequest;

import io.cortexj.stream.internal.ManagedProcess;

import java.io.Reader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class ProcessLiteRtRunner implements LiteRtRunner {

    private final String binaryPath;

    ProcessLiteRtRunner(String binaryPath) {
        this.binaryPath = binaryPath;
    }

    @Override
    public String run(Path modelPath, GenerationRequest request, TokenSink sink, AtomicBoolean cancelled)
            throws IOException {
        if (modelPath == null) {
            throw new IOException("LiteRT runner requires a local .litertlm / .tflite / .task model path");
        }
        if (request.isChat() || !request.tools().isEmpty()) {
            throw new IOException("This CLI requires a preformatted prompt; use a custom runner for chat or tools");
        }
        String prompt = request.prompt();
        List<String> cmd = new ArrayList<String>();
        cmd.add(binaryPath);
        cmd.add("--model_path=" + modelPath.toAbsolutePath());
        cmd.add("--input_prompt=" + prompt);
        if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
            cmd.add("--max_output_tokens=" + request.maxTokens());
        }

        cmd.add("--backend=cpu");
        return ManagedProcess.run(cmd, cancelled, reader -> decode(reader, prompt, sink), 300_000L);
    }

    // litert_lm_main prints the input first and a BenchmarkInfo block after generation.
    // A plain-output wrapper can instead emit just the generated text.
    static String decode(Reader reader, String prompt, TokenSink sink) throws IOException {
        StringBuilder text = new StringBuilder();
        String echo = "input_prompt: " + prompt + "\n";
        String marker = "\nBenchmarkInfo:";
        StringBuilder pending = new StringBuilder();
        boolean start = true;
        boolean header = true;
        char[] buf = new char[1024];
        int n;
        while ((n = reader.read(buf)) != -1) {
            pending.append(buf, 0, n);
            if (header) {
                if (pending.length() < echo.length() && echo.startsWith(pending.toString())) {
                    continue;
                }
                if (pending.indexOf(echo) == 0) {
                    pending.delete(0, echo.length());
                }
                header = false;
            }
            if (start) {
                if (pending.length() < 6 && "Error:".startsWith(pending.toString())) {
                    continue;
                }
                if (pending.indexOf("Error:") == 0) {
                    throw new IOException("LiteRT-LM reported an inference error");
                }
                start = false;
            }
            int end = pending.indexOf(marker);
            if (end >= 0) {
                // The native callback prints one extra line break before benchmark output.
                emit(text, pending.substring(0, end > 0 && pending.charAt(end - 1) == '\n' ? end - 1 : end), sink);
                while (reader.read(buf) != -1) {
                    // Drain remaining diagnostics to let the process exit.
                }
                return text.toString();
            }
            int ready = pending.length() - marker.length() - 1;
            if (ready > 0) {
                emit(text, pending.substring(0, ready), sink);
                pending.delete(0, ready);
            }
        }
        emit(text, pending.toString(), sink);
        return text.toString();
    }

    private static void emit(StringBuilder output, String piece, TokenSink sink) throws IOException {
        if (output.length() + piece.length() > 16 * 1024 * 1024) {
            throw new IOException("Native inference response too large");
        }
        output.append(piece);
        if (sink != null && !piece.isEmpty()) {
            sink.onToken(piece);
        }
    }
}
