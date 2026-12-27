# CortexJ Lab

Use a full JDK 17 or later. The optional `cortexj-notebook` module adds
JeroMQ and the Jupyter adapter to `cortexj-lab-api`. Build this checkout
with `mvn clean install` before trying the export example.

## Sessions and output

```java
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

A notebook cell can return a rendered value across the JShell JVM boundary.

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
uses the locally installed CortexJ BOM, Java 17 starter and Lab API. For
published versions configure the [CortexJ Maven repository](../README.md#quick-start).
Export supports Java imports, local declarations, statements and standalone
expressions from successful cells. JShell-only commands, variable redefinitions,
top-level methods and references to temporary JShell variables may need editing.
Use the explicit cell list overload for a curated Java program. Export to a fresh
directory to avoid replacing existing project files.

## Kernel profile and CI

The [Jupyter messaging protocol](https://jupyter-client.readthedocs.io/en/stable/messaging.html)
profile targets 5.3. It supports heartbeat, signed kernel info, execution,
stdout/stderr, rich display, errors, completion, completeness hints, interrupts
and shutdown. The kernel buffers each output stream up to 1 MiB per execution
and publishes it after evaluation. Completeness hints use delimiter matching.
Interactive stdin, arbitrary binary display buffers and a full frontend are
outside this profile. Interrupts use JShell's cooperative stop mechanism.
Code blocked in native calls may require process isolation.

The kernel listens on IPv4 loopback with a nonempty signing key. Select
ephemeral ports with -1. Use a private directory for the connection file.
POSIX creation uses mode 0600. Windows inherits directory ACLs. The test
client polls nonblocking receives with a deadline and checks signatures
independently. CI requires the live, cancellation and conformance suites
plus the exported Maven test on Linux, macOS and Windows with JDK 25.
