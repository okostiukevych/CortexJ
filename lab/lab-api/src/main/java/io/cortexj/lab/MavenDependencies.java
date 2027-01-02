package io.cortexj.lab;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.jar.JarFile;
import java.util.stream.Collectors;

/**
 * A resolved, ordered set of additional session JARs. Resolution requires
 * maven-resolver-supplier on the host. Use only trusted repositories and libraries.
 * The caller owns the cache and must keep it unchanged while sessions are open.
 */
public final class MavenDependencies {
    /** A host-selected repository. Only the logical ID goes into a lock. */
    public record Repository(String id, URI location) {
        public Repository {
            if (id == null || !id.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,63}") || id.equals("local")
                    || location == null || location.isOpaque() || location.getRawQuery() != null
                    || location.getRawFragment() != null || location.getRawUserInfo() != null
                    || !("https".equals(location.getScheme()) && location.getHost() != null
                    || "file".equals(location.getScheme()) && location.getAuthority() == null)) {
                throw new IllegalArgumentException("Expected a repository ID and a file or HTTPS URI without credentials");
            }
        }

        @Override public String toString() { return id; }
    }

    record Entry(String coordinate, Path jar, String jarHash, String pomHash) {}

    private final List<Entry> entries;
    private final String lock;

    MavenDependencies(List<Repository> repositories, List<String> roots, List<Entry> entries) {
        this.entries = List.copyOf(entries);
        var text = new StringBuilder("cortexj-maven-lock 1\n");
        repositories.forEach(repo -> text.append("repository ").append(repo.id()).append('\n'));
        roots.forEach(root -> text.append("request ").append(root).append('\n'));
        entries.forEach(e -> text.append("artifact ").append(e.coordinate()).append(' ')
                .append(e.jarHash()).append(' ').append(e.pomHash()).append('\n'));
        lock = text.toString();
    }

    /** Resolve exact group:artifact:version roots, using only the specified repositories and cache. */
    public static MavenDependencies resolve(Path cache, List<Repository> repositories,
                                            List<String> roots, boolean offline) throws IOException {
        repositories = List.copyOf(repositories);
        roots = List.copyOf(roots);
        if (repositories.isEmpty() || roots.isEmpty()
                || repositories.stream().map(Repository::id).distinct().count() != repositories.size()) {
            throw new IllegalArgumentException("Supply unique repositories and at least one dependency");
        }
        roots.forEach(MavenDependencies::validate);
        try {
            return MavenResolution.resolve(cache, repositories, roots, offline);
        } catch (NoClassDefFoundError missing) {
            throw new IllegalStateException("Install org.apache.maven.resolver:maven-resolver-supplier:1.9.27 "
                    + "and its dependencies on the kernel host", missing);
        }
    }

    /** Resolve the requests in a trusted lock using host-supplied repositories and verify every entry. */
    public static MavenDependencies replay(Path cache, List<Repository> repositories,
                                           String expectedLock, boolean offline) throws IOException {
        repositories = List.copyOf(repositories);
        var lines = expectedLock.lines().iterator();
        if (!lines.hasNext() || !lines.next().equals("cortexj-maven-lock 1")) {
            throw new IOException("Unknown Maven lock format");
        }
        for (var repository : repositories) {
            if (!lines.hasNext() || !lines.next().equals("repository " + repository.id())) {
                throw new IOException("Different Maven repository selection");
            }
        }
        var roots = new java.util.ArrayList<String>();
        while (lines.hasNext()) {
            String line = lines.next();
            if (line.startsWith("artifact ")) break;
            if (!line.startsWith("request ")) throw new IOException("Invalid Maven request in lock");
            roots.add(line.substring("request ".length()));
        }
        return resolve(cache, repositories, roots, offline).verify(expectedLock);
    }

    static void validate(String coordinate) {
        if (!coordinate.matches("[a-zA-Z0-9_-]+(\\.[a-zA-Z0-9_-]+)*:[a-zA-Z0-9][a-zA-Z0-9_.-]*:[a-zA-Z0-9][a-zA-Z0-9_.+-]*")
                || coordinate.startsWith("io.cortexj:") || coordinate.matches("(?i).*(:LATEST|:RELEASE|-SNAPSHOT)$")) {
            throw new IllegalArgumentException("Expected a fixed external Maven JAR release");
        }
    }

    /** Portable text with ordered repository IDs, direct requests, resolved JAR and POM SHA-256 values. */
    public String lock() { return lock; }

    /** Compare the complete resolution before starting a session. */
    public MavenDependencies verify(String expectedLock) throws IOException {
        if (!lock.equals(expectedLock)) throw new IOException("Maven dependency lock mismatch");
        return this;
    }

    static String hash(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            var digest = MessageDigest.getInstance("SHA-256");
            input.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), digest));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    String classpath() throws IOException {
        var classes = new HashSet<String>();
        for (var e : entries) {
            if (!hash(e.jar()).equals(e.jarHash())) throw new IOException("Changed JAR: " + e.coordinate());
            if (e.jar().toString().contains(java.io.File.pathSeparator)) throw new IOException("Invalid cache path");
            try (var jar = new JarFile(e.jar().toFile(), true, JarFile.OPEN_READ, Runtime.version())) {
                var manifest = jar.getManifest();
                if (manifest != null && manifest.getMainAttributes().getValue("Class-Path") != null) {
                    throw new IOException("Untracked manifest classpath: " + e.coordinate());
                }
                var names = jar.versionedStream().map(java.util.jar.JarEntry::getName).iterator();
                while (names.hasNext()) {
                    var name = names.next();
                    if (!name.endsWith(".class") || name.equals("module-info.class") || name.startsWith("META-INF/")) continue;
                    if (!classes.add(name) || LabSession.class.getClassLoader().getResource(name) != null) {
                        throw new IOException("Duplicate class " + name + " in " + e.coordinate());
                    }
                }
            }
        }
        return entries.stream().map(e -> e.jar().toString()).collect(Collectors.joining(java.io.File.pathSeparator));
    }

    void record(Map<String, String> settings) {
        settings.put("maven.lock", lock);
    }

    String dependenciesXml() {
        var xml = new StringBuilder();
        for (var entry : entries) {
            String[] gav = entry.coordinate().split(":");
            xml.append("    <dependency><groupId>").append(gav[0]).append("</groupId><artifactId>")
                    .append(gav[1]).append("</artifactId><version>").append(gav[2]).append("</version>")
                    .append("<exclusions><exclusion><groupId>*</groupId><artifactId>*</artifactId>")
                    .append("</exclusion></exclusions></dependency>\n");
        }
        return xml.toString();
    }

    String verificationXml() {
        var xml = new StringBuilder("""
                    <plugin>
                      <artifactId>maven-antrun-plugin</artifactId><version>3.2.0</version>
                      <executions><execution><id>check-locked-jars</id><phase>validate</phase>
                        <goals><goal>run</goal></goals><configuration><target>
                """);
        for (var entry : entries) {
            String[] gav = entry.coordinate().split(":");
            xml.append("          <fail message=\"Locked JAR mismatch: ").append(entry.coordinate())
                    .append("\"><condition><not><checksum file=\"").append("${")
                    .append(gav[0]).append(':').append(gav[1]).append(":jar}\" algorithm=\"SHA-256\" property=\"")
                    .append(entry.jarHash()).append("\"/></not></condition></fail>\n");
        }
        return xml.append("        </target></configuration></execution></executions>\n    </plugin>\n").toString();
    }
}
