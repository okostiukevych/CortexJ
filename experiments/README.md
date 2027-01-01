# Experiments 1.0.4

Save the inputs, metrics and output files of a run, then reopen it in a
different process. [Experiments 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/experiments-1.0.4)
stabilizes the Java 17+ API and local filesystem store under
[ADR-041](../docs/adr/ADR-041-experiments-promotion.md).
A replay descriptor identifies the inputs. Reproducing numerical results
also depends on the execution environment.

## Install

Import the BOM when combining tracks. For a standalone store, pin
`io.cortexj:cortexj-experiments-local:1.0.4` directly. It brings in
`cortexj-experiments-api`. The API alone is sufficient to implement a provider.

```xml
<repositories>
  <repository>
    <id>cortexj</id>
    <url>https://okostiukevych.github.io/CortexJ-maven/</url>
  </repository>
</repositories>
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>io.cortexj</groupId>
      <artifactId>cortexj-bom</artifactId>
      <version>1.0.4-RC7</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>io.cortexj</groupId>
    <artifactId>cortexj-experiments-local</artifactId>
  </dependency>
</dependencies>
```

## Save a result and reopen it

Run this example in a writable directory with JDK 17 or later. The fixture
uses a short dataset identifier. In production, supply the actual dataset
fingerprint and an immutable model revision.

```java
import io.cortexj.experiments.ExperimentAutoCapture;
import io.cortexj.experiments.local.LocalExperimentStore;
import io.cortexj.meta.ModelIdentity;
import java.nio.file.Files;
import java.nio.file.Path;

public class CaptureRun {
    public static void main(String[] args) throws Exception {
        Path root = Path.of("experiments");
        var store = new LocalExperimentStore(root);
        var model = ModelIdentity.of("example/ranker", "rev-17");
        Path output = Files.createTempFile("scores-", ".csv");
        Files.writeString(output, "id,score\n1,0.91\n");
        var run = store.start("ranking", 42L, "fixture-v1", model, "cpu");
        try {
            run.parameter("seed.shuffle", "7");
            run.metric("accuracy", "0.91");
            run.artifact(output);
            run.close();
        } catch (Exception failure) {
            run.abort();
            throw failure;
        }
        Files.delete(output);
        var saved = new LocalExperimentStore(root).get(run.id());
        var inputs = ExperimentAutoCapture.rerunDescriptorOf(saved);
        System.out.println(inputs.model() + " seed=" + inputs.seed()
                + " shuffle=" + inputs.parameters().get("seed.shuffle")
                + " copies=" + saved.artifacts().size());
    }
}
```

Expected output is `example/ranker@rev-17 seed=42 shuffle=7 copies=1`.
The store owns a copy of the CSV. The source remains yours to delete.
Each run gets a unique ID, even when all inputs match.

## Choose how much to capture

| Entry point | What it records |
| --- | --- |
| `store.start(...)` | A pending observation. Add parameters, metrics and files before closing. A partial observation can be useful even when replay is unavailable. |
| `ExperimentAutoCapture.capture(...)` | A complete set of basic inputs, parameters and metrics. The helper closes the run and returns the saved record. |
| `ExperimentAutoCapture.captureLocked(...)` | A resolved Runtime lock, accelerator, tokenizer and processor revisions, plus an optional explicit Git revision. The `cortexj.` parameter prefix is reserved. |

The local manifest includes the Runtime version, JDK vendor and version,
OS and architecture, hardware identity and creation time. Strict capture
preserves the lock's platform version separately. It records the pinned
model filename and validates an optional 64-digit hexadecimal SHA-256.
The caller verifies the actual model bytes. Runtime 1.0.4-RC1 can put
`selected` in a generated lock. Supply the verified provider version
before strict capture. Git metadata is opt-in.

Source builds read the platform version from the loaded Runtime API. Older
API JARs can supply their Maven metadata. The published Experiments 1.0.4
store records the Runtime version used when the store was built. When
comparing runs across Runtime upgrades, retain the original lock file.

## Replay and migration

- Read explicit or unmarked v1 runs in place. New writes use v2. A legacy
  zero seed is ambiguous and cannot drive replay. An explicit v2 zero is valid.
  Keep historical dataset fingerprints with their original algorithm.
- `rerunDescriptorOf` checks the stored inputs for consistency. The primary
  seed is available through `seed()`. Other seeds use `seed.<name>` in
  `parameters()`. Conflicting values prevent replay. Compare parameter maps
  by content. Their iteration order can change after reopening.
- With `cortexj-train-experiments:1.0.4`, the listener omits the trained
  model ID. After a successful job and before closing the run, copy it from
  the verified result manifest with
  `run.parameter("training.model", result.manifest().orElseThrow().model().id())`.
  Require a resolved revision. A historical training record carrying
  `training.schema` without the model ID remains readable for inspection.
  Replay refuses to infer that ID from the original request.

## Commit, verify and clean up

Use a local filesystem supporting atomic directory moves. Keep one writer per
run and serialize cleanup with other changes. Closing commits even if an
unrelated operation failed inside a try-with-resources block. Call `abort()`
before closing to discard a partial run. Repeated termination is harmless.

Each committed directory `<root>/<id>/` contains `manifest.properties`,
`metrics.properties` and `artifacts/`. The store prefixes equal filenames
with `2-`, `3-` and so on. Reads, listing and deletion verify every v2
artifact against the recorded inventory and SHA-256. Allow for this I/O
when listing large runs. A damaged copy blocks listing and bounded cleanup.

Retention defaults to unlimited. Set `retention.keep=true` as a run parameter
before close to protect a baseline. To retain the ten newest unpinned runs,
call `store.applyRetention(RetentionPolicy.keepLast(10))` explicitly.
`new RetentionPolicy(10, Duration.ofDays(30))` also expires older runs.
Either limit can trigger deletion. Only committed, verified and unpinned
v2 runs are eligible. A legacy deletion candidate stops the batch before
any deletion. Archive v1 directories separately.

The local store is the bundled provider. External trackers such as MLflow,
distributed coordination and ranking utilities remain follow-ups.

[Release checksums](https://github.com/okostiukevych/CortexJ/releases/download/experiments-1.0.4/SHA256SUMS)
use paths relative to [CortexJ Maven](https://okostiukevych.github.io/CortexJ-maven/).
See [Data](../data/README.md), [Train](../train/README.md) and [Research](../research/README.md).
