package io.cortexj.lab;

import org.apache.maven.repository.internal.MavenRepositorySystemUtils;
import org.eclipse.aether.RepositoryException;
import org.eclipse.aether.artifact.Artifact;
import org.eclipse.aether.artifact.DefaultArtifact;
import org.eclipse.aether.collection.CollectRequest;
import org.eclipse.aether.graph.Dependency;
import org.eclipse.aether.graph.DependencyNode;
import org.eclipse.aether.repository.LocalRepository;
import org.eclipse.aether.repository.RemoteRepository;
import org.eclipse.aether.repository.RepositoryPolicy;
import org.eclipse.aether.resolution.ArtifactRequest;
import org.eclipse.aether.supplier.RepositorySystemSupplier;
import org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Keep Resolver types out of the public Lab API and default session bootstrap. */
final class MavenResolution {
    private MavenResolution() {}

    static MavenDependencies resolve(Path cache, List<MavenDependencies.Repository> repositories,
                                     List<String> roots, boolean offline) throws IOException {
        var system = new RepositorySystemSupplier().get();
        String resolving = String.join(", ", roots);
        try {
            var session = MavenRepositorySystemUtils.newSession();
            // Maven evaluates JDK and OS profiles even in parent POMs. Never forward arbitrary -D values.
            session.setSystemProperties(Map.of(
                    "java.version", System.getProperty("java.version"),
                    "java.specification.version", System.getProperty("java.specification.version"),
                    "os.name", System.getProperty("os.name"),
                    "os.arch", System.getProperty("os.arch"),
                    "os.version", System.getProperty("os.version")));
            session.setOffline(offline);
            session.setIgnoreArtifactDescriptorRepositories(true);
            session.setArtifactDescriptorPolicy(new SimpleArtifactDescriptorPolicy(false, false));
            session.setChecksumPolicy(RepositoryPolicy.CHECKSUM_POLICY_FAIL);
            // Inspect both sides of a version conflict before Maven's nearest-wins mediation.
            session.setDependencyGraphTransformer(null);
            session.setLocalRepositoryManager(system.newLocalRepositoryManager(session,
                    new LocalRepository(cache.toAbsolutePath().toFile())));
            var remotes = repositories.stream().map(r -> new RemoteRepository.Builder(
                    r.id(), "default", r.location().toASCIIString()).build()).toList();
            var request = new CollectRequest().setRepositories(remotes);
            roots.forEach(root -> request.addDependency(new Dependency(new DefaultArtifact(root), "compile")));
            var graph = system.collectDependencies(session, request).getRoot();
            var entries = new ArrayList<MavenDependencies.Entry>();
            for (var artifact : ordered(graph)) {
                resolving = coordinate(artifact);
                var pom = new DefaultArtifact(artifact.getGroupId(), artifact.getArtifactId(), "pom", artifact.getVersion());
                Path descriptor = system.resolveArtifact(session, new ArtifactRequest(pom, remotes, null))
                        .getArtifact().getFile().toPath();
                Path jar = system.resolveArtifact(session, new ArtifactRequest(artifact, remotes, null))
                        .getArtifact().getFile().toPath();
                entries.add(new MavenDependencies.Entry(resolving, jar,
                        MavenDependencies.hash(jar), MavenDependencies.hash(descriptor)));
            }
            return new MavenDependencies(repositories, roots, entries);
        } catch (RepositoryException unavailable) {
            // Resolver messages may contain private URLs, transport settings or absolute paths.
            throw new IOException("Cannot resolve " + resolving + (offline ? " offline" : " from selected repositories"));
        } finally {
            system.shutdown();
        }
    }

    private static List<Artifact> ordered(DependencyNode root) throws IOException {
        var byName = new LinkedHashMap<String, Artifact>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<DependencyNode, Boolean>());
        var queue = new ArrayDeque<>(root.getChildren());
        while (!queue.isEmpty()) {
            var node = queue.remove();
            if (!seen.add(node)) continue;
            var artifact = node.getArtifact();
            MavenDependencies.validate(coordinate(artifact));
            if (artifact.isSnapshot() || !artifact.getClassifier().isEmpty() || !artifact.getExtension().equals("jar")
                    || !List.of("compile", "runtime").contains(node.getDependency().getScope())
                    || !node.getRelocations().isEmpty() || node.getVersionConstraint().getRange() != null) {
                throw new IOException("Expected a fixed compile or runtime JAR: " + coordinate(artifact));
            }
            String key = artifact.getGroupId() + ":" + artifact.getArtifactId();
            var old = byName.putIfAbsent(key, artifact);
            if (old != null && !old.getVersion().equals(artifact.getVersion())) {
                throw new IOException("Version conflict: " + coordinate(old) + " and " + coordinate(artifact));
            }
            queue.addAll(node.getChildren());
        }
        return List.copyOf(byName.values());
    }

    private static String coordinate(Artifact artifact) {
        return artifact.getGroupId() + ":" + artifact.getArtifactId() + ":" + artifact.getVersion();
    }
}
