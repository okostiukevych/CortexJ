package io.cortexj.model.artifact;

import io.cortexj.model.ArtifactFormat;
import io.cortexj.spi.artifact.ArtifactInspection;
import io.cortexj.spi.artifact.ArtifactInspector;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

public final class OnnxLightInspector implements ArtifactInspector {

    private static final int PROBE_LIMIT_BYTES = 1024 * 1024;

    @Override
    public boolean supports(ArtifactFormat format) {
        return format == ArtifactFormat.ONNX;
    }

    @Override
    public ArtifactInspection inspect(Path artifact) {
        try (InputStream input = Files.newInputStream(artifact)) {
            return inspectStream(input, Files.size(artifact));
        } catch (IOException e) {
            throw new IllegalArgumentException("Cannot read ONNX artifact " + artifact + ": " + e.getMessage(), e);
        }
    }

    public ArtifactInspection inspectStream(InputStream input, long totalSizeBytes) throws IOException {
        ArtifactInspection.Builder builder = ArtifactInspection.builder(ArtifactFormat.ONNX);
        LimitedInputStream limited = new LimitedInputStream(input, PROBE_LIMIT_BYTES);

        try {
            while (true) {
                long rawTag = readVarintLongOrEof(limited);
                if (rawTag < 0L) {
                    break;
                }
                int fieldNumber = (int) (rawTag >>> 3);
                int wireType = (int) (rawTag & 0x7L);
                if (fieldNumber == 0) {
                    break;
                }
                switch (wireType) {
                    case 0: {
                        long value = readVarintLong(limited);
                        if (fieldNumber == 1) {
                            builder.metadata("irVersion", String.valueOf(value));
                        }
                        if (fieldNumber == 5) {
                            builder.metadata("modelVersion", String.valueOf(value));
                        }
                        break;
                    }
                    case 2: {
                        long length = readVarintLong(limited);
                        if (length < 0L) {
                            throw new IOException("Negative ONNX field length: " + length);
                        }
                        if (fieldNumber == 2 || fieldNumber == 3 || fieldNumber == 4 || fieldNumber == 6) {
                            if (length > PROBE_LIMIT_BYTES) {
                                throw new IOException("Unreasonable ONNX metadata field length: " + length);
                            }
                            byte[] payload = new byte[(int) length];
                            readFully(limited, payload);
                            String text = new String(payload, java.nio.charset.StandardCharsets.UTF_8);
                            if (fieldNumber == 2) {
                                builder.metadata("producer", text);
                            } else if (fieldNumber == 3) {
                                builder.metadata("producerVersion", text);
                            } else if (fieldNumber == 4) {
                                builder.metadata("domain", text);
                            } else {
                                builder.metadata("doc", text);
                            }
                        } else {
                            if (fieldNumber == 7) {
                                builder.metadata("graphPresent", "true");
                            }
                            skip(limited, length);
                        }
                        break;
                    }
                    case 5: {
                        skip(limited, 4);
                        break;
                    }
                    case 1: {
                        skip(limited, 8);
                        break;
                    }
                    default:
                        throw new IOException("Unexpected ONNX wire type: " + wireType);
                }
            }
        } catch (TruncatedProbeException end) {
            builder.metadata("probe", "partial");
        } catch (IOException e) {
            // audit 2026-10-07 (#141): a structurally broken ONNX file must
            // fail inspection instead of masquerading as partial - otherwise
            // the planner can select an artifact that can never load.
            // Truncation (running past the 1 MB probe window) stays partial
            // by design.
            throw new MalformedArtifactException(
                    "ONNX artifact failed structural inspection: " + e.getMessage(), e);
        }
        if (totalSizeBytes > 0) {
            builder.parameterCount(totalSizeBytes / 2);
            builder.metadata("sizeBytes", String.valueOf(totalSizeBytes));
        }
        return builder.build();
    }

    private static long readVarintLongOrEof(InputStream input) throws IOException {
        int first = input.read();
        if (first < 0) {
            return -1L;
        }
        long result = first & 0x7FL;
        if ((first & 0x80) == 0) {
            return result;
        }
        int shift = 7;
        while (shift < 64) {
            int read = input.read();
            if (read < 0) {
                throw new TruncatedProbeException();
            }
            result |= ((long) (read & 0x7F)) << shift;
            if ((read & 0x80) == 0) {
                return result;
            }
            shift += 7;
        }
        throw new IOException("Malformed varint");
    }

    private static long readVarintLong(InputStream input) throws IOException {
        long result = 0L;
        int shift = 0;
        while (shift < 64) {
            int read = input.read();
            if (read < 0) {
                throw new TruncatedProbeException();
            }
            result |= ((long) (read & 0x7F)) << shift;
            if ((read & 0x80) == 0) {
                return result;
            }
            shift += 7;
        }
        throw new IOException("Malformed varint");
    }

    private static void skip(InputStream input, long count) throws IOException {
        long skipped = 0;
        while (skipped < count) {
            long value = input.skip(count - skipped);
            if (value <= 0) {
                int read = input.read();
                if (read < 0) {
                    throw new TruncatedProbeException();
                }
                value = 1;
            }
            skipped += value;
        }
    }

    private static void readFully(InputStream input, byte[] target) throws IOException {
        int offset = 0;
        while (offset < target.length) {
            int read = input.read(target, offset, target.length - offset);
            if (read < 0) {
                throw new TruncatedProbeException();
            }
            offset += read;
        }
    }

    private static final class TruncatedProbeException extends IOException {
        private TruncatedProbeException() {
            super("probe limit reached");
        }
    }

    private static final class LimitedInputStream extends InputStream {

        private final InputStream delegate;
        private long remaining;

        LimitedInputStream(InputStream delegate, long limit) {
            this.delegate = delegate;
            this.remaining = limit;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int value = delegate.read();
            if (value >= 0) {
                remaining--;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int allowed = (int) Math.min(length, remaining);
            int read = delegate.read(buffer, offset, allowed);
            if (read > 0) {
                remaining -= read;
            }
            return read;
        }
    }
}
