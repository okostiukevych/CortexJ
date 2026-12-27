package io.cortexj.a2a;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end A2A AgentCard, JSON-RPC lifecycle, SSE streaming, cancellation,
 * and SSRF guard tests (#268).
 */
class A2aProtocolTest {

    @Test
    void agentCardDiscoveryTaskSendAndSseStreaming() throws Exception {
        AgentCard card = new AgentCard(
                "cortexj-research-agent",
                "Local Java inference agent",
                "http://127.0.0.1/a2a",
                "1.0.3",
                true,
                List.of("summarize", "classify"));

        try (A2aServer server = new A2aServer(card, (input, ctx) -> {
            ctx.emitProgress("step-1:" + input);
            ctx.emitProgress("step-2:" + input);
            return "done:" + input;
        })) {
            int port = server.start(0);
            A2aClient client = new A2aClient("http://127.0.0.1:" + port, true,
                    A2aClient.DEFAULT_MAX_PAYLOAD_BYTES, Duration.ofSeconds(5));

            // 1. AgentCard discovery
            AgentCard fetched = client.fetchAgentCard();
            assertEquals("cortexj-research-agent", fetched.name());
            assertTrue(fetched.streaming());
            assertEquals(List.of("summarize", "classify"), fetched.skills());

            // 2. Synchronous tasks/send + tasks/get
            A2aTask sent = client.sendTask("task-1", "hello");
            assertEquals("task-1", sent.id());
            assertEquals(A2aTaskState.COMPLETED, sent.state());
            assertEquals("done:hello", sent.output());

            assertThrows(java.io.IOException.class, () -> client.cancelTask("task-1"));
            assertThrows(java.io.IOException.class, () -> client.sendTask("task-1", "duplicate"));
            A2aTask queried = client.getTask("task-1");
            assertEquals(A2aTaskState.COMPLETED, queried.state());

            // 3. Streaming tasks/sendSubscribe (SSE)
            List<A2aTask> events = new ArrayList<>();
            A2aTask streamed = client.sendTaskSubscribe("task-2", "stream-me", events::add);
            assertEquals(A2aTaskState.COMPLETED, streamed.state());
            assertEquals("done:stream-me", streamed.output());
            assertTrue(events.size() >= 4, "Expected SUBMITTED + 2 WORKING + COMPLETED events");
            assertEquals(A2aTaskState.SUBMITTED, events.get(0).state());
            assertEquals(A2aTaskState.COMPLETED, events.get(events.size() - 1).state());
        }
    }

    @Test
    void taskCancellationStopsInFlightHandler() throws Exception {
        AgentCard card = new AgentCard("cancel-agent", "desc", "", "1.0.3", true, List.of());
        CountDownLatch started = new CountDownLatch(1);
        try (A2aServer server = new A2aServer(card, (input, ctx) -> {
            started.countDown();
            while (!ctx.isCancelled()) {
                Thread.sleep(50);
            }
            return "stopped";
        })) {
            int port = server.start(0);
            A2aClient client = new A2aClient("http://127.0.0.1:" + port, true,
                    A2aClient.DEFAULT_MAX_PAYLOAD_BYTES, Duration.ofSeconds(5));
            ExecutorService exec = Executors.newSingleThreadExecutor();
            try {
                Future<A2aTask> running = exec.submit(() -> client.sendTask("cancel-1", "long-job"));
                assertTrue(started.await(3, TimeUnit.SECONDS));

                assertThrows(java.io.IOException.class, () -> client.sendTask("cancel-1", "duplicate"));
                A2aTask canceled = client.cancelTask("cancel-1");
                assertEquals(A2aTaskState.CANCELED, canceled.state());

                A2aTask finalState = running.get(3, TimeUnit.SECONDS);
                assertEquals(A2aTaskState.CANCELED, finalState.state());
            } finally {
                exec.shutdownNow();
            }
        }
    }

    @Test
    void ssrfGuardBlocksPrivateTargetsByDefault() {
        assertThrows(IllegalArgumentException.class,
                () -> new A2aClient("http://127.0.0.1:9000"));
        assertThrows(IllegalArgumentException.class,
                () -> new A2aClient("http://169.254.169.254/latest/meta-data/"));
    }

    @Test
    void rejectsDisabledStreamingAndOversizedBodies() throws Exception {
        AgentCard card = new AgentCard("bounded", "", "", "1", false, List.of());
        try (var server = new A2aServer(card, (input, ctx) -> input, 512)) {
            String base = "http://127.0.0.1:" + server.start(0);
            assertThrows(IllegalStateException.class, () -> server.start(0));
            A2aClient client = new A2aClient(base, true, 4096, Duration.ofSeconds(5));
            assertThrows(java.io.IOException.class, () -> client.sendTaskSubscribe("t", "hi", null));
            assertThrows(java.io.IOException.class, () -> client.sendTask("t", "界".repeat(200)));
            A2aClient tiny = new A2aClient(base, true, 32, Duration.ofSeconds(5));
            assertThrows(java.io.IOException.class, tiny::fetchAgentCard);
            assertThrows(java.io.IOException.class, () -> tiny.sendTask("x", "hi"));
            assertEquals("ok", client.sendTask("t", "ok").output());
        }
    }

    @Test
    void wireStatusUsesLegacyLowercaseAndAgentTextParts() throws Exception {
        AgentCard card = new AgentCard("wire", "", "", "1", true, List.of());
        try (var server = new A2aServer(card, (input, ctx) -> "response")) {
            var uri = java.net.URI.create("http://127.0.0.1:" + server.start(0) + "/a2a");
            String message = """
                    {"jsonrpc":"2.0","id":"wire-id","method":"tasks/send","params":{"id":"job",
                    "message":{"role":"user","parts":[{"type":"text","text":"hello"}]}}}
                    """;
            var request = java.net.http.HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(message)).build();
            var result = java.net.http.HttpClient.newHttpClient().send(request,
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            var reply = io.cortexj.protocol.internal.Rpc.mapper().readTree(result.body());
            assertEquals("wire-id", reply.path("id").asText());
            assertEquals("completed", reply.at("/result/status/state").asText());
            assertEquals("response", reply.at("/result/status/message/parts/0/text").asText());
        }
    }

    @Test
    @org.junit.jupiter.api.Timeout(30)
    void cancellationRemainsAvailableAtTaskCapacity() throws Exception {
        var ready = new CountDownLatch(8);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(8);
        var card = new AgentCard("capacity", "", "", "1", false, List.of());
        try (var server = new A2aServer(card, (input, ctx) -> {
            ready.countDown();
            release.await();
            return "done";
        })) {
            var client = new A2aClient("http://127.0.0.1:" + server.start(0), true, 4096, Duration.ofSeconds(15));
            List<Future<A2aTask>> tasks = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                String id = "running-" + i;
                tasks.add(pool.submit(() -> client.sendTask(id, "input")));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            assertThrows(java.io.IOException.class, () -> client.sendTask("overflow", "input"));
            assertEquals(A2aTaskState.CANCELED, client.cancelTask("running-0").state());
            assertEquals(A2aTaskState.CANCELED, tasks.get(0).get(5, TimeUnit.SECONDS).state());
            release.countDown();
            for (int i = 1; i < tasks.size(); i++) {
                assertEquals(A2aTaskState.COMPLETED, tasks.get(i).get(5, TimeUnit.SECONDS).state());
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
