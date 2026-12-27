package io.cortexj.examples.northstar;

import io.cortexj.inference.EmbeddingRequest;
import io.cortexj.inference.EmbeddingResponse;
import io.cortexj.runtime.onnx.OnnxRuntimeProvider;
import io.cortexj.spi.runtime.ModelRuntime;
import io.cortexj.spi.runtime.RuntimeModel;
import io.cortexj.spi.runtime.RuntimeModelRequest;
import io.cortexj.spi.runtime.RuntimeOpenRequest;
import io.cortexj.tck.RuntimeProviderContract;
import io.cortexj.train.TrainingContracts;
import io.cortexj.train.peft.LoRASafetensors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ResumedDeploymentTest {
    @Test
    void resumedArtifactDrivesRuntime(@TempDir Path root) throws Exception {
        Path resumed = root.resolve("resumed");
        Path control = root.resolve("control");
        var restored = NorthStarDemo.run(resumed, true);
        var uninterrupted = NorthStarDemo.run(control, false);
        assertEquals(uninterrupted.checksums(), restored.checksums());
        assertEquals(2, restored.parentArtifacts().size());
        TrainingContracts.verifyArtifacts(restored, resumed);
        Path file = resumed.resolve("adapter_model.safetensors");
        String lock = Files.readString(resumed.resolve("model.lockfile"));
        assertTrue(lock.contains("revision=" + restored.model().revision()));
        assertTrue(lock.contains("adapter_model.safetensors=sha256:" + TrainingContracts.sha256(file)));

        float trained = mergedWeight(file);
        float expected = mergedWeight(control.resolve("adapter_model.safetensors"));
        assertNotEquals(1.0f, trained);
        float[] base = embed(model(root.resolve("base.onnx"), 1.0f), "hello world");
        float[] output = embed(model(root.resolve("resumed.onnx"), trained), "hello world");
        assertArrayEquals(embed(model(root.resolve("control.onnx"), expected), "hello world"), output);
        assertTrue(base.length > 0);
        assertNotEquals(0f, base[0]);
        assertEquals(base[0] * trained, output[0], 1e-5f);
        assertNotEquals(base[0], output[0]);

        Files.write(file, new byte[]{0}, java.nio.file.StandardOpenOption.APPEND);
        assertThrows(java.io.IOException.class, () -> TrainingContracts.verifyArtifacts(restored, resumed));
    }

    private static float mergedWeight(Path file) throws Exception {
        var adapter = LoRASafetensors.read(file);
        assertEquals("projection", adapter.moduleName());
        return adapter.merge(new float[][]{{1}})[0][0];
    }

    // Build the minimal ONNX graph Cast(input_ids) * merged_weight using the Runtime TCK wire format.
    private static Path model(Path path, float weight) throws Exception {
        var graph = new ByteArrayOutputStream();
        writeFieldMessage(graph, 1, castNode("input_ids", "features"));
        var mul = new ByteArrayOutputStream();
        writeFieldString(mul, 1, "features");
        writeFieldString(mul, 1, "weight");
        writeFieldString(mul, 2, "embeddings");
        writeFieldString(mul, 4, "Mul");
        writeFieldMessage(graph, 1, mul.toByteArray());
        writeFieldString(graph, 2, "rating-projection");
        var tensor = new ByteArrayOutputStream();
        writeFieldVarint(tensor, 2, 1);
        writeFieldString(tensor, 8, "weight");
        writeFieldMessage(tensor, 9, java.nio.ByteBuffer.allocate(4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).putFloat(weight).array());
        writeFieldMessage(graph, 5, tensor.toByteArray());
        writeFieldMessage(graph, 11, tensorValueInfo("input_ids", 7, true));
        writeFieldMessage(graph, 12, tensorValueInfo("embeddings", 1, false));
        var model = new ByteArrayOutputStream();
        writeFieldVarint(model, 1, 8);
        writeFieldMessage(model, 7, graph.toByteArray());
        writeFieldMessage(model, 8, onnxDomainOpset());
        return Files.write(path, model.toByteArray());
    }

    private static float[] embed(Path modelPath, String text) {
        OnnxRuntimeProvider provider = new OnnxRuntimeProvider();
        ModelRuntime runtime = provider.open(new RuntimeOpenRequest(
                io.cortexj.model.ModelDescriptor.builder("tck/onnx-aux").build(),
                null, modelPath, io.cortexj.runtime.DeviceType.CPU,
                java.util.Collections.<String, Object>emptyMap(),
                java.util.Collections.<String, String>emptyMap(),
                RuntimeProviderContract.testEnvironment(),
                RuntimeProviderContract.testHardware(false), null, null));
        try {
            RuntimeModel loaded = runtime.load(new RuntimeModelRequest(
                    io.cortexj.model.ModelDescriptor.builder("tck/onnx-aux").build(),
                    null, modelPath, io.cortexj.runtime.DeviceType.CPU,
                    java.util.Collections.<String, Object>emptyMap()));
            try {
                EmbeddingResponse response = ((io.cortexj.inference.EmbeddingCapability) loaded)
                        .embed(EmbeddingRequest.text(text));
                return response.singleVector();
            } finally {
                loaded.close();
            }
        } finally {
            runtime.close();
        }
    }
    private static byte[] castNode(String input, String output) {
        ByteArrayOutputStream attribute = new ByteArrayOutputStream();
        writeFieldString(attribute, 1, "to");
        writeFieldVarint(attribute, 3, 1L);
        writeFieldVarint(attribute, 20, 2L);
        ByteArrayOutputStream node = new ByteArrayOutputStream();
        writeFieldString(node, 1, input);
        writeFieldString(node, 2, output);
        writeFieldString(node, 4, "Cast");
        writeFieldMessage(node, 5, attribute.toByteArray());
        return node.toByteArray();
    }

    private static byte[] tensorValueInfo(String name, long elemType, boolean fixedBatchDim) {
        ByteArrayOutputStream shape = new ByteArrayOutputStream();
        writeFieldMessage(shape, 1,
                fixedBatchDim ? dimensionValue(1L) : dimensionParam("batch"));
        writeFieldMessage(shape, 1, dimensionParam("seq"));
        ByteArrayOutputStream tensor = new ByteArrayOutputStream();
        writeFieldVarint(tensor, 1, elemType);
        writeFieldMessage(tensor, 2, shape.toByteArray());
        ByteArrayOutputStream type = new ByteArrayOutputStream();
        writeFieldMessage(type, 1, tensor.toByteArray());
        ByteArrayOutputStream valueInfo = new ByteArrayOutputStream();
        writeFieldString(valueInfo, 1, name);
        writeFieldMessage(valueInfo, 2, type.toByteArray());
        return valueInfo.toByteArray();
    }

    private static byte[] dimensionValue(long value) {
        ByteArrayOutputStream dimension = new ByteArrayOutputStream();
        writeFieldVarint(dimension, 1, value);
        return dimension.toByteArray();
    }

    private static byte[] dimensionParam(String param) {
        ByteArrayOutputStream dimension = new ByteArrayOutputStream();
        writeFieldString(dimension, 2, param);
        return dimension.toByteArray();
    }

    private static byte[] onnxDomainOpset() {
        ByteArrayOutputStream opset = new ByteArrayOutputStream();
        writeFieldVarint(opset, 2, 17L);
        return opset.toByteArray();
    }

    private static void writeFieldMessage(ByteArrayOutputStream out, int field, byte[] payload) {
        writeTag(out, field, 2);
        writeVarint(out, payload.length);
        out.write(payload, 0, payload.length);
    }

    private static void writeFieldVarint(ByteArrayOutputStream out, int field, long value) {
        writeTag(out, field, 0);
        writeVarint(out, value);
    }

    private static void writeFieldString(ByteArrayOutputStream out, int field, String value) {
        byte[] payload = value.getBytes(StandardCharsets.UTF_8);
        writeTag(out, field, 2);
        writeVarint(out, payload.length);
        out.write(payload, 0, payload.length);
    }

    private static void writeTag(ByteArrayOutputStream out, int field, int wireType) {
        writeVarint(out, tag(field, wireType));
    }

    private static int tag(int field, int wireType) {
        return (field << 3) | wireType;
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long remaining = value;
        while (true) {
            int byte7 = (int) (remaining & 0x7F);
            remaining >>>= 7;
            if (remaining == 0) {
                out.write(byte7);
                break;
            }
            out.write(byte7 | 0x80);
        }
    }
}
