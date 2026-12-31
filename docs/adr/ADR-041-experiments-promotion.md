# ADR-041 — Experiments 1.0.4

**Proposed on 2026-12-31. Pending CI and maintainer approval.** The audit covers
[main at 9823ff8](https://github.com/okostiukevych/CortexJ/commit/9823ff87f269a45f935b48b918b878b78f62d0f6)
for [#201](https://github.com/okostiukevych/CortexJ/issues/201) under
[#189](https://github.com/okostiukevych/CortexJ/issues/189).
[ADR-032](ADR-032-research-dod.md) already defines Research criteria.
This proposal uses [ADR-031](ADR-031-graduation-runbook.md) and
[ADR-033](ADR-033-provenance-v2.md). Keep Experiments incubating until
CI passes, the maintainer approves the contract and
the published artifacts pass verification.

## Context

Sections 138.1–138.3 cover run capture, provenance and the storage SPI.
The same record can drive a later evaluation, a Lab chart or a Research
bundle. Readers must distinguish a useful observation from a run with
enough evidence to repeat. Cleanup must preserve unrelated files even
when the original writer predates artifact inventories.

## Proposed decision

- Support JDK 17+ for `cortexj-experiments-api` and
  `cortexj-experiments-local`. Freeze `Experiment`, `ExperimentRecord`,
  `ExperimentStore`, `RetentionPolicy`, `ExperimentAutoCapture`, its
  `RerunDescriptor` and the public `LocalExperimentStore` operations.
  The only bundled provider is the local filesystem store.
- Stage runs privately. Publish a complete snapshot on successful close
  using an atomic directory move. Repeated close is harmless. Distinguish
  an explicit abort from a caller deliberately committing partial metrics.
  Require a local filesystem supporting atomic moves. Use one writer per
  run and serialize cleanup with other changes to its directory.
- Preserve historical model, seed and dataset values, including identifiers
  from before [Data 1.0.4](ADR-040-data-promotion.md). Read explicit v1,
  unmarked v1 and v2 without rewriting. Emit v2. Reject other markers.
  The provenance schema, Runtime lock schema and artifact versions evolve
  independently. Record the Runtime version and the locked platform version
  separately. Neither identifies the BOM.
- Treat `start` as observation. `captureLocked` binds caller-supplied
  identities to a resolved Runtime lock. Git capture requires explicit
  opt-in. A replay descriptor must identify consistent inputs. It cannot
  recover missing inputs or promise identical numerical outputs.
- Store independent copies of artifacts with SHA-256 digests. Keep runs
  indefinitely by default. Apply age or count limits only on request to
  committed, unpinned runs. Refuse unsafe cleanup before deleting anything.
  The local store owns its copies. Source files remain with the caller.

## Findings and regression coverage

The initial audit reproduced E1–E6 with a client compiled against RC1 on
JDK 17, 21 and 25. The legacy writer used published 1.0.3 JARs. All seven
new local regression methods failed on the original main revision. The
links below point to that revision.

| Finding | Decision and regression coverage |
| --- | --- |
| P0 [E1][e1] · Cleanup deleted unrelated files inside legacy runs | Treat all v1 directories as read-only. They lack a bound run ID and a trustworthy file inventory. Refuse direct deletion and preflight the entire retention batch before removing the first candidate. `ExperimentIntegrityTest` covers a v2 candidate followed by v1 with an extra file. |
| P0 [E2][e2] · Equal basenames overwrote a copy | Never replace a previous copy. On collision try `2-<name>`, `3-<name>` and so on, including when that prefix is already taken. `ExperimentIntegrityTest` verifies three payloads, their digests and all original files after deletion. |
| P0 [E3][e3] · Replay accepted incomplete or contradictory inputs | Require provenance, matching schemas, environment, parameters, dataset and backend, a resolved model and an unambiguous seed. Reject conflicting seed metadata. V1 zero could mean an omitted seed. Keep it readable and refuse replay. Explicit v2 zero and complete v1 nonzero runs remain usable. Covered by `ExperimentReplayTest`. |
| P1 [E4][e4] · Reads accepted missing or changed copies | Validate all v2 names, counts and SHA-256 values on `get`, `list` and deletion. Refuse the read if any copy is missing, extra, renamed or modified. Preserve the recorded digest. `ExperimentIntegrityTest` also restores the original files and reopens the run. |
| P1 [E5][e5] · Strict capture accepted unsupported locks and placeholders | Check the Runtime schema major and allow a numeric minor. Refuse blank or padded unknown identities, common mutable aliases and branch refs before staging. `ExperimentReplayTest` exercises unsupported versions, a newer minor and an empty store after refusal. Callers remain responsible for resolving other references. |
| P1 [E6][e6] · Closing after a failed write published a run | Discard local staging after a failed artifact write or commit. Repeated termination is harmless. Legacy providers inheriting the default abort receive `UnsupportedOperationException` without committing. The TCK checks visibility after scope exit and repeated abort. `ExperimentIntegrityTest` and `ExperimentFailureTest` exercise local and legacy failure paths. |
| P1 [E7][e7] · Missing reports escaped CI | Require successful Experiments and North Star cases from both report scripts. Reopen uninterrupted and resumed runs, verify their metadata, metrics and copied bytes, exercise the BOM consumer and check both japicmp removal controls. |

### Consequences for integrations

Train streams metrics before a job completes. Eval reads prior records as
baselines, Lab charts metrics and Research verifies artifact bytes
independently on export. A failure in training can still leave useful
metrics for a caller who closes the run. Call `abort()` to discard them.
Implementations must override `abort()` to pass the strengthened TCK.
Hashing on read adds I/O proportional to the stored bytes. A damaged v2
run also blocks listing and bounded retention until repaired.
Keep the original digest when a file changes.

## Promotion gates

The JDK 25 clean install passed all 97 projects. Surefire reported 1,202
passed, 40 skipped and zero failures or errors. All three architecture
guards ran. The 23 Experiments tests and five North Star tests passed
without skips on JDK 17, 21 and 25. The 49-project compatibility build
used a local mirror of the published artifacts. Both Experiments removal
controls and the existing track and Runtime controls detected the breaks.
The exported Lab project passed its separate smoke test.

On all three JDKs a client compiled against RC1 reopened actual runs
written by 1.0.3 using the staged Experiments JARs. It retained the v1
metadata and copies, refused direct and age-based deletion and rejected
ambiguous v1 zero while permitting an explicit v2 zero seed.

The original checkout passed both report scripts even with the Experiments
reports removed. The new shared checks cover both modules and the North
Star readback on all applicable JDKs. Both scripts rejected each missing
report and each skipped case across five representative suites. All 20
negative checks failed for the expected reason and both scripts passed
again after report restoration.

| ADR-031 gate | Evidence and outstanding work |
| --- | --- |
| 1. Public API | Pass for package scope. Both modules use `io.cortexj.experiments` or its `local` subpackage. No public `experimental.*` types. |
| 2. TCK and persistence | Local contract coverage. [#198](https://github.com/okostiukevych/CortexJ/issues/198), [#199](https://github.com/okostiukevych/CortexJ/issues/199), [#200](https://github.com/okostiukevych/CortexJ/issues/200) and [#230](https://github.com/okostiukevych/CortexJ/issues/230) are closed. The 23 tests include four provider-neutral scenarios, seven additional local contract cases, three integration cases, seven local regressions and two API tests. |
| 3. Independent version | Staging passed. No stable track tag or public promotion artifacts yet. See the release plan below. |
| 4. Binary compatibility | Both staged comparisons against 1.0.4-RC1 reported no changes. Removing `RetentionPolicy.keepLast(int)` and `LocalExperimentStore.root()` independently triggered `METHOD_REMOVED` against the staged 1.0.4 baseline during the audit. The PR checks both against public RC1 until promotion. Main still uses `none` and `true`. |
| 5. Smoke | Local readback passed for uninterrupted and resumed North Star runs with staged JARs. Each preserved model, fingerprint, seed 42, metrics and all three output hashes including the lockfile. The committed North Star test now checks both paths. |
| 6. Public documentation | Pending. Correct the site claims about identical run IDs, ordered parameters, CPU core capture and the `runs/<id>` layout. The store uses `<root>/<id>`. Document strict versus partial capture, retention, limits and dependencies. Update README, platform matrix, API stability and landing page after verification. Run the label audit and strict site build. |
| 7. Decision | Proposed. Maintainer approval and publication remain open. |
| 8. §159 | Draft below. Record the final evidence in #201 and #189. |

## Release plan

Historical shared releases already occupy 1.0.0 through 1.0.3.
[ADR-030](ADR-030-per-track-versioning.md) defines the campaign's 1.0.0 as
the first stable contract. The isolated `release_plan.py --only experiments`
rehearsal selected the two Experiments artifacts at **1.0.4**, parent and
detached BOM at **1.0.4-RC6**. Data, Tensor, Train and Research stay at
1.0.4. Runtime, Eval and Lab stay at 1.0.4-RC1. Recheck availability before
tagging `experiments-1.0.4`.

The shared `cortexj-platform-tck` belongs to Runtime. The reactor exercises
the stronger shared lifecycle scenario. Selective staging uses the published
RC1 TCK and independently checks the lifecycle in the local module. Ship
the updated shared suite with the next fresh Runtime coordinates. Keep
the published RC1 artifact intact.

The isolated JDK 25 build produced both binaries, sources, Javadoc and
CycloneDX metadata. SpotBugs reported zero findings. The original, mixed
and restored consumer scenarios each passed both tests. The consumer
checks both Experiments JAR versions, reopens a locked run with Unicode
and multiline values, verifies the seed and exercises abort and deletion.

After public verification set `cortexj.experiments.baseline=1.0.4` and
`cortexj.compat.experiments.skip=false`. Run compatibility checks against
the published JARs before changing maturity labels.

## §159 scope report

1. **Problem.** JVM teams need to connect a training or evaluation result
   to the exact inputs and output bytes after the process exits.
2. **Gap.** Properties files alone cannot define a shared lifecycle, lock
   compatibility, replay eligibility or safe ownership rules across tools.
3. **Minimum solution.** Keep the store SPI, local provider, immutable
   snapshots and shared provenance schema. Use Runtime's lock contract.
4. **Acceptance.** Require E1–E7, the local TCK, actual v1 migration
   fixtures, two North Star readbacks and a clean consumer on supported JDKs.
5. **Runtime impact.** Dependency direction remains Experiments to Runtime
   API and provenance. Keep the architecture guards green.
6. **Support cost.** Test JDK 17, 21 and 25. No new native library or
   service. Budget disk for each copied file and linear I/O for hashing.
   Document any additional verification cost on listing runs.
7. **Exit.** Confirm CI, approve the scope, verify the published
   release and baseline, update public documentation and record all eight
   gates. Keep #201 open until then.

## Follow-ups

- [#198](https://github.com/okostiukevych/CortexJ/issues/198) records MLflow
  and other external trackers as future adapters. Their implementation,
  ranking utilities and distributed coordination are outside this contract.
- [#207](https://github.com/okostiukevych/CortexJ/issues/207) owns Lab
  environment reporting across independently versioned tracks.
- [#189](https://github.com/okostiukevych/CortexJ/issues/189) tracks the
  remaining platform promotions.

[e1]: https://github.com/okostiukevych/CortexJ/blob/9823ff87f269a45f935b48b918b878b78f62d0f6/experiments/experiments-local/src/main/java/io/cortexj/experiments/local/LocalExperimentStore.java#L194-L217
[e2]: https://github.com/okostiukevych/CortexJ/blob/9823ff87f269a45f935b48b918b878b78f62d0f6/experiments/experiments-local/src/main/java/io/cortexj/experiments/local/LocalExperimentStore.java#L362-L377
[e3]: https://github.com/okostiukevych/CortexJ/blob/9823ff87f269a45f935b48b918b878b78f62d0f6/experiments/experiments-api/src/main/java/io/cortexj/experiments/ExperimentAutoCapture.java#L123-L133
[e4]: https://github.com/okostiukevych/CortexJ/blob/9823ff87f269a45f935b48b918b878b78f62d0f6/experiments/experiments-local/src/main/java/io/cortexj/experiments/local/LocalExperimentStore.java#L103-L161
[e5]: https://github.com/okostiukevych/CortexJ/blob/9823ff87f269a45f935b48b918b878b78f62d0f6/experiments/experiments-api/src/main/java/io/cortexj/experiments/ExperimentAutoCapture.java#L65-L91
[e6]: https://github.com/okostiukevych/CortexJ/blob/9823ff87f269a45f935b48b918b878b78f62d0f6/tck/platform/src/main/java/io/cortexj/experiments/tck/ExperimentStoreContract.java#L91-L98
[e7]: https://github.com/okostiukevych/CortexJ/blob/9823ff87f269a45f935b48b918b878b78f62d0f6/.github/scripts/check-tracks.py
