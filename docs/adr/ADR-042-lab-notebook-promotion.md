# ADR-042 — Lab and Notebook 1.0.4

**Accepted on 2027-01-01.** [Lab and Notebook 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/lab-1.0.4) is stable in the scope below.
This is the audit for [#207](https://github.com/okostiukevych/CortexJ/issues/207)
under [#189](https://github.com/okostiukevych/CortexJ/issues/189), against
[main at 38155c2](https://github.com/okostiukevych/CortexJ/commit/38155c2c34e16c506c5beec43bbc9a863fb990ad).
All eight prerequisite issues (#190, #191, #193 and #202–206) are closed.
[PR #302](https://github.com/okostiukevych/CortexJ/pull/302) addressed L1–L12.
A subsequent review of [main at 36cc2b3](https://github.com/okostiukevych/CortexJ/commit/36cc2b3e1bbfef2aa995c2c4a31e99547e9b21c1)
identified L13 and L14 in automatic Maven export. [PR #303](https://github.com/okostiukevych/CortexJ/pull/303)
resolved both. The maintainer confirmed the CI matrix and approved this
contract after the merged code passed the reference-client and export checks.

The issue predates [ADR-030](ADR-030-per-track-versioning.md).
Both modules already have shared releases from 1.0.0 through 1.0.3.
[ADR-033](ADR-033-provenance-v2.md) covers provenance. Use this ADR and
reserve fresh coordinates only after rechecking the repository.

## Stable contract

- Support a full JDK 17+ and trusted Java snippets. Keep session evaluation,
  completion, structured results, bounded stdout and stderr, cancellation,
  display and export in `cortexj-lab-api`. The caller closes a standalone
  session. A successfully constructed kernel owns its session and closes it
  on shutdown. A managed Experiments run remains caller-owned.
- Keep `cortexj-notebook` optional. Freeze the public Java signatures in
  `io.cortexj.lab` and `io.cortexj.notebook` after the corrections below.
  Document the [Jupyter messaging](https://jupyter-client.readthedocs.io/en/stable/messaging.html)
  5.3 subset in the [Lab guide](../../lab/README.md). Cover connection
  files, loopback heartbeat, signed requests and replies, kernel info,
  execution, streams, results, errors, displays, completion, completeness
  hints, interrupt and shutdown. Require parent correlation and a stable
  kernel identity. Each stream currently buffers up to 1 MiB per execution.
- Support Frame tables, plan explanations, numeric plots, SVG heatmaps,
  completed experiment metrics and HTML cards. Specify size limits and
  observable failures. Keep raw HTML and SVG restricted to trusted inputs.
- Preserve readable schema 1 manifests, explicit versioning, managed
  artifact checksums and Java 17 Maven export for a documented subset.
  Require an explicit decision for cells that cannot be replayed.
  Document the starter and provider needed for interactive Runtime use.
- Limit cancellation to cooperative Java execution. Native calls may need
  process isolation. Frontend installation, interactive stdin, arbitrary
  binary buffers and sandboxing user code are outside this contract.

## Original findings at 38155c2

The next two tables retain the original reproducers and acceptance criteria.
The [verification section](#corrections-and-verification) records the subsequent
fixes and the regression tests now in the repository.

### P0

| ID | Observed behavior | Required regression |
|---|---|---|
| L1 | [Kernel info][shell] sends only a shell reply. Two requests each produced zero IOPub messages. With a generated connection file, JDK 25 and `jupyter_client` 8.10.0, `wait_for_ready(timeout=5)` timed out. On the same connection `6 * 7` returned 42 and idle. The current Java test checks only the handshake reply. | Exercise a fresh connection before any execute request. Require matching busy and idle around kernel info and the other supported shell requests. Verify readiness with an independent client. |
| L2 | An [early interrupt][control] can be acknowledged while JShell is preparing a snippet. [Cancellation][eval] calls stop once. After receiving `execute_input`, interrupt a block that sleeps 1.5 s then writes a marker. One of two trials on **each** of 17, 21 and 25 wrote the marker despite an OK interrupt reply and subsequent `KeyboardInterrupt`. Execution took 1,749–1,894 ms in these trials. | Coordinate cancellation from admission through actual execution. Test the startup window with a barrier, already-running code, subsequent reuse, shutdown and thread/port cleanup. Require the delayed write to be absent. This does not imply rollback of earlier effects. |
| L3 | [Execution][execute] ignores `stop_on_error`. Queue `1/0` with the flag true and immediately submit `int afterFailure=9;`. The second reply was OK and a subsequent read returned 9. | On error, stop the already queued work when requested, reply to affected callers, keep later requests usable and prove that explicit false continues the queue. |
| L4 | [History policy][execute] only controls the execution counter. [LabSession][eval] stores every successful snippet. A silent declaration and one with `store_history=false` both appeared in exported Main.java while the counter stayed at zero. Export can replay hidden side effects. | Ensure excluded code never enters automatic export. Test silent, explicit opt-out, ordinary history, errors and interrupted cells. Report dependencies on omitted state without reinserting the excluded source. |
| L5 | [Inline display][display] depends on the formatted JShell value surviving intact. A 2×2 heatmap reached `display_data`. A 20×20 zero matrix returned a truncated `CORTEXJ_DISPLAY_V1` string as `text/plain` on every JDK. A 100,000-character HTML body yielded a 21,844-character value that failed decoding. | Transfer complete MIME content over a bounded path independent of formatted JShell strings. Compare decoded content with the host rendering, including non-ASCII data and a defined oversize error. Never show a partial token as a successful plot. |
| L6 | [Manifest defaults][tracks] describe build-time versions. An external consumer of **published BOM RC6** loaded Data and Experiments 1.0.4 while Lab RC1 reported both as RC1. The [module list][manifest] omits Notebook even in a live kernel. Staged Lab 1.0.4 reports Runtime RC1 as its kernel implementation version. | Resolve actual component identities separately from platform and export BOM versions. Distinguish unknown values and caller overrides. Verify a mixed classpath, standalone and kernel sessions, the file attached to a run, and the exported manifest. Keep Runtime at its real version. |
| L7 | [History capture][eval] repeats a declaration for each JShell event and [source generation][export] infers imports from string prefixes. Successful cells `int a=1,b=2;`, a comment followed by an import, and `Thread.sleep(1);` each produced uncompilable Java. After `int existing=42; 1/0`, the next successful cell `existing+1` also exported without its declaration. | Preserve each source unit once, classify imports correctly and handle checked exceptions in both generated entry points. Exercise Maven compilation and execution. Reject dependencies on failed cells explicitly or require a curated list. |

### P1

| ID | Evidence and required action |
|---|---|
| L8 | [Reply construction][wire] echoes the client session. Two client identities received different sender IDs from one kernel. Use a persistent kernel ID, retain each original parent and test two clients plus restart. [Execute replies][execute] also returned an empty object for `user_expressions={"answer":"6*7"}`. Return keyed results and per-expression errors. Check the advertised Java language metadata against the [protocol](https://jupyter-client.readthedocs.io/en/stable/messaging.html). |
| L9 | [Frame display][frame] on a nullable LONG column containing 5 and null rendered the missing sample as numeric zero in the ASCII chart. The table reached the client as plain text only. Preserve missing values or reject them consistently with SVG. Supply an escaped rich table plus a readable text fallback and verify both over IOPub for §154.4. |
| L10 | A custom settings map with a null key produced the invalid JSON fragment `null: "x"` in [schema 1][manifest]. Validate both maps at the public boundary. Test invalid entries, escapes, Unicode and round-trip parsing with an independent JSON reader. |
| L11 | [Lab API's POM](../../lab/lab-api/pom.xml) pulls in the planner implementation. [ExecutionPlan](../../api/src/main/java/io/cortexj/planner/ExecutionPlan.java) is in Runtime API. Replacing the dependency with `cortexj-api` in a disposable copy passed all nine Lab API tests. Align with [ADR-016](ADR-016-track-boundaries.md), update module reporting and test the downstream dependency tree. The existing architecture guard checks the reverse direction. |
| L12 | The [original guide](https://github.com/okostiukevych/CortexJ-site/blob/77ba78de0bd1ab1059a9b070bc957ded53474a7a/site-docs/docs/platform/lab.md) calls a nonexistent two-argument table method, describes charts as future work and omits the Runtime implementation needed by its builder example. Notebook alone returned “No CortexJ platform implementation found on the classpath.” Add a tested starter-based example, a clean Lab consumer and permanent wire assertions for load, generation, persisted metrics and close. The generic [consumer](../../.github/scripts/consumer/pom.xml) exercises neither Lab artifact directly. |

## Export findings after PR #302

The [expression wrapper](https://github.com/okostiukevych/CortexJ/blob/36cc2b3e1bbfef2aa995c2c4a31e99547e9b21c1/lab/lab-api/src/main/java/io/cortexj/lab/LabSession.java#L164-L175)
failed on JDK 17, 21 and 25. All three new regression tests reproduced
the failures on JDK 25 before the fix.

| ID | Reproduction | Required behavior |
|---|---|---|
| L13 (P1) | After `int x = 21;`, JShell returned 42 for `x * 2 // answer`. The line comment consumed the end of the generated call. A semicolon before a line or block comment also broke compilation. | Preserve comments and literal text, compile as Java 17 and evaluate each expression once. |
| L14 (P0) | The compiler could not resolve `println(null)` between its `String` and `char[]` overloads. Reading `letters` after `char[] letters = null;` compiled but threw a null pointer exception in the generated Maven test. | Both forms print `null`. A populated character array still prints its characters. |

## Corrections and verification

The initial JDK 25 run against the original code failed all nine new
regression cases then present. The stronger Maven export smoke
failed compilation. PR #302 added a separate JSON round-trip test.
[Lab regressions](../../lab/lab-api/src/test/java/io/cortexj/lab/LabRegressionTest.java)
and [Notebook regressions](../../lab/notebook/src/test/java/io/cortexj/notebook/NotebookRegressionTest.java)
run under Surefire. The [report check](../../.github/scripts/check-lab.py)
requires all eight suites with zero skipped, errored or failed tests.

| Findings | Correction and evidence |
|---|---|
| L1, L8 | The shell sends correlated busy/idle events. Replies use a UUID per kernel and retain the original parent. The tests cover two clients, restart, language metadata and independent expression results and errors. The [reference client](../../.github/scripts/check-jupyter.py) connected using the generated file, passed readiness, received 42 and observed idle on JDK 25 with jupyter_client 8.10.0. |
| L2 | An admission flag spans the interval before JShell starts. A temporary worker retries cooperative stop while the same evaluation is active. Three early interrupts per run prevented the delayed write and the session remained usable. Existing tests cover an already sleeping cell, disconnect, worker termination and port reuse. |
| L3 | The shell snapshots queued requests before sending an error. An execution already waiting receives an aborted reply by default. Explicit false allows it to run. The next fresh request succeeds. |
| L4, L7 | History records eligible JShell source units once, including canonical imports. The compiler checks the generated Java 17 program before writing it. A missing declaration from a failed or hidden cell prevents export. The [Maven example](../../lab/lab-api/src/test/java/io/cortexj/lab/ChartRendererAndExportTest.java) now exercises a commented import, multiple declarations, a checked exception and a final expression. Compilation cannot infer changes to shared objects or external state. |
| L5, L9 | Read large tokens in bounded chunks from the existing JShell value. The tests compare a 20×20 Unicode-titled heatmap with the original SVG, round-trip 100,000 bytes of HTML, and reject more than 1 MiB. Nullable tables deliver escaped HTML and readable text. Missing chart samples are rejected. |
| L6, L10 | Read coordinates from the JAR supplying each type. Missing metadata produces `unknown`. Report Notebook separately from Runtime, mark explicit overrides, reject invalid map entries and parse escaped Unicode JSON independently. Consumer checks cover the live kernel, managed file and exported manifest. |
| L11 | Lab API now references Runtime API directly. [The track guard](../../.github/scripts/check-tracks.py) checks its production CortexJ dependencies against ADR-016. |
| L12 | The [standalone consumer](../../.github/scripts/consumer/src/test/java/io/cortexj/notebook/NotebookConsumerTest.java) tests a file load, text generation in a later cell, handle and platform close, and SVG from a persisted run. [Site PR #2](https://github.com/okostiukevych/CortexJ-site/pull/2) corrects dependencies, examples and ownership. Its strict MkDocs build passed. |
| L13, L14 | [LabSession](../../lab/lab-api/src/main/java/io/cortexj/lab/LabSession.java) emits a scoped Object initializer with a terminator on a separate line. A fresh local name avoids collisions with session variables. The generated code converts non-null character arrays to strings before printing. The tests run the generated Main in a separate JVM and assert its output, including a mutation, comment markers inside a string and a user variable named `$labValue`. The CI Maven project also exercises a trailing comment and both null cases. |

Pre-release tests ran on macOS arm64 with JDK 17.0.12, 21.0.8 and 25.0.4.
Each passed 31 Lab and Notebook tests without skips and the separate Maven
export test. On JDK 25, JaCoCo recorded 11 of 11 lines and 10 of 12
branches in `LabSession.exportSource`.
JDK 25 `clean install` passed across all 97 projects. The 274 Surefire
reports recorded 1,267 tests with 1,225 passes, 42 skips and zero failures
or errors. Two skips required explicit container image properties. A
separate run of `ResearchWorkflowTest` with those properties passed all
12 tests, including both container cases. The 40 remaining skips were
outside Lab and Notebook. The separate export smoke is excluded from
the reactor count.

The offline [worker fixture](../../worker/src/test/java/io/cortexj/worker/teststub/EchoStubProvider.java)
validates a local file and returns `stub-generated:ping`. This verifies
the JVM integration. A separate local check after PR #302 used TinyStories 15M Q4_0 with
`llama.cpp` and `gpuLayers=0` on all three JDKs. Jupyter cells loaded
the model, generated text, closed the model and platform, then returned
42 for `6 * 7`. The planner rejected an explicit CPU requirement on the
test Mac, so the successful runs used automatic device selection.
The same Jupyter workflow exported to Maven with BOM RC7 and ran
on JDK 17, 21 and 25 using the local model and server. The JDK 25
client also received the plan explanation as plain text over IOPub.
This checks integration without making a model quality or device guarantee.

## Lab 1.0 definition of done (§154)

| Criterion | Local evidence and remaining conditions |
|---|---|
| 1. Documented Java baseline | Pass. Full JDK 17+, both modules target Java 17. |
| 2. Jupyter workflow on supported systems | Local pass. [CI](../../.github/workflows/ci.yml) runs Java wire and export checks on Linux, macOS and Windows with JDK 25. Linux adds a reference-client check. The maintainer confirmed the matrix for #302 and #303. |
| 3. Interactive Runtime load and generation | The automated suite covers the offline provider. A separate local run used real model weights as described above. |
| 4. Rich Frame/table output | Pass. Escaped HTML and text fallback over IOPub. |
| 5. Charts, images and metrics | Pass. SVG, heatmap, HTML and persisted metric output verified. |
| 6. Reproducible environment | Pass for Maven JARs with component metadata and schema 1. |
| 7. Experiment provenance | Pass. Local store preserves the checksummed manifest with the selected versions. |
| 8. Documented Maven export | Local pass for the documented subset, including L13 and L14. Complex sessions require a curated program. |
| 9. Cancellation and cleanup | Local pass for cooperative Java execution. No native preemption guarantee. |
| 10. No required Python kernel | Pass. Only the optional independent test client uses Python. |

## Graduation gates and release rehearsal

| [ADR-031](ADR-031-graduation-runbook.md) gate | Status |
|---|---|
| 1. Public surface | No experimental packages in the eight public types. The [API tiers](https://okostiukevych.github.io/CortexJ-site/docs/reference/api-stability/) list all eight. |
| 2. SPI and TCK | No public Lab provider SPI or service registration. The client suite checks the wire contract. Runtime and Experiments own their providers. |
| 3. Independent version | Both modules published at 1.0.4 with parent and BOM 1.0.4-RC7. |
| 4. Binary compatibility | Both modules use the published 1.0.4 baseline. CI checks removal of one method per module. |
| 5. CI smoke | All 31 tests passed locally on JDK 17, 21 and 25. The maintainer confirmed CI on the three supported operating systems. |
| 6. Public labels | Updated the [guide](https://okostiukevych.github.io/CortexJ-site/docs/platform/lab/), README, index, maturity table, roadmap, compatibility matrix, API tiers and landing page. Strict MkDocs and the label audit passed. |
| 7. Promotion ADR | Accepted. The seven numbered follow-ups below remain outside the stable scope. |
| 8. Scope report | See §159 below for the verified scope and exit evidence. |

The rehearsal used the [published Maven snapshot](https://github.com/okostiukevych/CortexJ-maven/commit/500c6f04c5bd091b15ae30b69cd10eea26778bfb).
`release_plan.py --only lab` selected only parent and detached BOM
`1.0.4-RC7`, `cortexj-lab-api` and `cortexj-notebook` at `1.0.4`.
Runtime and Eval stayed at RC1. Data, Experiments, Train, Tensor and
Research stayed at 1.0.4. The release tag is `lab-1.0.4`.

JDK 25 local file staging with Pages, compatibility, SBOM and SpotBugs
profiles succeeded. Both modules had zero SpotBugs findings. Validation
covered 51 new or updated files, archived sources, Javadoc, Java 17
bytecode, POMs, CycloneDX metadata and checksums. Historical artifact
files were unchanged. The original, mixed and original-again
consumer runs each passed all three tests against local staging. Both japicmp comparisons against published RC1
reported no binary incompatibilities. The compatibility reactor passed
across 49 projects and produced 35 comparison reports, including both Lab
modules. An unchanged client compiled against RC1 ran on
the staged pair on all three JDKs. Temporary removal of `LabSession.isClosed()`
and `JupyterKernel.controlPort()` independently failed with `METHOD_REMOVED`
against the staged 1.0.4 binaries.

The staged JARs generated six separate Maven projects on each of JDK 17,
21 and 25. All 18 builds ran their generated tests. The control expression
and its three commented variants printed 42. Both the null literal and the
nullable character array printed `null`. The generated POMs selected BOM
`1.0.4-RC7`.

## Publication evidence

[Release commit 096f995](https://github.com/okostiukevych/CortexJ/commit/096f9951f3d43c83b4fe0005a12e9d1b92a6777b)
passed a clean install across 97 projects on JDK 25. Surefire reported
1,227 passed, 40 skipped and zero failures or errors with both container
fixtures enabled. The release includes [51 Maven files](https://github.com/okostiukevych/CortexJ-maven/commit/963048539aa398786bf1620a4815183712e3e195).
Each public file matched the publication tree. The [SHA256SUMS](https://github.com/okostiukevych/CortexJ/releases/download/lab-1.0.4/SHA256SUMS)
cover six JARs, four POMs and three CycloneDX files. No historical version
files changed. A standalone Maven consumer resolved BOM RC7 from an empty
cache, exercised the Jupyter wire suite and replayed a generated program
on JDK 17, 21 and 25. Both compatibility baselines matched the public JARs.
The [removal checks](../../.github/scripts/test-track-compat.sh) detected
both incompatible changes with the default Lab settings.

## Scope report (§159)

1. **User problem.** Iterate on Java model calls and data, inspect results
   and hand a reproducible program to another JVM developer.
2. **Integration gap.** JShell evaluates Java. The host still needs
   CortexJ display, run provenance, reproducible export and Jupyter events.
3. **Smallest adapter.** Retain [ADR-018](ADR-018-notebook-kernel-strategy.md).
   Adapt JShell behind the session and use the optional JeroMQ bridge.
4. **Acceptance.** Require all ten rows above, including real client
   readiness, correct cancellation and queue behavior, intact rich output
   and a Maven project that runs outside the reactor.
5. **Runtime impact.** Keep Runtime independent of Lab. Depend on public
   APIs in the session and isolate transport dependencies in Notebook.
6. **Support cost.** Budget one JShell execution JVM per session, five
   loopback sockets and three kernel workers per running adapter. Cover
   three operating systems and JDK 17, 21 and 25 as described above.
   No native plotting engine or Python kernel is required.
7. **Exit.** The maintainer confirmed CI for L1–L14 and approved the scope.
   The release, compatibility checks and [site](https://github.com/okostiukevych/CortexJ-site/commit/277f5c73e607de2b9f28d40401220d9c214ef820)
   cover the ten criteria above. Deferred work remains outside the guarantee.

## Follow-ups

The following features remain outside the 1.0.4 contract under [#207](https://github.com/okostiukevych/CortexJ/issues/207).

- [#304](https://github.com/okostiukevych/CortexJ/issues/304) Additional chart types
- [#305](https://github.com/okostiukevych/CortexJ/issues/305) Alternative JVM kernels
- [#306](https://github.com/okostiukevych/CortexJ/issues/306) Maven dependency bootstrap
- [#307](https://github.com/okostiukevych/CortexJ/issues/307) Frame table paging
- [#308](https://github.com/okostiukevych/CortexJ/issues/308) Streaming output during execution
- [#309](https://github.com/okostiukevych/CortexJ/issues/309) Live training metrics
- [#310](https://github.com/okostiukevych/CortexJ/issues/310) Audio displays

[#189](https://github.com/okostiukevych/CortexJ/issues/189) tracks the
campaign. Closed prerequisites provide historical evidence only.

[shell]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/notebook/src/main/java/io/cortexj/notebook/JupyterKernel.java#L455-L495
[control]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/notebook/src/main/java/io/cortexj/notebook/JupyterKernel.java#L300-L313
[execute]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/notebook/src/main/java/io/cortexj/notebook/JupyterKernel.java#L504-L554
[wire]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/notebook/src/main/java/io/cortexj/notebook/WireMessage.java#L86-L102
[eval]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/lab-api/src/main/java/io/cortexj/lab/LabSession.java#L97-L153
[export]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/lab-api/src/main/java/io/cortexj/lab/LabSession.java#L251-L351
[display]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/lab-api/src/main/java/io/cortexj/lab/Displayable.java#L42-L88
[tracks]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/lab-api/src/main/java/io/cortexj/lab/LabSession.java#L212-L245
[manifest]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/lab-api/src/main/java/io/cortexj/lab/EnvironmentManifest.java#L69-L121
[frame]: https://github.com/okostiukevych/CortexJ/blob/38155c2c34e16c506c5beec43bbc9a863fb990ad/lab/lab-api/src/main/java/io/cortexj/lab/Displayable.java#L90-L153
