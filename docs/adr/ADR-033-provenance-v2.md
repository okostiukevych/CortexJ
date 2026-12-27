# ADR-033 — Provenance manifest v2

Status — accepted for Phase 2. Updates [ADR-020](ADR-020-provenance-schema.md).

## Decision and migration

The manifest owns its schema independently of the experiment store, artifact
version and Runtime model lockfile. Writers emit `schemaVersion=2` and record
run identity, seeds, parameters, platform details and output SHA-256 digests.
Readers support the current and immediately preceding version. An absent
marker denotes the original v1 layout. Explicit v1 stays v1 on read. Readers
reject malformed, older and newer markers. Upgrade readers before writers.
Keep existing run directories in place. Reading v1 requires no rewrite,
preserves available fields and leaves absent optional information unknown.
An old run without sufficient metadata cannot serve as a strict replay input.
The Runtime lock keeps its own schema. Pass the resolved lock to
`ExperimentAutoCapture.captureLocked` to bind an experiment to that plan.

## Managed capture (§138.2)

| Field | Source |
| --- | --- |
| CortexJ version | Maven-filtered platform version in the local store |
| JDK, OS and architecture | Java vendor and version, OS name and architecture |
| Accelerator | Explicit device identity, including CPU when applicable |
| Backend, runtime and platform versions | Runtime id, runtime version and platform version from the lock, with its schema |
| Model | Locked id and immutable revision, plus artifact SHA-256 when available |
| Dataset | Caller supplies the content fingerprint |
| Tokenizer and processor | Caller supplies both revisions |
| Hyperparameters and seed | Parameter map and explicit long seed, with the cortexj. prefix reserved |
| Git | Omitted by default. Supply the revision to opt in. No repository scan |
| Outputs | Local store hashes each artifact copied through Experiment.artifact |

Strict capture rejects missing, blank or unknown required identities and
common mutable model aliases. Callers must resolve immutable revisions before
capture. The simpler capture and start methods support partial observations.
Compare repeated runs by model, dataset, versions, parameters, seeds and
artifact content. Exclude run id, creation time and machine-specific identity
(OS, JDK, hardware and accelerator) when comparing across hosts. Preserve
those fields in the original manifest for diagnosis.

## Lifecycle

The local store publishes on close by atomic directory move. Abort discards a
pending run. Retention is unbounded by default. Call `applyRetention` explicitly
with `RetentionPolicy.keepLast(n)` or `new RetentionPolicy(n, maxAge)`.
Zero count and null or zero age disable the respective limits. Either exceeded
limit can expire an unpinned run. Set parameter `retention.keep=true` before
close to protect a run, including a baseline needed for later comparisons.
Cleanup skips pending and pinned runs and refuses unsafe deletion. Each deleted
run takes its own manifest and artifact copies with it. Keep the source data
and external model artifacts separately.

Third-party stores can run the provider-neutral `ExperimentStoreContract` in
`tck/platform`. MLflow and other external trackers are follow-up integrations.
