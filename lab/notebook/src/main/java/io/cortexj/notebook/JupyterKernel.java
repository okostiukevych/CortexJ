package io.cortexj.notebook;

import io.cortexj.lab.Displayable;
import io.cortexj.lab.LabSession;
import io.cortexj.lab.SnippetResult;
import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZMQ;

import java.util.ArrayList;
import java.util.List;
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
    private final AtomicBoolean evaluating = new AtomicBoolean();
    private final AtomicInteger executionCount = new AtomicInteger(0);
    private final List<Thread> workers = new ArrayList<>();
    private final String sessionId = java.util.UUID.randomUUID().toString();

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
        this.session = session;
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
    }

    private static int bindFixed(ZMQ.Socket socket, int port) {
        socket.bind("tcp://127.0.0.1:" + port);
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
                + "\"key\":" + WireMessage.quoteValue(new String(key, java.nio.charset.StandardCharsets.US_ASCII))
                + "}";
        java.nio.file.Path file = directory.resolve("kernel.json");
        try {
            java.nio.file.attribute.FileAttribute<java.util.Set<java.nio.file.attribute.PosixFilePermission>> attrs =
                    java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                            java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            java.nio.file.Files.deleteIfExists(file);
            java.nio.file.Files.createFile(file, attrs);
        } catch (UnsupportedOperationException nonPosix) {
            // Non-POSIX filesystem (e.g., Windows); fall through to direct write.
        }
        java.nio.file.Files.writeString(file, json, java.nio.charset.StandardCharsets.UTF_8);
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
    public void start() {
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
                boolean restart = message.content().contains("\"restart\":true");
                sendFrames(control, routing, WireMessage.reply(message, "shutdown_reply",
                        "{\"status\":\"ok\",\"restart\":" + restart + "}"));
                if (!restart) {
                    close();
                }
                break;
            }
            case "interrupt_request":
                if (evaluating.get()) {
                    session.cancel();
                }
                sendFrames(control, routing, WireMessage.reply(message, "interrupt_reply",
                        "{\"status\":\"ok\"}"));
                break;
            default:
                sendFrames(control, routing, WireMessage.reply(message, "error_reply",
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

    private void shellLoop() {
        while (running.get() && !Thread.currentThread().isInterrupted()) {
            List<byte[]> frames;
            try {
                frames = receiveRouted(shell);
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
                handleShell(frames);
            } catch (Throwable e) {
                // a handler failure must not kill the shell worker
            }
        }
    }

    private static final int MAX_ROUTING_FRAMES = 16;
    private static final int MAX_EXTRA_FRAMES = 16;

    private List<byte[]> receiveRouted(ZMQ.Socket socket) {
        List<byte[]> frames = new ArrayList<>();
        byte[] routing = socket.recv();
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

    private void handleShell(List<byte[]> frames) {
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
        switch (message.messageType()) {
            case "kernel_info_request":
                send(routing, WireMessage.reply(message, "kernel_info_reply",
                        "{\"protocol_version\":\"5.3\",\"implementation\":\"cortexj\","
                                + "\"implementation_version\":\"0.1.0\","
                                + "\"language_info\":{\"name\":\"java\",\"version\":\""
                                + System.getProperty("java.version") + "\"},"
                                + "\"status\":\"ok\"}"));
                break;
            case "execute_request":
                executeAndPublish(routing, message);
                break;
            case "is_complete_request": {
                String code = stringValue(message.content(), "code", "");
                send(routing, WireMessage.reply(message, "is_complete_reply",
                        "{\"status\":\"" + completenessOf(code) + "\"}"));
                break;
            }
            case "complete_request": {
                String code = stringValue(message.content(), "code", "");
                int cursor = intValue(message.content(), "cursor_pos", code.length());
                List<String> matches = session.complete(code, cursor);
                StringBuilder matchesJson = new StringBuilder("[");
                for (int i = 0; i < matches.size(); i++) {
                    if (i > 0) {
                        matchesJson.append(',');
                    }
                    matchesJson.append(WireMessage.quoteValue(matches.get(i)));
                }
                matchesJson.append(']');
                send(routing, WireMessage.reply(message, "complete_reply",
                        "{\"matches\":" + matchesJson
                                + ",\"cursor_start\":" + cursor
                                + ",\"cursor_end\":" + cursor
                                + ",\"metadata\":{},\"status\":\"ok\"}"));
                break;
            }
            default:
                send(routing, WireMessage.reply(message, "error_reply",
                        "{\"status\":\"error\",\"ename\":\"NotImplemented\","
                                + "\"evalue\":" + WireMessage.quoteValue(message.messageType()) + "}"));
        }
    }

    private void executeAndPublish(List<byte[]> routing, WireMessage request) {
        String code = stringValue(request.content(), "code", "");
        publishStatus(request, "busy");
        int count = executionCount.incrementAndGet();
        try {
            if (code == null || code.trim().isEmpty()) {
                send(routing, WireMessage.reply(request, "execute_reply",
                        "{\"status\":\"ok\",\"execution_count\":" + count + "}"));
                return;
            }
            evaluating.set(true);
            SnippetResult result;
            try {
                result = session.eval(code);
            } finally {
                evaluating.set(false);
            }
            if (result.hasErrors()) {
                String errMsg = first(result.errors());
                WireMessage errorMsg = WireMessage.reply(request, "error",
                        "{\"ename\":\"EvalError\",\"evalue\":"
                                + WireMessage.quoteValue(errMsg) + ",\"traceback\":["
                                + WireMessage.quoteValue(errMsg) + "]}");
                publish(routing, errorMsg);
                send(routing, WireMessage.reply(request, "execute_reply",
                        "{\"status\":\"error\",\"ename\":\"EvalError\",\"evalue\":"
                                + WireMessage.quoteValue(errMsg) + ",\"execution_count\":" + count + "}"));
                return;
            }
            // Emit any queued Displayable items via display_data on iopub
            for (Displayable displayable : session.drainDisplays()) {
                publishDisplayData(routing, request, displayable);
            }
            Displayable inlineDisplay = Displayable.fromWireToken(result.value());
            if (inlineDisplay != null) {
                publishDisplayData(routing, request, inlineDisplay);
            } else {
                // execute_result on iopub
                WireMessage resultMessage = WireMessage.reply(request, "execute_result",
                        "{\"execution_count\":" + count + ",\"data\":{\"text/plain\":"
                                + WireMessage.quoteValue(result.value()) + "},\"metadata\":{}}");
                publish(routing, resultMessage);
            }
            send(routing, WireMessage.reply(request, "execute_reply",
                    "{\"status\":\"ok\",\"execution_count\":" + count + "}"));
        } catch (RuntimeException failure) {
            String ename = failure.getClass().getSimpleName();
            String evalue = failure.getMessage() == null ? "" : failure.getMessage();
            WireMessage errorMsg = WireMessage.reply(request, "error",
                    "{\"ename\":" + WireMessage.quoteValue(ename)
                            + ",\"evalue\":" + WireMessage.quoteValue(evalue)
                            + ",\"traceback\":[" + WireMessage.quoteValue(ename + ": " + evalue) + "]}");
            publish(routing, errorMsg);
            send(routing, WireMessage.reply(request, "execute_reply",
                    "{\"status\":\"error\",\"ename\":"
                            + WireMessage.quoteValue(ename)
                            + ",\"evalue\":"
                            + WireMessage.quoteValue(evalue)
                            + ",\"execution_count\":" + count + "}"));
        } finally {
            publishStatus(request, "idle");
        }
    }

    private void publishDisplayData(List<byte[]> routing, WireMessage request, Displayable item) {
        StringBuilder data = new StringBuilder("{");
        data.append(WireMessage.quoteValue(item.mimeType()))
                .append(':')
                .append(WireMessage.quoteValue(item.content()));
        if (!"text/plain".equals(item.mimeType())) {
            data.append(",\"text/plain\":")
                    .append(WireMessage.quoteValue("[" + item.mimeType() + " display]"));
        }
        data.append('}');
        WireMessage displayMessage = WireMessage.reply(request, "display_data",
                "{\"data\":" + data + ",\"metadata\":{}}");
        publish(routing, displayMessage);
    }

    public boolean isRunning() {
        return running.get() && !closed.get();
    }

    private void publishStatus(WireMessage request, String state) {
        WireMessage status = WireMessage.reply(request, "status",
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

    private static int intValue(String json, String field, int fallback) {
        if (json == null || field == null) {
            return fallback;
        }
        int at = json.indexOf("\"" + field + "\"");
        if (at < 0) {
            return fallback;
        }
        int colon = json.indexOf(':', at + field.length() + 2);
        if (colon < 0) {
            return fallback;
        }
        int i = colon + 1;
        while (i < json.length() && Character.isWhitespace(json.charAt(i))) {
            i++;
        }
        int start = i;
        if (i < json.length() && json.charAt(i) == '-') {
            i++;
        }
        while (i < json.length() && Character.isDigit(json.charAt(i))) {
            i++;
        }
        if (i == start) {
            return fallback;
        }
        try {
            return Integer.parseInt(json.substring(start, i));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        running.set(false);
        if (evaluating.get()) {
            session.cancel();
        }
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
        heartbeat.close();
        shell.close();
        iopub.close();
        stdin.close();
        control.close();
        context.close();
        session.close();
    }
}
