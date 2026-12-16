package io.cortexj.lab;

import jdk.jshell.JShell;
import jdk.jshell.SnippetEvent;
import jdk.jshell.SourceCodeAnalysis;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Interactive lab session over the JDK-built-in JShell (ADR-018). The
 * session inherits the process classpath, so CortexJ snippets work
 * wherever the lab runs.
 */
public final class LabSession implements AutoCloseable {

    private static final String DEFAULT_CORTEXJ_VERSION = "1.0.3";

    private final JShell shell;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentLinkedQueue<Displayable> pendingDisplays = new ConcurrentLinkedQueue<>();

    private LabSession(JShell shell) {
        this.shell = shell;
    }

    public static LabSession create() {
        return new LabSession(JShell.create());
    }

    public SnippetResult eval(String code) {
        if (closed.get()) {
            throw new IllegalStateException("LabSession is closed");
        }
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("code must not be empty");
        }
        List<SnippetEvent> events = shell.eval(code);
        StringBuilder value = new StringBuilder();
        List<String> errors = new ArrayList<String>();
        for (SnippetEvent event : events) {
            if (event.value() != null && !event.value().isEmpty()) {
                value.append(event.value());
            }
            if (event.exception() != null) {
                errors.add(String.valueOf(event.exception().getMessage()));
            } else if (event.status() != jdk.jshell.Snippet.Status.VALID) {
                errors.add("snippet status: " + event.status());
            }
        }
        return new SnippetResult(value.toString(), Collections.unmodifiableList(errors));
    }

    /**
     * Stops any currently executing snippet in this JShell session (DoD §154.9).
     */
    public void cancel() {
        if (!closed.get()) {
            shell.stop();
        }
    }

    public boolean isClosed() {
        return closed.get();
    }

    /**
     * Queues a rich {@link Displayable} payload to be emitted by the notebook
     * frontend on the next flush.
     */
    public void display(Displayable item) {
        if (item == null) {
            throw new IllegalArgumentException("item must not be null");
        }
        pendingDisplays.add(item);
    }

    /**
     * Drains all queued {@link Displayable} items in FIFO order.
     */
    public List<Displayable> drainDisplays() {
        List<Displayable> out = new ArrayList<>();
        Displayable next;
        while ((next = pendingDisplays.poll()) != null) {
            out.add(next);
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Computes code completion suggestions at {@code cursor} using JShell's
     * {@link SourceCodeAnalysis}.
     */
    public List<String> complete(String code, int cursor) {
        if (closed.get() || code == null) {
            return Collections.emptyList();
        }
        int clamped = Math.max(0, Math.min(cursor, code.length()));
        int[] anchor = new int[1];
        List<SourceCodeAnalysis.Suggestion> suggestions =
                shell.sourceCodeAnalysis().completionSuggestions(code, clamped, anchor);
        List<String> matches = new ArrayList<>(suggestions.size());
        for (SourceCodeAnalysis.Suggestion s : suggestions) {
            if (s.continuation() != null && !s.continuation().isEmpty()) {
                matches.add(s.continuation());
            }
        }
        return Collections.unmodifiableList(matches);
    }

    public EnvironmentDescriptor describeEnvironment() {
        String version = LabSession.class.getPackage() == null
                ? null : LabSession.class.getPackage().getImplementationVersion();
        return new EnvironmentDescriptor(
                System.getProperty("java.version"),
                System.getProperty("java.vm.vendor"),
                System.getProperty("os.name", "unknown").toLowerCase(Locale.ROOT)
                        + "-" + System.getProperty("os.arch", "unknown"),
                Runtime.getRuntime().availableProcessors(),
                version,
                System.currentTimeMillis());
    }

    /**
     * Captures a versioned {@link EnvironmentManifest} for this session (#205).
     */
    public EnvironmentManifest captureManifest() {
        return captureManifest(Collections.emptyMap(), Collections.emptyMap());
    }

    public EnvironmentManifest captureManifest(Map<String, String> trackVersions,
                                               Map<String, String> kernelSettings) {
        Map<String, String> defaults = new LinkedHashMap<>();
        defaults.put("protocol", "jupyter-5.3");
        defaults.put("engine", "jdk-jshell");
        if (kernelSettings != null) {
            defaults.putAll(kernelSettings);
        }
        return EnvironmentManifest.capture(describeEnvironment(), trackVersions, defaults);
    }

    /**
     * Exports the cells of this session into a runnable Maven project
     * skeleton (starter-java17 based) with an {@code environment-manifest.json}.
     */
    public void exportProjectSkeleton(java.nio.file.Path target, String projectId)
            throws java.io.IOException {
        exportProjectSkeleton(target, projectId, DEFAULT_CORTEXJ_VERSION, Collections.emptyList());
    }

    public void exportProjectSkeleton(java.nio.file.Path target,
                                      String projectId,
                                      String cortexjVersion,
                                      List<String> cells) throws java.io.IOException {
        if (target == null || projectId == null || projectId.trim().isEmpty()) {
            throw new IllegalArgumentException("target and projectId must not be empty");
        }
        String bomVersion = (cortexjVersion == null || cortexjVersion.trim().isEmpty())
                ? DEFAULT_CORTEXJ_VERSION : cortexjVersion.trim();
        java.nio.file.Path sourceRoot = target.resolve("src/main/java/mylab");
        java.nio.file.Path testRoot = target.resolve("src/test/java/mylab");
        java.nio.file.Files.createDirectories(sourceRoot);
        java.nio.file.Files.createDirectories(testRoot);
        String artifactId = projectId.trim().replaceAll("[^A-Za-z0-9._-]", "-");
        String pom = "<project xmlns=\"http://maven.apache.org/POM/4.0.0\">\n"
                + "  <modelVersion>4.0.0</modelVersion>\n"
                + "  <groupId>io.cortexj.examples</groupId>\n"
                + "  <artifactId>" + artifactId + "</artifactId>\n"
                + "  <version>1.0.0-SNAPSHOT</version>\n"
                + "  <packaging>jar</packaging>\n"
                + "  <properties>\n"
                + "    <maven.compiler.release>17</maven.compiler.release>\n"
                + "    <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>\n"
                + "  </properties>\n"
                + "  <dependencyManagement>\n"
                + "    <dependencies>\n"
                + "      <dependency>\n"
                + "        <groupId>io.cortexj</groupId>\n"
                + "        <artifactId>cortexj-bom</artifactId>\n"
                + "        <version>" + bomVersion + "</version>\n"
                + "        <type>pom</type>\n"
                + "        <scope>import</scope>\n"
                + "      </dependency>\n"
                + "    </dependencies>\n"
                + "  </dependencyManagement>\n"
                + "  <dependencies>\n"
                + "    <dependency>\n"
                + "      <groupId>io.cortexj</groupId>\n"
                + "      <artifactId>cortexj-starter-java17</artifactId>\n"
                + "    </dependency>\n"
                + "  </dependencies>\n"
                + "</project>\n";
        java.nio.file.Files.writeString(target.resolve("pom.xml"), pom);
        captureManifest().writeTo(target.resolve("environment-manifest.json"));
        java.nio.file.Files.writeString(target.resolve("README.md"),
                "# " + artifactId + "\n\nExported from a CortexJ lab session.\n\n"
                        + "Run: `mvn compile exec:java -Dexec.mainClass=mylab.Main`\n");
        StringBuilder mainBody = new StringBuilder();
        mainBody.append("        System.out.println(\"Hello from ").append(artifactId).append("\");\n");
        if (cells != null) {
            for (int i = 0; i < cells.size(); i++) {
                String cell = cells.get(i);
                if (cell != null && !cell.trim().isEmpty()) {
                    mainBody.append("        // Cell ").append(i + 1).append('\n');
                    String stmt = cell.trim();
                    if (!stmt.endsWith(";") && !stmt.endsWith("}")) {
                        stmt = stmt + ";";
                    }
                    mainBody.append("        ").append(stmt).append('\n');
                }
            }
        }
        java.nio.file.Files.writeString(sourceRoot.resolve("Main.java"),
                "package mylab;\n\n"
                        + "public final class Main {\n\n"
                        + "    public static void main(String[] args) {\n"
                        + mainBody
                        + "    }\n"
                        + "}\n");
        java.nio.file.Files.writeString(testRoot.resolve("MainSmokeTest.java"),
                "package mylab;\n\n"
                        + "public final class MainSmokeTest {\n\n"
                        + "    public static void run() {\n"
                        + "        Main.main(new String[0]);\n"
                        + "    }\n"
                        + "}\n");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            pendingDisplays.clear();
            shell.close();
        }
    }
}
