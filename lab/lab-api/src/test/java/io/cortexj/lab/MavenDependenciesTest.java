package io.cortexj.lab;

import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class MavenDependenciesTest {
    private static final String GROUP = "fixture.cortexj.lab";
    private static final String ROOT = GROUP + ":extra:1";
    private static final String BASE = GROUP + ":base:1";
    private static final String CALL = "sample.Extra.value()";
    @TempDir Path temp;

    @Test
    void isolatedSessionsRecordAndExportTheResolvedClasspath() throws Exception {
        Path repo = temp.resolve("private-token");
        publish(repo, "1");
        publish(repo, "2");
        var repositories = List.of(new MavenDependencies.Repository("fixture", repo.toUri()));
        var cache = temp.resolve("cache");
        var one = MavenDependencies.resolve(cache, repositories, List.of(ROOT), false);
        var two = MavenDependencies.resolve(cache, repositories, List.of(GROUP + ":extra:2"), false);
        assertTrue(one.lock().contains("artifact " + ROOT));
        assertTrue(one.lock().contains("artifact " + BASE));
        assertFalse(one.lock().contains("private-token"));
        assertThrows(IOException.class, () -> two.verify(one.lock()));
        Files.move(repo, temp.resolve("unavailable"));
        var replay = MavenDependencies.replay(cache, repositories, one.lock(), true);
        assertThrows(IOException.class, () -> MavenDependencies.replay(cache, repositories,
                one.lock().replace("repository fixture", "repository untrusted"), true));
        var store = new LocalExperimentStore(temp.resolve("runs"));
        var run = store.start("fixture", 7L, "fp", ModelIdentity.of("fixture", "v1"), "cpu");
        try (run; var a = LabSession.createWithDependencies(replay, run);
             var b = LabSession.createWithDependencies(two); var plain = LabSession.create()) {
            assertEquals("1", a.eval(CALL).value());
            assertEquals("2", b.eval(CALL).value());
            assertEquals("1", a.eval(CALL).value());
            assertTrue(plain.eval(CALL).hasErrors());
            assertFalse(plain.captureManifest().kernelSettings().containsKey("maven.lock"));
            assertEquals(one.lock(), a.captureManifest(Map.of(), Map.of("maven.lock", "bad"))
                    .kernelSettings().get("maven.lock"));
            Path project = temp.resolve("standalone");
            a.exportProjectSkeleton(project, "sample");
            assertEquals(one.lock(), Files.readString(project.resolve("maven.lock")));
            String pom = Files.readString(project.resolve("pom.xml"));
            assertTrue(pom.contains("<artifactId>base</artifactId><version>1</version>"));
            assertTrue(pom.contains("<artifactId>extra</artifactId><version>1</version>"));
            assertFalse(pom.contains("private-token"));
            assertFalse(pom.contains("<repositories>"));
            assertFalse(Files.readString(project.resolve("environment-manifest.json")).contains("private-token"));
        }
        String manifest = Files.readString(Path.of(store.get(run.id()).artifacts().get(0)));
        assertTrue(manifest.contains("artifact " + BASE));
        assertFalse(manifest.contains("private-token"));
    }

    @Test
    void rejectsConflictsMissingArtifactsAndChangedBytes() throws Exception {
        Path repo = temp.resolve("private-token");
        publish(repo, "1");
        publish(repo, "2");
        var repositories = List.of(new MavenDependencies.Repository("fixture", repo.toUri()));
        var cache = temp.resolve("cache");
        assertThrows(IOException.class, () -> MavenDependencies.resolve(cache, repositories, List.of(ROOT), true));
        var conflict = assertThrows(IOException.class, () -> MavenDependencies.resolve(cache, repositories,
                List.of(ROOT, GROUP + ":base:2"), false));
        assertTrue(conflict.getMessage().contains("Version conflict"), conflict::getMessage);
        var missing = assertThrows(IOException.class, () -> MavenDependencies.resolve(cache, repositories,
                List.of(GROUP + ":missing:1"), false));
        assertFalse(missing.getMessage().contains("private-token"));
        assertNull(missing.getCause());
        var resolved = MavenDependencies.resolve(cache, repositories, List.of(ROOT), false);
        Files.writeString(cache.resolve("fixture/cortexj/lab/base/1/base-1.jar"), "broken");
        assertThrows(IOException.class, () -> LabSession.createWithDependencies(resolved));
        assertThrows(IOException.class, () -> MavenDependencies.resolve(cache, repositories, List.of(ROOT), true)
                .verify(resolved.lock()));
        Files.delete(repo.resolve("fixture/cortexj/lab/extra/1/extra-1.jar"));
        assertThrows(IOException.class, () -> MavenDependencies.resolve(temp.resolve("new-cache"), repositories,
                List.of(ROOT), false));
    }

    @Test
    void resolvesTransitiveDependenciesActivatedByJdkProfile() throws Exception {
        Path repo = temp.resolve("profile");
        publish(repo, "1");
        var pom = repo.resolve("fixture/cortexj/lab/extra/1/extra-1.pom");
        Files.writeString(pom, Files.readString(pom).replace("<dependencies>",
                "<profiles><profile><id>java17</id><activation><jdk>[17,)</jdk></activation><dependencies>")
                .replace("</dependencies>", "</dependencies></profile></profiles>"));
        checksum(pom);
        var repositories = List.of(new MavenDependencies.Repository("fixture", repo.toUri()));
        var result = MavenDependencies.resolve(temp.resolve("cache"), repositories, List.of(ROOT), false);
        assertTrue(result.lock().contains("artifact " + BASE));
    }

    @Test
    void onlyExplicitRepositoriesAreUsedAndMissingDescriptorsFail() throws Exception {
        Path main = temp.resolve("main");
        Path extra = temp.resolve("other");
        publish(main, "1");
        Files.createDirectories(extra.resolve("fixture/cortexj/lab"));
        Files.move(main.resolve("fixture/cortexj/lab/base"), extra.resolve("fixture/cortexj/lab/base"));
        var pom = main.resolve("fixture/cortexj/lab/extra/1/extra-1.pom");
        Files.writeString(pom, Files.readString(pom).replace("</project>",
                "<repositories><repository><id>other</id><url>" + extra.toUri()
                        + "</url></repository></repositories></project>"));
        checksum(pom);
        var primary = new MavenDependencies.Repository("main", main.toUri());
        var secondary = new MavenDependencies.Repository("other", extra.toUri());
        assertThrows(IOException.class, () -> MavenDependencies.resolve(temp.resolve("primary"),
                List.of(primary), List.of(ROOT), false));
        var both = List.of(primary, secondary);
        var result = MavenDependencies.resolve(temp.resolve("both"), both, List.of(ROOT), false);
        assertTrue(result.lock().contains("artifact " + BASE));
        Files.delete(extra.resolve("fixture/cortexj/lab/base/1/base-1.pom"));
        assertThrows(IOException.class, () -> MavenDependencies.resolve(temp.resolve("no-pom"),
                both, List.of(ROOT), false));
    }

    @Test
    void rejectsCredentialsDynamicVersionsAndHostOverrides() {
        for (String url : List.of("https://user:secret@example.org/repo", "https://example.org/?token=secret",
                "http://example.org/", "file://remote/repo")) {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> new MavenDependencies.Repository("fixture", URI.create(url)));
            assertFalse(error.toString().contains("secret"));
        }
        var repositories = List.of(new MavenDependencies.Repository("fixture", temp.toUri()));
        for (String gav : List.of("a:b:LATEST", "a:b:1-SNAPSHOT", "a:b:[1,2)", "a:b:jar:1", "io.cortexj:x:1")) {
            assertThrows(IllegalArgumentException.class, () -> MavenDependencies.resolve(temp, repositories, List.of(gav), false));
        }
    }

    @Test
    void standaloneMavenFixture() throws Exception {
        Path target = Path.of("target").toAbsolutePath();
        Path repo = target.resolve("lab-test-repository");
        publish(repo, "1");
        var dependencies = MavenDependencies.resolve(temp.resolve("cache"),
                List.of(new MavenDependencies.Repository("fixture", repo.toUri())), List.of(ROOT), false);
        try (var lab = LabSession.createWithDependencies(dependencies)) {
            assertFalse(lab.eval("if (sample.Extra.value() != 1) throw new AssertionError();").hasErrors());
            lab.exportProjectSkeleton(target.resolve("export-dependencies"), "export-dependencies");
        }
    }

    private void publish(Path repo, String version) throws Exception {
        Path classes = temp.resolve("classes-" + version);
        Files.createDirectories(classes);
        Path base = Files.writeString(classes.resolve("Base.java"),
                "package sample; public class Base { public static int value() { return " + version + "; } }");
        Path extra = Files.writeString(classes.resolve("Extra.java"),
                "package sample; public class Extra { public static int value() { return Base.value(); } }");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "--release", "17",
                "-d", classes.toString(), base.toString(), extra.toString()));
        for (String name : List.of("Base", "Extra")) {
            String artifact = name.toLowerCase(java.util.Locale.ROOT);
            Path dir = repo.resolve("fixture/cortexj/lab/" + artifact + "/" + version);
            Files.createDirectories(dir);
            String prefix = artifact + "-" + version;
            Path jar = dir.resolve(prefix + ".jar");
            try (var stream = new JarOutputStream(Files.newOutputStream(jar))) {
                var entry = new JarEntry("sample/" + name + ".class");
                entry.setTime(0);
                stream.putNextEntry(entry);
                Files.copy(classes.resolve(entry.getName()), stream);
            }
            String dependency = name.equals("Base") ? "" : "<dependencies><dependency><groupId>" + GROUP
                    + "</groupId><artifactId>base</artifactId><version>" + version + "</version></dependency></dependencies>";
            Path pom = Files.writeString(dir.resolve(prefix + ".pom"),
                    "<project><modelVersion>4.0.0</modelVersion><groupId>" + GROUP + "</groupId><artifactId>"
                    + artifact + "</artifactId><version>" + version + "</version>" + dependency + "</project>");
            checksum(jar);
            checksum(pom);
        }
    }

    private static void checksum(Path file) throws Exception {
        Files.writeString(Path.of(file + ".sha1"), HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(file))));
    }
}
