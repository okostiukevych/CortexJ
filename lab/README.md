# CortexJ Lab

Use a full JDK 17 or later. The optional `cortexj-notebook` module adds
JeroMQ and the Jupyter adapter to `cortexj-lab-api`. [Lab and Notebook 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/lab-1.0.4)
is stable within [ADR-042](../docs/adr/ADR-042-lab-notebook-promotion.md).

Configure [CortexJ Maven](https://okostiukevych.github.io/CortexJ-maven/).
Import `io.cortexj:cortexj-bom:1.0.4-RC7` or pin
`io.cortexj:cortexj-lab-api:1.0.4` for standalone sessions.
For Jupyter, use `io.cortexj:cortexj-notebook:1.0.4`, which includes Lab API.
When upgrading from RC1, update both modules together. Regenerate exports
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

## Export verification

Review generated code before running `mvn -f demo/pom.xml test`. This compiles
the exported Java 17 project and executes its JUnit smoke test. The project
uses BOM 1.0.4-RC7, the Java 17 starter and Lab API in the Lab 1.0.4 release.
In a source build, automatic export keeps the Lab BOM when the loaded Runtime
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
Before writing, the Java compiler checks the source against the host
classpath without executing it. Missing declarations from excluded cells
fail this check. Runtime changes to existing objects cannot be inferred.
Use the explicit cell list overload for a curated Java program and add
any extra dependencies required by that program. Export to a fresh
directory to avoid replacing existing project files.

## Kernel profile and CI

The [Jupyter messaging protocol](https://jupyter-client.readthedocs.io/en/stable/messaging.html)
profile targets 5.3. It supports heartbeat, signed kernel info, execution,
stdout/stderr, rich display, errors, completion, completeness hints, interrupts
and shutdown. The kernel buffers each output stream up to 1 MiB per execution
and publishes it after evaluation. Completeness hints use delimiter matching.
Interactive stdin, arbitrary binary display buffers and a full frontend are
outside this profile. Each kernel uses a distinct session ID and sends
correlated busy and idle status events around shell requests. With
`stop_on_error=true` (the default), an error aborts queued execution
requests. Later requests are accepted. User expressions have individual
results or errors. Interrupts use JShell's cooperative stop mechanism.
Cancellation cannot roll back effects that a cell has already performed.
Code blocked in native calls may require process isolation.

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
