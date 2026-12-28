# ADR-036 — Train and PEFT 1.0.4

**Accepted on 2026-12-28.** The maintainer approved the two CPU paths below
for [#224](https://github.com/okostiukevych/CortexJ/issues/224).
[ADR-035](ADR-035-tensor-autograd-promotion.md) covers Tensor and Autograd.
[ADR-030](ADR-030-per-track-versioning.md) requires fresh coordinates because
Train 1.0.0 was already published. The first stable Train contract uses
`train-1.0.4`, parent and BOM 1.0.4-RC3. Tensor stays at 1.0.4 and Runtime
dependencies stay at 1.0.4-RC1. Runtime 1.0.3 remains the general release.

## Accepted contract

A JVM application must be able to resume training with its optimizer history,
identify the exact inputs and load the resulting adapter into Runtime.
The contract covers two CPU paths.

- **Scalar reference.** `TrainingJobs.fit(plan, listener)` and
  `start(plan)` with `adapterMode=rank-one-v1` execute the Java loss and
  checkpointable optimizer. DJL or an explicit Remote worker projects
  F32 values. The [North Star example](../../examples/north-star) uses a
  local reference projection to keep the ONNX deployment test portable.
- **DJL decoder.** `start(request)` uses CPU F32 LoRA, masked causal loss,
  AdamW and warmup. Require the same model, inputs, options and execution
  environment for exact replay. The miniature decoder establishes recovery.
  A provisioned GGUF test establishes deployment for the fixture below.

`Trainer` is an interface. `Trainers` constructs plans and `TrainingJobs`
executes them. Data-bearing plans that would discard Java policy objects
now fail before dispatch. Use a request for native training. The tiny DJL
SGD example exports only a first-layer delta. GPU, native half precision,
QLoRA, generic remote submission, distributed training, alignment and
cross-engine parity remain outside this contract.

### API and follow-ups

The JDK 17 API covers request and plan construction, `TrainingJobs`, the
`Trainer` interface, scalar loss and checkpointable AdamW, precision negotiation,
memory planning, step listeners, provenance verification and LoRA artifacts.
The provider contract covers `TrainingBackend` and `AdapterTraining.Provider`
as exercised by the shared TCK. A synchronous projection worker does not
provide a general remote fine-tuning service. The interface makes no
cancellation guarantee. The DJL CPU path was verified on JDK 21, macOS arm64.
Other native environments need independent qualification.

- [#179](https://github.com/okostiukevych/CortexJ/issues/179) tracks two general FULL backends.
- [#228](https://github.com/okostiukevych/CortexJ/issues/228) tracks distributed training and multinode contracts.
- [#229](https://github.com/okostiukevych/CortexJ/issues/229) tracks broader PyTorch interchange and deployment.
- [#178](https://github.com/okostiukevych/CortexJ/issues/178) tracks CUDA verification. Alignment, QLoRA and native half precision remain experimental.

## Findings and regression evidence

| Finding on main | Change and regression |
| --- | --- |
| P0-1. Demo used literal factors and a placeholder checksum | [ResumedDeploymentTest](../../examples/north-star/src/test/java/io/cortexj/examples/northstar/ResumedDeploymentTest.java) compares resumed and uninterrupted exports, checks the lockfile, merges the trained factors into an ONNX graph, observes different output from the base and rejects modified bytes. [LoRAAdapterTest](../../train/train-peft/src/test/java/io/cortexj/train/peft/LoRAAdapterTest.java) checks the full configuration including dropout and multiple targets. |
| P0-2. Decoder restarted AdamW and lost partial accumulation groups | [DecoderState](../../train/train-djl/src/main/java/io/cortexj/train/djl/DecoderState.java) saves both moments, F32 factors, shapes, epoch and global update count. Each epoch flushes the final group at its actual size. [BackendLlmLiveTest](../../train/train-djl/src/test/java/io/cortexj/train/djl/BackendLlmLiveTest.java) compares losses at updates 5–8 and export digests for 2+2 and 4 epochs. Changed revision, seed, warmup or accumulation fails restore. |
| P0-3. Requested policies and recorded inputs diverged from execution | [TrainingJobs](../../train/train-api/src/main/java/io/cortexj/train/TrainingJobs.java) rejects unsupported policies. The tiny model honors epochs, rate and seed. [DecoderRun](../../train/train-djl/src/main/java/io/cortexj/train/djl/DecoderRun.java) resolves effective options, hashes decoded weights, configuration, tokens and masks, and binds the checkpoint to the run. The v2 manifest records effective policies, starting counters and parent digest. |
| P1-1. Invalid strategies, dimensions and numeric options reached loading | [BackendLlmGatesTest](../../train/train-djl/src/test/java/io/cortexj/train/djl/BackendLlmGatesTest.java) exercises rejection before loading. The backend validates targets, supervision, vocabulary, split, device and memory with checked arithmetic. The tiny estimate includes the hidden width and square export buffer. |
| P1-2. Listeners only saw the final result map | [ExperimentTrainingListenerTest](../../train/train-experiments/src/test/java/io/cortexj/train/experiments/ExperimentTrainingListenerTest.java) verifies that a failed second projection leaves the first loss visible. Built-in loops emit step events as they run. The job signals completion once on success. The default SPI overload preserves legacy providers. |
| P1-3. Native tests could skip and the documented plan failed compilation | [CI](../../.github/workflows/ci.yml) adds a macOS arm64 DJL lane. [Report checks](../../.github/scripts/check-training.py) require successful test cases. The [external consumer](../../.github/scripts/consumer/src/test/java/RatingPlan.java) compiles the corrected [site example](https://github.com/okostiukevych/CortexJ-site/pull/1) and validates its plan. |

### Follow-up after #289

The initial miniature run missed three failures on
[main at e35b800](https://github.com/okostiukevych/CortexJ/commit/e35b800a47177faedd1eb4a76ec76f0e02ffa552).

| Finding | Correction and regression |
| --- | --- |
| P0. A multithreaded resume could diverge from uninterrupted training. | `DecoderState` reads finite gradients, clears the native accumulator in place and closes its temporary handle. [LmTrainingLoopTest](../../train/train-djl/src/test/java/io/cortexj/train/djl/LmTrainingLoopTest.java) observes the reset through an existing view. Restoring the old `set(float[])` in isolation left 1.5 in that view instead of zero. The real-model test requires exact loss at every update and identical checksums for every adapter and its sidecar. |
| P1. A frozen decoder could not run the reference comparison. | Initialize optimizer factors only for trainable projections. Test finite logits with no adapters and reject training, checkpoint writes and restores in that mode. |
| P1. Malformed decoder manifests passed artifact verification. | [TrainingContractsAndResumeTest](../../train/train-api/src/test/java/io/cortexj/train/TrainingContractsAndResumeTest.java) covers corrupted digests, LoRA targets, numeric bounds, non-finite policies, missing format and inconsistent resume counters or parents. The verifier checks structure. Authenticating the manifest and retaining the referenced checkpoint remain the consumer's responsibility. |

### Format and migration

Keep the [rank-one CJTENSOR format](../../train/README.md#checkpoint-and-reproducibility).
The native decoder writes `decoder.v2` in `checkpoint-0` at the end of a
run. Resume counts additional epochs. Old weights alone cannot restore
optimizer history and are rejected. Preserve the old export for inference
or start a new run. Pin the same inputs and keep each run in its own directory.

[ADR-022](ADR-022-peft-artifact-model.md) exports use CortexJ tensor names
`adapter.A` and `adapter.B`. A single adapter ships as
`adapter_model.safetensors` plus `adapter_config.json`. The decoder writes
one file per layer and target with shared configuration. Verify all files
against the trusted manifest before conversion. Legacy containers cannot
recover configuration values absent from the original header. External
tensor naming schemes require conversion.

## §155 decision record

| # | Criterion | Evidence and boundary |
| --- | --- | --- |
| 1 | Production PEFT | CPU miniature decoder and pinned SmolLM2-135M passed locally. Scope is limited to the configurations below. |
| 2 | Checkpoint and resume | Scalar 5+5, miniature decoder 2+2 and SmolLM2 2+3 agree exactly with their controls under the tested conditions. Resume is at completed epoch boundaries. |
| 3 | Provenance | Effective parameters, revision, input identity, environment, seeds, parent checkpoint and artifact checksums are recorded. Consumers must retain the referenced inputs and trusted manifest. |
| 4 | Metrics | The listener receives every step. The external JDK 17 consumer rendered Lab SVG during callbacks and from the saved experiment. LocalExperimentStore publishes the record on close. |
| 5 | Memory | Planner payload, overflow and budget checks passed. Estimates exclude native workspaces, transient copies and process overhead. |
| 6 | Backends | [Shared scalar TCK](../../tck/train/src/main/java/io/cortexj/train/tck/TrainingBackendContract.java) ran on DJL and Remote. Only DJL executes decoder training. |
| 7 | Runtime | Scalar ONNX passed. The [resumed decoder merge](../../train/train-djl/src/test/java/io/cortexj/train/djl/EndToEndLiveTest.java) passed on the provisioned Q8_0 base below. |
| 8 | Early rejection | Device, unsupported precision and policy conflicts, invalid dimensions and unsafe budgets fail before expensive work. |
| 9 | Precision | CPU F32. Scalar strict F16/BF16 requests fail. Explicit fallback records requested and effective precision. Decoder requires F32. |
| 10 | Reproducibility | Exact local comparisons require fixed model, input order, seed, policies, backend and software environment. No cross-platform guarantee. |

## Local verification

Counts are passed / skipped Surefire cases. All three builds completed
with zero failures and errors. The Train column counts modules under
`train/`. Hosted results are separate.

| Build | All modules in run | Train |
| --- | ---: | ---: |
| JDK 17 targeted | 463 / 27 | 96 / 21 |
| JDK 21 macOS arm64 with DJL/PyTorch and multinode | 511 / 7 | 125 / 0 |
| JDK 25 full reactor, 97 modules, coverage and compatibility | 1140 / 41 | 104 / 21 |

SpotBugs passed on the Train DJL, Remote and North Star reactor.
All ten Train compatibility reports showed no API changes against published
1.0.4-RC1. JDK 17 and the full reactor omit the native profile. JDK 21 ran
every Train test with the local fixture.
The external Maven consumer passed the original, mixed-version and restored
BOM scenarios. The companion site change passed strict MkDocs and plan
compilation on JDK 17 during the earlier review.

```sh
mvn -B clean verify -Pcoverage,compat \
  -Dcortexj.api.baseline=1.0.3 -Dcortexj.compat.skip=false \
  -Dcortexj.train.baseline=1.0.4-RC1 -Dcortexj.compat.train.skip=false
python3 -B .github/scripts/check-training.py 25
python3 -B .github/scripts/check-tracks.py
python3 -B .github/scripts/test-release.py
```

### Provisioned CPU smoke

Follow the [live CPU instructions](../../train/README.md#alignment-and-tests)
with JDK 21 on macOS arm64. The `--release` check passed and requires tokenizer,
parity and deployment tests. Hosted CI exercises the miniature model without
downloading external weights.

- **Fixture.** [SmolLM2-135M](https://huggingface.co/HuggingFaceTB/SmolLM2-135M/tree/93efa2f097d58c2a74874c7e644dbc9b0cee75a2)
  uses 30 Llama layers. The original BF16 safetensors weigh 257 MiB.
  Prebuilt GGUF weights differed. For the local F16 reference we retained the
  [GGUF layout and tokenizer metadata](https://huggingface.co/prithivMLmods/SmolLM2-135M-GGUF/tree/0271e1009059f0662ddba6b8063c65d14acfe90f)
  and replaced all 272 tensors from the pinned BF16 file, including the
  Llama Q/K row permutation. llama.cpp build 11429 quantized this reference to Q8_0.
- **Parity.** Nine of ten greedy 16-token continuations matched llama.cpp
  exactly. “Cats are” diverged within the existing one-prompt tolerance.
- **Replay.** DJL 0.39.0, PyTorch CPU 2.7.1, four threads, 2500 MiB test
  heap, seed 42, batch 1, accumulation 2, warmup 5, sequence limit 256,
  learning rate 0.001. Rank 8, alpha 16, V and output projections avoid the
  Q/K layout conversion during merge. Two epochs plus three matched five
  uninterrupted epochs at all 20 updates and across all 60 adapter files
  plus the shared configuration. A second run with six threads passed the
  same exact comparison within that run. We did not compare weights across
  different thread counts. No numeric tolerance applies to replay.
- **Deployment.** Runtime loaded both GGUFs. In raw llama-server completion
  only the merged model produced the learned phrase for the training prompt.
  A separate prompt produced text without that phrase. This probes conversion
  and deployment. It does not assess general model quality, other target
  layouts, larger models such as Qwen3 or other machines.

Local SHA-256 values identify the exact files used. Re-encoding metadata may
change the GGUF digests.

| File | SHA-256 |
| --- | --- |
| `model.safetensors` | `80521b40281d6ce74e35c9282c22539e75aa0ac8578892b2a59955ef78d55da1` |
| `reference.gguf` | `d43f09e617cc188823b932877bf8333a72cc92d02247446d4d3146776f4403cc` |
| `base-q8_0.gguf` | `8e2f80a0c4eb913068d843cd203fb73f21c5f577af584683104d8a376da266fc` |

## ADR-031 promotion gates

| Gate | Disposition |
| --- | --- |
| 1. API | Approved surfaces and exclusions above. No experimental package or deprecated declaration in Train or its TCK. |
| 2. SPI and TCK | DJL and the Remote projection worker passed the shared suite. The native lane requires the DJL checks. |
| 3. Release | Published ten Train modules including the TCK, plus parent and BOM. Staging preserved 7,104 historical files. |
| 4. Compatibility | Ten comparisons against 1.0.4-RC1 showed no API changes. All ten modules are protected against published 1.0.4. The negative control detected removal of TrainingPlan.evaluation(). |
| 5. Smoke | North Star, the miniature decoder and the provisioned SmolLM2 deployment passed. The candidate passed all 125 Train tests on JDK 21. |
| 6. Documentation | The [ADR-031](ADR-031-graduation-runbook.md) label audit and strict site build passed. Distributed training and general PyTorch interchange retain separate maturity labels. |
| 7. ADR | Accepted with the numbered follow-ups above. |
| 8. Scope | The seven points below apply to the two approved paths. |

## Release verification

[train-1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/train-1.0.4)
was built from [0ffa166](https://github.com/okostiukevych/CortexJ/commit/0ffa166097da6244c8720c6a9f925197abf58b0b).
All 198 files fetched from the public [Maven repository](https://github.com/okostiukevych/CortexJ-maven/commit/003141c361d736c2080bbd3103c773fa23ab9900)
matched staging. The published [SHA256SUMS](https://github.com/okostiukevych/CortexJ/releases/download/train-1.0.4/SHA256SUMS)
covers 12 POMs, 31 JARs and 11 CycloneDX SBOMs. A fresh JDK 21 consumer
resolved all ten Train JARs through BOM 1.0.4-RC3, ran the rating plan,
verified the adapter and rendered step metrics in Lab. The JDK 25 compatibility
build covered 49 modules. The [Train regression](../../.github/scripts/test-track-compat.sh)
requires `METHOD_REMOVED` for a deliberately changed copy of the plan API.

The [public guide](https://okostiukevych.github.io/CortexJ-site/docs/platform/training/),
[API tiers](https://okostiukevych.github.io/CortexJ-site/docs/reference/api-stability/)
and [compatibility matrix](https://okostiukevych.github.io/CortexJ-site/docs/reference/compatibility-matrix/)
describe the supported scope. Eight public pages matched the strict site build
and its landing page.

## §159 scope report

1. **User problem.** Resume JVM fine-tuning and deploy the verified result.
2. **Gap.** Native model operations alone leave recovery and lineage to applications.
3. **Minimal solution.** Reuse DJL, checkpoint codecs, Experiments and the existing converter.
4. **Acceptance.** Compare uninterrupted and resumed training, verify identity and observe the changed Runtime output.
5. **Runtime impact.** ONNX is test-scoped in North Star. PEFT uses managed Jackson for JSON. Runtime gains no Train dependency.
6. **Support cost.** Keep Java 17 portability, JDK 21+ multinode tests, native CPU CI and a provisioned real-model check. Additional platforms require independent evidence.
7. **Exit.** Complete the remaining gates, publish and verify the approved track, record the baseline and close #224 with the release evidence.
