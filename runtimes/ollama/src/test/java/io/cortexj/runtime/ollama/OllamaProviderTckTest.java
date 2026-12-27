package io.cortexj.runtime.ollama;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import io.cortexj.inference.EmbeddingCapability;
import io.cortexj.inference.EmbeddingRequest;
import io.cortexj.inference.EmbeddingResponse;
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
import io.cortexj.spi.runtime.RuntimeProbeContext;
import io.cortexj.spi.runtime.RuntimeProbeResult;
import io.cortexj.spi.runtime.RuntimeProvider;
import io.cortexj.runtime.RuntimeHealth;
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
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OllamaProviderTckTest extends RuntimeProviderContract {

    private static HttpServer server;
    private static String baseUrl;

    @BeforeAll
    static void startStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();

        server.createContext("/api/tags", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                respond(exchange, 200, "{\"models\":[{\"name\":\"llama3.2:latest\"}]}");
            }
        });
        server.createContext("/api/chat", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                String body = OllamaHttpClient.readBounded(exchange.getRequestBody());
                if (body.contains("fail-after-token")) {
                    respond(exchange, 200, "{\"message\":{\"content\":\"partial\"},\"done\":false}\n{\"error\":\"backend failed\"}\n\n");
                    return;
                }
                if (body.contains("truncated-reply")) {
                    respond(exchange, 200, "{\"message\":{\"content\":\"partial\"},\"done\":false}\n");
                    return;
                }
                if (body.contains("\"stream\":true")) {
                    String ndjson = "{\"message\":{\"role\":\"assistant\",\"content\":\"Hello \"},\"done\":false}\n"
                            + "{\"message\":{\"role\":\"assistant\",\"content\":\"Ollama\"},\"done\":false}\n"
                            + "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":4,\"eval_count\":2}\n";
                    respond(exchange, 200, ndjson);
                } else {
                    respond(exchange, 200,
                            "{\"message\":{\"role\":\"assistant\",\"content\":\"Hello from Ollama\"},\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":5,\"eval_count\":3}");
                }
            }
        });
        server.createContext("/api/embed", new HttpHandler() {
            @Override
            public void handle(HttpExchange exchange) throws IOException {
                respond(exchange, 200, "{\"model\":\"llama3.2\",\"embeddings\":[[0.1,0.2,0.3]]}");
            }
        });
        server.start();
    }

    @AfterAll
    static void stopStub() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        OutputStream out = exchange.getResponseBody();
        try {
            out.write(bytes);
        } finally {
            out.close();
        }
    }

    @Override
    protected RuntimeProvider provider() {
        return new OllamaProvider();
    }

    @Override
    protected RuntimeProbeContext contractProbeContext() {
        return new RuntimeProbeContext(testEnvironment(), testHardware(true), false,
                Collections.singletonMap(OllamaProvider.CONFIG_BASE_URL, baseUrl));
    }

    @Override
    protected Path loadableArtifactPath() {
        return Paths.get("ollama-virtual");
    }

    @Override
    protected DeviceType loadableArtifactDevice() {
        return DeviceType.REMOTE;
    }

    @Override
    protected boolean failedLoadContractApplies() {
        return false;
    }

    @Override
    protected RuntimeOpenRequest openRequest(Path artifactPath) {
        return new RuntimeOpenRequest(
                ModelDescriptor.builder("llama3.2")
                        .revision("latest")
                        .task(TaskCapability.TEXT_GENERATION)
                        .build(),
                artifactNodeFor(ArtifactFormat.REMOTE),
                artifactPath,
                DeviceType.REMOTE,
                Collections.<String, Object>emptyMap(),
                Collections.singletonMap(OllamaProvider.CONFIG_BASE_URL, baseUrl),
                testEnvironment(), testHardware(false), null, null);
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
    void probeGenerateStreamAndEmbed() throws InterruptedException {
        OllamaProvider provider = new OllamaProvider();
        RuntimeProbeResult probe = provider.probe(contractProbeContext());
        assertEquals(RuntimeHealth.AVAILABLE, probe.health());
        assertTrue(probe.message().contains("1 local model"));

        ModelRuntime runtime = provider.open(openRequest(loadableArtifactPath()));
        try {
            RuntimeModel model = runtime.load(new RuntimeModelRequest(
                    ModelDescriptor.builder("llama3.2").revision("latest").task(TaskCapability.TEXT_GENERATION).build(),
                    artifactNodeFor(ArtifactFormat.REMOTE),
                    null,
                    DeviceType.REMOTE,
                    Collections.<String, Object>emptyMap()));
            try {
                OllamaRuntime.OllamaModel ollama = (OllamaRuntime.OllamaModel) model;
                GenerationResponse gen = ollama.generate(GenerationRequest.prompt("hi"));
                assertEquals("Hello from Ollama", gen.text());
                assertEquals(5, gen.usage().inputTokens());
                assertEquals(3, gen.usage().outputTokens());

                TokenStream stream = ollama.stream(GenerationRequest.prompt("hi"));
                assertEquals("Hello Ollama", collect(stream));
                org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.InferenceException.class,
                        () -> collect(ollama.stream(GenerationRequest.prompt("fail-after-token"))));
                org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.InferenceException.class,
                        () -> collect(ollama.stream(GenerationRequest.prompt("truncated-reply"))));

                EmbeddingResponse emb = ((EmbeddingCapability) model).embed(EmbeddingRequest.texts(Collections.singletonList("hi")));
                assertEquals(1, emb.vectors().size());
                assertEquals(3, emb.vectors().get(0).length);
            } finally {
                model.close();
            }
        } finally {
            runtime.close();
        }
    }

    @Test
    void probeUnavailableWhenDaemonDown() {
        OllamaProvider provider = new OllamaProvider();
        Map<String, String> cfg = Collections.singletonMap(OllamaProvider.CONFIG_BASE_URL, "http://127.0.0.1:1");
        RuntimeProbeResult probe = provider.probe(new RuntimeProbeContext(testEnvironment(), testHardware(false), false, cfg));
        assertEquals(RuntimeHealth.UNAVAILABLE, probe.health());
    }

    @Test
    void httpInferenceRespectsRemoteAndOfflinePolicy() {
        RuntimeProvider http = provider();
        assertEquals(DeviceType.REMOTE, http.evaluate(evaluationRequest(ArtifactFormat.REMOTE)).proposedDevice());
        assertTrue(!http.evaluate(evaluationRequest(ArtifactFormat.GGUF)).isSupported());
        RuntimeOpenRequest offline = new RuntimeOpenRequest(null, null, null, DeviceType.REMOTE,
                null, Collections.singletonMap("offline", "true"), testEnvironment(), testHardware(false), null, null);
        org.junit.jupiter.api.Assertions.assertThrows(io.cortexj.error.RuntimeCompatibilityException.class,
                () -> http.open(offline));
    }
}
