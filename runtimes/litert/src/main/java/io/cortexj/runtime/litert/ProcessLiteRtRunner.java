package io.cortexj.runtime.litert;

import io.cortexj.inference.GenerationRequest;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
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
        StringBuilder prompt = new StringBuilder();
        if (request.isChat()) {
            for (io.cortexj.model.ChatMessage msg : request.messages()) {
                if (prompt.length() > 0) {
                    prompt.append('\n');
                }
                prompt.append(msg.content());
            }
        } else {
            prompt.append(request.prompt());
        }
        List<String> cmd = new ArrayList<String>();
        cmd.add(binaryPath);
        cmd.add("--model_path=" + modelPath.toAbsolutePath());
        cmd.add("--input_prompt=" + prompt.toString());
        if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
            cmd.add("--max_num_tokens=" + request.maxTokens());
        }

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(false);
        Process process = pb.start();
        StringBuilder output = new StringBuilder();
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        try {
            char[] buf = new char[256];
            int n;
            while (!cancelled.get() && (n = reader.read(buf)) != -1) {
                String chunk = new String(buf, 0, n);
                output.append(chunk);
                if (sink != null) {
                    sink.onToken(chunk);
                }
            }
        } finally {
            reader.close();
            if (cancelled.get()) {
                process.destroyForcibly();
            }
        }
        if (cancelled.get()) {
            return output.toString();
        }
        try {
            if (!process.waitFor(300, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("LiteRT-LM process timed out");
            }
            if (process.exitValue() != 0) {
                throw new IOException("LiteRT-LM process exited with code " + process.exitValue());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted waiting for LiteRT-LM process", e);
        }
        return output.toString();
    }
}
