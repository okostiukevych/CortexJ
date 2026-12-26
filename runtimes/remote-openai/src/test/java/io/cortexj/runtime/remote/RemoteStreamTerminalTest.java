package io.cortexj.runtime.remote;

import com.sun.net.httpserver.HttpServer;
import io.cortexj.ErrorCode;
import io.cortexj.error.CortexJException;
import io.cortexj.inference.FinishReason;
import io.cortexj.inference.GenerationRequest;
import io.cortexj.model.ToolCall;
import io.cortexj.runtime.RuntimeId;
import io.cortexj.stream.StreamCompletion;
import io.cortexj.stream.Token;
import io.cortexj.stream.TokenConsumer;
import io.cortexj.stream.TokenStream;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RemoteStreamTerminalTest {
    private static final String PARTIAL = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n";
    private static final String DONE = "data: [DONE]\n\n";
    private static final String TIMEOUT =
            "data: {\"error\":{\"code\":\"CORTEXJ-SERVER-5040\",\"message\":\"private detail\"}}\n\n";

    @Test
    void prematureEofFailsInsteadOfCompleting() throws Exception {
        assertStreamFailure(read(PARTIAL));
    }

    @Test
    void serverErrorWinsEvenIfFollowedByDone() throws Exception {
        assertStreamFailure(read(PARTIAL + TIMEOUT + DONE));
    }

    @Test
    void incompleteToolCallsAreNeverPublishedOnTruncation() throws Exception {
        String tool = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,"
                + "\"function\":{\"name\":\"lookup\",\"arguments\":\"{\"}}]}}]}\n\n";
        assertStreamFailure(read(PARTIAL + tool));
    }

    @Test
    void acceptsDoneOrExplicitFinishReason() throws Exception {
        assertEquals(FinishReason.STOP, read(PARTIAL + DONE).completion.finishReason());
        String length = "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}\n\n";
        assertEquals(FinishReason.LENGTH, read(PARTIAL + length).completion.finishReason());
    }

    private static void assertStreamFailure(RecordingConsumer result) {
        assertNull(result.completion);
        assertNotNull(result.failure);
        assertEquals(ErrorCode.INFERENCE_STREAM_FAILED, result.failure.code());
        assertFalse(result.failure.getMessage().contains("private detail"));
        assertEquals(0, result.tools);
    }

    private RecordingConsumer read(String frames) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.getRequestBody().close();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(frames.getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (RemoteOpenAiRuntime runtime = new RemoteOpenAiRuntime(RuntimeId.of("test"), url, null, null, null, null);
             RemoteOpenAiRuntime.RemoteModel model = runtime.new RemoteModel("test", false);
             TokenStream stream = model.stream(GenerationRequest.prompt("hello"))) {
            RecordingConsumer result = new RecordingConsumer();
            stream.subscribe(result);
            assertTrue(result.terminal.await(5, TimeUnit.SECONDS));
            assertEquals("partial", result.text);
            return result;
        } finally {
            server.stop(0);
        }
    }

    private static final class RecordingConsumer implements TokenConsumer {
        final CountDownLatch terminal = new CountDownLatch(1);
        String text = "";
        int tools;
        StreamCompletion completion;
        CortexJException failure;

        public void onToken(Token token) { text += token.text(); }
        public void onToolCalls(List<ToolCall> calls) { tools += calls.size(); }
        public void onComplete(StreamCompletion value) {
            completion = value;
            terminal.countDown();
        }
        public void onError(CortexJException error) {
            failure = error;
            terminal.countDown();
        }
    }
}
