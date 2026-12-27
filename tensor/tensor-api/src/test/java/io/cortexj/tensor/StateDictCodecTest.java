package io.cortexj.tensor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class StateDictCodecTest {
    @TempDir Path dir;

    @Test
    void v1HeaderAndTruncatedPayloads() throws IOException {
        Path file = dir.resolve("v1");
        StateDictCodec.saveArrays(Map.of("a", new double[]{-0.0}), file);
        byte[] data = Files.readAllBytes(file);
        ByteBuffer expected = ByteBuffer.allocate(48);
        expected.putLong(0x434a54454e534f52L).putInt(1).putInt(1).putInt(1).put((byte) 'a')
                .putInt(3).put(new byte[]{'F', '3', '2'}).putInt(1).putLong(1).putDouble(-0.0);
        assertArrayEquals(expected.array(), data);
        for (int size = 0; size < data.length; size++) {
            reject(file, Arrays.copyOf(data, size));
        }
        reject(file, Arrays.copyOf(data, data.length + 1));
        reject(file, ByteBuffer.wrap(data.clone()).putInt(8, 2).array());
        reject(file, ByteBuffer.wrap(data.clone()).putInt(12, -1).array());
        reject(file, ByteBuffer.wrap(data.clone()).putInt(16, 16385).array());
        reject(file, ByteBuffer.wrap(data.clone()).put(20, (byte) 0xff).array());
        reject(file, ByteBuffer.wrap(data.clone()).put(25, (byte) 'X').array());
        reject(file, ByteBuffer.wrap(data.clone()).putInt(28, 33).array());
        reject(file, ByteBuffer.wrap(data.clone()).putLong(32, 0).array());
        reject(file, ByteBuffer.wrap(data.clone()).putLong(32, 100_000_000).array());
        reject(file, ByteBuffer.wrap(data.clone()).putInt(28, 2).putLong(32, Long.MAX_VALUE).putLong(40, 2).array());
        reject(file, ByteBuffer.allocate(80).put(data).put(data, 16, 32).putInt(12, 2).array());
    }

    private static void reject(Path file, byte[] data) throws IOException {
        Files.write(file, data);
        assertThrows(IOException.class, () -> StateDictCodec.loadEntries(file));
    }

    @Test
    void deterministicOrderAndFailedSavePreservesExistingFile() throws IOException {
        Path file = dir.resolve("weights");
        var arrays = new LinkedHashMap<String, double[]>();
        arrays.put("β", new double[]{0.1, -0.0});
        arrays.put("a", new double[]{Math.PI});
        StateDictCodec.saveArrays(arrays, file);
        byte[] original = Files.readAllBytes(file);
        StateDictCodec.saveArrays(arrays.reversed(), file);
        assertArrayEquals(original, Files.readAllBytes(file));
        assertArrayEquals(arrays.get("β"), StateDictCodec.loadArrays(file).get("β"));
        var item = StateDictCodec.loadEntries(file).get("a");
        assertThrows(IOException.class, () -> StateDictCodec.saveEntries(Map.of("b", item), file));
        for (String name : new String[]{"\ud800", "β".repeat(8193)}) {
            assertThrows(IOException.class, () -> StateDictCodec.saveArrays(Map.of(name, new double[]{1}), file));
        }
        assertArrayEquals(original, Files.readAllBytes(file));
    }
}
