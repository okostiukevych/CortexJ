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

    private static final java.util.Properties VERSIONS = versions();
    private static final String DEFAULT_CORTEXJ_VERSION = VERSIONS.getProperty("runtime");
    private final EnvironmentDescriptor environment;
    private final CellOutput stdout = new CellOutput();
    private final CellOutput stderr = new CellOutput();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final List<String> history = new ArrayList<>();

    private static java.util.Properties versions() {
        java.util.Properties versions = new java.util.Properties();
        try (var in = LabSession.class.getResourceAsStream("versions.properties")) {
            if (in == null) throw new IllegalStateException("Lab versions missing");
            versions.load(in);
            return versions;
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static final class CellOutput extends java.io.OutputStream {
        private final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        private static final int LIMIT = 1024 * 1024;
        private boolean truncated;

        @Override public synchronized void write(int value) {
            if (buffer.size() < LIMIT) buffer.write(value);
            else truncated = true;
        }

        synchronized String take() {
            String result = buffer.toString(java.nio.charset.StandardCharsets.UTF_8);
            buffer.reset();
            if (truncated) result += "[output truncated]";
            truncated = false;
            return result;
        }
    }

    private final JShell shell;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentLinkedQueue<Displayable> pendingDisplays = new ConcurrentLinkedQueue<>();

    private LabSession() {
        this.environment = describeHost();
        this.shell = JShell.builder()
                .out(new java.io.PrintStream(stdout, true, java.nio.charset.StandardCharsets.UTF_8))
                .err(new java.io.PrintStream(stderr, true, java.nio.charset.StandardCharsets.UTF_8))
                .build();
        // JShell executes snippets in a separate JVM, including under Surefire.
        shell.addToClasspath(System.getProperty("java.class.path"));
    }

    public static LabSession create() {
        return new LabSession();
    }

    /** Copy the environment into a managed run before returning the session. */
    public static LabSession create(io.cortexj.experiments.Experiment run) throws java.io.IOException {
        java.nio.file.Path directory = java.nio.file.Files.createTempDirectory("cortexj-env-");
        java.nio.file.Path manifest = directory.resolve("environment-manifest.json");
        LabSession session = create();
        try {
            try {
                run.artifact(session.captureManifest().writeTo(manifest));
            } finally {
                java.nio.file.Files.deleteIfExists(manifest);
                java.nio.file.Files.deleteIfExists(directory);
            }
            return session;
        } catch (java.io.IOException | RuntimeException failure) {
            session.close();
            throw failure;
        }
    }

    public synchronized SnippetResult eval(String code) {
        if (closed.get()) {
            throw new IllegalStateException("LabSession is closed");
        }
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("code must not be empty");
        }
        cancelled.set(false);
        stdout.take();
        stderr.take();
        String value = "";
        List<String> errors = new ArrayList<>();
        List<String> cells = new ArrayList<>();
        String rest = code;
        while (!rest.isBlank() && !cancelled.get()) {
            var part = shell.sourceCodeAnalysis().analyzeCompletion(rest);
            if (part.source() == null || part.remaining().equals(rest)) {
                errors.add("Incomplete snippet");
                break;
            }
            rest = part.remaining();
            value = "";
            if (cancelled.get()) break;
            for (SnippetEvent event : shell.eval(part.source())) {
                if (event.causeSnippet() != null) continue;
                if (event.value() != null) value = event.value();
                String source = part.source().strip();
                if (event.snippet().subKind() == jdk.jshell.Snippet.SubKind.TEMP_VAR_EXPRESSION_SUBKIND
                        || event.snippet().kind() == jdk.jshell.Snippet.Kind.EXPRESSION) {
                    if (source.endsWith(";")) source = source.substring(0, source.length() - 1);
                    source = "System.out.println(" + source + ");";
                }
                cells.add(source);
                if (event.exception() != null) {
                    errors.add(String.valueOf(event.exception().getMessage()));
                } else if (event.status() != jdk.jshell.Snippet.Status.VALID) {
                    errors.add("snippet status: " + event.status());
                }
            }
            if (!errors.isEmpty()) break;
        }
        if (cancelled.get()) {
            errors.clear();
            errors.add("Execution interrupted");
        }
        if (errors.isEmpty()) history.addAll(cells);
        return new SnippetResult(value, errors, stdout.take(), stderr.take(), cancelled.get());
    }

    /**
     * Stops any currently executing snippet in this JShell session (DoD §154.9).
     */
    public void cancel() {
        if (!closed.get()) {
            cancelled.set(true);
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
        if (closed.get()) throw new IllegalStateException("LabSession is closed");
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
        return complete(code, cursor, new int[1]);
    }

    public synchronized List<String> complete(String code, int cursor, int[] anchor) {
        if (closed.get() || code == null) {
            return Collections.emptyList();
        }
        int clamped = Math.max(0, Math.min(cursor, code.length()));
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
        return environment;
    }

    private static EnvironmentDescriptor describeHost() {
        String version = DEFAULT_CORTEXJ_VERSION;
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
        Map<String, String> tracks = new LinkedHashMap<>();
        for (String track : List.of("runtime", "lab", "experiments", "data")) {
            tracks.put(track, VERSIONS.getProperty(track));
        }
        if (trackVersions != null) tracks.putAll(trackVersions);
        return EnvironmentManifest.capture(describeEnvironment(), tracks, defaults);
    }

    /**
     * Exports the cells of this session into a runnable Maven project
     * skeleton (starter-java17 based) with an {@code environment-manifest.json}.
     */
    public synchronized void exportProjectSkeleton(java.nio.file.Path target, String projectId)
            throws java.io.IOException {
        exportProjectSkeleton(target, projectId, DEFAULT_CORTEXJ_VERSION, List.copyOf(history));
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
        if (!bomVersion.matches("[a-zA-Z0-9][a-zA-Z0-9._+-]*")) {
            throw new IllegalArgumentException("Invalid BOM version");
        }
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
                + "    <dependency><groupId>io.cortexj</groupId><artifactId>cortexj-lab-api</artifactId></dependency>\n"
                + "    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>"
                + "<version>" + VERSIONS.getProperty("junit") + "</version><scope>test</scope></dependency>\n"
                + "  </dependencies>\n"
                + "  <build><plugins>\n"
                + "    <plugin><artifactId>maven-compiler-plugin</artifactId><version>"
                + VERSIONS.getProperty("compiler") + "</version></plugin>\n"
                + "    <plugin><artifactId>maven-surefire-plugin</artifactId><version>"
                + VERSIONS.getProperty("surefire") + "</version><configuration><failIfNoTests>true</failIfNoTests>"
                + "</configuration></plugin>\n"
                + "  </plugins></build>\n"
                + "</project>\n";
        java.nio.file.Files.writeString(target.resolve("pom.xml"), pom);
        captureManifest(Map.of(), Map.of("exportBomVersion", bomVersion))
                .writeTo(target.resolve("environment-manifest.json"));
        java.nio.file.Files.writeString(target.resolve("README.md"),
                "# " + artifactId + "\n\nExported from a CortexJ lab session.\n\n"
                        + "Review exported code before running mvn test.\n");
        StringBuilder imports = new StringBuilder();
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
                    if (stmt.startsWith("import ")) {
                        imports.append(stmt).append('\n');
                        continue;
                    }
                    mainBody.append("        ").append(stmt).append('\n');
                }
            }
        }
        java.nio.file.Files.writeString(sourceRoot.resolve("Main.java"),
                "package mylab;\n\n"
                        + imports
                + "public final class Main {\n\n"
                        + "    public static void main(String[] args) {\n"
                        + mainBody
                        + "    }\n"
                        + "}\n");
        java.nio.file.Files.writeString(testRoot.resolve("MainSmokeTest.java"),
                "package mylab;\n\n"
                        + "public final class MainSmokeTest {\n\n"
                        + "    @org.junit.jupiter.api.Test\n    void run() {\n"
                        + "        Main.main(new String[0]);\n"
                        + "    }\n"
                        + "}\n");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            cancelled.set(true);
            shell.stop();
            pendingDisplays.clear();
            shell.close();
        }
    }
}
