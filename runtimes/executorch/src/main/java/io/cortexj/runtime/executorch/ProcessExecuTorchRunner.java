package io.cortexj.runtime.executorch;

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
        if (tokenizerPath != null && !tokenizerPath.isEmpty()) {
            cmd.add("--tokenizer_path=" + tokenizerPath);
        }
        cmd.add("--prompt=" + prompt.toString());
        if (request.maxTokens() != null && request.maxTokens().intValue() > 0) {
            cmd.add("--seq_len=" + request.maxTokens());
        }
        if (request.temperature() != null && request.temperature().doubleValue() >= 0.0) {
            cmd.add("--temperature=" + request.temperature());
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
                throw new IOException("ExecuTorch process timed out");
            }
            if (process.exitValue() != 0) {
                throw new IOException("ExecuTorch process exited with code " + process.exitValue());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            throw new IOException("Interrupted waiting for ExecuTorch process", e);
        }
        return output.toString();
    }
}
