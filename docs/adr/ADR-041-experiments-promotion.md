# ADR-041 — Experiments 1.0.4

**Accepted on 2027-01-01.** The first audit covers
[main at 9823ff8](https://github.com/okostiukevych/CortexJ/commit/9823ff87f269a45f935b48b918b878b78f62d0f6)
for [#201](https://github.com/okostiukevych/CortexJ/issues/201) under
[#189](https://github.com/okostiukevych/CortexJ/issues/189).
[ADR-032](ADR-032-research-dod.md) already defines Research criteria.
This decision follows [ADR-031](ADR-031-graduation-runbook.md) and
[ADR-033](ADR-033-provenance-v2.md). The maintainer approved the scope
after [PR #301](https://github.com/okostiukevych/CortexJ/pull/301) resolved
E12 and E13 and CI passed. [Experiments 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/experiments-1.0.4)
is the first stable release of this contract. See the [migration guide](../../experiments/README.md).

## Context

Sections 138.1–138.3 cover run capture, provenance and the storage SPI.
The same record can drive a later evaluation, a Lab chart or a Research
bundle. Readers must distinguish a useful observation from a run with
enough evidence to repeat. Cleanup must preserve unrelated files even
when the original writer predates artifact inventories.

## Decision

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
new local regression methods failed on the original main revision. [PR #299](https://github.com/okostiukevych/CortexJ/pull/299)
addressed E1–E7. A second audit of
[1e2cd31](https://github.com/okostiukevych/CortexJ/commit/1e2cd310cc95bad63902f44c11de4a967397b03a)
reproduced E8–E11 on all three JDKs using a client compiled against RC1.
Seven regression checks failed on that revision, including the direct
and conversion planning paths. [PR #300](https://github.com/okostiukevych/CortexJ/pull/300)
addressed E8–E11. The next audit reproduced E12 and E13 on all three JDKs.
All five new regression tests failed on
[e8831c1](https://github.com/okostiukevych/CortexJ/commit/e8831c1be8e101871dc681e712311f7524d57736).

| Finding | Decision and regression coverage |
| --- | --- |
| P0 [E1][e1] · Cleanup deleted unrelated files inside legacy runs | Treat all v1 directories as read-only. They lack a bound run ID and a trustworthy file inventory. Refuse direct deletion and preflight the entire retention batch before removing the first candidate. `ExperimentIntegrityTest` covers a v2 candidate followed by v1 with an extra file. |
| P0 [E2][e2] · Equal basenames overwrote a copy | Never replace a previous copy. On collision try `2-<name>`, `3-<name>` and so on, including when that prefix is already taken. `ExperimentIntegrityTest` verifies three payloads, their digests and all original files after deletion. |
| P0 [E3][e3] · Replay accepted incomplete or contradictory inputs | Require provenance, matching schemas, environment, parameters, dataset and backend, a resolved model and an unambiguous seed. Reject conflicting seed metadata. V1 zero could mean an omitted seed. Keep it readable and refuse replay. Explicit v2 zero and complete v1 nonzero runs remain usable. Covered by `ExperimentReplayTest`. |
| P1 [E4][e4] · Reads accepted missing or changed copies | Validate all v2 names, counts and SHA-256 values on `get`, `list` and deletion. Refuse the read if any copy is missing, extra, renamed or modified. Preserve the recorded digest. `ExperimentIntegrityTest` also restores the original files and reopens the run. |
| P1 [E5][e5] · Strict capture accepted unsupported locks and placeholders | Check the Runtime schema major and allow a numeric minor. Refuse blank or padded unknown identities, common mutable aliases and branch refs before staging. `ExperimentReplayTest` exercises unsupported versions, a newer minor and an empty store after refusal. Callers remain responsible for resolving other references. |
| P1 [E6][e6] · Closing after a failed write published a run | Discard local staging after a failed artifact write or commit. Repeated termination is harmless. Legacy providers inheriting the default abort receive `UnsupportedOperationException` without committing. The TCK checks visibility after scope exit and repeated abort. `ExperimentIntegrityTest` and `ExperimentFailureTest` exercise local and legacy failure paths. |
| P1 [E7][e7] · Missing reports escaped CI | Require successful Experiments and North Star cases from both report scripts. Reopen uninterrupted and resumed runs, verify their metadata, metrics and copied bytes, exercise the BOM consumer and check both japicmp removal controls. |

### Runtime locks and Train integration

| Finding | Decision and regression coverage |
| --- | --- |
| P0 [E8][e8] · Different weight files gave identical replay inputs | Copy the complete pinned artifact identifier into `cortexj.model.file` independently of the optional digest. `ExperimentLockTest` reopens Q4 and Q8 captures with no hashes, compares an identical pin and checks different hashes for the same name. |
| P0 [E9][e9] · Train recorded dataset B while replay reported A | Compare the supplied `training.dataset`, `training.revision`, `training.backend` and primary `seed.training.0` with the experiment inputs. Fail on a conflict. `ExperimentTrainingListenerTest` exercises matching and conflicting completed runs through the actual listener. |
| P1 [E10][e10] · The planner wrote `selected` as a version | Carry the provider descriptor version through direct and converted candidates. Clear it when changing runtime IDs. Strict capture and replay reject missing versions and the `selected` and `0.0.0` placeholders. Covered by `LockfileTest`, `ConversionPlanningTest` and `ExperimentLockTest`. |
| P1 [E11][e11] · Invalid model digests survived replay | A supplied `cortexj.model.sha256` must contain exactly 64 hexadecimal digits. Canonicalize to lowercase in new captures and replay descriptors. Reject a different checksum algorithm when creating a Runtime lock. Check invalid inputs before staging and again on historical replay. |
| P0 [E12][e12] · A matching revision hid a different training model | Store the completed job's model ID and revision. Check both against the run. `ExperimentTrainingListenerTest` covers two model IDs at the same revision, absent revision, missing manifest and stale caller values. `ExperimentReplayTest` exercises the historical Train 1.0.4 layout and rejects contradictory capture before staging. |
| P1 [E13][e13] · Replay dropped named seeds | Carry every additional provenance seed into the descriptor's parameters. `ExperimentReplayTest` distinguishes shuffle seeds 7 and 8 on both v1 and v2, preserves nested names and checks duplicate and conflicting sources. |

These checks preserve the v2 storage layout. A file pin identifies a
specific artifact within the locked revision. The optional digest describes
its expected bytes. Capture validates the digest syntax without reading the
model. An older run that omitted a pin cannot recover it from the run ID.
Consult the original lock when distinguishing old variants. Reading a run
remains possible even when its metadata prevents replay.

### Training identity and named seeds

When `training.schema` is present, capture and replay require a supported
schema and matching `training.model`, `training.revision`, dataset, backend
and primary training seed. A job without a manifest gets the explicit
`unknown` marker. An absent revision clears any caller-supplied value.
These observations retain metrics and artifact paths. Only a complete,
consistent record can produce a training replay descriptor.

The published Train 1.0.4 listener omits the model ID. For new runs with
that listener, copy `training.model` from the completed job's verified
`result.manifest().orElseThrow().model().id()` before closing the run.
Never substitute the model selected at start. Keep historical runs without
the ID readable and refuse their replay. Records with no training marker
remain ordinary observations. Older writers did not identify completions
without a manifest, so readers cannot distinguish those from ordinary runs.

The primary seed stays in `RerunDescriptor.seed()`. Add each other named
seed to the descriptor copy under `seed.<name>` in signed decimal, including
zero. Accept identical duplicate values. Reject conflicting parameters,
including inconsistent `seed.seed` and `seed.training.0`. Preserve the stored
manifest and the record's original parameter map.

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

The release build on JDK 25 passed all 97 projects. Surefire reported
1,214 passed, 40 skipped and zero failures or errors. The run included
both Research container tests and five North Star tests.
All three architecture guards ran. The targeted matrix covered 57 tests
per JDK on 17, 21 and 25.
It includes 30 Experiments, 17 planner, five Train bridge and five North
Star tests. The 49-project compatibility build
used a local mirror of the published artifacts. Both Experiments removal
controls and the existing track and Runtime controls detected the breaks.
The exported Lab project passed its separate smoke test.

During #299 a client compiled against RC1 reopened actual runs written
by 1.0.3 on all three JDKs with the staged Experiments JARs. It retained the v1
metadata and copies, refused direct and age-based deletion and rejected
ambiguous v1 zero while permitting an explicit v2 zero seed.

During #300 a Java 17 client compiled against RC1 ran on JDK 17, 21 and 25
with that revision's staged Experiments JARs, Runtime RC1 and Train 1.0.4.
It distinguished files and digests, rejected unresolved provider versions
and malformed digests, accepted matching Train inputs and refused a
conflicting dataset.

For E12 and E13 the same Java 17 client binary, compiled against Experiments
RC1 and Train 1.0.4, ran on JDK 17, 21 and 25 with the staged Experiments
JARs. With the published Train listener, only a matching run supplied with
the actual training model ID could replay. With the updated listener the
same run replayed automatically. Both combinations rejected other models,
different or missing revisions and distinguished shuffle seeds 7 and 8 on
both schemas. The Train bridge passed japicmp against 1.0.4.
On JDK 21 the staged reader also reopened a fresh 1.0.3 run and refused
both deletion and replay with an ambiguous zero seed. Uninterrupted and
resumed North Star runs retained their metadata and artifact hashes with
both listeners. Replay succeeded with the updated listener and refused
the missing model ID with the unmodified Train 1.0.4 listener.

The original checkout passed both report scripts even with the Experiments
reports removed. The shared checks cover both modules, planner locks,
the Train listener and North Star readback on all applicable JDKs.
Both scripts rejected each missing report and each skipped case across
nine representative suites. All 36 negative checks failed for the
expected reason and both scripts passed again after report restoration.

| ADR-031 gate | Release evidence |
| --- | --- |
| 1. Public API | Pass for package scope. Both modules use `io.cortexj.experiments` or its `local` subpackage. No public `experimental.*` types. |
| 2. TCK and persistence | Local contract coverage. [#198](https://github.com/okostiukevych/CortexJ/issues/198), [#199](https://github.com/okostiukevych/CortexJ/issues/199), [#200](https://github.com/okostiukevych/CortexJ/issues/200) and [#230](https://github.com/okostiukevych/CortexJ/issues/230) are closed. The 30 tests include four provider-neutral scenarios, seven additional local contract cases, three integration cases, fourteen local regressions and two API tests. |
| 3. Independent version | Published both Experiments modules at 1.0.4 with parent and BOM 1.0.4-RC6. See the verified coordinates below. |
| 4. Binary compatibility | Both comparisons against RC1 passed. The permanent baseline uses the published 1.0.4 JARs. Removing `RetentionPolicy.keepLast(int)` or `LocalExperimentStore.root()` in isolated copies triggered `METHOD_REMOVED`. |
| 5. Smoke | Local readback passed for uninterrupted and resumed North Star runs with staged JARs. Each preserved model, fingerprint, seed 42, metrics and all three output hashes including the lockfile. The North Star test checks both paths. |
| 6. Public documentation | Updated the [guide](https://okostiukevych.github.io/CortexJ-site/docs/platform/experiments/), README, [maturity table](https://okostiukevych.github.io/CortexJ-site/docs/platform/), API tiers, roadmap, compatibility matrix and landing page. The label audit and strict MkDocs build passed. |
| 7. Decision | Accepted for the JDK 17+ API, store SPI, local implementation and replay inputs. External trackers remain follow-ups. |
| 8. §159 | The scope report below defines the supported surfaces and exit evidence for [#201](https://github.com/okostiukevych/CortexJ/issues/201) and [#189](https://github.com/okostiukevych/CortexJ/issues/189). |

## Release and verification

Historical shared releases already occupy 1.0.0 through 1.0.3.
[ADR-030](ADR-030-per-track-versioning.md) defines the campaign's 1.0.0 as
the first stable contract. The isolated `release_plan.py --only experiments`
rehearsal selected the two Experiments artifacts at **1.0.4**, parent and
detached BOM at **1.0.4-RC6**. Data, Tensor, Train and Research stay at
1.0.4. Runtime, Eval and Lab stay at 1.0.4-RC1. The [release tag](https://github.com/okostiukevych/CortexJ/tree/experiments-1.0.4) points to [a432d7f](https://github.com/okostiukevych/CortexJ/commit/a432d7f6bb4d08404b3912bef95daf725a2d4ac7).

The updated listener belongs to `cortexj-train-experiments`. Ship it with
fresh Train coordinates. An Experiments-only release keeps the existing
Train 1.0.4 binary and requires the explicit model ID step above for Train
replay. Do not overwrite any published Train artifact.

Runtime owns the new `ExecutionCandidate.runtimeVersion()` accessor,
its builder method and planner propagation. These changes ship with fresh
Runtime coordinates. Experiments still builds against the published RC1
Runtime API. Its older planner can emit `selected`. Supply a lock with the
verified provider version before strict capture. No new Runtime method is
required by the two Experiments JARs.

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

All 51 public files matched [CortexJ Maven](https://github.com/okostiukevych/CortexJ-maven/commit/500c6f04c5bd091b15ae30b69cd10eea26778bfb).
The six JARs, four POMs and three CycloneDX reports matched the
[release checksums](https://github.com/okostiukevych/CortexJ/releases/download/experiments-1.0.4/SHA256SUMS).
The release preserved 7,455 files in earlier version directories. An
external Maven client resolved the published BOM, Train listener and
local store and passed both tests on JDK 17, 21 and 25. The 49-project
compatibility build used byte-identical baselines for both modules.
The root POM sets `cortexj.experiments.baseline=1.0.4` and
`cortexj.compat.experiments.skip=false`.

## §159 scope report

1. **Problem.** JVM teams need to connect a training or evaluation result
   to the exact inputs and output bytes after the process exits.
2. **Gap.** Properties files alone cannot define a shared lifecycle, lock
   compatibility, replay eligibility or safe ownership rules across tools.
3. **Minimum solution.** Keep the store SPI, local provider, immutable
   snapshots and shared provenance schema. Use Runtime's lock contract.
4. **Acceptance.** Require E1–E13, the local TCK, actual v1 migration
   fixtures, two North Star readbacks and a clean consumer on supported JDKs.
5. **Runtime impact.** Dependency direction remains Experiments to Runtime
   API and provenance. Keep the architecture guards green.
6. **Support cost.** Test JDK 17, 21 and 25. No new native library or
   service. Budget disk for each copied file and linear I/O for hashing.
   Document any additional verification cost on listing runs.
7. **Exit.** The maintainer approved the scope after CI. The published
   artifacts, consumer tests, baseline checks and documentation audit
   provide evidence for all eight gates above.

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
[e8]: https://github.com/okostiukevych/CortexJ/blob/1e2cd310cc95bad63902f44c11de4a967397b03a/experiments/experiments-api/src/main/java/io/cortexj/experiments/ExperimentAutoCapture.java#L109-L119
[e9]: https://github.com/okostiukevych/CortexJ/blob/1e2cd310cc95bad63902f44c11de4a967397b03a/experiments/experiments-api/src/main/java/io/cortexj/experiments/ExperimentAutoCapture.java#L148-L179
[e10]: https://github.com/okostiukevych/CortexJ/blob/1e2cd310cc95bad63902f44c11de4a967397b03a/api/src/main/java/io/cortexj/planner/ModelLockfile.java#L230-L247
[e11]: https://github.com/okostiukevych/CortexJ/blob/1e2cd310cc95bad63902f44c11de4a967397b03a/experiments/experiments-api/src/main/java/io/cortexj/experiments/ExperimentAutoCapture.java#L115-L116
[e12]: https://github.com/okostiukevych/CortexJ/blob/e8831c1be8e101871dc681e712311f7524d57736/train/train-experiments/src/main/java/io/cortexj/train/experiments/ExperimentTrainingListener.java#L29-L41
[e13]: https://github.com/okostiukevych/CortexJ/blob/e8831c1be8e101871dc681e712311f7524d57736/experiments/experiments-api/src/main/java/io/cortexj/experiments/ExperimentAutoCapture.java#L211-L219
