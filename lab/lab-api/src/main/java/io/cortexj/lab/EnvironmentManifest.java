package io.cortexj.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Versioned environment manifest captured with a CortexJ Lab session (#205).
 *
 * <p>Records the JVM, OS/architecture, available cores, CortexJ version,
 * active track versions, and kernel settings so a notebook session can be
 * reproduced or exported to a standalone Maven project.</p>
 */
public final class EnvironmentManifest {

    public static final int CURRENT_SCHEMA_VERSION = 1;

    private final int schemaVersion;
    private final EnvironmentDescriptor environment;
    private final Map<String, String> trackVersions;
    private final Map<String, String> kernelSettings;

    public EnvironmentManifest(int schemaVersion,
                               EnvironmentDescriptor environment,
                               Map<String, String> trackVersions,
                               Map<String, String> kernelSettings) {
        if (environment == null) {
            throw new IllegalArgumentException("environment must not be null");
        }
        if (schemaVersion != CURRENT_SCHEMA_VERSION) throw new IllegalArgumentException("Unknown Lab schema");
        this.schemaVersion = schemaVersion;
        this.environment = environment;
        this.trackVersions = checkedCopy(trackVersions);
        this.kernelSettings = checkedCopy(kernelSettings);
    }

    private static Map<String, String> checkedCopy(Map<String, String> values) {
        if (values == null) return Map.of();
        Map<String, String> result = new LinkedHashMap<>();
        values.forEach((key, value) -> {
            if (key == null || key.isBlank() || value == null) {
                throw new IllegalArgumentException("Manifest entries require a nonblank key and a value");
            }
            result.put(key, value);
        });
        return Collections.unmodifiableMap(result);
    }

    public static EnvironmentManifest capture(EnvironmentDescriptor environment,
                                              Map<String, String> trackVersions,
                                              Map<String, String> kernelSettings) {
        return new EnvironmentManifest(CURRENT_SCHEMA_VERSION, environment, trackVersions, kernelSettings);
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public EnvironmentDescriptor environment() {
        return environment;
    }

    public Map<String, String> trackVersions() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(trackVersions));
    }

    public Map<String, String> kernelSettings() {
        return Collections.unmodifiableMap(new LinkedHashMap<>(kernelSettings));
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"schemaVersion\": ").append(schemaVersion).append(",\n");
        sb.append("  \"javaVersion\": ").append(quote(environment.javaVersion())).append(",\n");
        sb.append("  \"jvmVendor\": ").append(quote(environment.jvmVendor())).append(",\n");
        sb.append("  \"osArch\": ").append(quote(environment.osArch())).append(",\n");
        sb.append("  \"availableCores\": ").append(environment.availableCores()).append(",\n");
        sb.append("  \"cortexjVersion\": ").append(quote(environment.cortexjVersion())).append(",\n");
        sb.append("  \"timestampMillis\": ").append(environment.timestampMillis()).append(",\n");
        sb.append("  \"modules\": [\"cortexj-lab-api\", \"cortexj-data-api\", \"cortexj-experiments-api\", \"cortexj-api\"");
        if (trackVersions.containsKey("notebook")) sb.append(", \"cortexj-notebook\"");
        sb.append("],\n");
        sb.append("  \"trackVersions\": ").append(mapToJson(trackVersions)).append(",\n");
        sb.append("  \"kernelSettings\": ").append(mapToJson(kernelSettings)).append("\n");
        sb.append("}\n");
        return sb.toString();
    }

    public Path writeTo(Path file) throws IOException {
        if (file == null) {
            throw new IllegalArgumentException("file must not be null");
        }
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.writeString(file, toJson(), StandardCharsets.UTF_8);
        return file;
    }

    private static String mapToJson(Map<String, String> map) {
        if (map.isEmpty()) {
            return "{}";
        }
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> entry : map.entrySet()) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(quote(entry.getKey())).append(": ").append(quote(entry.getValue()));
        }
        sb.append('}');
        return sb.toString();
    }

    private static String quote(String s) {
        if (s == null) return "null";
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else if (c < 32) out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else out.append(c);
        }
        return out.append('"').toString();
    }
}
