package io.cortexj.mcp;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MCP stdio transport (#268) with strict security defaults:
 * <ul>
 *   <li>Clears the child process environment by default and passes only explicitly allowlisted keys.</li>
 *   <li>Enforces a bounded payload size on both requests and responses.</li>
 *   <li>Terminates the child process cleanly on {@link #close()}.</li>
 * </ul>
 */
public final class StdioMcpTransport implements McpTransport {

    public static final int DEFAULT_MAX_PAYLOAD_BYTES = 4 * 1024 * 1024;

    private final Process process;
    private final BufferedWriter writer;
    private final BufferedReader reader;
    private final int maxPayloadBytes;
    private final Map<String, String> effectiveEnv;

    /**
     * Spawns an MCP stdio server subprocess with an allowlisted environment.
     */
    public StdioMcpTransport(List<String> command,
                             Set<String> allowedEnvKeys,
                             Map<String, String> explicitEnv,
                             int maxPayloadBytes) throws IOException {
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException("command must not be empty");
        }
        if (maxPayloadBytes <= 0) {
            throw new IllegalArgumentException("maxPayloadBytes must be positive");
        }
        this.maxPayloadBytes = maxPayloadBytes;
        ProcessBuilder pb = new ProcessBuilder(command);
        Map<String, String> env = pb.environment();
        Map<String, String> parentSnapshot = new LinkedHashMap<>(env);
        env.clear();
        if (allowedEnvKeys != null) {
            for (String key : allowedEnvKeys) {
                if (key != null && parentSnapshot.containsKey(key)) {
                    env.put(key, parentSnapshot.get(key));
                }
            }
        }
        if (explicitEnv != null) {
            env.putAll(explicitEnv);
        }
        this.effectiveEnv = Collections.unmodifiableMap(new LinkedHashMap<>(env));
        this.process = pb.start();
        this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        this.reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
    }

    /**
     * Creates a stdio transport backed by existing streams (for piped or in-process servers).
     */
    public StdioMcpTransport(InputStream input, OutputStream output, int maxPayloadBytes) {
        if (input == null || output == null) {
            throw new IllegalArgumentException("input and output streams must not be null");
        }
        if (maxPayloadBytes <= 0) {
            throw new IllegalArgumentException("maxPayloadBytes must be positive");
        }
        this.process = null;
        this.maxPayloadBytes = maxPayloadBytes;
        this.effectiveEnv = Collections.emptyMap();
        this.writer = new BufferedWriter(new OutputStreamWriter(output, StandardCharsets.UTF_8));
        this.reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8));
    }

    /**
     * Returns the effective (allowlisted) environment passed to the child process.
     */
    public Map<String, String> effectiveEnvironment() {
        return effectiveEnv;
    }

    @Override
    public synchronized String send(String jsonRpcRequest) throws IOException {
        if (jsonRpcRequest == null || jsonRpcRequest.trim().isEmpty()) {
            throw new IllegalArgumentException("jsonRpcRequest must not be blank");
        }
        String singleLine = jsonRpcRequest.replace('\r', ' ').replace('\n', ' ');
        byte[] bytes = singleLine.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxPayloadBytes) {
            throw new IOException("MCP request payload exceeds limit (" + bytes.length + " > " + maxPayloadBytes + ")");
        }
        writer.write(singleLine);
        writer.newLine();
        writer.flush();

        String line = readBoundedLine();
        if (line == null) {
            throw new IOException("MCP stdio server closed stream before responding");
        }
        return line;
    }

    private String readBoundedLine() throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        int byteCount = 0;
        while ((ch = reader.read()) != -1) {
            if (ch == '\n') {
                return sb.toString();
            }
            if (ch == '\r') {
                continue;
            }
            byteCount += (ch < 0x80) ? 1 : (ch < 0x800 ? 2 : 3);
            if (byteCount > maxPayloadBytes) {
                throw new IOException("MCP response payload exceeds limit (" + maxPayloadBytes + " bytes)");
            }
            sb.append((char) ch);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    @Override
    public void close() throws IOException {
        try {
            writer.close();
        } finally {
            try {
                reader.close();
            } finally {
                if (process != null) {
                    process.destroyForcibly();
                }
            }
        }
    }
}
