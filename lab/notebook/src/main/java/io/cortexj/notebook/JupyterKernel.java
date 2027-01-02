package io.cortexj.notebook;

import io.cortexj.lab.CellStreams;
import io.cortexj.lab.Displayable;
import io.cortexj.lab.LabSession;
import io.cortexj.lab.SnippetResult;
import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZMQ;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Jupyter kernel adapter (ADR-018): the ZeroMQ wire protocol with the
 * {@link LabSession} behind execute_request. Sockets: heartbeat (REP),
 * shell (ROUTER), iopub (PUB). Handles kernel_info, execute_request
 * (execute_result/error on iopub + reply on shell), status.
 */
public final class JupyterKernel implements AutoCloseable {

    private final byte[] key;
    private final LabSession session;
    private final ZContext context;
    private final ZMQ.Socket heartbeat;
    private final ZMQ.Socket shell;
    private final ZMQ.Socket iopub;
    private final ZMQ.Socket stdin;
    private final ZMQ.Socket control;
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final String kernelId = java.util.UUID.randomUUID().toString();
    private final Object executionLock = new Object();
    private final AtomicBoolean interrupted = new AtomicBoolean();
    private boolean evaluating;
    // Owned by the shell thread. Snapshot pending requests before reporting a failed execution.
    private final java.util.Deque<List<byte[]>> pendingAtError = new java.util.ArrayDeque<>();
    private final AtomicInteger executionCount = new AtomicInteger(0);
    private final List<Thread> workers = new ArrayList<>();
    private final ExecutorService evaluator = Executors.newSingleThreadExecutor(task -> {
        Thread worker = new Thread(task, "cortexj-kernel-evaluator");
        worker.setDaemon(true);
        return worker;
    });

    public JupyterKernel(LabSession session, byte[] key,
                         int heartbeatPort, int shellPort, int iopubPort) {
        this(session, key, heartbeatPort, shellPort, iopubPort, -1);
    }

    public JupyterKernel(LabSession session, byte[] key,
                         int heartbeatPort, int shellPort, int iopubPort, int stdinPort) {
        this(session, key, heartbeatPort, shellPort, iopubPort, stdinPort, -1);
    }

    public JupyterKernel(LabSession session, byte[] key,
                         int heartbeatPort, int shellPort, int iopubPort, int stdinPort,
                         int controlPort) {
        this.session = java.util.Objects.requireNonNull(session, "session");
        if (key == null || key.length == 0) {
            throw new IllegalArgumentException("HMAC key must not be null or empty");
        }
        // audit 2026-10-10 (SpotBugs EI_EXPOSE_REP2): own a private copy of
        // the HMAC key - the caller's array must not alias kernel state
        this.key = java.util.Arrays.copyOf(key, key.length);
        this.context = new ZContext();
        this.context.setLinger(0);
        this.heartbeat = context.createSocket(SocketType.REP);
        this.shell = context.createSocket(SocketType.ROUTER);
        this.iopub = context.createSocket(SocketType.PUB);
        this.stdin = context.createSocket(SocketType.ROUTER);
        this.control = context.createSocket(SocketType.ROUTER);
        this.heartbeat.setLinger(0);
        this.shell.setLinger(0);
        this.iopub.setLinger(0);
        this.stdin.setLinger(0);
        this.control.setLinger(0);
        this.heartbeat.setSendTimeOut(1_000);
        this.shell.setSendTimeOut(1_000);
        this.iopub.setSendTimeOut(1_000);
        this.stdin.setSendTimeOut(1_000);
        this.control.setSendTimeOut(1_000);
        this.heartbeat.setReceiveTimeOut(200);
        this.shell.setReceiveTimeOut(200);
        this.control.setReceiveTimeOut(200);
        // port < 0 binds an ephemeral port; bindToRandomPort returns it
        try {
            this.heartbeatPort = heartbeatPort < 0
                    ? this.heartbeat.bindToRandomPort("tcp://127.0.0.1")
                    : bindFixed(this.heartbeat, heartbeatPort);
            this.shellPort = shellPort < 0
                    ? this.shell.bindToRandomPort("tcp://127.0.0.1")
                    : bindFixed(this.shell, shellPort);
            this.iopubPort = iopubPort < 0
                    ? this.iopub.bindToRandomPort("tcp://127.0.0.1")
                    : bindFixed(this.iopub, iopubPort);
            this.stdinPort = stdinPort < 0
                    ? this.stdin.bindToRandomPort("tcp://127.0.0.1")
                    : bindFixed(this.stdin, stdinPort);
            this.controlPort = controlPort < 0
                    ? this.control.bindToRandomPort("tcp://127.0.0.1")
                    : bindFixed(this.control, controlPort);
        } catch (RuntimeException failure) {
            context.close();
            throw failure;
        }
    }

    private static int bindFixed(ZMQ.Socket socket, int port) {
        if (!socket.bind("tcp://127.0.0.1:" + port)) {
            throw new IllegalStateException("Cannot bind kernel port " + port);
        }
        return port;
    }

    private final int heartbeatPort;
    private final int shellPort;
    private final int iopubPort;
    private final int stdinPort;
    private final int controlPort;

    public int heartbeatPort() {
        return heartbeatPort;
    }

    public int shellPort() {
        return shellPort;
    }

    public int iopubPort() {
        return iopubPort;
    }

    public int stdinPort() {
        return stdinPort;
    }

    public int controlPort() {
        return controlPort;
    }

    /**
     * Writes the Jupyter connection file (kernel.json) for this kernel:
     * transport, ip, the five ports, signature scheme and key.
     */
    public java.nio.file.Path writeConnectionFile(java.nio.file.Path directory) throws java.io.IOException {
        if (directory == null) {
            throw new IllegalArgumentException("directory must not be null");
        }
        java.nio.file.Files.createDirectories(directory);
        String json = "{"
                + "\"transport\":\"tcp\","
                + "\"ip\":\"127.0.0.1\","
                + "\"shell_port\":" + shellPort + ","
                + "\"iopub_port\":" + iopubPort + ","
                + "\"stdin_port\":" + stdinPort + ","
                + "\"control_port\":" + controlPort + ","
                + "\"hb_port\":" + heartbeatPort + ","
                + "\"signature_scheme\":\"hmac-sha256\","
                + "\"key\":" + WireMessage.quoteValue(new String(key, java.nio.charset.StandardCharsets.UTF_8))
                + "}";
        java.nio.file.Path file = directory.resolve("kernel.json");
        try {
            java.nio.file.attribute.FileAttribute<java.util.Set<java.nio.file.attribute.PosixFilePermission>> attrs =
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            java.nio.file.Files.createFile(file, attrs);
        } catch (UnsupportedOperationException nonPosix) {
            java.nio.file.Files.createFile(file);
            // Non-POSIX filesystem (e.g., Windows); fall through to direct write.
        }
        java.nio.file.Files.writeString(file, json, java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
        return file;
    }

    /**
     * Code completeness for is_complete_request: balanced brackets and
     * quotes means complete; anything else is incomplete (the frontend
     * keeps the cell open). A heuristic, documented as such.
     */
    static String completenessOf(String code) {
        if (code == null || code.trim().isEmpty()) {
            return "complete";
        }
        int round = 0;
        int square = 0;
        int curly = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = 0; i < code.length(); i++) {
            char ch = code.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (ch == '\\') {
                escaped = true;
                continue;
            }
            if (ch == '"') {
                inString = !inString;
                continue;
            }
            if (inString) {
                continue;
            }
            switch (ch) {
                case '(':
                    round++;
                    break;
                case ')':
                    round--;
                    break;
                case '[':
                    square++;
                    break;
                case ']':
                    square--;
                    break;
                case '{':
                    curly++;
                    break;
                case '}':
                    curly--;
                    break;
                default:
                    break;
            }
            if (round < 0 || square < 0 || curly < 0) {
                return "invalid";
            }
        }
        if (inString || round > 0 || square > 0 || curly > 0) {
            return "incomplete";
        }
        return "complete";
    }

    /**
     * Starts the heartbeat and shell workers.
     */
    public synchronized void start() {
        if (closed.get()) throw new IllegalStateException("Kernel closed");
        if (!running.compareAndSet(false, true)) {
            return;
        }
        Thread heart = new Thread(this::heartbeatLoop, "cortexj-kernel-heartbeat");
        heart.setDaemon(true);
        Thread shellWorker = new Thread(this::shellLoop, "cortexj-kernel-shell");
        shellWorker.setDaemon(true);
        Thread controlWorker = new Thread(this::controlLoop, "cortexj-kernel-control");
        controlWorker.setDaemon(true);
        synchronized (workers) {
            workers.add(heart);
            workers.add(shellWorker);
            workers.add(controlWorker);
        }
        heart.start();
        shellWorker.start();
        controlWorker.start();
    }

    private void controlLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            List<byte[]> frames;
            try {
                frames = receiveRouted(control);
            } catch (Throwable e) {
                if (!running.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                continue;
            }
            if (frames == null) {
                continue;
            }
            try {
                handleControl(frames);
            } catch (Throwable e) {
                // a handler failure must not kill the control worker
            }
        }
    }

    private void handleControl(List<byte[]> frames) {
        int delimiterAt = -1;
        for (int i = 0; i < frames.size(); i++) {
            if (java.util.Arrays.equals(frames.get(i), WireMessage.delimiter())) {
                delimiterAt = i;
                break;
            }
        }
        if (delimiterAt < 0 || frames.size() < delimiterAt + 6) {
            return;
        }
        String signature = new String(frames.get(delimiterAt + 1), java.nio.charset.StandardCharsets.US_ASCII);
        WireMessage message = new WireMessage(
                new String(frames.get(delimiterAt + 2), java.nio.charset.StandardCharsets.UTF_8),
                new String(frames.get(delimiterAt + 3), java.nio.charset.StandardCharsets.UTF_8),
                new String(frames.get(delimiterAt + 4), java.nio.charset.StandardCharsets.UTF_8),
                new String(frames.get(delimiterAt + 5), java.nio.charset.StandardCharsets.UTF_8),
                List.of());
        if (!WireMessage.verify(message, key, signature)) {
            return;
        }
        List<byte[]> routing = new ArrayList<>(frames.subList(0, delimiterAt));
        switch (message.messageType()) {
            case "shutdown_request": {
                boolean restart = WireMessage.object(message.content()).path("restart").asBoolean();
                sendFrames(control, routing, reply(message, "shutdown_reply",
                        "{\"status\":\"ok\",\"restart\":" + restart + "}"));
                close();
                break;
            }
            case "interrupt_request":
                interruptExecution();
                sendFrames(control, routing, reply(message, "interrupt_reply",
                        "{\"status\":\"ok\"}"));
                break;
            default:
                sendFrames(control, routing, reply(message, "error_reply",
                        "{\"status\":\"error\",\"ename\":\"NotImplemented\","
                                + "\"evalue\":" + WireMessage.quoteValue(message.messageType()) + "}"));
        }
    }

    private void sendFrames(ZMQ.Socket socket, List<byte[]> routing, WireMessage message) {
        synchronized (socket) {
            // the ROUTER routes by the leading identity frames: echo them back
            // in the received order
            for (byte[] routingFrame : routing) {
                socket.send(routingFrame, ZMQ.SNDMORE);
            }
            socket.send(WireMessage.delimiter(), ZMQ.SNDMORE);
            socket.send(message.signature(key).getBytes(java.nio.charset.StandardCharsets.US_ASCII), ZMQ.SNDMORE);
            socket.send(message.header().getBytes(java.nio.charset.StandardCharsets.UTF_8), ZMQ.SNDMORE);
            socket.send(message.parentHeader().getBytes(java.nio.charset.StandardCharsets.UTF_8), ZMQ.SNDMORE);
            socket.send(message.metadata().getBytes(java.nio.charset.StandardCharsets.UTF_8), ZMQ.SNDMORE);
            socket.send(message.content().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private void heartbeatLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            try {
                byte[] ping = heartbeat.recv();
                if (ping == null) {
                    continue;
                }
                heartbeat.send(ping);
            } catch (Throwable e) {
                if (!running.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
            }
        }
    }

    private WireMessage reply(WireMessage request, String type, String content) {
        return WireMessage.reply(request, type, content, kernelId);
    }

    private void interruptExecution() {
        synchronized (executionLock) {
            if (evaluating) {
                interrupted.set(true);
                session.cancel();
            }
        }
    }

    private void shellLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            List<byte[]> frames;
            boolean queuedBeforeError = !pendingAtError.isEmpty();
            try {
                frames = queuedBeforeError ? pendingAtError.removeFirst() : receiveRouted(shell);
            } catch (Throwable e) {
                if (!running.get() || Thread.currentThread().isInterrupted()) {
                    break;
                }
                continue;
            }
            if (frames == null) {
                continue;
            }
            try {
                handleShell(frames, queuedBeforeError);
            } catch (Throwable e) {
                // a handler failure must not kill the shell worker
            }
        }
    }

    private static final int MAX_ROUTING_FRAMES = 16;
    private static final int MAX_EXTRA_FRAMES = 16;

    private List<byte[]> receiveRouted(ZMQ.Socket socket) {
        return receiveRouted(socket, 0);
    }

    private List<byte[]> receiveRouted(ZMQ.Socket socket, int flags) {
        List<byte[]> frames = new ArrayList<>();
        byte[] routing = socket.recv(flags);
        if (routing == null) {
            return null;
        }
        frames.add(routing);
        while (socket.hasReceiveMore()) {
            if (frames.size() > MAX_ROUTING_FRAMES) {
                drainRemaining(socket);
                return null;
            }
            byte[] frame = socket.recv();
            if (frame == null) {
                return null;
            }
            if (java.util.Arrays.equals(frame, WireMessage.delimiter())) {
                frames.add(frame);
                // signature + 4 JSON parts
                for (int i = 0; i < 5; i++) {
                    if (!socket.hasReceiveMore()) {
                        return null;
                    }
                    byte[] part = socket.recv();
                    if (part == null) {
                        return null;
                    }
                    frames.add(part);
                }
                int extraCount = 0;
                while (socket.hasReceiveMore()) {
                    byte[] extra = socket.recv();
                    if (extra != null && extraCount < MAX_EXTRA_FRAMES) {
                        frames.add(extra);
                    }
                    extraCount++;
                }
                return frames;
            }
            frames.add(frame);
        }
        return null;
    }

    private static void drainRemaining(ZMQ.Socket socket) {
        while (socket.hasReceiveMore()) {
            if (socket.recv() == null) {
                break;
            }
        }
    }

    private void handleShell(List<byte[]> frames, boolean queuedBeforeError) {
        // frames: [routing..., delimiter, signature, header, parent, metadata,
        // content] - every frame before the delimiter is a routing identity
        // (the DEALER prefix plus the client's own routing frames)
        int delimiterAt = -1;
        for (int i = 0; i < frames.size(); i++) {
            if (java.util.Arrays.equals(frames.get(i), WireMessage.delimiter())) {
                delimiterAt = i;
                break;
            }
        }
        if (delimiterAt < 0 || frames.size() < delimiterAt + 6) {
            return;
        }
        String signature = new String(frames.get(delimiterAt + 1), java.nio.charset.StandardCharsets.US_ASCII);
        WireMessage message = new WireMessage(
                new String(frames.get(delimiterAt + 2), java.nio.charset.StandardCharsets.UTF_8),
                new String(frames.get(delimiterAt + 3), java.nio.charset.StandardCharsets.UTF_8),
                new String(frames.get(delimiterAt + 4), java.nio.charset.StandardCharsets.UTF_8),
                new String(frames.get(delimiterAt + 5), java.nio.charset.StandardCharsets.UTF_8),
                List.of());
        if (!WireMessage.verify(message, key, signature)) {
            return;
        }
        List<byte[]> routing = new ArrayList<>(frames.subList(0, delimiterAt));
        boolean execute = "execute_request".equals(message.messageType());
        if (execute && !queuedBeforeError) {
            synchronized (executionLock) {
                interrupted.set(false);
                evaluating = true;
            }
        }
        try {
            publishStatus(message, "busy");
            if (execute && queuedBeforeError) {
                send(routing, reply(message, "execute_reply", "{\"status\":\"aborted\"}"));
            } else {
                dispatch(routing, message);
            }
        } finally {
            if (execute) {
                synchronized (executionLock) {
                    evaluating = false;
                }
            }
            publishStatus(message, "idle");
        }
    }

    private void dispatch(List<byte[]> routing, WireMessage message) {
        switch (message.messageType()) {
            case "kernel_info_request":
                send(routing, reply(message, "kernel_info_reply",
                        "{\"protocol_version\":\"5.3\",\"implementation\":\"cortexj\","
                                + "\"implementation_version\":" + WireMessage.quoteValue(session.captureManifest().trackVersions().getOrDefault("notebook", "unknown"))
                        + ",\"banner\":\"CortexJ Lab\",\"help_links\":[],"
                                + "\"language_info\":{\"name\":\"java\",\"mimetype\":\"text/x-java-source\","
                        + "\"file_extension\":\".java\",\"version\":\""
                                + System.getProperty("java.version") + "\"},"
                                + "\"status\":\"ok\"}"));
                break;
            case "execute_request":
                executeAndPublish(routing, message);
                break;
            case "is_complete_request": {
                String code = stringValue(message.content(), "code", "");
                send(routing, reply(message, "is_complete_reply",
                        "{\"status\":\"" + completenessOf(code) + "\"}"));
                break;
            }
            case "complete_request": {
                String code = stringValue(message.content(), "code", "");
                int length = code.codePointCount(0, code.length());
                int cursor = Math.min(length, Math.max(0, WireMessage.object(message.content())
                        .path("cursor_pos").asInt(length)));
                int[] anchor = new int[1];
                List<String> matches = session.complete(code, code.offsetByCodePoints(0, cursor), anchor);
                int start = code.codePointCount(0, anchor[0]);
                StringBuilder matchesJson = new StringBuilder("[");
                for (int i = 0; i < matches.size(); i++) {
                    if (i > 0) {
                        matchesJson.append(',');
                    }
                    matchesJson.append(WireMessage.quoteValue(matches.get(i)));
                }
                matchesJson.append(']');
                send(routing, reply(message, "complete_reply",
                        "{\"matches\":" + matchesJson
                                + ",\"cursor_start\":" + start
                                + ",\"cursor_end\":" + cursor
                                + ",\"metadata\":{},\"status\":\"ok\"}"));
                break;
            }
            default:
                send(routing, reply(message, "error_reply",
                        "{\"status\":\"error\",\"ename\":\"NotImplemented\","
                                + "\"evalue\":" + WireMessage.quoteValue(message.messageType()) + "}"));
        }
    }

    private void executeAndPublish(List<byte[]> routing, WireMessage request) {
        var content = WireMessage.object(request.content());
        String code = content.path("code").asText("");
        boolean silent = content.path("silent").asBoolean(false);
        boolean history = !silent && content.path("store_history").asBoolean(true);
        int count = history ? executionCount.incrementAndGet() : executionCount.get();
        try {
            if (!code.isBlank()) {
                if (!silent) {
                    publish(routing, reply(request, "execute_input",
                            "{\"execution_count\":" + count + ",\"code\":" + WireMessage.quoteValue(code) + "}"));
                }
                SnippetResult result = silent ? session.eval(code, history, interrupted::get)
                        : evaluateWithStreams(routing, request, code, history);
                if (result.hasErrors()) {
                    error(routing, request, count, silent, result.interrupted() ? "KeyboardInterrupt" : "EvalError",
                            first(result.errors()));
                    return;
                }
                if (!silent) {
                    for (Displayable display : session.drainDisplays()) {
                        publishDisplayData(routing, request, display);
                    }
                    Displayable inline = Displayable.fromWireToken(result.value());
                    if (inline != null) {
                        publishDisplayData(routing, request, inline);
                    } else if (!result.value().isEmpty()) {
                        publish(routing, reply(request, "execute_result",
                                "{\"execution_count\":" + count + ",\"data\":{\"text/plain\":"
                                        + WireMessage.quoteValue(result.value()) + "},\"metadata\":{}}"));
                    }
                }
            }
            send(routing, reply(request, "execute_reply",
                    "{\"status\":\"ok\",\"payload\":[],\"user_expressions\":" + expressions(content.path("user_expressions"))
                            + ",\"execution_count\":" + count + "}"));
        } catch (RuntimeException failure) {
            error(routing, request, count, silent, failure.getClass().getSimpleName(), failure.getMessage());
        } finally {
            session.drainDisplays();
        }
    }

    // The shell thread alone touches the IOPub socket. The evaluator only
    // writes into a bounded per-request buffer, including during disconnects.
    private SnippetResult evaluateWithStreams(List<byte[]> routing, WireMessage request,
                                               String code, boolean history) {
        CellStreams streams = new CellStreams();
        var evaluation = evaluator.submit(() -> session.eval(code, history, interrupted::get, streams));
        try {
            while (true) {
                try {
                    SnippetResult result = evaluation.get(25, TimeUnit.MILLISECONDS);
                    publishStreams(routing, request, streams);
                    return result;
                } catch (TimeoutException pending) {
                    publishStreams(routing, request, streams);
                }
            }
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Kernel stopped while evaluating a cell", stopping);
        } catch (ExecutionException failed) {
            publishStreams(routing, request, streams);
            if (failed.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException("Cell evaluation failed", failed.getCause());
        } finally {
            if (!evaluation.isDone()) {
                interruptExecution();
                evaluation.cancel(false);
            }
        }
    }

    private void publishStreams(List<byte[]> routing, WireMessage request, CellStreams streams) {
        for (CellStreams.Chunk chunk : streams.drain()) {
            stream(routing, request, chunk.name(), chunk.text());
        }
    }

    private String expressions(com.fasterxml.jackson.databind.JsonNode expressions) {
        var results = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        if (expressions.isObject()) {
            expressions.properties().forEach(entry -> {
                var out = results.putObject(entry.getKey());
                String source = entry.getValue().asText("");
                if (source.isBlank()) {
                    expressionError(out, "Empty expression");
                    return;
                }
                var result = session.eval(source, false, interrupted::get);
                if (result.hasErrors()) {
                    expressionError(out, first(result.errors()));
                } else {
                    out.put("status", "ok");
                    out.putObject("data").put("text/plain", result.value());
                    out.putObject("metadata");
                }
            });
        }
        return results.toString();
    }

    private static void expressionError(com.fasterxml.jackson.databind.node.ObjectNode out, String detail) {
        out.put("status", "error").put("ename", "EvalError").put("evalue", detail);
        out.putArray("traceback").add(detail);
    }

    private void stream(List<byte[]> routing, WireMessage request, String name, String text) {
        if (!text.isEmpty()) {
            publish(routing, reply(request, "stream", "{\"name\":\"" + name
                    + "\",\"text\":" + WireMessage.quoteValue(text) + "}"));
        }
    }

    private void error(List<byte[]> routing, WireMessage request, int count, boolean silent,
                       String name, String detail) {
        if (WireMessage.object(request.content()).path("stop_on_error").asBoolean(true)) {
            List<byte[]> queued;
            while (running.get() && (queued = receiveRouted(shell, ZMQ.DONTWAIT)) != null) {
                pendingAtError.addLast(queued);
            }
        }
        String value = WireMessage.quoteValue(detail);
        String fields = "\"ename\":" + WireMessage.quoteValue(name) + ",\"evalue\":" + value
                + ",\"traceback\":[" + value + "]";
        if (!silent) publish(routing, reply(request, "error", "{" + fields + "}"));
        send(routing, reply(request, "execute_reply",
                "{\"status\":\"error\",\"execution_count\":" + count + "," + fields + "}"));
    }

    private void publishDisplayData(List<byte[]> routing, WireMessage request, Displayable item) {
        StringBuilder data = new StringBuilder("{");
        data.append(WireMessage.quoteValue(item.mimeType()))
                .append(':')
                .append(WireMessage.quoteValue(item.content()));
        if (item.htmlAlternative() != null) {
            data.append(",\"text/html\":").append(WireMessage.quoteValue(item.htmlAlternative()));
        }
        if (!"text/plain".equals(item.mimeType())) {
            data.append(",\"text/plain\":")
                    .append(WireMessage.quoteValue("[" + item.mimeType() + " display]"));
        }
        data.append('}');
        WireMessage displayMessage = reply(request, "display_data",
                "{\"data\":" + data + ",\"metadata\":{}}");
        publish(routing, displayMessage);
    }

    public boolean isRunning() {
        return running.get() && !closed.get();
    }

    private void publishStatus(WireMessage request, String state) {
        WireMessage status = reply(request, "status",
                "{\"execution_state\":\"" + state + "\"}");
        byte[][] statusFrames = {
                topic("status"), WireMessage.delimiter(),
                status.signature(key).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                status.header().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                status.parentHeader().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                status.metadata().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                status.content().getBytes(java.nio.charset.StandardCharsets.UTF_8)};
        sendFrames(iopub, statusFrames);
    }

    private void publish(List<byte[]> routing, WireMessage message) {
        byte[][] resultFrames = {
                topic(message.messageType()), WireMessage.delimiter(),
                message.signature(key).getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                message.header().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                message.parentHeader().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                message.metadata().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                message.content().getBytes(java.nio.charset.StandardCharsets.UTF_8)};
        sendFrames(iopub, resultFrames);
    }

    private void sendFrames(ZMQ.Socket socket, byte[][] frames) {
        synchronized (socket) {
            for (int i = 0; i < frames.length; i++) {
                socket.send(frames[i], i < frames.length - 1 ? ZMQ.SNDMORE : 0);
            }
        }
    }

    private void send(List<byte[]> routing, WireMessage message) {
        sendFrames(shell, routing, message);
    }

    private static byte[] topic(String messageType) {
        return ("kernel." + messageType).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    private static String first(List<String> values) {
        return values.isEmpty() ? "" : values.get(0);
    }

    private static String stringValue(String json, String field, String fallback) {
        return WireMessage.stringValue(json, field, fallback);
    }

    @Override
    public synchronized void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        interruptExecution();
        Thread current = Thread.currentThread();
        List<Thread> snapshot;
        synchronized (workers) {
            snapshot = new ArrayList<>(workers);
            workers.clear();
        }
        for (Thread worker : snapshot) {
            if (worker != current) {
                worker.interrupt();
            }
        }
        for (Thread worker : snapshot) {
            if (worker != current) {
                try {
                    worker.join(2_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        evaluator.shutdownNow();
        try {
            evaluator.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException stopping) {
            Thread.currentThread().interrupt();
        }
        heartbeat.close();
        shell.close();
        iopub.close();
        stdin.close();
        control.close();
        context.close();
        session.close();
    }
}
