# Migration guide for CortexJ 1.0.4

## 1. Align the application dependencies

Replace the 1.0.3 BOM or any 1.0.4 release candidate BOM, including RC7,
with `io.cortexj:cortexj-bom:1.0.4`. If your application inherits
`cortexj-parent`, upgrade it to 1.0.4 as well. Remove explicit versions
from managed dependencies. For example, a Java 17 application can use
these elements inside its Maven project.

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
      <version>1.0.4</version>
      <type>pom</type>
      <scope>import</scope>
    </dependency>
  </dependencies>
</dependencyManagement>
<dependencies>
  <dependency>
    <groupId>io.cortexj</groupId>
    <artifactId>cortexj-starter-java17</artifactId>
  </dependency>
</dependencies>
```

Run `mvn dependency:tree -Dincludes=io.cortexj`. Expect Runtime 1.0.4,
Experiments API and Local 1.0.5, Lab API and Notebook 1.0.5 where used.
Data, Tensor, Train and Research stay at 1.0.4. Eval stays at 1.0.4-RC1.
For direct pins, upgrade both modules of each patch release together.
Keep your existing Java starter unless changing the application JDK.

## 2. Check the CLI and device selection

```sh
base=https://okostiukevych.github.io/CortexJ-maven/io/cortexj
curl -fLO "$base/cortexj-cli/1.0.4/cortexj-cli-1.0.4.jar"
java -jar cortexj-cli-1.0.4.jar doctor
```

For Parquet evaluation on JDK 17+, set `MODEL` and prepare a
[suite](https://github.com/okostiukevych/CortexJ/blob/1.0.4/eval/README.md).
Keep both JAR versions identical. On Windows use the platform classpath separator.

```sh
curl -fLO "$base/cortexj-cli-parquet/1.0.4/cortexj-cli-parquet-1.0.4.jar"
java -cp "cortexj-cli-1.0.4.jar:cortexj-cli-parquet-1.0.4.jar" \
  io.cortexj.cli.CortexJMain eval suite.yaml --model "$MODEL"
```

For CPU-only llama.cpp, use `requiredDevice(DevicePreference.CPU)` or
`gpuLayers=0`. Remove any conflicting positive layer count. Inspect the
new plan on the deployment host before enabling acceleration.

## 3. Preserve existing locks and experiment history

Keep original locks, run directories and dataset fingerprints. Older locks
can carry a placeholder platform version such as `0.1.0` or a provider
version of `selected`. Generate a fresh lock for a new run and verify the
provider version, model revision and file hash before strict capture.
Rebuild clients that inlined the old `CortexJInfo.VERSION` constant.

Experiments 1.0.5 records the loaded Runtime API version independently of
the lock. Experiments 1.0.4 recorded the Runtime version used to build
the store. Preserve this distinction when comparing historical runs.
With Train 1.0.4, supply `training.model` from the verified result manifest
before closing the run. See the [replay procedure](https://github.com/okostiukevych/CortexJ/blob/1.0.4/experiments/README.md#replay-and-migration).

## 4. Regenerate Lab exports

Use a full JDK 17 or newer. Keep schema 1 manifests. Export trusted cells
to a new directory, configure the CortexJ repository there and review
the generated POM and Java before running `mvn -f demo/pom.xml test`.
Expect BOM 1.0.4 for this release. If packaging stripped Runtime metadata,
use `exportProjectSkeleton(target, projectId, bomVersion, cells)` with
an explicit compatible BOM.

## 5. Verify before rollout

Run your application tests against the resolved dependencies. Compare
new plans with your saved device choices and verify one captured run
and one exported project if applicable. Download
[SHA256SUMS](https://github.com/okostiukevych/CortexJ/releases/download/1.0.4/SHA256SUMS)
and use `shasum -a 256 -c SHA256SUMS` from a mirror containing the listed
paths. For a single download, compare its SHA-256 with its manifest entry.
To roll back, restore the previous BOM, any explicit pins, the matching CLI
and your saved inputs. Keep new outputs separate from the old run directory.
