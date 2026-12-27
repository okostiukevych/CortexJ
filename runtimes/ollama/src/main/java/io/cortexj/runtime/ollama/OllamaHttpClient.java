package io.cortexj.runtime.ollama;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.cortexj.spi.support.HttpGuards;
import io.cortexj.stream.internal.ModelOperations;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;

final class OllamaHttpClient {

    private static final int MAX_RESPONSE_BYTES = 16 * 1024 * 1024;

    private final ObjectMapper mapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    static final class Response {
        final int status;
        final String body;

        Response(int status, String body) {
            this.status = status;
            this.body = body;
        }

        boolean isOk() {
            return status >= 200 && status < 300;
        }
    }

    String toJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot serialize Ollama request: " + e.getMessage(), e);
        }
    }

    <T> T fromJson(String json, Class<T> type) {
        try {
            return mapper.readValue(json, type);
        } catch (IOException e) {
            throw new IllegalArgumentException("Malformed Ollama response: " + e.getMessage(), e);
        }
    }

    Response get(String baseUrl, String path) throws IOException {
        return exchange(null, "GET", baseUrl, path, null, 3_000, 10_000);
    }

    Response post(ModelOperations.Call call, String baseUrl, String path, String jsonBody) throws IOException {
        return exchange(call, "POST", baseUrl, path, jsonBody, 15_000, 120_000);
    }

    HttpURLConnection openStreamPost(ModelOperations.Call call, String baseUrl, String path, String jsonBody) throws IOException {
        String target = trimSlash(baseUrl) + path;
        validateTargetUrl(target);
        HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
        call.attach(conn);
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(30_000);
        conn.setRequestProperty("Accept", "application/x-ndjson, application/json");
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setDoOutput(true);
        byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
        OutputStream out = conn.getOutputStream();
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
        return conn;
    }

    private Response exchange(ModelOperations.Call call, String method, String baseUrl, String path, String jsonBody,
                              int connectTimeoutMs, int readTimeoutMs) throws IOException {
        String target = trimSlash(baseUrl) + path;
        validateTargetUrl(target);
        HttpURLConnection conn = (HttpURLConnection) new URL(target).openConnection();
        try {
            if (call != null) {
                call.attach(conn);
            }
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod(method);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("Accept", "application/json");
            if (jsonBody != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setDoOutput(true);
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                OutputStream out = conn.getOutputStream();
                try {
                    out.write(bytes);
                } finally {
                    out.close();
                }
            }
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String body = readBounded(stream);
            return new Response(status, body);
        } finally {
            if (call == null) {
                conn.disconnect();
            }
        }
    }

    static void validateTargetUrl(String url) {
        if (isLoopbackHttp(url)) {
            return;
        }
        HttpGuards.requirePublicHttpUrl(url);
    }

    static boolean isLoopbackHttp(String url) {
        if (url == null || url.trim().isEmpty()) {
            return false;
        }
        try {
            URI uri = new URI(url.trim());
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                return false;
            }
            if ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "::1".equals(host) || "[::1]".equals(host)) {
                return true;
            }
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses.length == 0) {
                return false;
            }
            for (InetAddress address : addresses) {
                if (!address.isLoopbackAddress()) {
                    return false;
                }
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    static String readBounded(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        try {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > MAX_RESPONSE_BYTES) {
                    throw new IOException("Ollama response exceeded " + MAX_RESPONSE_BYTES + " bytes");
                }
                out.write(buffer, 0, read);
            }
        } finally {
            in.close();
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    static String trimSlash(String url) {
        if (url == null) {
            return "";
        }
        String trimmed = url.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }
}
