package io.cortexj.tensor.tck;

import io.cortexj.tensor.DType;
import io.cortexj.tensor.Device;
import io.cortexj.tensor.Shape;
import io.cortexj.tensor.Tensor;
import io.cortexj.tensor.TensorBackend;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class GoldenFixtures {
    private GoldenFixtures() {
    }

    static void verify(TensorBackend backend) throws IOException {
        Set<String> ids = new HashSet<>();
        try (var stream = Objects.requireNonNull(GoldenFixtures.class.getResourceAsStream("golden-v1.tsv"));
             var reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.US_ASCII))) {
            assertTrue(reader.readLine().startsWith("id\top\tdtype\t"));
            String line;
            while ((line = reader.readLine()) != null) {
                String[] fields = line.split("\t", -1);
                assertEquals(11, fields.length, line);
                assertTrue(ids.add(fields[0]), fields[0]);
                verifyCase(backend, fields);
            }
        }
        assertEquals(41, ids.size());
    }

    private static void verifyCase(TensorBackend backend, String[] f) {
        DType dtype = DType.valueOf(f[2]);
        Shape expected = Shape.of(longs(f[8]));
        try (Tensor a = backend.create(values(f[4]), Shape.of(longs(f[3])), dtype, Device.CPU);
             Tensor b = f[5].isEmpty() ? null :
                     backend.create(values(f[6]), Shape.of(longs(f[5])), dtype, Device.CPU);
             Tensor result = switch (f[1]) {
                 case "create" -> backend.create(values(f[4]), a.shape(), dtype, Device.CPU);
                 case "zeros" -> backend.zeros(a.shape(), dtype, Device.CPU);
                 case "fill" -> backend.fill(a.shape(), Double.parseDouble(f[7]), dtype, Device.CPU);
                 case "add" -> backend.add(a, b);
                 case "mul" -> backend.mul(a, b);
                 case "matmul" -> backend.matmul(a, b);
                 case "batchMatmul" -> backend.batchMatmul(a, b);
                 case "sum" -> backend.sum(a);
                 case "mean" -> backend.mean(a);
                 case "relu" -> backend.relu(a);
                 case "sigmoid" -> backend.sigmoid(a);
                 case "tanh" -> backend.tanh(a);
                 case "gelu" -> backend.gelu(a);
                 case "softmax" -> backend.softmax(a);
                 case "logSoftmax" -> backend.logSoftmax(a);
                 case "layerNorm" -> backend.layerNorm(a, Double.parseDouble(f[7]));
                 case "gather" -> backend.gather(a, longs(f[7]));
                 case "scatter" -> backend.scatter(longs(f[7]), a, expected);
                 case "transpose" -> backend.transpose(a);
                 case "reshape" -> backend.reshape(a, expected);
                 case "slice" -> backend.slice(a, longs(f[7])[0], longs(f[7])[1]);
                 case "square" -> backend.mul(a, a);
                 case "mse" -> {
                     try (Tensor squared = backend.mul(a, a)) {
                         yield backend.mean(squared);
                     }
                 }
                 case "dot" -> {
                     try (Tensor product = backend.mul(a, b)) {
                         yield backend.sum(product);
                     }
                 }
                 case "gram" -> {
                     try (Tensor transpose = backend.transpose(a)) {
                         yield backend.matmul(a, transpose);
                     }
                 }
                 case "linearRelu" -> {
                     try (Tensor product = backend.matmul(a, b)) {
                         yield backend.relu(product);
                     }
                 }
                 default -> throw new AssertionError(f[1]);
             }) {
            assertEquals(expected, result.shape(), f[0]);
            assertEquals(dtype, result.dtype(), f[0]);
            assertArrayEquals(values(f[9]), result.toArray(), Double.parseDouble(f[10]), f[0]);
        }
    }

    private static long[] longs(String csv) {
        return Arrays.stream(csv.split(",")).mapToLong(Long::parseLong).toArray();
    }

    private static double[] values(String csv) {
        return Arrays.stream(csv.split(",")).mapToDouble(Double::parseDouble).toArray();
    }
}
