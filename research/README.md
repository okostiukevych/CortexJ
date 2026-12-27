# Research workflows on Java 21+

## Cards and citations

`CardStore` separates model and dataset IDs. The local `FileCardStore`
stores JSON in `models/` and `datasets/` under a caller-owned root. Use
a trusted directory without concurrent untrusted filesystem writers.
Names start with an ASCII letter, digit, underscore or hyphen and may also
contain dots after the first character. The maximum is 120 characters.
The store rejects symlinked card directories and files, uses atomic
replacement, lists IDs in sorted order and limits each file to 1 MiB.

Card schema v1 preserves nullable revisions, structured authors, optional
citations and an optional run link. A run link contains a run ID, model
revision and dataset fingerprint. Model cards include model ID, revision,
intended use, limitations and license. Dataset cards include fingerprint,
source, row count and license. Existing in-memory constructors remain
available. Archive export requires linked cards. Readers reject unsupported
versions, duplicate keys and missing fields. Changes to the wire shape need
a new version and an explicit migration. Keep existing fixtures readable
or document a migration before advancing the version.

`CardJson` renders and reads UTF-8 cards. `BibTeXRenderer` emits Markdown
and BibTeX with escaped fields. The [benchmark test](research/src/test/java/io/cortexj/research/ResearchWorkflowTest.java)
runs a scalar operation, records its inputs, elapsed time and result in
LocalExperimentStore, renders a linked card with a citation and replays
the exported data after removing the original input. The timing belongs
to this example only.

## Portable experiment archive

Call `ExperimentBundleExporter.export(bundle, zip, artifacts, metrics)`
with the run's provenance v2 manifest, both linked cards and the recorded
artifact checksums. Artifact maps use simple file names. Include the data
and parameters needed by the receiving application. Load with
`ExperimentBundleExporter.load(zip)` and use `run()`, `modelCard()`,
`datasetCard()` and `artifact(name)`. No entry is extracted or executed.

Archive v1 stores manifest.json, JSON and Markdown cards, citations.bib,
the artifact bytes and a canonical SHA-256 inventory. The manifest captures
the run ID, parameters, seeds, runtime environment, parent lineage and
metrics. Loading requires a matching inventory, artifact digests, run
links, model revision and dataset fingerprint. The limits are 256 entries
and 32 MiB uncompressed. Hashes establish internal consistency. Verify
publisher authenticity separately when accepting an external archive.
The replay example compares exact deterministic results. Timing is recorded
as an observation and can vary on another machine.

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

Run the suite with `mvn -B -pl research/research -am clean verify`.
For the opt-in container smoke test set
`-Dcortexj.test.image=python:3.12-alpine` with that image already installed.

## Research 1.0 checklist

| [ADR-032](../docs/adr/ADR-032-research-dod.md) criterion | Evidence or remaining work |
| --- | --- |
| 1. Card versioning | Versioned JSON cards and archive manifest |
| 2. Rendering | Markdown and JSON tests |
| 3. Citations | BibTeX and inline output covered. CSL-JSON round-trip remains a promotion check |
| 4. Store | CardStoreContract against FileCardStore |
| 5. Benchmark | LocalExperimentStore capture, card render and replay |
| 6. Isolation | Negative policy tests, opt-in Docker smoke |
| 7. Provenance | Linked model and dataset cards, run metadata and checksummed data |
| 8. Tensor foundation | Separate promotion decision #217 |
| 9. Boundaries | Runtime ArchitectureGuardTest |
| 10. Release gates | Maintainer review #227 under ADR-031 |
