# CortexJ Lab

Use a full JDK 17 or later. The optional `cortexj-notebook` module adds
JeroMQ and the Jupyter adapter to `cortexj-lab-api`. [Lab and Notebook 1.0.5](https://github.com/okostiukevych/CortexJ/releases/tag/lab-1.0.5)
is stable within [ADR-042](../docs/adr/ADR-042-lab-notebook-promotion.md).

Configure [CortexJ Maven](https://okostiukevych.github.io/CortexJ-maven/).
Import `io.cortexj:cortexj-bom:1.0.4` or pin
`io.cortexj:cortexj-lab-api:1.0.5` for standalone sessions.
For Jupyter, use `io.cortexj:cortexj-notebook:1.0.5`, which includes Lab API.
Upgrade both modules together. Regenerate exports
to pick up the corrected handling of comments and null values. Schema 1
manifests remain readable.

Lab API depends on Runtime API, Data API and Experiments API. Add
`cortexj-starter-java17` for a Runtime implementation and choose a
provider and model compatible with your machine. Add
`cortexj-experiments-local` for a local run store. The JShell execution
JVM inherits the host classpath.

## Sessions and output

```java
import io.cortexj.lab.LabSession;
import io.cortexj.lab.SnippetResult;
import java.nio.file.Path;

try (LabSession lab = LabSession.create()) {
    SnippetResult result = lab.eval("int x = 21; x * 2");
    if (result.hasErrors()) throw new IllegalStateException(result.errors().toString());
    lab.exportProjectSkeleton(Path.of("demo"), "demo");
}
```

`LabSession.create(run)` copies `environment-manifest.json` into the
supplied open Experiments run. Close the session before committing the run.
The store includes the manifest in its artifact checksums. A standalone
session has the same environment available through `captureManifest()`.
Schema 1 records the session creation time, JDK, vendor, OS and architecture,
processor count, platform version, Lab dependencies, track versions and kernel
settings. The schema evolves independently of Experiments provenance.
The kernel key and process environment are excluded. Supply only non-secret
custom settings. The exported copy includes the selected BOM version.

The version of each component comes from its supplying JAR's Maven
metadata. Classes without that metadata (including exploded development
classes) report `unknown`. The module list includes Notebook when available
to the session. `cortexjVersion` identifies Runtime. Notebook reports its
own version in `kernel_info_reply`. Explicit version overrides are marked
by `override.<track>` in kernel settings. Keys must be nonblank and values
must be non-null.

A notebook cell can return a rendered value across the JShell JVM boundary.
Inline display content is limited to 1 MiB of UTF-8 including alternatives.
A large value is retrieved in chunks from the already evaluated JShell
variable. Exceeding the limit reports an evaluation error. For a Data
Frame, use `Displayable.table(frame).toWireToken()` for an escaped HTML
table and plain text fallback. Numeric charts reject missing samples.

```java
io.cortexj.lab.ChartRenderer.matrixHeatmapSvg("Weights", new double[][]{{0.1, 0.9}}).toWireToken()
```

A host application can also enqueue `session.display(ChartRenderer.experimentChartSvg(record))`
before an execution. The renderer selects numeric metrics from a completed
ExperimentRecord. Bar and line charts, Frame charts and matrix heatmaps use
SVG. HTML cards wrap trusted display content. Missing numeric samples fail
validation. Never execute untrusted notebooks or render untrusted raw HTML
or SVG. JShell runs Java code with the user's privileges.

### Scatter plots and histograms (development preview)

Use matching development builds of Lab API and Notebook. Evaluate each
expression in a separate cell with a nonempty numeric Frame named `frame`.

```java
io.cortexj.lab.ChartRenderer.frameScatterPlotSvg(frame, "Time (s)", "Loss").toWireToken()
```

```java
io.cortexj.lab.ChartRenderer.frameHistogramSvg(frame, "Time (s)", 8).toWireToken()
```

The scatter plot pairs columns by row in Frame order. Both axes are
linear, increasing rightward and upward. A constant axis is centered.
Use at most 4,096 pairs. For larger inputs, explicitly select a subset
such as `frame.head(4096)`. The renderer does not sample automatically.

The histogram scans the column for its range and counts observations
in 1–64 equal-width bins. Each bin includes its lower edge. Only the
last includes its upper edge. For a constant column, one bin holds all
rows. The vertical axis shows counts. For instance, two bins over
`[1, 2, 3]` give counts `[1, 2]`.

Column names label the axes, including any units. Use printable names
of up to 48 UTF-16 code units. Values retain their original units.
Missing, nonnumeric and non-finite samples fail the whole chart.
Jupyter sends SVG and a plain-text summary with the axis ranges and
point count or bin counts. Call `plainText()` to read it outside Jupyter.

### Page through a Frame (development preview)

For a large Frame, request a bounded page in each cell. The three-argument
overload is available on the development branch. The one-argument overload
continues to render the whole table.

```java
import io.cortexj.lab.Displayable;

Displayable.table(frame, 0, 25).toWireToken()
```

Use the next offset in the caption for the next cell, for example
`Displayable.table(frame, 25, 25).toWireToken()`. The offset is zero-based
and the caption shows one-based row numbers, the total row count and the
available previous and next offsets. Columns and rows keep their Frame order.
Both plain text and escaped HTML show `<null>` for a missing cell.

The page size is 1 through 1,000. An offset at or past the end returns
headers and zero rows. Negative offsets and invalid sizes are rejected.
The renderer reads only the requested cells by column index. Both display
formats together must fit in 1 MiB of UTF-8, including the caption and HTML
escaping. If a wide page exceeds this limit, use fewer rows or select fewer
columns. A single oversized value must be shortened before display.

## Export verification

Review generated code before running `mvn -f demo/pom.xml test`. This compiles
the exported Java 17 project and executes its JUnit smoke test. The project
uses BOM 1.0.4, the Java 17 starter and Lab API in the Lab 1.0.5 release.
Automatic export keeps the Lab BOM when the loaded Runtime
matches the version Lab was built with. After a Runtime upgrade it reads the
matching BOM from the loaded API. If that metadata is unavailable, use
`exportProjectSkeleton(target, projectId, bomVersion, cells)` with an explicit
compatible BOM. Configure the
[CortexJ Maven repository](../README.md#quick-start) for the generated project
as well, or install the matching source tree with `mvn clean install`.
Export supports Java imports, local declarations, statements and standalone
expressions from successful cells. Automatic export evaluates each expression
once, preserves trailing comments and prints `null` for null values, including
a null `char[]`. A populated `char[]` prints its characters.
JShell-only commands, variable redefinitions,
top-level methods and references to temporary JShell variables may need editing.
Silent requests, requests with `store_history=false`, user expressions,
failed cells and interrupted cells are excluded from automatic export.
Before writing, the Java compiler checks the source against the session
classpath without executing it. Missing declarations from excluded cells
fail this check. Runtime changes to existing objects cannot be inferred.
Use the explicit cell list overload for a curated Java program and add
any extra dependencies required by that program. Export to a fresh
directory to avoid replacing existing project files.

### Maven dependencies for a notebook (development preview)

Use the development build of Lab and add
`org.apache.maven.resolver:maven-resolver-supplier:1.9.27` with its
dependencies to the kernel host. Ordinary sessions do not need Resolver.
Declare one exact `groupId:artifactId:version` per line in a UTF-8 file
beside the notebook. For example, `dependencies.txt` could contain
`org.apache.commons:commons-math3:3.6.1`. Keep repository selection in
the host launcher. The following Java code runs before the first cell.

```java
import io.cortexj.lab.LabSession;
import io.cortexj.lab.MavenDependencies;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

var repositories = List.of(new MavenDependencies.Repository(
        "team", Path.of("team-maven-repository").toUri()));
var cache = Path.of("notebook-cache");
var libraries = MavenDependencies.resolve(cache, repositories,
        Files.readAllLines(Path.of("dependencies.txt")), false);
try (var lab = LabSession.createWithDependencies(libraries)) {
    var result = lab.eval("org.apache.commons.math3.util.FastMath.sqrt(64.0)");
    if (result.hasErrors()) throw new IllegalStateException(result.errors().toString());
    lab.exportProjectSkeleton(Path.of("math-demo"), "math-demo");
}
```

For Jupyter, pass this session to `JupyterKernel` and keep it open for
the lifetime of the kernel. Use `createWithDependencies(libraries, run)`
to attach the resolved environment to an open experiment. Each session
inherits the host classpath and adds its own JARs. Restart it to change
dependencies. This is classpath isolation between sessions. All Java code
still runs with the user's privileges.

**Resolution.** Supply an ordered list of unique repository IDs and local
`file:` or HTTPS locations. The directory above must already contain
the Maven repository layout, including POMs, JARs and checksums.
The host resolver uses the selected repositories and the supplied cache.
It ignores repositories declared by dependencies and does not import
Maven settings or add Central automatically. Use a trusted, dedicated
cache and keep its contents unchanged while sessions are open. Use
non-secret IDs. Credentials in URLs, query strings and fragments are
rejected. Authenticated sources can be staged in a local repository.

Lab collects compile and runtime JARs in breadth-first order. POM profiles
can select dependencies based on the current JDK and OS. Replay fails if
that selection changes the locked set. Conflicting versions also fail
resolution. Classifiers, snapshots, ranges, relocations,
additional `io.cortexj` artifacts and manifest classpaths are unsupported.
Duplicate classes across the extra JARs or with host libraries fail
before the first cell. Missing descriptors or artifacts also stop startup.

**Replay.** The schema 1 manifest stores the versioned lock under
`kernelSettings["maven.lock"]`. Export writes the same text to
`maven.lock`. It includes the repository IDs, requests, resolved
coordinates and SHA-256 hashes of the JARs and their POMs. It omits
repository URLs, cache locations and credentials. From a trusted export,
reuse the populated cache without contacting repositories.

```java
var locked = MavenDependencies.replay(cache, repositories,
        Files.readString(Path.of("math-demo/maven.lock")), true);
try (var lab = LabSession.createWithDependencies(locked)) {
    // Run the notebook with the verified libraries.
}
```

Passing `false` permits downloads. Replay checks the entire lock before
returning. To change the library set, resolve again and review the new lock.
The lock covers additional dependencies only. Keep the host JDK and
CortexJ libraries consistent between machines.

**Standalone build.** The export pins each additional JAR directly,
excludes further transitive expansion from these entries and checks the
resolved JAR hashes in Maven's `validate` phase. No third-party binaries
are copied. Supply the repositories separately in Maven settings and
review the generated project. Run `mvn -f math-demo/pom.xml clean test`.
After Maven has cached the libraries, BOM and plugins, repeat with
`mvn -o -f math-demo/pom.xml clean test`. Maven's local repository is
independent of the session cache.

## Kernel profile and CI

The [Jupyter messaging protocol](https://jupyter-client.readthedocs.io/en/stable/messaging.html)
profile targets 5.3. It supports heartbeat, signed kernel info, execution,
stdout/stderr, rich display, errors, completion, completeness hints, interrupts
and shutdown. Lab 1.0.5 publishes buffered output after evaluation. The
development branch adds live output as described below. Completeness hints
use delimiter matching.
Interactive stdin, arbitrary binary display buffers and a full frontend are
outside this profile. Each kernel uses a distinct session ID and sends
correlated busy and idle status events around shell requests. With
`stop_on_error=true` (the default), an error aborts queued execution
requests. Later requests are accepted. User expressions have individual
results or errors. Interrupts use JShell's cooperative stop mechanism.
Cancellation cannot roll back effects that a cell has already performed.
Code blocked in native calls may require process isolation.

### Live cell output (development preview)

The JShell child JVM uses UTF-8 for its default charset, stdout and stderr.
The host JVM keeps its own settings. Specify a charset explicitly when a
cell reads or writes files in another encoding.

A long-running cell may print progress to stdout and diagnostics to stderr.
Flush after each progress update. The kernel checks for output about every
25 ms while evaluation runs. It preserves the order observed at the host,
coalesces adjacent writes to one channel and retains incomplete UTF-8
characters across reads. The last pending chunks precede the result or
error and the final idle status. Each stream message carries the request's
parent ID. Silent requests produce no stream messages.

Each channel is capped at 1 MiB per execution. The live queue holds at
most 128 blocks of up to 8 KiB. When a slow consumer fills the queue the
producer stops enqueueing for that cell. Each affected channel receives
one `[output truncated]` marker at completion. A subscriber that disconnects
can miss published output. Reconnecting does not replay prior cells.

A standalone caller can pass a new `CellStreams` to the four-argument
`LabSession.eval` overload, drain it from another thread, then drain once
more after evaluation returns. `SnippetResult` retains its normal bounded
capture for existing callers. Avoid printing that capture again after
delivering the live chunks.

The kernel listens on IPv4 loopback with a nonempty signing key. Select
ephemeral ports with -1. Use a private directory for the connection file.
After successful construction the kernel owns the session. Closing it
closes the session. The caller removes the connection file after use.
POSIX creation uses mode 0600. Windows inherits directory ACLs. The test
client polls nonblocking receives with a deadline and checks signatures
independently. CI requires the live, cancellation and conformance suites
plus the exported Maven test on Linux, macOS and Windows with JDK 25.

The JDK 25 Linux lane also uses the optional Python Jupyter reference
client to check readiness and execution on the Java kernel. After the
Java tests, run `python .github/scripts/check-jupyter.py` with
`jupyter_client==8.10.0` installed in an isolated environment. The
[release consumer](../.github/scripts/test-release.py) loads a local
fixture with the offline worker test provider, checks the generated text
on IOPub, displays persisted metrics and verifies the managed manifest.
This test does not exercise inference with real model weights.

### Live training metrics (development preview)

Use development builds of `cortexj-notebook` and
`cortexj-train-experiments` on the kernel classpath. Add
`cortexj-experiments-local` for the local store. Train remains optional
for Lab. The published Train 1.0.4 and Lab 1.0.5 releases predate this
workflow.

Given a configured `TrainingJobs jobs`, a `TrainingPlan plan` and a
`LocalExperimentStore store`, start a run with the plan's provenance.
For the [four-step CPU example](notebook/src/test/java/io/cortexj/notebook/LiveTrainingMetricsTest.java),
use the following cell.

```java
var run = store.start("scalar", 42L, "fixture",
        io.cortexj.meta.ModelIdentity.of("scalar", "v1"), "cpu");
try (var live = new io.cortexj.train.experiments.LiveTrainingMetrics(run, "loss", 2, System.out)) {
    jobs.fit(plan, live);
} catch (RuntimeException | Error failure) {
    run.abort();
    throw failure;
}
run.close();
```

The first line reads `step 1  loss=1.0`. The next appears at step 3.
Successful completion flushes step 4. The interval is the minimum distance
from the last displayed step. Only names with a nonnegative integer step
such as `loss.1` advance the display. Older and duplicate steps, other
series and summaries such as `final.loss` still reach the experiment.
Backends without indexed metrics produce no progress lines.

Each listener serves one job. Completion detaches it. Closing early drops
pending output and ignores later callbacks. It does not stop training,
close the stream or commit the run. Use a fresh listener on retry and
abort the run to discard partial results on failure or cancellation.
Progress uses plain stdout with the same limits, silent mode and lack of
replay as live cell output. No background worker is required.

After a successful close, render the saved run in a new cell. The chart
uses the full record, including step 2, even if progress was truncated.

```java
io.cortexj.lab.ChartRenderer.experimentChartSvg(store.get(run.id())).toWireToken()
```
