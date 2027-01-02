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
    private final EnvironmentDescriptor environment;
    private final CellOutput stdout = new CellOutput(false);
    private final CellOutput stderr = new CellOutput(true);
    private static final Map<String, String> COMPONENTS = LabComponents.versions();
    private final Execution execution = new Execution();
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
        private final boolean error;
        private CellStreams live;
        private final byte[] single = new byte[1];

        CellOutput(boolean error) { this.error = error; }

        synchronized void attach(CellStreams streams) {
            live = streams;
            buffer.reset();
            truncated = false;
        }

        @Override public synchronized void write(int value) {
            single[0] = (byte) value;
            write(single, 0, 1);
        }

        @Override public synchronized void write(byte[] data, int offset, int length) {
            java.util.Objects.checkFromIndexSize(offset, length, data.length);
            int accepted = Math.min(length, LIMIT - buffer.size());
            buffer.write(data, offset, accepted);
            if (live != null) live.write(error, data, offset, accepted);
            if (accepted < length && !truncated) {
                truncated = true;
                if (live != null) live.truncate(error);
            }
        }

        synchronized String take() {
            live = null;
            String result = buffer.toString(java.nio.charset.StandardCharsets.UTF_8);
            buffer.reset();
            if (truncated) result += "[output truncated]";
            truncated = false;
            return result;
        }
    }

    private final JShell shell;
    private final MavenDependencies dependencies;
    private final String classpath;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final ConcurrentLinkedQueue<Displayable> pendingDisplays = new ConcurrentLinkedQueue<>();

    private LabSession(MavenDependencies dependencies, String classpath) {
        this.dependencies = dependencies;
        this.classpath = classpath;
        this.environment = describeHost();
        this.shell = JShell.builder()
                // The remote JVM encodes output before it reaches our streams.
                // JDK 17 uses the default charset, newer JDKs use the channel charsets.
                .remoteVMOptions("-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8")
                .out(new java.io.PrintStream(stdout, true, java.nio.charset.StandardCharsets.UTF_8))
                .err(new java.io.PrintStream(stderr, true, java.nio.charset.StandardCharsets.UTF_8))
                .build();
        // JShell executes snippets in a separate JVM, including under Surefire.
        try {
            shell.addToClasspath(classpath);
        } catch (RuntimeException failure) {
            close();
            throw failure;
        }
    }

    public static LabSession create() {
        return new LabSession(null, System.getProperty("java.class.path"));
    }

    /** Add a resolved set of libraries to this session only, before the first cell. */
    public static LabSession createWithDependencies(MavenDependencies dependencies) throws java.io.IOException {
        String classpath = System.getProperty("java.class.path") + java.io.File.pathSeparator
                + dependencies.classpath();
        return new LabSession(dependencies, classpath);
    }

    /** Attach the resolved environment to the caller's open experiment. */
    public static LabSession createWithDependencies(MavenDependencies dependencies,
            io.cortexj.experiments.Experiment run) throws java.io.IOException {
        return createWithDependencies(dependencies).attach(run);
    }

    /** Copy the environment into a managed run before returning the session. */
    public static LabSession create(io.cortexj.experiments.Experiment run) throws java.io.IOException {
        return create().attach(run);
    }

    private LabSession attach(io.cortexj.experiments.Experiment run) throws java.io.IOException {
        try {
            java.nio.file.Path directory = java.nio.file.Files.createTempDirectory("cortexj-env-");
            java.nio.file.Path manifest = directory.resolve("environment-manifest.json");
            try {
                run.artifact(captureManifest().writeTo(manifest));
            } finally {
                java.nio.file.Files.deleteIfExists(manifest);
                java.nio.file.Files.deleteIfExists(directory);
            }
            return this;
        } catch (java.io.IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    public SnippetResult eval(String code) {
        return eval(code, true, () -> false);
    }

    /** Evaluate a cell with explicit history policy and a cancellation signal covering admission. */
    public synchronized SnippetResult eval(String code, boolean storeHistory,
                                           java.util.function.BooleanSupplier interrupted) {
        return eval(code, storeHistory, interrupted, null);
    }

    /** Optionally mirror bounded output into a fresh queue for a concurrent consumer. */
    public synchronized SnippetResult eval(String code, boolean storeHistory,
                                           java.util.function.BooleanSupplier interrupted, CellStreams streams) {
        if (code == null || code.trim().isEmpty()) {
            throw new IllegalArgumentException("code must not be empty");
        }
        if (streams != null) streams.begin();
        AtomicBoolean cancelled = execution.begin();
        try {
            stdout.attach(streams);
            stderr.attach(streams);
            if (interrupted.getAsBoolean()) cancelled.set(true);
            return evaluate(code, storeHistory, cancelled);
        } finally {
            stdout.attach(null);
            stderr.attach(null);
            if (streams != null) streams.finish();
            execution.finish();
        }
    }

    private SnippetResult evaluate(String code, boolean storeHistory, AtomicBoolean cancelled) {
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
            boolean recorded = false;
            for (SnippetEvent event : shell.eval(part.source())) {
                if (event.causeSnippet() != null) continue;
                if (event.value() != null) {
                    try {
                        value = InlineDisplay.read(shell, event, cancelled);
                    } catch (IllegalArgumentException failure) {
                        errors.add(failure.getMessage());
                    }
                }
                if (storeHistory && !recorded) {
                    cells.add(exportSource(part.source(), event.snippet()));
                    recorded = true;
                }
                if (event.exception() != null) {
                    errors.add(String.valueOf(event.exception().getMessage()));
                } else if (event.status() != jdk.jshell.Snippet.Status.VALID) {
                    errors.add("snippet status: " + event.status());
                }
            }
            if (!errors.isEmpty()) break;
        }
        execution.finish();
        if (cancelled.get()) {
            errors.clear();
            errors.add("Execution interrupted");
        }
        if (errors.isEmpty() && storeHistory) history.addAll(cells);
        return new SnippetResult(value, errors, stdout.take(), stderr.take(), cancelled.get());
    }

    private String exportSource(String input, jdk.jshell.Snippet snippet) {
        if (snippet instanceof jdk.jshell.ImportSnippet item) {
            return "import " + (item.isStatic() ? "static " : "") + item.fullname() + ";";
        }
        String source = input.strip();
        if (snippet.subKind() == jdk.jshell.Snippet.SubKind.TEMP_VAR_EXPRESSION_SUBKIND
                || snippet.kind() == jdk.jshell.Snippet.Kind.EXPRESSION) {
            var variables = shell.variables().map(jdk.jshell.VarSnippet::name).toList();
            String result = "$labValue";
            for (int i = 1; variables.contains(result) || source.contains(result); i++) {
                result = "$labValue" + i;
            }
            // The separate terminator survives trailing comments and is harmless after a semicolon.
            // Capture once as Object so null bypasses the String and char[] overloads of println.
            return "{\n"
                    + "            java.lang.Object " + result + " = " + source + "\n"
                    + "            ;\n"
                    + "            System.out.println(" + result + " instanceof char[]"
                    + " ? new java.lang.String((char[]) " + result + ") : " + result + ");\n"
                    + "        }";
        }
        return source;
    }

    /** Stop the current evaluation, including a request still being compiled by JShell. */
    public void cancel() {
        execution.cancel();
    }

    /** Independent of the session monitor held for the duration of eval. */
    private final class Execution {
        private AtomicBoolean active;

        synchronized AtomicBoolean begin() {
            if (closed.get()) throw new IllegalStateException("LabSession is closed");
            active = new AtomicBoolean();
            return active;
        }

        synchronized void finish() {
            active = null;
        }

        synchronized void cancel() {
            AtomicBoolean target = active;
            if (target == null || !target.compareAndSet(false, true)) return;
            // JShell.stop() can be a no-op during compilation. Never stop a subsequent cell.
            Thread stopper = new Thread(() -> {
                while (stopIfCurrent(target)) {
                    java.util.concurrent.locks.LockSupport.parkNanos(10_000_000L);
                }
            }, "cortexj-lab-interrupt");
            stopper.setDaemon(true);
            stopper.start();
        }

        private synchronized boolean stopIfCurrent(AtomicBoolean target) {
            if (active != target || closed.get()) return false;
            shell.stop();
            return true;
        }

        synchronized void close() {
            if (active != null) active.set(true);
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
        String version = COMPONENTS.get("runtime");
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
        if (dependencies != null) dependencies.record(defaults);
        Map<String, String> tracks = new LinkedHashMap<>(COMPONENTS);
        if (trackVersions != null) {
            tracks.putAll(trackVersions);
            for (String track : trackVersions.keySet()) {
                if (track != null) defaults.put("override." + track, "true");
            }
        }
        return EnvironmentManifest.capture(describeEnvironment(), tracks, defaults);
    }

    /**
     * Exports the cells of this session into a runnable Maven project
     * skeleton (starter-java17 based) with an {@code environment-manifest.json}.
     */
    public synchronized void exportProjectSkeleton(java.nio.file.Path target, String projectId)
            throws java.io.IOException {
        exportProjectSkeleton(target, projectId, null, List.copyOf(history));
    }

    public void exportProjectSkeleton(java.nio.file.Path target,
                                      String projectId,
                                      String cortexjVersion,
                                      List<String> cells) throws java.io.IOException {
        if (target == null || projectId == null || projectId.trim().isEmpty()) {
            throw new IllegalArgumentException("target and projectId must not be empty");
        }
        String bomVersion = (cortexjVersion == null || cortexjVersion.trim().isEmpty())
                ? LabComponents.exportBom(VERSIONS, COMPONENTS.get("runtime")) : cortexjVersion.trim();
        if (!bomVersion.matches("[a-zA-Z0-9][a-zA-Z0-9._+-]*")) {
            throw new IllegalArgumentException("Invalid BOM version");
        }
        java.nio.file.Path sourceRoot = target.resolve("src/main/java/mylab");
        java.nio.file.Path testRoot = target.resolve("src/test/java/mylab");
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
                + (dependencies == null ? "" : dependencies.dependenciesXml())
                + "    <dependency>\n"
                + "      <groupId>io.cortexj</groupId>\n"
                + "      <artifactId>cortexj-starter-java17</artifactId>\n"
                + "    </dependency>\n"
                + "    <dependency><groupId>io.cortexj</groupId><artifactId>cortexj-lab-api</artifactId></dependency>\n"
                + "    <dependency><groupId>org.junit.jupiter</groupId><artifactId>junit-jupiter</artifactId>"
                + "<version>" + VERSIONS.getProperty("junit") + "</version><scope>test</scope></dependency>\n"
                + "  </dependencies>\n"
                + "  <build><plugins>\n"
                + (dependencies == null ? "" : dependencies.verificationXml())
                + "    <plugin><artifactId>maven-compiler-plugin</artifactId><version>"
                + VERSIONS.getProperty("compiler") + "</version></plugin>\n"
                + "    <plugin><artifactId>maven-surefire-plugin</artifactId><version>"
                + VERSIONS.getProperty("surefire") + "</version><configuration><failIfNoTests>true</failIfNoTests>"
                + "</configuration></plugin>\n"
                + "  </plugins></build>\n"
                + "</project>\n";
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
        String mainSource = "package mylab;\n\n"
                        + imports
                + "public final class Main {\n\n"
                        + "    public static void main(String[] args) throws Exception {\n"
                        + mainBody
                        + "    }\n"
                        + "}\n";
        ExportValidation.check(mainSource, classpath);
        java.nio.file.Files.createDirectories(sourceRoot);
        java.nio.file.Files.createDirectories(testRoot);
        java.nio.file.Files.writeString(target.resolve("pom.xml"), pom);
        if (dependencies != null) {
            java.nio.file.Files.writeString(target.resolve("maven.lock"), dependencies.lock());
        }
        captureManifest(Map.of(), Map.of("exportBomVersion", bomVersion))
                .writeTo(target.resolve("environment-manifest.json"));
        java.nio.file.Files.writeString(target.resolve("README.md"),
                "# " + artifactId + "\n\nExported from a CortexJ lab session.\n\n"
                        + (dependencies == null ? "" : "Configure repository IDs from maven.lock in Maven settings. "
                        + "The POM pins additional libraries and checks JAR hashes before compilation.\n\n")
                        + "Review exported code before running mvn test.\n");
        java.nio.file.Files.writeString(sourceRoot.resolve("Main.java"), mainSource);
        java.nio.file.Files.writeString(testRoot.resolve("MainSmokeTest.java"),
                "package mylab;\n\n"
                        + "public final class MainSmokeTest {\n\n"
                        + "    @org.junit.jupiter.api.Test\n    void run() throws Exception {\n"
                        + "        Main.main(new String[0]);\n"
                        + "    }\n"
                        + "}\n");
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            execution.close();
            pendingDisplays.clear();
            shell.close();
        }
    }
}
