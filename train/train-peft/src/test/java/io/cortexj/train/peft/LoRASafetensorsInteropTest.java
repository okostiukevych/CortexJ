package io.cortexj.train.peft;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Interoperability contract: the container is standard safetensors, but
 * foreign adapter naming (HuggingFace PEFT style) fails typed with a
 * clear message, never silent misinterpretation.
 */
class LoRASafetensorsInteropTest {

    @Test
    void pytorchFactorsMergeAndReexportWithoutRenaming() throws Exception {
        Path file = Path.of(getClass().getResource("/interop/pytorch.safetensors").toURI());
        LoRAAdapter adapter = LoRASafetensors.read(file);
        assertEquals("v_proj", adapter.moduleName());
        assertEquals(2, adapter.config().rank());
        assertEquals(4, adapter.config().alpha());
        float[][] expected = {{2, 0, 9}, {-2, 5, 1}, {4, -8, 2}, {0, -2, -4}};
        float[][] merged = adapter.merge(new float[4][3]);
        for (int row = 0; row < expected.length; row++) {
            assertArrayEquals(expected[row], merged[row]);
        }
        Path export = Files.createDirectories(Path.of("target", "interop")).resolve("adapter_model.safetensors");
        LoRASafetensors.write(adapter, export, java.util.Map.of());
        assertEquals(adapter.moduleName(), LoRASafetensors.read(export).moduleName());
    }

    @Test
    void nonFiniteFactorsCannotReachTheMergedModel(@org.junit.jupiter.api.io.TempDir Path dir)
            throws Exception {
        Path file = dir.resolve("bad.safetensors");
        writeCanonical(file, LoRASafetensors.TENSOR_A, LoRASafetensors.TENSOR_B);
        byte[] bytes = Files.readAllBytes(file);
        java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .putFloat(bytes.length - Float.BYTES, Float.NaN);
        Files.write(file, bytes);
        assertThrows(IOException.class, () -> LoRASafetensors.read(file));
        LoRAConfig config = new LoRAConfig(2, 4, 0, java.util.List.of("v_proj"));
        assertThrows(IllegalArgumentException.class, () -> new LoRAAdapter("v_proj", 1, 1,
                config, new float[][]{{1}, {Float.POSITIVE_INFINITY}}, new float[][]{{1, 2}}));
        assertThrows(IllegalArgumentException.class, () -> new LoRAAdapter("v_proj", 1, 1,
                config, new float[][]{{1}, {}}, new float[][]{{1, 2}}));
    }

    @Test
    void foreignNamingFailsTyped() throws Exception {
        Path foreign = Files.createTempFile("foreign-adapter", ".safetensors");
        try {
            writeCanonical(foreign,
                    "base_model.model.q_proj.lora_A.weight",
                    "base_model.model.q_proj.lora_B.weight");
            IOException failure = assertThrows(IOException.class,
                    () -> LoRASafetensors.read(foreign));
            assertTrue(failure.getMessage().contains("adapter tensors"),
                    failure.getMessage());
        } finally {
            Files.deleteIfExists(foreign);
        }
    }

    @Test
    void corruptedContainerFailsTyped() throws Exception {
        Path corrupt = Files.createTempFile("corrupt-adapter", ".safetensors");
        try {
            Files.write(corrupt, new byte[]{1, 2, 3});
            assertThrows(IOException.class, () -> LoRASafetensors.read(corrupt));
        } finally {
            Files.deleteIfExists(corrupt);
        }
    }

    @Test
    void offsetsBeyondFileSizeFailTyped(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        Path file = dir.resolve("invalid.safetensors");
        writeCanonical(file, LoRASafetensors.TENSOR_A, LoRASafetensors.TENSOR_B);
        byte[] data = Files.readAllBytes(file);
        Files.write(file, java.util.Arrays.copyOf(data, data.length - 1));
        assertThrows(IOException.class, () -> LoRASafetensors.read(file));

        // The low 64 bits of this oversized JSON integer are zero.
        // A narrowing longValue() alone would accept it as the first offset.
        writeCanonical(file, LoRASafetensors.TENSOR_A, LoRASafetensors.TENSOR_B, "18446744073709551616");
        assertThrows(IOException.class, () -> LoRASafetensors.read(file));
    }

    /**
     * Writes a canonical safetensors container (what a foreign producer
     * would emit) with the given tensor names and a 2x2/3x2 shape.
     */
    private static void writeCanonical(Path file, String nameA, String nameB) throws Exception {
        writeCanonical(file, nameA, nameB, "0");
    }

    private static void writeCanonical(Path file, String nameA, String nameB, String firstOffset) throws Exception {
        String header = "{"
                + "\"" + nameA + "\":{\"dtype\":\"F32\",\"shape\":[2,2],\"data_offsets\":[" + firstOffset + ",16]},"
                + "\"" + nameB + "\":{\"dtype\":\"F32\",\"shape\":[3,2],\"data_offsets\":[16,40]}"
                + "}";
        byte[] headerBytes = header.getBytes(StandardCharsets.UTF_8);
        int padding = (8 - (headerBytes.length % 8)) % 8;
        try (var out = Files.newOutputStream(file)) {
            long length = headerBytes.length + padding;
            for (int i = 0; i < 8; i++) {
                out.write((byte) ((length >>> (8 * i)) & 0xFF));
            }
            out.write(headerBytes);
            for (int i = 0; i < padding; i++) {
                out.write(' ');
            }
            // A is 2x2 (16 bytes), B is 3x2 (24 bytes): 40 data bytes
            for (int i = 0; i < 5; i++) {
                for (int c = 0; c < 2; c++) {
                    int bits = Float.floatToIntBits(i + c * 0.5f);
                    out.write(bits & 0xFF);
                    out.write((bits >>> 8) & 0xFF);
                    out.write((bits >>> 16) & 0xFF);
                    out.write((bits >>> 24) & 0xFF);
                }
            }
        }
        assertEquals(8 + headerBytes.length + padding + 40, Files.size(file));
    }
}
