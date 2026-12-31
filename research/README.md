# Research workflows on Java 21+

[Research and NN 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/research-1.0.4)
is stable for cards, citations, storage, experiment replay and local NN
state on CPU and Vector. [ADR-039](../docs/adr/ADR-039-research-promotion.md)
records the [ten criteria](../docs/adr/ADR-032-research-dod.md), the scope
of the guarantee and the compatibility checks for both JARs.

## Install and replay

Use [CortexJ Maven](https://okostiukevych.github.io/CortexJ-maven/) and
import `io.cortexj:cortexj-bom:1.0.4-RC5`. Add `io.cortexj:cortexj-research`
for cards and bundles. For local layers add `io.cortexj:cortexj-nn` and
`io.cortexj:cortexj-tensor-cpu`. All three resolve to 1.0.4. See the
[Maven example and replay program](https://okostiukevych.github.io/CortexJ-site/docs/platform/research/)
and the [Vector setup](../tensor/README.md). Distributed scheduling
([#228](https://github.com/okostiukevych/CortexJ/issues/228)), GPU execution
and broader PyTorch interchange
([#229](https://github.com/okostiukevych/CortexJ/issues/229)) remain outside
this contract.

## Cards and citations

`CardStore` has independent model, dataset and experiment namespaces.
The local `FileCardStore` keeps JSON in `models/`, `datasets/` and
`experiments/` under a trusted, caller-owned root. Use the SPI for lookup.
An ID starts with an ASCII letter, digit, underscore or hyphen. Subsequent
characters can also include dots. The limit is 120 characters. The store
rejects symlinks, replaces files atomically, lists IDs in sorted order
and limits each file to 1 MiB. A model must have a nonblank model ID.
Saving a null card fails in all three namespaces. FileCardStore decodes
the proposed bytes with the corresponding schema reader before touching
the destination. A validation error leaves the previous card readable.

IDs are case-sensitive on every platform. New files use a tilde followed
by lowercase hex of the ASCII ID and the suffix `.json`. An exact legacy
filename remains readable. Saving the same ID creates an encoded file
which takes precedence. The original stays on disk. Back up the directory
before removing migrated originals. Older clients cannot see encoded writes.
Third-party providers can adopt experiment operations separately. The
default methods throw `UnsupportedOperationException`.

Card schema v1 preserves nullable model revisions, optional citations,
literal author lists and optional draft links. A link contains a run ID,
revision and dataset fingerprint. The experiment schema starts at v1 and
requires that link, model ID, backend and a string map of recorded metrics.
Use unit-bearing keys such as `elapsed.ns`. Readers reject unsupported
versions, duplicate keys, missing fields and numeric coercion.
[Fixtures](research/src/test/resources/cards) fix UTF-8 JSON and Markdown
for all three types. Changes require a new version and a migration path.

`BibTeXRenderer.toBibTeX` emits a braced misc entry.
`BibTeXRenderer.toCslJson` emits one UTF-8 CSL item with literal authors.
A bare identifier starting with `10.` maps to DOI. Other identifiers map to
a note. Year zero means unknown. The [benchmark](research/src/test/java/io/cortexj/research/ResearchWorkflowTest.java)
records a Java scalar square, backend, result and elapsed nanoseconds.
Only the deterministic result is compared during replay. Timing describes
this example on its original host.

## Portable experiment archive

Obtain the record from a trusted store after the run completes. Provide
linked model and dataset cards and all recorded files by simple filename.

```java
var record = store.get(runId);
var bundle = Cards.ExperimentBundle.recorded(record, modelCard, datasetCard);
ExperimentBundleExporter.export(bundle, zip, artifacts);
if (!ExperimentBundleExporter.verify(zip, record)) {
    throw new IOException("record and archive disagree");
}
var loaded = ExperimentBundleExporter.load(zip);
String report = BibTeXRenderer.toMarkdown(loaded.experimentCard());
```

Archive v2 includes the canonical run, JSON and Markdown for all three
cards, BibTeX, artifact bytes and a SHA-256 inventory. The original
manifest-only constructor still creates in-memory drafts. Exporting
those drafts now fails. Migrate to `recorded` and omit the metrics argument.
If supplied, metrics must equal the snapshot. The archive is limited to
256 entries and 32 MiB uncompressed. Loading never extracts or executes
entries. It checks artifact digests, inventory, links and rendered content.

`verify(zip)` checks internal integrity for v1 and v2. Only
`verify(zip, trustedRecord)` additionally compares the v2 run, including
measurements and artifact digests, against independent evidence. Keep that
record separate from the archive. Publisher authentication is external.
A v1 archive has no experiment card and cannot pass attribution. Re-export
from the original trusted record to migrate.

## NN state

Register distinct parameters and TensorModule children under unique,
nonblank path segments without dots. Shared state paths and cyclic trees
are unsupported. Loading checks all names and lengths before writing,
keeps gradients and attempts rollback on a backend write failure. Use
live writable tensors and exclude concurrent access during restore.

For a tree with multiple state entries, both `stateDict()` and
`loadStateDict()` require a distinct owning tensor with a tracked mutation
version for each parameter. Wrapping the same tensor in two variables
still shares memory. The current Tensor API cannot prove that two views
or externally managed arrays are disjoint, so multi-entry state rejects
them even if their values differ. For independent trainable parameters,
copy the values at construction with `ag.variable(t.toArray(), t.shape())`
for each slot. This changes weight sharing semantics. Tied weights are
outside the supported state format. Single-entry state can still use a
view or an untracked tensor.

Both shard layouts require a matrix shaped `[inputSize, batch]`.
Initialization values, uniform bounds and moment coefficients must be
finite. Distributed execution remains outside this local contract.

## Untrusted experiments

[ADR-028](../docs/adr/ADR-028-research-isolation.md) keeps Research
execution separate from Runtime loading. Call
`ContainerIsolationProfile.startUntrusted(worker, profile, image)` with an
explicit NOTEBOOK or TRAINING worker, a non-null profile and a trusted,
preloaded image. The image entrypoint must accept the corresponding
`notebook` or `training` argument and read experiment input on stdin.
The caller manages streams, timeout and process lifetime. Launch failure
propagates to the caller. There is no host execution fallback.

All three profiles require a numeric non-root identity, read-only root,
bounded memory, CPU and PID counts, no added host mounts, dropped
capabilities and no new privileges. [Docker run](https://docs.docker.com/reference/cli/docker/container/run/)
receives `--pull=never` and [network none](https://docs.docker.com/engine/network/drivers/none/).
The runtime must be configured and available locally. Trusted local
execution remains the application's explicit responsibility. Container
isolation depends on the host, image and runtime configuration.

Run the suite with `mvn -B -pl research/research,research/nn -am clean verify`.
For the opt-in container smoke test set
`-Dcortexj.test.image=python:3.12-alpine` with that image already installed.

To exercise both worker entry points, build the test fixture with
`docker build --network=none -t cortexj-research-worker:test research/research/src/test/worker`
and set `-Dcortexj.test.workerImage=cortexj-research-worker:test` on the
same Maven command. The fixture requires the Python base image. The worker
itself never pulls an image. The Linux JDK 25 CI lane requires both workers
to pass success and missing-image checks.
