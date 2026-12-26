package io.cortexj.runtime.executorch;

import io.cortexj.inference.GenerationRequest;

import io.cortexj.stream.internal.ManagedProcess;

import java.io.Reader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class ProcessExecuTorchRunner implements ExecuTorchRunner {

    private final String binaryPath;

    ProcessExecuTorchRunner(String binaryPath) {
        this.binaryPath = binaryPath;
    }

    @Override
    public String run(Path modelPath, String tokenizerPath, GenerationRequest request,
                      TokenSink sink, AtomicBoolean cancelled) throws IOException {
        if (modelPath == null) {
            throw new IOException("ExecuTorch runner requires a local .pte model path");
        }
        if (request.isChat() || !request.tools().isEmpty()) {
            throw new IOException("This CLI requires a preformatted prompt; use a custom runner for chat or tools");
        }
        String prompt = request.prompt();
        List<String> cmd = new ArrayList<String>();
        cmd.add(binaryPath);
        cmd.add("--model_path=" + modelPath.toAbsolutePath());
        if (tokenizerPath != null && !tokenizerPath.isEmpty()) {
            cmd.add("--tokenizer_path=" + tokenizerPath);
        }
        cmd.add("--prompt=" + prompt);
        if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
            cmd.add("--max_new_tokens=" + request.maxTokens());
        }
        if (request.temperature() != null && request.temperature().doubleValue() >= 0.0) {
            cmd.add("--temperature=" + request.temperature());
        }

        return ManagedProcess.run(cmd, cancelled, reader -> decode(reader, prompt, sink), 300_000L);
    }

    // llama_main may echo the input before the first generated token.
    static String decode(Reader reader, String prompt, TokenSink sink) throws IOException {
        StringBuilder text = new StringBuilder();
        StringBuilder prefix = new StringBuilder();
        char[] buf = new char[1024];
        boolean checkEcho = !prompt.isEmpty();
        int n;
        while ((n = reader.read(buf)) != -1) {
            String piece = new String(buf, 0, n);
            if (checkEcho) {
                prefix.append(piece);
                if (prefix.length() < prompt.length() && prompt.startsWith(prefix.toString())) {
                    continue;
                }
                piece = prefix.indexOf(prompt) == 0 ? prefix.substring(prompt.length()) : prefix.toString();
                checkEcho = false;
            }
            emit(text, piece, sink);
        }
        if (checkEcho) {
            emit(text, prefix.toString(), sink);
        }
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
