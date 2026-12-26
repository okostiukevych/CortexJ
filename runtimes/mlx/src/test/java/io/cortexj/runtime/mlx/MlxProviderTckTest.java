package io.cortexj.runtime.mlx;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.inference.GenerationResponse;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelDescriptor;
import io.cortexj.model.TaskCapability;
import io.cortexj.runtime.DeviceType;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import io.cortexj.spi.runtime.RuntimeProvider;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.stream.Token;
import io.cortexj.stream.TokenConsumer;
import io.cortexj.stream.TokenStream;
import io.cortexj.tck.RuntimeProviderContract;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MlxProviderTckTest extends RuntimeProviderContract {

    private static HttpServer server;
    private static String baseUrl;
    private static Path tempModelDir;

    @BeforeAll
    static void startStub() throws IOException {
        tempModelDir = java.nio.file.Files.createTempDirectory("cortexj-mlx-tck-");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/v1/chat/completions", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                byte[] reqBytes = new byte[4096];
                int n = exchange.getRequestBody().read(reqBytes);
                String body = n > 0 ? new String(reqBytes, 0, n, StandardCharsets.UTF_8) : "";
                if (body.contains("fail-after-token")) {
                    respond(exchange, 200, "text/event-stream", "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\ndata: {\"error\":\"backend failed\"}\n\n");
                    return;
                }
                if (body.contains("truncated-reply")) {
                    respond(exchange, 200, "text/event-stream", "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n");
                    return;
                }
                if (body.contains("\"stream\":true")) {
                    String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Apple \"}}]}\n\n"
                            + "data: {\"choices\":[{\"delta\":{\"content\":\"MLX\"}}]}\n\n"
                            + "data: [DONE]\n\n";
                    respond(exchange, 200, "text/event-stream", sse);
                } else {
                    respond(exchange, 200, "application/json",
                            "{\"choices\":[{\"message\":{\"content\":\"Hello from MLX\"}}],\"usage\":{\"prompt_tokens\":3,\"completion_tokens\":3}}");
                }
            }
        });
        server.start();
    }

    @AfterAll
    static void stopStub() throws IOException {
        if (server != null) {
            server.stop(0);
        }
        if (tempModelDir != null) {
            java.nio.file.Files.deleteIfExists(tempModelDir);
        }
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        OutputStream out = exchange.getResponseBody();
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    private static MlxServerLauncher stubLauncher() {
        return new MlxServerLauncher() {
            @Override
            public Endpoint launch(String modelRef, long startupTimeoutMillis) {
                return new Endpoint() {
                    @Override
                    public String baseUrl() {
                        return baseUrl;
                    }

                    @Override
                    public void close() {
                    }
                };
            }
        };
    }

    @Override
    protected RuntimeProvider provider() {
        return new MlxProvider(stubLauncher());
    }

    @Override
    protected Path loadableArtifactPath() {
        return tempModelDir;
    }

    @Override
    protected DeviceType loadableArtifactDevice() {
        return DeviceType.GPU;
    }

    @Override
    protected RuntimeOpenRequest openRequest(Path artifactPath) {
        return new RuntimeOpenRequest(
                ModelDescriptor.builder("mlx-community/Qwen2.5-7B-Instruct-4bit")
                        .revision("main")
                        .task(TaskCapability.TEXT_GENERATION)
                        .build(),
                artifactNodeFor(ArtifactFormat.SAFETENSORS),
                artifactPath,
                DeviceType.GPU,
                Collections.<String, Object>emptyMap(),
                Collections.<String, String>emptyMap(),
                testEnvironment(), testHardware(true), null, null);
    }

    private static String collect(TokenStream stream) throws InterruptedException {
        final StringBuilder sb = new StringBuilder();
        final CountDownLatch done = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<io.cortexj.error.CortexJException> failure =
                new java.util.concurrent.atomic.AtomicReference<>();
        stream.subscribe(new TokenConsumer() {
            @Override
            public void onToken(Token token) {
                sb.append(token.text());
            }

            @Override
            public void onComplete(StreamCompletion completion) {
                done.countDown();
            }

            @Override
            public void onError(io.cortexj.error.CortexJException error) {
                failure.set(error);
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        if (failure.get() != null) {
            throw failure.get();
        }
        return sb.toString();
    }

    @Test
    void generateAndStreamViaMlxServer() throws InterruptedException {
        MlxProvider provider = new MlxProvider(stubLauncher());
        ModelRuntime runtime = provider.open(openRequest(loadableArtifactPath()));
        try {
            RuntimeModel model = runtime.load(new RuntimeModelRequest(
                    ModelDescriptor.builder("mlx-community/Qwen2.5-7B-Instruct-4bit")
                            .revision("main").task(TaskCapability.TEXT_GENERATION).build(),
                    artifactNodeFor(ArtifactFormat.SAFETENSORS),
                    null,
                    DeviceType.GPU,
                    Collections.<String, Object>emptyMap()));
            try {
                MlxRuntime.MlxModel mlx = (MlxRuntime.MlxModel) model;
                GenerationResponse gen = mlx.generate(GenerationRequest.prompt("hi"));
                assertEquals("Hello from MLX", gen.text());
                TokenStream stream = mlx.stream(GenerationRequest.prompt("hi"));
                assertEquals("Apple MLX", collect(stream));
                org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.InferenceException.class,
                        () -> collect(mlx.stream(GenerationRequest.prompt("fail-after-token"))));
                org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.InferenceException.class,
                        () -> collect(mlx.stream(GenerationRequest.prompt("truncated-reply"))));
            } finally {
                model.close();
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void lateServerIsStoppedWhenRuntimeClosedDuringLaunch() {
        java.util.concurrent.atomic.AtomicInteger stopped = new java.util.concurrent.atomic.AtomicInteger();
        ModelRuntime[] owner = new ModelRuntime[1];
        MlxProvider provider = new MlxProvider((path, timeout) -> {
            owner[0].close();
            return new MlxServerLauncher.Endpoint() {
                public String baseUrl() { return baseUrl; }
                public void close() { stopped.incrementAndGet(); }
            };
        });
        owner[0] = provider.open(openRequest(tempModelDir));
        org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.ModelLoadException.class, () ->
                owner[0].load(new RuntimeModelRequest(null, null, tempModelDir, DeviceType.GPU, null)));
        owner[0].close();
        assertEquals(1, stopped.get());
    }
}
