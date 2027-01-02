import io.cortexj.lab.LabSession;
import io.cortexj.lab.MavenDependencies;
import io.cortexj.notebook.JupyterKernel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

/** Local kernel for the reference-client readiness check. The parent owns stdin. */
class JupyterSmoke {
    public static void main(String[] args) throws Exception {
        byte[] key = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
        try (var session = args.length == 1 ? LabSession.create() : lockedSession(Path.of(args[0]), Path.of(args[1]));
             var kernel = new JupyterKernel(session, key, -1, -1, -1)) {
            kernel.start();
            System.out.println(kernel.writeConnectionFile(Path.of(args[0])));
            System.in.read();
        }
    }

    private static LabSession lockedSession(Path directory, Path target) throws Exception {
        var repo = new MavenDependencies.Repository("fixture", target.resolve("lab-test-repository").toUri());
        var lock = Files.readString(target.resolve("export-dependencies/maven.lock"));
        return LabSession.createWithDependencies(
                MavenDependencies.replay(directory.resolve("cache"), List.of(repo), lock, false));
    }
}
