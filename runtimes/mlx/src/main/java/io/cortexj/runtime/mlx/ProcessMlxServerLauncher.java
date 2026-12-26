package io.cortexj.runtime.mlx;

import io.cortexj.stream.internal.ManagedProcess;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

final class ProcessMlxServerLauncher implements MlxServerLauncher {

    private final String serverBinary;

    ProcessMlxServerLauncher(String serverBinary) {
        this.serverBinary = serverBinary;
    }

    @Override
    public Endpoint launch(String modelRef, long startupTimeoutMillis) throws IOException {
        int port = findFreePort();
        List<String> cmd = new ArrayList<String>();
        cmd.add(serverBinary);
        cmd.add("--model");
        cmd.add(modelRef);
        cmd.add("--host");
        cmd.add("127.0.0.1");
        cmd.add("--port");
        cmd.add(String.valueOf(port));

        ProcessBuilder pb = new ProcessBuilder(cmd);
        // Never leave the long-running server blocked on an unread log pipe.
        pb.redirectErrorStream(true);
        final Process process = pb.start();
        try {
            ManagedProcess.drainDiagnostics(process.getInputStream());
            process.getOutputStream().close();
        } catch (IOException e) {
            process.destroyForcibly();
            throw e;
        }
        final String baseUrl = "http://127.0.0.1:" + port;

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1000L, startupTimeoutMillis));
        while (System.nanoTime() < deadline) {
            if (!process.isAlive()) {
                throw new IOException("mlx_lm.server exited early with code " + process.exitValue());
            }
            if (isHealthy(baseUrl)) {
                return new Endpoint() {
                    @Override
                    public String baseUrl() {
                        return baseUrl;
                    }

                    @Override
                    public void close() {
                        process.destroy();
                        try {
                            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                                process.destroyForcibly();
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            process.destroyForcibly();
                        }
                    }
                };
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
                throw new IOException("Interrupted waiting for mlx_lm.server startup", e);
            }
        }
        process.destroyForcibly();
        throw new IOException("Timed out waiting for mlx_lm.server to become ready on " + baseUrl);
    }

    private static int findFreePort() throws IOException {
        ServerSocket socket = new ServerSocket(0);
        try {
            return socket.getLocalPort();
        } finally {
            socket.close();
        }
    }

    private static boolean isHealthy(String baseUrl) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(baseUrl + "/v1/models").openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(500);
            conn.setReadTimeout(500);
            int code = conn.getResponseCode();
            return code >= 200 && code < 300;
        } catch (IOException ignored) {
            return false;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
