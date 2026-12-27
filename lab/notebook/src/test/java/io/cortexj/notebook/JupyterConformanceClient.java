package io.cortexj.notebook;

import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZMQ;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * External Jupyter wire-protocol v5.3 client harness (#204).
 *
 * <p>Speaks real ZeroMQ + HMAC-SHA256 over heartbeat, shell, iopub, and
 * control channels independently of {@link JupyterKernel} internals. Uses
 * non-blocking {@link ZMQ#DONTWAIT} polling rather than dynamic
 * {@code setReceiveTimeOut} to avoid JeroMQ 0.6.0 Windows selector stalls.</p>
 */
final class JupyterConformanceClient implements AutoCloseable {

    private static final long DEFAULT_TIMEOUT_MS = 15_000L;

    private final byte[] key;
    private final ZContext ctx;
    private final ZMQ.Socket heartbeat;
    private final ZMQ.Socket shell;
    private final ZMQ.Socket iopub;
    private final ZMQ.Socket control;

    JupyterConformanceClient(JupyterKernel kernel, byte[] key) throws InterruptedException {
        this.key = Arrays.copyOf(key, key.length);
        this.ctx = new ZContext();
        this.ctx.setLinger(0);
        this.heartbeat = ctx.createSocket(SocketType.REQ);
        this.shell = ctx.createSocket(SocketType.DEALER);
        this.iopub = ctx.createSocket(SocketType.SUB);
        this.control = ctx.createSocket(SocketType.DEALER);

        for (ZMQ.Socket s : new ZMQ.Socket[]{heartbeat, shell, iopub, control}) {
            s.setLinger(0);
            s.setSendTimeOut(3_000);
        }
        this.heartbeat.connect("tcp://127.0.0.1:" + kernel.heartbeatPort());
        this.shell.connect("tcp://127.0.0.1:" + kernel.shellPort());
        this.iopub.connect("tcp://127.0.0.1:" + kernel.iopubPort());
        this.iopub.subscribe("kernel.".getBytes(StandardCharsets.US_ASCII));
        this.control.connect("tcp://127.0.0.1:" + kernel.controlPort());
        // Allow PUB/SUB slow-joiner subscription propagation
        Thread.sleep(250);
    }

    byte[] pingHeartbeat(byte[] payload) {
        heartbeat.send(payload);
        return recvWithTimeout(heartbeat, DEFAULT_TIMEOUT_MS);
    }

    WireMessage sendShell(String msgType, String contentJson) {
        submitShell(msgType, contentJson);
        return receiveAndVerify(shell, DEFAULT_TIMEOUT_MS);
    }

    void submitShell(String msgType, String contentJson) {
        WireMessage req = WireMessage.reply(null, msgType, contentJson);
        sendSigned(shell, req, sign(req));
    }

    void sendShellWithSignature(WireMessage req, String rawSignature) {
        sendSigned(shell, req, rawSignature);
    }

    WireMessage receiveShellWithTimeout(int timeoutMs) {
        return receiveAndVerify(shell, timeoutMs);
    }

    WireMessage sendControl(String msgType, String contentJson) {
        WireMessage req = WireMessage.reply(null, msgType, contentJson);
        sendSigned(control, req, sign(req));
        return receiveAndVerify(control, DEFAULT_TIMEOUT_MS);
    }

    List<WireMessage> drainIopub(int maxMessages, int perRecvTimeoutMs) {
        List<WireMessage> received = new ArrayList<>();
        for (int i = 0; i < maxMessages; i++) {
            WireMessage msg = receiveAndVerify(iopub, perRecvTimeoutMs);
            if (msg == null) {
                break;
            }
            received.add(msg);
        }
        return received;
    }

    // Independent client calculation checks the exact four JSON frames in protocol order.
    private String sign(WireMessage message) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            for (String part : List.of(message.header(), message.parentHeader(), message.metadata(), message.content())) {
                mac.update(part.getBytes(StandardCharsets.UTF_8));
            }
            return java.util.HexFormat.of().formatHex(mac.doFinal());
        } catch (java.security.GeneralSecurityException failure) {
            throw new AssertionError(failure);
        }
    }

    private void sendSigned(ZMQ.Socket socket, WireMessage message, String signature) {
        socket.send(new byte[0], ZMQ.SNDMORE);
        socket.send(WireMessage.delimiter(), ZMQ.SNDMORE);
        socket.send(signature.getBytes(StandardCharsets.US_ASCII), ZMQ.SNDMORE);
        socket.send(message.header().getBytes(StandardCharsets.UTF_8), ZMQ.SNDMORE);
        socket.send(message.parentHeader().getBytes(StandardCharsets.UTF_8), ZMQ.SNDMORE);
        socket.send(message.metadata().getBytes(StandardCharsets.UTF_8), ZMQ.SNDMORE);
        socket.send(message.content().getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] recvWithTimeout(ZMQ.Socket socket, long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1L, timeoutMs));
        while (true) {
            byte[] data = socket.recv(ZMQ.DONTWAIT);
            if (data != null) {
                return data;
            }
            if (System.nanoTime() >= deadline) {
                return null;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    private WireMessage receiveAndVerify(ZMQ.Socket socket, long timeoutMs) {
        List<byte[]> frames = new ArrayList<>();
        byte[] first = recvWithTimeout(socket, timeoutMs);
        if (first == null) {
            return null;
        }
        frames.add(first);
        while (socket.hasReceiveMore()) {
            byte[] next = recvWithTimeout(socket, DEFAULT_TIMEOUT_MS);
            if (next == null) {
                return null;
            }
            frames.add(next);
        }
        int delim = -1;
        for (int i = 0; i < frames.size(); i++) {
            if (Arrays.equals(frames.get(i), WireMessage.delimiter())) {
                delim = i;
                break;
            }
        }
        if (delim < 0 || frames.size() < delim + 6) {
            return null;
        }
        String sig = new String(frames.get(delim + 1), StandardCharsets.US_ASCII);
        WireMessage msg = new WireMessage(
                new String(frames.get(delim + 2), StandardCharsets.UTF_8),
                new String(frames.get(delim + 3), StandardCharsets.UTF_8),
                new String(frames.get(delim + 4), StandardCharsets.UTF_8),
                new String(frames.get(delim + 5), StandardCharsets.UTF_8),
                List.of());
        if (!sign(msg).equals(sig)) {
            throw new AssertionError("Invalid HMAC-SHA256 signature on " + msg.messageType());
        }
        return msg;
    }

    @Override
    public void close() {
        heartbeat.close();
        shell.close();
        iopub.close();
        control.close();
        ctx.close();
    }
}
