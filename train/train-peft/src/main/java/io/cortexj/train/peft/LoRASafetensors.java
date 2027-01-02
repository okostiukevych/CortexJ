package io.cortexj.train.peft;

import java.io.IOException;
import java.io.OutputStream;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Safetensors container (ADR-022): 8-byte little-endian header length,
 * a UTF-8 JSON header mapping tensor names to dtype/shape/offsets, then
 * raw F32 tensor data. Standard adapter naming: {@code adapter.A} /
 * {@code adapter.B}; module name and alpha ride the canonical
 * {@code __metadata__} object. Pure Java, no Python.
 */
public final class LoRASafetensors {

    public static final String TENSOR_A = "adapter.A";
    public static final String TENSOR_B = "adapter.B";

    private static final ObjectMapper JSON = new ObjectMapper();

    private LoRASafetensors() {
    }

    /** Publish the trained factors separately from the optimizer checkpoint. */
    public static io.cortexj.provenance.ProvenanceManifest exportRankOne(
            io.cortexj.train.TrainingResult result, Path directory) throws IOException {
        var source = result.manifest().orElseThrow();
        io.cortexj.train.TrainingContracts.requireManifest(source);
        Path checkpoint = Path.of(result.artifactPath());
        String digest = io.cortexj.train.TrainingContracts.sha256(checkpoint);
        if (!"rank-one-v1".equals(source.parameters().get("adapterMode"))
                || !digest.equals(source.checksums().get("adapter.cjtensor"))) {
            throw new IOException("Expected the original rank-one checkpoint");
        }
        double[] weights = io.cortexj.train.TrainingCheckpoint.load(checkpoint).weights();
        if (weights.length != 2 || !Float.isFinite((float) weights[0]) || !Float.isFinite((float) weights[1])) {
            throw new IOException("Expected two finite F32 factors");
        }
        var config = new LoRAConfig(1, 1, 0.0, List.of("projection"));
        var adapter = new LoRAAdapter("projection", 1, 1, config,
                new float[][]{{(float) weights[0]}}, new float[][]{{(float) weights[1]}});
        Files.createDirectories(directory);
        Path target = directory.resolve("adapter_model.safetensors");
        write(adapter, target, Map.of("revision", source.model().revision(), "checkpoint", digest));
        var manifest = io.cortexj.provenance.ProvenanceManifest.builder().model(source.model())
                .producer("cortexj-train-peft").datasetFingerprint(source.datasetFingerprint())
                .jdk(source.jdk()).osArch(source.osArch()).backend(source.backend()).hardware(source.hardware())
                .parentArtifact("sha256:" + digest);
        source.parameters().forEach(manifest::parameter);
        source.seeds().forEach(manifest::seed);
        source.parentArtifacts().forEach(manifest::parentArtifact);
        for (String file : List.of("adapter_model.safetensors", "adapter_config.json")) {
            manifest.checksum(file, "sha256:" + io.cortexj.train.TrainingContracts.sha256(directory.resolve(file)));
        }
        return manifest.build();
    }

    public static void write(LoRAAdapter adapter, Path file, java.util.Map<String, String> metadata)
            throws IOException {
        float[][] a = adapter.matrixA();
        float[][] b = adapter.matrixB();
        long aBytes = (long) a.length * (a.length > 0 ? a[0].length : 0) * 4;
        long bBytes = (long) b.length * (b.length > 0 ? b[0].length : 0) * 4;
        var info = new java.util.LinkedHashMap<String, String>();
        info.put("targetModules", adapter.moduleName());
        info.put("alpha", Integer.toString(adapter.config().alpha()));
        info.put("config", JSON.writeValueAsString(config(adapter.config())));
        if (metadata != null) {
            new java.util.TreeMap<>(metadata).forEach((key, value) -> info.put("__metadata__." + key, value));
        }
        var header = new java.util.LinkedHashMap<String, Object>();
        header.put(TENSOR_A, descriptor(a, 0, aBytes));
        header.put(TENSOR_B, descriptor(b, aBytes, aBytes + bBytes));
        header.put("__metadata__", info);
        byte[] headerBytes = JSON.writeValueAsBytes(header);
        int padding = (8 - (headerBytes.length % 8)) % 8;
        byte[] padded = new byte[headerBytes.length + padding];
        System.arraycopy(headerBytes, 0, padded, 0, headerBytes.length);
        for (int i = headerBytes.length; i < padded.length; i++) {
            padded[i] = ' ';
        }

        try (OutputStream output = Files.newOutputStream(file)) {
            byte[] lengthBytes = new byte[8];
            long length = padded.length;
            for (int i = 0; i < 8; i++) {
                lengthBytes[i] = (byte) ((length >>> (8 * i)) & 0xFF);
            }
            output.write(lengthBytes);
            output.write(padded);
            writeTensor(output, a);
            writeTensor(output, b);
        }
        if (file.endsWith("adapter_model.safetensors")) {
            writeConfig(adapter.config(), file.resolveSibling("adapter_config.json"));
        }
    }

    private static Map<String, Object> descriptor(float[][] matrix, long start, long end) {
        var values = new java.util.LinkedHashMap<String, Object>();
        values.put("dtype", "F32");
        values.put("shape", List.of(matrix.length, matrix[0].length));
        values.put("data_offsets", List.of(start, end));
        return values;
    }

    private static Map<String, Object> config(LoRAConfig config) {
        var values = new java.util.LinkedHashMap<String, Object>();
        values.put("peft_type", "LORA");
        values.put("r", config.rank());
        values.put("lora_alpha", config.alpha());
        values.put("lora_dropout", config.dropout());
        values.put("target_modules", config.targetModules());
        return values;
    }

    public static void writeConfig(LoRAConfig config, Path file) throws IOException {
        Files.write(file, JSON.writeValueAsBytes(config(config)));
    }

    public static LoRAAdapter read(Path file) throws IOException {
        byte[] all = Files.readAllBytes(file);
        if (all.length < 8) {
            throw new IOException("safetensors file is too short: " + file);
        }
        long headerLength = 0;
        for (int i = 0; i < 8; i++) {
            headerLength |= (long) (all[i] & 0xFF) << (8 * i);
        }
        if (headerLength < 2 || headerLength > 100_000_000L || headerLength > all.length - 8) {
            throw new IOException("safetensors header length is invalid: " + headerLength);
        }
        var header = JSON.readTree(all, 8, (int) headerLength);
        var a = header.path(TENSOR_A);
        var b = header.path(TENSOR_B);
        int rank = dimension(a, 0);
        int input = dimension(a, 1);
        int output = dimension(b, 0);
        long aEnd = (long) rank * input * 4;
        long bEnd = aEnd + (long) output * rank * 4;
        if (rank != dimension(b, 1) || aEnd <= 0 || aEnd > all.length || bEnd != all.length - 8 - headerLength
                || !validOffsets(a, 0, aEnd) || !validOffsets(b, aEnd, bEnd)) {
            throw new IOException("Invalid adapter tensors or offsets");
        }
        var info = header.path("__metadata__");
        String module = info.path("targetModules").asText("adapter");
        try {
            int alpha = Integer.parseInt(info.path("alpha").asText(Integer.toString(rank)));
            LoRAConfig config = new LoRAConfig(rank, alpha, 0.0, List.of(module));
            if (info.has("config")) {
                var stored = JSON.readTree(info.path("config").asText());
                List<String> targets = new java.util.ArrayList<>();
                for (var target : stored.path("target_modules")) {
                    targets.add(target.textValue());
                }
                config = new LoRAConfig(rank, alpha, stored.path("lora_dropout").asDouble(Double.NaN), targets);
                if (!stored.equals(JSON.valueToTree(config(config)))) {
                    throw new IOException("Adapter configuration disagrees with the matrices");
                }
                if (file.endsWith("adapter_model.safetensors")
                        && !stored.equals(JSON.readTree(Files.readAllBytes(file.resolveSibling("adapter_config.json"))))) {
                    throw new IOException("Adapter sidecar disagrees with embedded configuration");
                }
            }
            long start = 8 + headerLength;
            return new LoRAAdapter(module, input, output, config, readTensor(all, start, rank, input),
                    readTensor(all, start + aEnd, output, rank));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid adapter configuration or factors", invalid);
        }
    }

    private static int dimension(com.fasterxml.jackson.databind.JsonNode tensor, int index) throws IOException {
        var shape = tensor.path("shape");
        var value = shape.path(index);
        if (!"F32".equals(tensor.path("dtype").asText()) || shape.size() != 2
                || !value.isInt() || value.intValue() <= 0) {
            throw new IOException("Expected F32 2D adapter tensors");
        }
        return value.intValue();
    }

    private static boolean validOffsets(com.fasterxml.jackson.databind.JsonNode tensor, long start, long end) {
        var offsets = tensor.path("data_offsets");
        return offsets.size() == 2 && offsets.path(0).isIntegralNumber() && offsets.path(1).isIntegralNumber()
                && offsets.path(0).canConvertToLong() && offsets.path(1).canConvertToLong()
                && offsets.path(0).longValue() == start && offsets.path(1).longValue() == end;
    }

    private static void writeTensor(OutputStream output, float[][] matrix) throws IOException {
        for (float[] row : matrix) {
            for (float value : row) {
                int bits = Float.floatToIntBits(value);
                output.write(bits & 0xFF);
                output.write((bits >>> 8) & 0xFF);
                output.write((bits >>> 16) & 0xFF);
                output.write((bits >>> 24) & 0xFF);
            }
        }
    }

    private static float[][] readTensor(byte[] all, long offset, long rowsLong, long colsLong) throws IOException {
        if (rowsLong <= 0 || colsLong <= 0 || rowsLong > Integer.MAX_VALUE || colsLong > Integer.MAX_VALUE) {
            throw new IOException("invalid safetensors tensor shape: [" + rowsLong + ", " + colsLong + "]");
        }
        long byteLen;
        long end;
        try {
            long elems = Math.multiplyExact(rowsLong, colsLong);
            byteLen = Math.multiplyExact(elems, 4L);
            end = Math.addExact(offset, byteLen);
        } catch (ArithmeticException overflow) {
            throw new IOException("safetensors tensor byte size overflows", overflow);
        }
        if (offset < 0 || end > all.length) {
            throw new IOException("safetensors data offsets exceed the file size");
        }
        int rows = (int) rowsLong;
        int columns = (int) colsLong;
        float[][] matrix = new float[rows][columns];
        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < columns; c++) {
                int pos = (int) (offset + ((long) r * columns + c) * 4L);
                int bits = (all[pos] & 0xFF)
                        | ((all[pos + 1] & 0xFF) << 8)
                        | ((all[pos + 2] & 0xFF) << 16)
                        | ((all[pos + 3] & 0xFF) << 24);
                matrix[r][c] = Float.intBitsToFloat(bits);
            }
        }
        return matrix;
    }
}
