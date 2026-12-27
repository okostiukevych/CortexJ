package io.cortexj.train;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Deterministic training checkpoint capturing model weights, optimizer moment
 * vectors, step/epoch counters, and RNG seed for exact resume (DoD §155.2/.10, #219).
 */
public final class TrainingCheckpoint {

    private static final byte[] MAGIC = "CJTENSOR".getBytes(StandardCharsets.US_ASCII);

    private static final int MAX_LENGTH = 8_000_000;
    private final MixedPrecisionPolicy.Precision requested;
    private final int epoch;
    private final long step;
    private final long seed;
    private final double lastLoss;
    private final double[] weights;
    private final double[] optimizerM;
    private final double[] optimizerV;
    private final byte[] binding;

    public TrainingCheckpoint(int epoch,
                              long step,
                              long seed,
                              double lastLoss,
                              double[] weights,
                              double[] optimizerM,
                              double[] optimizerV) {
        this(epoch, step, seed, lastLoss, weights, optimizerM, optimizerV, MixedPrecisionPolicy.Precision.F32);
    }

    public TrainingCheckpoint(int epoch, long step, long seed, double lastLoss, double[] weights,
                              double[] optimizerM, double[] optimizerV, MixedPrecisionPolicy.Precision requested) {
        this(epoch, step, seed, lastLoss, weights, optimizerM, optimizerV, requested, new byte[32]);
    }

    private TrainingCheckpoint(int epoch, long step, long seed, double lastLoss, double[] weights,
                               double[] optimizerM, double[] optimizerV, MixedPrecisionPolicy.Precision requested,
                               byte[] binding) {
        this.binding = binding.clone();
        if (epoch < 0 || step < 0 || !Double.isFinite(lastLoss) || requested == null) {
            throw new IllegalArgumentException("invalid checkpoint metadata");
        }
        this.requested = requested;
        if (weights == null || optimizerM == null || optimizerV == null) {
            throw new IllegalArgumentException("weights and optimizer states must not be null");
        }
        if (weights.length == 0 || weights.length > MAX_LENGTH || weights.length != optimizerM.length || weights.length != optimizerV.length) {
            throw new IllegalArgumentException("weights and optimizer state lengths must match");
        }
        this.epoch = epoch;
        this.step = step;
        this.seed = seed;
        this.lastLoss = lastLoss;
        this.weights = weights.clone();
        this.optimizerM = optimizerM.clone();
        this.optimizerV = optimizerV.clone();
        for (int i = 0; i < weights.length; i++) {
            if (!Double.isFinite(this.weights[i]) || !Double.isFinite(this.optimizerM[i])
                    || !Double.isFinite(this.optimizerV[i]) || this.optimizerV[i] < 0) {
                throw new IllegalArgumentException("invalid weights or moments");
            }
        }
    }

    TrainingCheckpoint bind(byte[] digest) {
        if (digest.length != 32) {
            throw new IllegalArgumentException("expected SHA-256 binding");
        }
        return new TrainingCheckpoint(epoch, step, seed, lastLoss, weights, optimizerM, optimizerV, requested, digest);
    }

    boolean matches(byte[] digest) {
        return Arrays.equals(binding, digest);
    }

    public int epoch() {
        return epoch;
    }

    public long step() {
        return step;
    }

    public long seed() {
        return seed;
    }

    public double lastLoss() {
        return lastLoss;
    }

    public double[] weights() {
        return weights.clone();
    }

    public double[] optimizerM() {
        return optimizerM.clone();
    }

    public double[] optimizerV() {
        return optimizerV.clone();
    }

    public MixedPrecisionPolicy.Precision requested() {
        return requested;
    }

    /** CJTENSOR v1 subset readable on Java 17. Long counters use two exact unsigned words. */
    public void save(Path file) throws IOException {
        Path target = file.toAbsolutePath();
        Path parent = target.getParent();
        if (parent == null) {
            throw new IOException("missing checkpoint filename");
        }
        Files.createDirectories(parent);
        Path temp = Files.createTempFile(parent, ".training-", ".tmp");
        try {
            try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                out.write(MAGIC);
                out.writeInt(1);
                out.writeInt(4);
                write(out, "adam.m", optimizerM);
                write(out, "adam.v", optimizerV);
                int code = switch (requested) {
                    case F32 -> 32;
                    case F16 -> 16;
                    case BF16 -> 116;
                };
                double[] metadata = Arrays.copyOf(new double[]{epoch, step >>> 32, step & 0xffffffffL,
                        seed >>> 32, seed & 0xffffffffL, lastLoss, code, 32}, 40);
                for (int i = 0; i < binding.length; i++) {
                    metadata[8 + i] = Byte.toUnsignedInt(binding[i]);
                }
                write(out, "training.v1", metadata);
                write(out, "weights", weights);
            }
            Files.move(temp, target, java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void write(DataOutputStream out, String name, double[] data) throws IOException {
        out.writeInt(name.length());
        out.writeBytes(name);
        out.writeInt(3);
        out.writeBytes("F64");
        out.writeInt(1);
        out.writeLong(data.length);
        for (double value : data) {
            out.writeDouble(value);
        }
    }

    private static double[] read(DataInputStream in, String name, int length) throws IOException {
        if (in.readInt() != name.length()
                || !Arrays.equals(in.readNBytes(name.length()), name.getBytes(StandardCharsets.US_ASCII))
                || in.readInt() != 3 || !Arrays.equals(in.readNBytes(3), new byte[]{'F', '6', '4'})
                || in.readInt() != 1 || in.readLong() != length) {
            throw new IOException("invalid checkpoint tensor " + name);
        }
        double[] values = new double[length];
        for (int i = 0; i < length; i++) {
            values[i] = in.readDouble();
        }
        return values;
    }

    private static long word(double value) throws IOException {
        if (!(value >= 0 && value <= 0xffffffffL && value == Math.rint(value))) {
            throw new IOException("invalid checkpoint counter");
        }
        return (long) value;
    }

    public static TrainingCheckpoint load(Path file) throws IOException {
        // Header, four rank-one F64 descriptors (23 + name length), eight counters and 32 digest bytes.
        long fixed = 16 + 4 * 23 + "adam.m".length() + "adam.v".length()
                + "training.v1".length() + "weights".length() + 40 * Double.BYTES;
        try (var channel = Files.newByteChannel(file);
             var in = new DataInputStream(new BufferedInputStream(java.nio.channels.Channels.newInputStream(channel)))) {
            long payload = channel.size() - fixed;
            if (payload <= 0 || payload % 24 != 0 || payload / 24 > MAX_LENGTH
                    || !Arrays.equals(in.readNBytes(8), MAGIC) || in.readInt() != 1 || in.readInt() != 4) {
                throw new IOException("invalid CJTENSOR training checkpoint");
            }
            int length = (int) (payload / 24);
            double[] m = read(in, "adam.m", length);
            double[] v = read(in, "adam.v", length);
            double[] meta = read(in, "training.v1", 40);
            byte[] digest = new byte[32];
            for (int i = 0; i < digest.length; i++) {
                long value = word(meta[8 + i]);
                if (value > 255) {
                    throw new IOException("invalid checkpoint binding");
                }
                digest[i] = (byte) value;
            }
            double[] w = read(in, "weights", length);
            if (in.read() != -1 || meta[7] != 32) {
                throw new IOException("unexpected data or unsupported effective precision");
            }
            var precision = switch (Math.toIntExact(word(meta[6]))) {
                case 32 -> MixedPrecisionPolicy.Precision.F32;
                case 16 -> MixedPrecisionPolicy.Precision.F16;
                case 116 -> MixedPrecisionPolicy.Precision.BF16;
                default -> throw new IOException("unknown requested precision");
            };
            return new TrainingCheckpoint(Math.toIntExact(word(meta[0])), word(meta[1]) << 32 | word(meta[2]),
                    word(meta[3]) << 32 | word(meta[4]), meta[5], w, m, v, precision, digest);
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            throw new IOException("invalid training checkpoint", invalid);
        }
    }
}
