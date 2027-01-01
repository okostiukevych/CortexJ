import io.cortexj.lab.LabSession;
import io.cortexj.notebook.JupyterKernel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

/** Local kernel for the reference-client readiness check. The parent owns stdin. */
class JupyterSmoke {
    public static void main(String[] args) throws Exception {
        byte[] key = UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII);
        try (var session = LabSession.create();
             var kernel = new JupyterKernel(session, key, -1, -1, -1)) {
            kernel.start();
            System.out.println(kernel.writeConnectionFile(Path.of(args[0])));
            System.in.read();
        }
    }
}
