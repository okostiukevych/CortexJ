package io.cortexj.data;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/** Ordered frame identity. The v2 format is specified in ADR-040. */
public final class Fingerprint {

    private Fingerprint() {
    }

    /** Returns 64 lowercase hex digits. Recompute old frame identities from the source data. */
    public static String ofFrame(Frame frame) {
        Schema schema = frame.schema();
        StringBuilder canonical = new StringBuilder("CortexJ.Frame/v2\n");
        canonical.append(schema.size()).append(':');
        for (int i = 0; i < schema.size(); i++) {
            appendText(canonical, schema.names().get(i));
            appendText(canonical, schema.types().get(i).name());
        }
        List<List<String>> rows = frame.rows();
        if (rows.size() != frame.rowCount()) throw new IllegalArgumentException("Frame row count mismatch");
        canonical.append(rows.size()).append(':');
        for (List<String> row : rows) {
            if (row.size() != schema.size()) throw new IllegalArgumentException("Frame row width mismatch");
            for (String cell : row) {
                if (cell == null) canonical.append("-1:");
                else appendText(canonical, cell);
            }
        }
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(canonical)) {
            throw new IllegalArgumentException("Frame contains malformed Unicode");
        }
        return sha256Hex(canonical.toString());
    }

    private static void appendText(StringBuilder out, String value) {
        out.append(value.length()).append(':').append(value);
    }

    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required", e);
        }
    }
}
