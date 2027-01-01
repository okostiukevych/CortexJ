package io.cortexj.lab;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarFile;

/** Resolve coordinates from the JAR that actually supplied each public type. */
final class LabComponents {
    private LabComponents() {}

    static Map<String, String> versions() {
        Map<String, String> versions = new LinkedHashMap<>();
        versions.put("runtime", version(io.cortexj.CortexJ.class, "api"));
        versions.put("lab", version(LabSession.class, "lab-api"));
        versions.put("experiments", version(io.cortexj.experiments.Experiment.class, "experiments-api"));
        versions.put("data", version(io.cortexj.data.Frame.class, "data-api"));
        try {
            Class<?> kernel = Class.forName("io.cortexj.notebook.JupyterKernel", false,
                    LabSession.class.getClassLoader());
            versions.put("notebook", version(kernel, "notebook"));
        } catch (ClassNotFoundException absent) {
            // Standalone Lab has no notebook dependency.
        }
        return Map.copyOf(versions);
    }

    // A Lab-only release may have a newer BOM than the Runtime it uses.
    // Prefer that BOM unless the consumer actually upgraded Runtime.
    static String exportBom(Properties lab, String runtime) throws IOException {
        if (lab.getProperty("runtime").equals(runtime)) return lab.getProperty("bom");
        Properties api = new Properties();
        try (var in = io.cortexj.CortexJ.class.getResourceAsStream("runtime.properties")) {
            if (in != null) api.load(in);
        }
        return selectBom(lab, runtime, api);
    }

    static String selectBom(Properties lab, String runtime, Properties api) {
        String loaded = "unknown".equals(runtime) ? api.getProperty("version") : runtime;
        if (lab.getProperty("runtime").equals(loaded)) return lab.getProperty("bom");
        String bom = api.getProperty("bom");
        if (loaded != null && loaded.equals(api.getProperty("version")) && bom != null && !bom.isBlank()) {
            return bom;
        }
        throw new IllegalStateException("No matching BOM for Runtime " + runtime
                + ". Supply an explicit BOM version to exportProjectSkeleton.");
    }

    private static String version(Class<?> type, String artifact) {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null) return "unknown";
        try {
            var location = source.getLocation();
            if (!"file".equals(location.getProtocol())) return "unknown";
            var file = new java.io.File(location.toURI());
            if (!file.isFile()) return "unknown";
            try (var jar = new JarFile(file)) {
                var entry = jar.getJarEntry("META-INF/maven/io.cortexj/cortexj-" + artifact + "/pom.properties");
                if (entry == null) return "unknown";
                try (var in = jar.getInputStream(entry)) {
                    Properties pom = new Properties();
                    pom.load(in);
                    return pom.getProperty("version", "unknown");
                }
            }
        } catch (IOException | java.net.URISyntaxException unavailable) {
            return "unknown";
        }
    }
}
