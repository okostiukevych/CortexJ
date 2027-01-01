import io.cortexj.inference.GenerationRequest;
import io.cortexj.planner.ExecutionCandidate;
import io.cortexj.planner.ModelLockfile;
import io.cortexj.stream.Token;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;

/** Compile once against the published baseline, then run unchanged against the candidate. */
public final class LegacyApiClient {
    public static void main(String[] args) throws Exception {
        if (new Token("old", 17, Collections.<String, String>emptyMap()).index() != 17
                || !"local".equals(ExecutionCandidate.builder("local").build().runtimeId())) {
            throw new AssertionError("Legacy API changed");
        }
        GenerationRequest.prompt("hello");
        Path file = Paths.get(args[0]);
        if (args.length > 1) {
            ModelLockfile.builder("org/a").revision("abc").runtimeId("cpu")
                    .runtimeVersion("selected").platformVersion(args[1]).build().writeTo(file);
        }
        ModelLockfile lock = ModelLockfile.readFrom(file);
        if (!"cpu".equals(lock.runtimeId()) || !"abc".equals(lock.revision())
                || !"selected".equals(lock.runtimeVersion())) {
            throw new AssertionError("Could not read the legacy lock file");
        }
    }
}
