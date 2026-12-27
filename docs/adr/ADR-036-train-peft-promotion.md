# ADR-036 — Train and PEFT promotion review

**Proposed on 2026-12-27. Train remains incubating.**
[Issue #224](https://github.com/okostiukevych/CortexJ/issues/224) tracks
promotion. [ADR-035](ADR-035-tensor-autograd-promotion.md) already covers
Tensor and Autograd. Its acceptance cleared the final track prerequisite.
This record compares [the audited main revision](https://github.com/okostiukevych/CortexJ/commit/5c3e1a6c951c9de74445e9b331fcdbb11a6ca9d5)
with the recovery and deployment changes proposed here. Maintainer approval,
release verification and publication remain outstanding.

## Proposed contract

A JVM application must be able to resume training with its optimizer history,
identify the exact inputs and load the resulting adapter into Runtime.
Qualify two CPU paths with different evidence.

- **Scalar reference.** `TrainingJobs.fit(plan, listener)` and
  `start(plan)` with `adapterMode=rank-one-v1` execute the Java loss and
  checkpointable optimizer. DJL or an explicit Remote worker projects
  F32 values. The [North Star example](../../examples/north-star) uses a
  local reference projection to keep the ONNX deployment test portable.
- **DJL decoder.** `start(request)` uses CPU F32 LoRA, masked causal loss,
  AdamW and warmup. Require the same model, inputs, options and execution
  environment for exact replay. The miniature decoder establishes recovery.
  A separate provisioned GGUF test must establish real-model deployment.

`Trainer` is an interface. `Trainers` constructs plans and `TrainingJobs`
executes them. Data-bearing plans that would discard Java policy objects
now fail before dispatch. Use a request for native training. The tiny DJL
SGD example exports only a first-layer delta. GPU, native half precision,
QLoRA, generic remote submission, distributed training, alignment and
cross-engine parity remain outside this proposal.

## Findings and regression evidence

| Finding on main | Change and regression |
| --- | --- |
| P0-1. Demo used literal factors and a placeholder checksum | [ResumedDeploymentTest](../../examples/north-star/src/test/java/io/cortexj/examples/northstar/ResumedDeploymentTest.java) compares resumed and uninterrupted exports, checks the lockfile, merges the trained factors into an ONNX graph, observes different output from the base and rejects modified bytes. [LoRAAdapterTest](../../train/train-peft/src/test/java/io/cortexj/train/peft/LoRAAdapterTest.java) checks the full configuration including dropout and multiple targets. |
| P0-2. Decoder restarted AdamW and lost partial accumulation groups | [DecoderState](../../train/train-djl/src/main/java/io/cortexj/train/djl/DecoderState.java) saves both moments, F32 factors, shapes, epoch and global update count. Each epoch flushes the final group at its actual size. [BackendLlmLiveTest](../../train/train-djl/src/test/java/io/cortexj/train/djl/BackendLlmLiveTest.java) compares losses at updates 5–8 and export digests for 2+2 and 4 epochs. Changed revision, seed, warmup or accumulation fails restore. |
| P0-3. Requested policies and recorded inputs diverged from execution | [TrainingJobs](../../train/train-api/src/main/java/io/cortexj/train/TrainingJobs.java) rejects unsupported policies. The tiny model honors epochs, rate and seed. [DecoderRun](../../train/train-djl/src/main/java/io/cortexj/train/djl/DecoderRun.java) resolves effective options, hashes decoded weights, configuration, tokens and masks, and binds the checkpoint to the run. The v2 manifest records effective policies, starting counters and parent digest. |
| P1-1. Invalid strategies, dimensions and numeric options reached loading | [BackendLlmGatesTest](../../train/train-djl/src/test/java/io/cortexj/train/djl/BackendLlmGatesTest.java) exercises rejection before loading. The backend validates targets, supervision, vocabulary, split, device and memory with checked arithmetic. The tiny estimate includes the hidden width and square export buffer. |
| P1-2. Listeners only saw the final result map | [ExperimentTrainingListenerTest](../../train/train-experiments/src/test/java/io/cortexj/train/experiments/ExperimentTrainingListenerTest.java) verifies that a failed second projection leaves the first loss visible. Built-in loops emit step events as they run. The job signals completion once on success. The default SPI overload preserves legacy providers. |
| P1-3. Native tests could skip and the documented plan failed compilation | [CI](../../.github/workflows/ci.yml) adds a macOS arm64 DJL lane. [Report checks](../../.github/scripts/check-training.py) require successful test cases. The [external consumer](../../.github/scripts/consumer/src/test/java/RatingPlan.java) compiles the corrected [site example](https://github.com/okostiukevych/CortexJ-site/pull/1) and validates its plan. |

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
| 1 | Production PEFT | CPU miniature decoder passed locally. Qualifying a pinned production model remains pending. |
| 2 | Checkpoint and resume | Scalar 5+5 and decoder 2+2 agree exactly with their controls under the tested conditions. Resume is at completed epoch boundaries. |
| 3 | Provenance | Effective parameters, revision, input identity, environment, seeds, parent checkpoint and artifact checksums are recorded. Consumers must retain the referenced inputs and trusted manifest. |
| 4 | Metrics | Step metrics and experiment persistence passed. No live Lab UI observation is claimed. |
| 5 | Memory | Planner payload, overflow and budget checks passed. Estimates exclude native workspaces, transient copies and process overhead. |
| 6 | Backends | [Shared scalar TCK](../../tck/train/src/main/java/io/cortexj/train/tck/TrainingBackendContract.java) ran on DJL and Remote. Only DJL executes decoder training. |
| 7 | Runtime | Scalar ONNX passed. The [resumed decoder merge](../../train/train-djl/src/test/java/io/cortexj/train/djl/EndToEndLiveTest.java) requires the provisioned GGUF run below. |
| 8 | Early rejection | Device, unsupported precision and policy conflicts, invalid dimensions and unsafe budgets fail before expensive work. |
| 9 | Precision | CPU F32. Scalar strict F16/BF16 requests fail. Explicit fallback records requested and effective precision. Decoder requires F32. |
| 10 | Reproducibility | Exact local comparisons require fixed model, input order, seed, policies, backend and software environment. No cross-platform guarantee. |

## Local verification

Counts are passed / skipped Surefire cases. All three builds completed
with zero failures and errors. The Train column counts modules under
`train/`. Hosted results are separate.

| Build | All modules in run | Train |
| --- | ---: | ---: |
| JDK 17 targeted | 462 / 25 | 95 / 19 |
| JDK 21 macOS arm64 with DJL/PyTorch and multinode | 505 / 10 | 119 / 3 |
| JDK 25 full reactor, 97 modules, coverage and compatibility | 1139 / 39 | 103 / 19 |

SpotBugs passed on the Train DJL, Remote and North Star reactor.
All ten Train compatibility reports passed against published 1.0.4-RC1.
The external Maven consumer passed the original, mixed-version and restored
BOM scenarios. The site passed strict MkDocs and the plan compiled on JDK 17.

```sh
mvn -B clean verify -Pcoverage,compat \
  -Dcortexj.api.baseline=1.0.3 -Dcortexj.compat.skip=false \
  -Dcortexj.train.baseline=1.0.4-RC1 -Dcortexj.compat.train.skip=false
python3 -B .github/scripts/check-training.py 25
python3 -B .github/scripts/check-tracks.py
python3 -B .github/scripts/test-release.py
```

Use the [live CPU instructions](../../train/README.md#alignment-and-tests)
on JDK 21. The three skipped Train tests lacked `CORTEXJ_E2E_MODEL_DIR`,
`CORTEXJ_PARITY_MODEL_DIR` and `CORTEXJ_TEST_TOKENIZER_JSON`. The
`--live` check passed. The separate `--release` check correctly failed
on the skipped GGUF test. Before promotion, provision matching weights,
tokenizer, configuration, Q8_0 base and llama-server. Repeat the live build
and require `python3 -B .github/scripts/check-training.py 21 --release`.
That test compares 2+3 epochs against 5, verifies the export, merges the
resumed adapter and checks generation through Runtime.

## ADR-031 promotion gates

| Gate | Disposition |
| --- | --- |
| 1. API | Proposed policy and migration above. Review and record stable packages before freeze. |
| 2. SPI and TCK | Shared projection TCK passed locally. Confirm hosted coverage for the approved SPI scope. |
| 3. Release | Pending. Train API 1.0.0 already exists. The earlier local rehearsal used Train 1.0.4, parent and BOM 1.0.4-RC3. Recheck fresh coordinates and repeat staging for the final revision under [ADR-030](ADR-030-per-track-versioning.md). |
| 4. Compatibility | RC1 comparison passed. Enable the stable baseline after verifying the new published artifacts. |
| 5. Smoke | ONNX passed locally. Require hosted smoke and provisioned GGUF evidence before including real decoder deployment. |
| 6. Documentation | Guide and site example updated. Keep incubation labels until publication, then update the matrix, stability tiers and landing pages and repeat the label audit. |
| 7. ADR | Proposed. Obtain maintainer approval and link approved follow-up issues before acceptance. |
| 8. Scope | Recorded below. Promotion remains open under [ADR-031](ADR-031-graduation-runbook.md). |

## §159 scope report

1. **User problem.** Resume JVM fine-tuning and deploy the verified result.
2. **Gap.** Native model operations alone leave recovery and lineage to applications.
3. **Minimal solution.** Reuse DJL, checkpoint codecs, Experiments and the existing converter.
4. **Acceptance.** Compare uninterrupted and resumed training, verify identity and observe the changed Runtime output.
5. **Runtime impact.** ONNX is test-scoped in North Star. PEFT uses managed Jackson for JSON. Runtime gains no Train dependency.
6. **Support cost.** Keep Java 17 portability, JDK 21+ multinode tests, native CPU CI and a provisioned real-model check. Additional platforms require independent evidence.
7. **Exit.** Complete the remaining gates, publish and verify the approved track, record the baseline and close #224 with the release evidence.
