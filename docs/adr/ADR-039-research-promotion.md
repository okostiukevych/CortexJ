# ADR-039 — Research and NN promotion review

**Accepted on 2026-12-29. Proposed on 2026-12-28.**
The changes for [#227](https://github.com/okostiukevych/CortexJ/issues/227)
address four correctness defects and six gaps in the initial review,
plus two data integrity defects found during candidate verification
on 2026-12-29.
The maintainer approved the scope below after confirming green CI for
[#291](https://github.com/okostiukevych/CortexJ/pull/291) and
[#292](https://github.com/okostiukevych/CortexJ/pull/292). The release evidence below
covers the published artifacts and independent compatibility checks.

The original review covered [main at 68b0471](https://github.com/okostiukevych/CortexJ/commit/68b04719b167c054b2d07f19a76f06bd1c0a0b3d).
[ADR-032](ADR-032-research-dod.md) defines the ten criteria. The original
issue predates [ADR-036](ADR-036-train-peft-promotion.md) for Train and PEFT.
ADR-037 and ADR-038 are reserved by [#228](https://github.com/okostiukevych/CortexJ/issues/228)
and [#229](https://github.com/okostiukevych/CortexJ/issues/229).
The seven dependencies of #227 are closed
(#190, #191, #193, #194, #217, #225 and #226), as is #232.

## Accepted contract

A Java 21 application can share a measured result with its model, dataset,
input artifacts and run metadata. A second application can verify the
archive against a separately obtained record, replay the computation
and restore NN parameters. The [guide](../../research/README.md)
describes the migration and supported operations.

- Versioned model and dataset JSON remain at v1. ExperimentCard starts at
  v1. Markdown and JSON use UTF-8. Citation authors are literal names.
  BibTeX export supports braced misc entries. CSL-JSON emits one item.
- CardStore IDs are case-sensitive in three independent namespaces.
  New local files have a distinct hex encoding. An exact legacy spelling
  remains readable until superseded. Saving preserves the old file.
  Legacy providers inherit explicit unsupported experiment operations.
  Model IDs must be nonblank. Each save rejects null and checks the
  serialized bytes against the corresponding reader before replacing a
  file. A failed validation preserves the previous card.
- Only an immutable ExperimentRecord from a trusted source can bind an
  export. Migrate manifest-only drafts to `ExperimentBundle.recorded`.
  Export checks identity, revision, fingerprint, environment, parameters,
  metrics, inventory and payload digests. Archive v2 includes JSON and
  Markdown experiment cards. The loader also checks rendered content.
- `verify(path)` checks internal integrity. `verify(path, trustedRecord)`
  compares the entire v2 run with independent evidence. A v1 archive can
  pass integrity checks and is never treated as an attributed result.
  The caller establishes trust in the supplied record. The archive alone
  cannot authenticate a publisher.
- TensorModule registers a tree of uniquely named parameters and
  TensorModule children. A validation failure leaves weights and gradients
  untouched. A backend write failure triggers rollback and exposes rollback
  errors as suppressed exceptions. Callers own the lifetime of writable
  tensors and exclude concurrent mutation. Shared parameter paths and
  arbitrary Module children cannot be serialized by this contract.
  In a tree with multiple state entries, both snapshot and restore require
  distinct owning tensors with tracked mutation versions. The check uses
  tensor identity across the complete tree. A second Variable can wrap the
  same handle. Views and untracked buffers may overlap even with distinct
  handles. Tensor 1.0.4 has no public storage range identity, so the check
  conservatively rejects these handles even for disjoint ranges. A single
  entry cannot collide with another path and keeps its previous behaviour.
- The numerical scope is local CPU and Vector on [Tensor and Autograd
  1.0.4](ADR-035-tensor-autograd-promotion.md). The shard tests exercise
  local mathematics. Pipeline scheduling, distributed execution
  ([#228](https://github.com/okostiukevych/CortexJ/issues/228)), GPU
  backends and general PyTorch interchange
  ([#229](https://github.com/okostiukevych/CortexJ/issues/229)) remain
  outside this contract. Untrusted execution follows
  [ADR-028](ADR-028-research-isolation.md) on a provisioned container host.

## Findings and regression evidence

The original diagnostic probes produced the same observations on JDK 21
and 25. The table maps those failures to permanent assertions in the
[NN suite](../../research/nn/src/test/java/io/cortexj/nn/StateAndShapeTest.java),
[workflow](../../research/research/src/test/java/io/cortexj/research/ResearchWorkflowTest.java),
[store contract](../../research/research/src/test/java/io/cortexj/research/CardStoreContract.java),
[schema tests](../../research/research/src/test/java/io/cortexj/research/CardSchemaTest.java)
and [citation tests](../../research/research/src/test/java/io/cortexj/research/CitationContractTest.java).

| Priority | Original finding | Regression requirement |
| --- | --- | --- |
| P0.1 | An internally consistent ZIP could reference an absent run or report 999 for a recorded 4. | Reject unbound exports, disagreeing links and supplied metrics. Compare to a different snapshot and reject attribution for the [original v1 fixture](../../research/research/src/test/resources/cards/archive-v1.fixture). |
| P0.2 | Rejecting a missing bias changed inference from 3 to 26. Duplicate names also hid active parameters. | Validate all paths and lengths first. Test late failure, unchanged inference and gradients, nested restore, duplicate paths, aliases and cycles. |
| P0.3 | ROW padded three input features or truncated five when four were required. | Check rank and feature count before every slice. Test both layouts on CPU and Vector, including two forwards and batch gradients. |
| P0.4 | Saving testcase overwrote TestCase on a case-insensitive volume. | Save and reopen both spellings in all namespaces. Check exact legacy lookup, update precedence and unique enumeration. |
| P1.1 | Fractional schema versions and row counts, including −0.5, silently converted to integers. ExperimentCard was missing. | Reject coercion and invalid experiment metadata. Preserve published v1 model and dataset wire shapes. |
| P1.2 | A null author failed at render time. Unlinked revisions disappeared. | Validate metadata, render the revision and compare six independent [UTF-8 fixtures](../../research/research/src/test/resources/cards). |
| P1.3 | Missing CSL-JSON and semantic citation checks. | Read the emitted BibTeX subset and CSL item independently. Check grouped authors, Unicode, special characters, year, venue, DOI and omitted fields. |
| P1.4 | The rendered card omitted benchmark measurements. | Assert the run ID, Java reference backend, scalar result and elapsed nanoseconds. Recompute from archived input after deleting the original. |
| P1.5 | Tests inspected arguments and one configured builder. | Run notebook and training workers with a local image and a missing image. Check container restrictions, no host fallback and fresh Runtime defaults after every launch. |
| P1.6 | NaN coefficients poisoned sharded moments. Xavier fan addition could overflow. | Check both coefficients, finite initialization and gradients, unchanged state after rejection and extreme fan sizes. |

### Candidate verification after [#291](https://github.com/okostiukevych/CortexJ/pull/291)

A separate JDK 21 consumer of the local candidate built from
[d08a53b](https://github.com/okostiukevych/CortexJ/commit/d08a53beed7a460ca81e862ae2dd963f11bfda16)
reproduced three failures. The shared store contract and NN suite now
exercise all three on every required CI run.

| Finding | Reproduction | Required behaviour |
| --- | --- | --- |
| P0.5 Card replacement | A blank model ID or null experiment overwrote a valid file. The next read failed. | Reject both writes. Reopen the store and compare the saved model, dataset and experiment. |
| P0.6 Shared weights | Two Variables referenced one Tensor. Loading 7 and 9 returned 9 for both entries. | Reject the state before any write. Preserve the mutation version, pending backward pass and values. Cover nested aliases, transfers, reshapes, slices, untracked arrays and independent tensors with equal values. |

## §161 evidence

| # | Criterion | Evidence in this change |
| --- | --- | --- |
| 1 | Schema | [CardJson](../../research/research/src/main/java/io/cortexj/research/CardJson.java), typed experiment card and v1 fixtures |
| 2 | Rendering | Exact UTF-8 JSON and Markdown for model, dataset and experiment |
| 3 | Citations | Deterministic BibTeX and CSL-JSON with independent semantic checks for the supported subset |
| 4 | Store | FileCardStore runs the shared contract in all three namespaces, including rejected replacements and reopen checks |
| 5 | Benchmark | Scalar capture, measured card and archive replay in the required workflow test |
| 6 | Isolation | [Worker fixture](../../research/research/src/test/worker/Dockerfile) required in Linux JDK 25 CI. Other hosts can opt in. |
| 7 | Provenance | [Record-bound export](../../research/research/src/main/java/io/cortexj/research/ExperimentBundleExporter.java), canonical inventory and independent attribution checks |
| 8 | Tensor foundation | Tensor and Autograd 1.0.4. [LinearGradientContractTest](../../research/nn/src/test/java/io/cortexj/nn/LinearGradientContractTest.java) compares CPU and Vector with the NumPy fixture. |
| 9 | Boundaries | [ArchitectureGuardTest](../../cli/src/test/java/io/cortexj/cli/ArchitectureGuardTest.java) covers both Research and NN. Runtime has no dependency on the track. |
| 10 | Documentation and graduation | [Release](https://github.com/okostiukevych/CortexJ/releases/tag/research-1.0.4), [guide](https://okostiukevych.github.io/CortexJ-site/docs/platform/research/) and both published baselines verified below. |

## Local verification

On 2026-12-29, the full JDK 25 `mvn -B -ntp clean install` built all 97 modules
with the two Docker test properties from the guide. Surefire recorded
1,156 passes, 40 skips and zero failures or errors. All 23 Research and
24 NN tests passed, including the v1 reader, the offline container,
both worker entry points and the five additional regression tests.
All three architecture tests passed. The Training, Tensor, Lab and
track checks passed, including 33 track artifacts and eight adapter suites.

The JDK 21 build of the two modules and their dependencies passed all
214 tests across 17 modules with the same two Docker fixtures.
The JDK 25 candidate build passed SpotBugs and japicmp for both
libraries against the published 1.0.4-RC1 references. The same external
JDK 21 consumer that found the three failures on d08a53b passed all four
checks using the rebuilt 1.0.4 JARs and BOM 1.0.4-RC4. Its fourth check
verified experiment replay and the result of inference after a rejected
restore.

The stricter card validation and state ownership rules above are
intentional behaviour changes for callers migrating from earlier versions.

The [Research check](../../.github/scripts/check-training.py) and
[NN check](../../.github/scripts/check-tensor.py) require successful
Surefire reports for the new tests. Local results do not certify hosted runs.

## Published release

The requested 1.0.0 coordinates already exist in the
[Maven snapshot](https://github.com/okostiukevych/CortexJ-maven/commit/003141c361d736c2080bbd3103c773fa23ab9900).
Following [ADR-030](ADR-030-per-track-versioning.md), we released Research and
NN at 1.0.4 with parent and BOM 1.0.4-RC4. Tensor and Train stay at 1.0.4
and the remaining groups at 1.0.4-RC1.

The [tag](https://github.com/okostiukevych/CortexJ/tree/research-1.0.4)
points to [9c7a12e](https://github.com/okostiukevych/CortexJ/commit/9c7a12ef28ce5791ffe089c1e56a5a7883267b42).
A clean export of that commit passed 47 tests, SpotBugs and both
comparisons with 1.0.4-RC1. A fresh repository copy preserved all 7,266
files in older version directories. The [consumer test](../../.github/scripts/test-release.py)
passed the original, mixed and restored BOM scenarios.

All 51 public [Maven files](https://github.com/okostiukevych/CortexJ-maven/commit/cfbaff0c6f5ccc694631838a0c4d40f3206e606b)
matched staging. [SHA256SUMS](https://github.com/okostiukevych/CortexJ/releases/download/research-1.0.4/SHA256SUMS)
covers four POMs, six JARs and three CycloneDX documents. A JDK 21
consumer with no cached CortexJ artifacts resolved the published BOM and
both libraries, replayed the result 4 and preserved the output 3 after
an invalid restore. It also rejected blank IDs, null replacements and
shared state. All four consumer tests passed.

The local JDK 25 compatibility build passed for all 49 selected modules.
Both downloaded japicmp references matched the public JARs byte for byte.
The method removal checks also passed for Runtime, Data, Tensor and Train.

## [ADR-031](ADR-031-graduation-runbook.md) gates

| Gate | Verification |
| --- | --- |
| 1. API | Both namespaces are free of experimental packages. The contract above defines the frozen surface. |
| 2. SPI and TCK | FileCardStore is the reference provider. CI requires the shared suite. The TCK is currently in test sources. Module and InitializationPolicy are user extension points. |
| 3. Release | Research and NN 1.0.4 are available with parent and BOM 1.0.4-RC4. See the checks above. |
| 4. Compatibility | The [root POM](../../pom.xml) enables japicmp against 1.0.4 for both modules. The [CI regression](../../.github/scripts/test-track-compat.sh) detected removal of `ExperimentBundle.checksumPresent()` and `ShardedLinear.shards()` in isolated copies. |
| 5. Smoke | The scalar replay asserts the rendered measurements. The maintainer confirmed green CI for #292. |
| 6. Documentation | The README, replay example, maturity table, landing page and API tiers reflect the approved scope. Strict MkDocs and the label audit passed. Nine public pages matched the [site build](https://github.com/okostiukevych/CortexJ-site/tree/f2f8309254d4d12f77d5e4e90560e8dd612b4e37). |
| 7. ADR | Approved for the scope above. Follow-ups are #228 and #229. |
| 8. Scope | See §159 below for the scope and exit conditions. |

## §159 scope report

1. **User problem.** Publish a reproducible experiment from the JVM and
   restore a module without risking an existing trained state.
2. **Gap.** General JVM JSON, citation and numerical libraries do not bind a
   CortexJ run to its dataset, checkpoint and measured output.
3. **Minimal solution.** Reuse the Experiments record, provenance manifest,
   existing store, Jackson and Tensor operations. Prefer a citation adapter
   and a test parser. Keep the current local container boundary.
4. **Acceptance.** Replay the scalar example from an archive. Verify the
   displayed result against the record. Pass every negative case above,
   the reference provider contract and CPU/Vector gradient fixtures.
5. **Runtime impact.** No reverse dependency. Research uses Experiments API, provenance and
   Jackson. LocalExperimentStore is test-scoped. Keep any record adapter
   independent of the local implementation. NN uses Tensor API and Autograd.
6. **Support cost.** Maintain JDK 21 and 25 coverage, CPU and Vector checks,
   two filesystem case behaviours and a provisioned offline Docker lane.
   No new native backend is proposed.
7. **Exit.** The maintainer approved the ten criteria after the regression
   suite passed. The public consumer, compatibility checks and documentation
   audit confirm the released scope. Track the outcome in
   [#227](https://github.com/okostiukevych/CortexJ/issues/227) and
   [#189](https://github.com/okostiukevych/CortexJ/issues/189).
