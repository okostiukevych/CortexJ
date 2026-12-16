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

    private static final byte[] MAGIC = "CJCKPT01".getBytes(StandardCharsets.US_ASCII);

    private final int epoch;
    private final long step;
    private final long seed;
    private final double lastLoss;
    private final double[] weights;
    private final double[] optimizerM;
    private final double[] optimizerV;

    public TrainingCheckpoint(int epoch,
                              long step,
                              long seed,
                              double lastLoss,
                              double[] weights,
                              double[] optimizerM,
                              double[] optimizerV) {
        if (weights == null || optimizerM == null || optimizerV == null) {
            throw new IllegalArgumentException("weights and optimizer states must not be null");
        }
        if (weights.length != optimizerM.length || weights.length != optimizerV.length) {
            throw new IllegalArgumentException("weights and optimizer state lengths must match");
        }
        this.epoch = epoch;
        this.step = step;
        this.seed = seed;
        this.lastLoss = lastLoss;
        this.weights = weights.clone();
        this.optimizerM = optimizerM.clone();
        this.optimizerV = optimizerV.clone();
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

    public void save(Path file) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        try (DataOutputStream out = new DataOutputStream(
                new BufferedOutputStream(Files.newOutputStream(file)))) {
            out.write(MAGIC);
            out.writeInt(epoch);
            out.writeLong(step);
            out.writeLong(seed);
            out.writeDouble(lastLoss);
            out.writeInt(weights.length);
            for (double v : weights) {
                out.writeDouble(v);
            }
            for (double v : optimizerM) {
                out.writeDouble(v);
            }
            for (double v : optimizerV) {
                out.writeDouble(v);
            }
        }
    }

    public static TrainingCheckpoint load(Path file) throws IOException {
        try (DataInputStream in = new DataInputStream(
                new BufferedInputStream(Files.newInputStream(file)))) {
            byte[] magic = new byte[MAGIC.length];
            in.readFully(magic);
            if (!Arrays.equals(MAGIC, magic)) {
                throw new IOException("Invalid training checkpoint magic header");
            }
            int epoch = in.readInt();
            long step = in.readLong();
            long seed = in.readLong();
            double lastLoss = in.readDouble();
            int len = in.readInt();
            if (len < 0 || len > 50_000_000) {
                throw new IOException("Invalid checkpoint weight length: " + len);
            }
            double[] w = new double[len];
            double[] m = new double[len];
            double[] v = new double[len];
            for (int i = 0; i < len; i++) {
                w[i] = in.readDouble();
            }
            for (int i = 0; i < len; i++) {
                m[i] = in.readDouble();
            }
            for (int i = 0; i < len; i++) {
                v[i] = in.readDouble();
            }
            return new TrainingCheckpoint(epoch, step, seed, lastLoss, w, m, v);
        }
    }
}
