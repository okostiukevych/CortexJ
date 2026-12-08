package io.cortexj.convert.gguf;

import io.cortexj.convert.gguf.internal.Float16;
import io.cortexj.convert.gguf.internal.GgufBinaryReader;
import io.cortexj.convert.gguf.internal.GgufBinaryWriter;
import io.cortexj.convert.gguf.internal.GgufDocument;
import io.cortexj.spi.conversion.ConversionRequest;
import io.cortexj.spi.conversion.ConversionResult;
import io.cortexj.spi.conversion.ConversionSupport;
import io.cortexj.spi.conversion.ConverterId;
import io.cortexj.spi.conversion.ModelConverter;
import io.cortexj.model.ArtifactFormat;
import io.cortexj.model.ModelArtifact;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Deterministic GGUF float-width converter:
 * F32 tensors -> F16 (MEMORY_FIRST) and F16 tensors -> F32, everything else
 * passed through byte-for-byte. Original artifacts are never modified.
 */
public final class GgufFloatConverter implements ModelConverter {

    public static final String ID = "gguf-float";

    private static final int GGUF_MAGIC = 0x46554747;

    public enum Direction {
        TO_F16("f16"),
        TO_F32("f32");

        public final String label;

        Direction(String label) {
            this.label = label;
        }
    }

    @Override
    public ConverterId id() {
        return ConverterId.of(ID);
    }

    @Override
    public ConversionSupport evaluate(ConversionRequest request) {
        if (request.sourceArtifact().format() != ArtifactFormat.GGUF
                || request.targetFormat() != ArtifactFormat.GGUF) {
            return ConversionSupport.unsupported(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "gguf-float converts GGUF to GGUF only");
        }
        String quantization = request.targetQuantization();
        if (quantization != null && !quantization.isEmpty()
                && !Direction.TO_F16.label.equals(quantization)
                && !Direction.TO_F32.label.equals(quantization)) {
            return ConversionSupport.unsupported(
                    io.cortexj.planner.ReasonCode.FORMAT_UNSUPPORTED,
                    "gguf-float only produces f16 or f32 targets, not '" + quantization + "'");
        }
        if (request.sourcePath() == null || !Files.isRegularFile(request.sourcePath())) {
            return ConversionSupport.unsupported(
                    io.cortexj.planner.ReasonCode.ARTIFACT_NOT_FOUND,
                    "conversion requires a local source file (pull the model first)");
        }
        return ConversionSupport.supported();
    }

    @Override
    public ConversionResult convert(ConversionRequest request) {
        Direction direction = Direction.TO_F32.label.equals(request.targetQuantization())
                ? Direction.TO_F32
                : Direction.TO_F16;
        Path source = request.sourcePath();
        Path temp = null;
        boolean moved = false;
        try {
            GgufDocument document = GgufDocument.read(source);
            long f32Tensors = 0;
            long f16Tensors = 0;
            for (GgufDocument.TensorInfo tensor : document.tensors) {
                if (tensor.type == GgufDocument.TENSOR_F32) {
                    f32Tensors++;
                } else if (tensor.type == GgufDocument.TENSOR_F16) {
                    f16Tensors++;
                }
            }
            if (direction == Direction.TO_F16 && convertibleTensors(document, direction) == 0) {
                // real-model verification 2026-10-10: narrowing 1-D F32
                // tensors (norms, rope factors, biases) produces files real
                // llama.cpp refuses at inference (f32/f16 binary-op mix), so
                // only 2-D+ weight matrices are narrowed - like
                // llama-quantize F16. A Q4_K_M model has no convertible
                // tensors at all: refuse honestly instead of writing a
                // file that crashes the runtime.
                throw new io.cortexj.error.ConversionException(
                        io.cortexj.ErrorCode.CONVERSION_FAILED,
                        f32Tensors == 0
                                ? "GGUF f16 conversion failed: source contains no F32 tensors to convert"
                                : "GGUF f16 conversion failed: source contains no convertible F32 weight "
                                + "tensors (all " + f32Tensors + " F32 tensors are 1-D)",
                        "Narrowing applies to 2-D+ weight matrices; 1-D tensors such as norms stay F32 "
                                + "(that is also what real F16 checkpoints look like). Convert a full-precision "
                                + "checkpoint instead, or run the quantized model as is.");
            }
            if (direction == Direction.TO_F32 && f16Tensors == 0) {
                // audit 2026-10-10: same failure class as the TO_F16 path -
                // unify the taxonomy (was a bare IOException)
                throw new io.cortexj.error.ConversionException(
                        io.cortexj.ErrorCode.CONVERSION_FAILED,
                        "GGUF f32 conversion failed: source contains no F16 tensors to convert",
                        "Widening applies to F16 tensors; convert a real F16 checkpoint, "
                                + "or run the source as is.");
            }

            Path output = request.outputDirectory().resolve(outputName(source, direction));
            Files.createDirectories(request.outputDirectory());
            temp = output.resolveSibling(output.getFileName() + ".part");
            long converted = 0L;

            try (InputStream input = new BufferedInputStream(Files.newInputStream(source), 1 << 16);
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(temp), 1 << 16)) {
                GgufBinaryReader reader = new GgufBinaryReader(input);
                GgufBinaryWriter writer = new GgufBinaryWriter(out);

                reader.readInt32(); // magic
                // skip the remaining source header (version, counts, kv, tensor dir, padding)
                reader.skip(document.dataStartOffset - 4L);

                document.upsert("cortexj.converted_by", GgufBinaryReader.Types.STRING,
                        "cortexj-convert-gguf/" + direction.label);
                // real-model verification 2026-10-10: general.file_type is
                // UINT32 per the GGUF file-format spec, and llama.cpp rejects anything else -
                // stamping INT32 produced files no runtime would load.
                // Preserve the source declaration, defaulting to UINT32.
                document.upsert("general.file_type", fileTypeTypeOf(document),
                        Long.valueOf(direction == Direction.TO_F16 ? 1L : 0L));

                // temporarily swap tensor types to the converted ones so the shared
                // header writer computes the new offsets/sizes
                int[] originalTypes = new int[document.tensors.size()];
                for (int i = 0; i < document.tensors.size(); i++) {
                    GgufDocument.TensorInfo tensor = document.tensors.get(i);
                    originalTypes[i] = tensor.type;
                    int targetType = targetType(tensor, direction);
                    if (targetType != originalTypes[i]) {
                        converted++;
                    }
                    // a changed type is always float<->float (derive the new
                    // size); an unchanged quantized tensor keeps its exact
                    // parsed byte size, otherwise the sequential copy below
                    // desyncs mid-file on ordinary Q4_K_M models
                    long explicit = targetType == tensor.type ? tensor.explicitByteSize : -1L;
                    document.tensors.set(i, new GgufDocument.TensorInfo(
                            tensor.name, tensor.dimensions, targetType, tensor.offset, explicit));
                }
                document.writeHeader(writer);
                for (int i = 0; i < document.tensors.size(); i++) {
                    GgufDocument.TensorInfo tensor = document.tensors.get(i);
                    document.tensors.set(i, new GgufDocument.TensorInfo(
                            tensor.name, tensor.dimensions, originalTypes[i], tensor.offset,
                            tensor.explicitByteSize));
                }

                byte[] buffer = new byte[1 << 16];
                long currentDataPos = 0L;
                for (int i = 0; i < document.tensors.size(); i++) {
                    GgufDocument.TensorInfo tensor = document.tensors.get(i);
                    if (tensor.offset < currentDataPos) {
                        throw new IOException("GGUF tensor '" + tensor.name + "' offset "
                                + tensor.offset + " precedes current stream position " + currentDataPos);
                    }
                    if (tensor.offset > currentDataPos) {
                        reader.skip(tensor.offset - currentDataPos);
                        currentDataPos = tensor.offset;
                    }
                    int targetType = targetType(tensor, direction);
                    long declaredSize = tensor.byteSize();
                    long writtenSize;
                    if (targetType == tensor.type) {
                        copyExactly(reader, writer, declaredSize, buffer);
                        writtenSize = declaredSize;
                    } else if (tensor.type == GgufDocument.TENSOR_F32
                            && targetType == GgufDocument.TENSOR_F16) {
                        convertFloats(reader, writer, tensor.elementCount(), true);
                        writtenSize = Math.multiplyExact(tensor.elementCount(), 2L);
                    } else {
                        convertFloats(reader, writer, tensor.elementCount(), false);
                        writtenSize = Math.multiplyExact(tensor.elementCount(), 4L);
                    }
                    GgufDocument.writePadding(writer, writtenSize);
                    currentDataPos += declaredSize;
                }
                writer.flush();
            }
            try {
                Files.move(temp, output, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicFailed) {
                Files.move(temp, output, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;

            String sha256 = sha256Hex(output);
            Map<String, String> provenance = new LinkedHashMap<String, String>();
            provenance.put("converterId", ID);
            provenance.put("direction", direction.label);
            provenance.put("sourceArtifact", request.sourceArtifact().id());
            provenance.put("sourceBytes", String.valueOf(Files.size(source)));
            provenance.put("outputBytes", String.valueOf(Files.size(output)));
            provenance.put("tensorsConverted", String.valueOf(converted));
            provenance.put("tensorsTotal", String.valueOf(document.tensors.size()));
            provenance.put("outputChecksum", "sha256:" + sha256);

            Map<String, String> metadata = new LinkedHashMap<String, String>(request.sourceArtifact().metadata());
            metadata.put("quantization", direction.label);
            metadata.put("convertedFrom", request.sourceArtifact().id());
            ModelArtifact artifact = new ModelArtifact.Abstract(
                    fileNameOf(output), ArtifactFormat.GGUF,
                    Files.size(output), null, metadata) {
            };
            return new ConversionResult(artifact, output, provenance);
        } catch (IOException e) {
            throw new io.cortexj.error.ConversionException(
                    io.cortexj.ErrorCode.CONVERSION_FAILED,
                    "GGUF " + direction.label + " conversion failed: " + e.getMessage(),
                    "Verify the source file is a valid GGUF container with F32/F16 tensors.");
        } finally {
            if (!moved && temp != null) {
                // audit M-11: a mid-conversion failure must not strand a
                // model-sized partial next to the output
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static int targetType(GgufDocument.TensorInfo tensor, Direction direction) {
        if (direction == Direction.TO_F16
                && tensor.type == GgufDocument.TENSOR_F32
                && tensor.dimensions != null
                && tensor.dimensions.length >= 2) {
            return GgufDocument.TENSOR_F16;
        }
        if (direction == Direction.TO_F32 && tensor.type == GgufDocument.TENSOR_F16) {
            return GgufDocument.TENSOR_F32;
        }
        return tensor.type;
    }

    private static long convertibleTensors(GgufDocument document, Direction direction) {
        long convertible = 0L;
        for (GgufDocument.TensorInfo tensor : document.tensors) {
            if (targetType(tensor, direction) != tensor.type) {
                convertible++;
            }
        }
        return convertible;
    }

    private static int fileTypeTypeOf(GgufDocument document) {
        GgufDocument.KeyValue existing = document.find("general.file_type");
        if (existing != null) {
            switch (existing.type) {
                case GgufBinaryReader.Types.UINT8:
                case GgufBinaryReader.Types.INT8:
                case GgufBinaryReader.Types.UINT16:
                case GgufBinaryReader.Types.INT16:
                case GgufBinaryReader.Types.UINT32:
                case GgufBinaryReader.Types.INT32:
                case GgufBinaryReader.Types.UINT64:
                case GgufBinaryReader.Types.INT64:
                    return existing.type;
                default:
                    break;
            }
        }
        return GgufBinaryReader.Types.UINT32;
    }

    private static long alignedByteSize(GgufDocument.TensorInfo tensor, int targetType) {
        if (targetType == tensor.type) {
            return tensor.byteSize();
        }
        // audit 2026-10-08: exact arithmetic to match TensorInfo.byteSize()
        long elements = tensor.elementCount();
        return targetType == GgufDocument.TENSOR_F16
                ? Math.multiplyExact(elements, 2L)
                : Math.multiplyExact(elements, 4L);
    }

    private static final int CONVERT_CHUNK_ELEMENTS = 8192;

    private static void convertFloats(GgufBinaryReader reader, GgufBinaryWriter writer,
                                      long count, boolean toHalf) throws IOException {
        // audit M-17: bulk chunk conversion - two reused scratch buffers, zero
        // per-element allocation; little-endian packing is bit-identical to the
        // per-element path (verified by the round-trip tests)
        byte[] inBuffer = new byte[CONVERT_CHUNK_ELEMENTS * (toHalf ? 4 : 2)];
        byte[] outBuffer = new byte[CONVERT_CHUNK_ELEMENTS * (toHalf ? 2 : 4)];
        int elementSize = toHalf ? 4 : 2;
        long remaining = count;
        while (remaining > 0) {
            int elements = (int) Math.min(CONVERT_CHUNK_ELEMENTS, remaining);
            reader.readFully(inBuffer, 0, elements * elementSize);
            if (toHalf) {
                for (int i = 0; i < elements; i++) {
                    int base = i * 4;
                    int bits = ((inBuffer[base + 3] & 0xFF) << 24)
                            | ((inBuffer[base + 2] & 0xFF) << 16)
                            | ((inBuffer[base + 1] & 0xFF) << 8)
                            | (inBuffer[base] & 0xFF);
                    short half = Float16.toHalf(Float.intBitsToFloat(bits));
                    int out = i * 2;
                    outBuffer[out] = (byte) half;
                    outBuffer[out + 1] = (byte) (half >> 8);
                }
                writer.write(outBuffer, 0, elements * 2);
            } else {
                for (int i = 0; i < elements; i++) {
                    int base = i * 2;
                    int half = ((inBuffer[base + 1] & 0xFF) << 8) | (inBuffer[base] & 0xFF);
                    int bits = Float.floatToIntBits(Float16.fromHalf((short) half));
                    int out = i * 4;
                    outBuffer[out] = (byte) bits;
                    outBuffer[out + 1] = (byte) (bits >> 8);
                    outBuffer[out + 2] = (byte) (bits >> 16);
                    outBuffer[out + 3] = (byte) (bits >> 24);
                }
                writer.write(outBuffer, 0, elements * 4);
            }
            remaining -= elements;
        }
    }

    private static void copyExactly(GgufBinaryReader reader, GgufBinaryWriter writer,
                                    long bytes, byte[] buffer) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            int chunk = (int) Math.min(buffer.length, remaining);
            reader.readFully(buffer, 0, chunk);
            writer.write(buffer, 0, chunk);
            remaining -= chunk;
        }
    }

    private static long headerSize(GgufDocument document) {
        long size = 4L + 4L + 8L + 8L;
        for (GgufDocument.KeyValue kv : document.metadata) {
            size += 8L + kv.key.getBytes(StandardCharsets.UTF_8).length + 4L + valueSize(kv.type, kv.value);
        }
        for (GgufDocument.TensorInfo tensor : document.tensors) {
            size += 8L + tensor.name.getBytes(StandardCharsets.UTF_8).length + 4L
                    + 8L * tensor.dimensions.length + 4L + 8L;
        }
        return size;
    }

    private static long valueSize(int type, Object value) {
        switch (type) {
            case GgufBinaryReader.Types.UINT8:
            case GgufBinaryReader.Types.INT8:
            case GgufBinaryReader.Types.BOOL:
                return 1L;
            case GgufBinaryReader.Types.UINT16:
            case GgufBinaryReader.Types.INT16:
                return 2L;
            case GgufBinaryReader.Types.UINT32:
            case GgufBinaryReader.Types.INT32:
            case GgufBinaryReader.Types.FLOAT32:
                return 4L;
            case GgufBinaryReader.Types.UINT64:
            case GgufBinaryReader.Types.INT64:
            case GgufBinaryReader.Types.FLOAT64:
                return 8L;
            case GgufBinaryReader.Types.STRING:
                return 8L + ((String) value).getBytes(StandardCharsets.UTF_8).length;
            case GgufBinaryReader.Types.ARRAY:
                GgufBinaryReader.ArrayValue array = (GgufBinaryReader.ArrayValue) value;
                long size = 12L;
                for (Object element : array.values) {
                    size += valueSize(array.elementType, element);
                }
                return size;
            default:
                return 0L;
        }
    }

    private static String outputName(Path source, Direction direction) {
        String name = fileNameOf(source);
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        return base + "." + direction.label + extension;
    }

    private static String fileNameOf(Path path) {
        java.nio.file.Path name = path == null ? null : path.getFileName();
        return name == null ? "" : name.toString();
    }

    private static String sha256Hex(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream input = Files.newInputStream(file)) {
                byte[] buffer = new byte[1 << 16];
                int read;
                while ((read = input.read(buffer)) >= 0) {
                    digest.update(buffer, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }
}
