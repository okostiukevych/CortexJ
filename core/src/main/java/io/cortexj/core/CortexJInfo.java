package io.cortexj.core;

public final class CortexJInfo {

    public static final String VERSION = loadVersion();

    private static String loadVersion() {
        java.util.Properties properties = new java.util.Properties();
        try (java.io.InputStream stream = CortexJInfo.class.getResourceAsStream("version.properties")) {
            if (stream == null) throw new IllegalStateException("Missing cortexj-core version");
            properties.load(stream);
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException(failure);
        }
        String version = properties.getProperty("version");
        if (version == null || version.isEmpty() || version.contains("${")) {
            throw new IllegalStateException("Invalid cortexj-core version");
        }
        return version;
    }

    private CortexJInfo() {
    }
}
