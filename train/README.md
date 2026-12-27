# Training contracts on Java 17+

## Selecting an execution path

Train is incubating. `TrainingJobs.start(TrainingRequest)` selects the
first FULL provider, optionally constrained by `requireBackend`. The native
DJL decoder takes `lmData`, `lora` and a local `modelPath`. It uses CPU
F32 with AdamW and masked causal cross entropy. The separate tiny DJL
example uses SGD and mean squared error. Its first-layer delta alone
cannot reconstruct the whole network.

Use a request for native jobs. A data-bearing `start(TrainingPlan)` must
select the rank-one path below. It fails early if the Java optimizer or
other policies would otherwise be silently replaced by a native loop.
`Trainers` builds plans and `TrainingJobs` executes them.

Use `TrainingJobs.fit(plan, listener)` for a full-batch rank-one adapter.
The same path is selectable through `start(plan)` by setting
`adapterMode=rank-one-v1`. The frozen scalar weight is 1 and its update
is B × A. The provider computes F32 projections. Java computes the loss,
gradient and optimizer state using doubles. The plan requires a pinned
revision, scalar TrainingData, LORA and a checkpointable optimizer. A final
checkpoint is automatic. Unsupported schedules, evaluation and checkpoint
policies fail before the first projection.

```java
var request = TrainingRequest.builder().model("scalar").dataset(fingerprint)
        .strategy(TrainingStrategy.LORA).data(data).epochs(10).learningRate(0.05)
        .parameter("adapterMode", "rank-one-v1").parameter("revision", "rev1")
        .parameter("seed", "41").parameter("outputDir", work.toString()).build();
var plan = new TrainingPlan(request, Standard.adamW(request.learningRate()),
        Loss.meanSquaredError(), null, null, null, null, Device.CPU);
var result = new TrainingJobs(List.of(new DjlTrainingBackend())).start(plan);
```

The DJL provider needs the PyTorch engine. The remote alternative requires
an explicit trusted `RemoteTrainingBackend.adapterWorker(uri)`. This small
projection protocol sends raw features over HTTPS. HTTP is restricted to
127.0.0.1 for local testing. The endpoint receives one POST per step with a
big-endian int32 row count, a float32 weight and one float32 input per row.
It must return HTTP 200 and exactly one finite big-endian float32 per row.
Redirects are disabled. Labels, loss computation and optimizer state stay
local. This is a dedicated worker protocol. A generic fine-tuning endpoint
does not opt into data transfer.

## Device, precision and memory

| Path | Execution | Strict F16 / BF16 | Explicit fallback |
| --- | --- | --- | --- |
| DJL rank-one | CPU F32 with PyTorch | Reject | F32 |
| Remote rank-one | F32 projections, local CPU optimizer | Reject | F32 |
| Generic Remote | PARTIAL, no automatic job submission | No dispatch | No dispatch |

A missing policy selects F32. Conflicting device selections, GPU requests
on the CPU path and unsupported QLoRA training fail before dispatch.
The F16/BF16 policy authorizes fallback only when `fallbackAllowed()`
is true. The manifest records requested and effective precision separately.
The planner can model QLoRA independently of provider availability.

Pass a `TrainingMemoryPlanner.DeviceProfile` to `start(plan, profile)`
to enforce an explicit budget. The estimate includes parameters at compute
width, FP32 gradients, two FP32 Adam moments per trainable element and a
single batch × sequence × hidden activation. For QLoRA, frozen weights
use one byte each including an allowance for quantization metadata.
Arithmetic is checked. The test compares against the exact byte payload of
five allocated arrays. JVM headers, double-precision reference buffers,
engine workspaces, additional layers, fragmentation and process RSS are
outside this estimate. Leave headroom for them.

## Checkpoint and reproducibility

The [tensor format](../tensor/README.md#cjtensor-state-dictionary-v1) is
shared at the byte level so Java 17 can read the training subset without a
Java 21 runtime dependency. The file contains four sorted rank-one F64
entries. The Tensor API interoperability test reads and rewrites the same
file. Saving uses a temporary sibling and requires atomic replacement.

- `adam.m`, `adam.v` and `weights` have the same length, from 1 to 8 million.
- `training.v1` has 40 values. The first eight are epoch, step high and low
  words, seed high and low words, last pre-update loss, requested precision
  (32, 16 or 116 for BF16) and effective precision (32). Each word is an
  unsigned 32-bit integer. The last 32 values are the SHA-256 binding bytes.
- For rank-one fit, the binding covers model, revision, dataset fingerprint,
  actual scalar data, optimizer settings and loss ID. Standalone optimizer
  snapshots have a zero binding. Seed and precision are checked separately.

Set `resumeFrom` to the saved path. Epochs count **additional** steps.
The test compares losses at steps 6–10 and all checkpoint bytes with
a continuous ten-step run. The tolerance is zero for the same frozen base,
data order, seed, policy, optimizer, provider and software environment.
The generic DJL model path, GPU reductions, different engines and different
hardware carry no bitwise reproducibility guarantee.

Rank-one results include a provenance v2 manifest. Supply the same
fingerprinted data for a replay. The manifest records the data identity,
model revision, hyperparameters, seed, device, precision, backend, environment
and artifact hashes. Resume records the parent digest. Use
`ExperimentTrainingListener` to store parameters and metrics in an open
experiment. Legacy providers may omit inputs. Call
`TrainingContracts.requireManifest` when complete inputs are required.
Built-in training paths emit loss metrics during execution.
`onComplete` runs once after success. A later failed step leaves earlier
events visible. The default SPI overload forwards the final metrics for
providers that only implement the legacy method.

### Export and deployment

Pass the rank-one result to `LoRASafetensors.exportRankOne(result, directory)`.
It checks the original checkpoint digest, exports both trained F32
factors and returns the deployment manifest. Ship `adapter_model.safetensors`
and `adapter_config.json` together. Call
`TrainingContracts.verifyArtifacts(manifest, directory)` against a trusted
manifest before reading the adapter. The CortexJ tensor names are
`adapter.A` and `adapter.B`. Other naming schemes need conversion.
The [North Star example](../examples/north-star) records the trained
artifact digest in its lockfile. Its test merges the learned scalar
weight into an ONNX graph and compares Runtime predictions to both the
frozen base and an uninterrupted run.

### DJL decoder checkpoints

The decoder exports a safetensors file per layer and target plus a
shared configuration. Save each run in its own `outputDir`. At the end
of the requested epochs, `checkpoint-0` contains the `decoder.v2` state.
Pass that directory as `resumeFrom` to run additional epochs. Older
weight-only snapshots lack optimizer history and are rejected for resume.

The checkpoint binds the decoded base and configuration, dataset identity,
actual token IDs and masks, LoRA settings, seed, precision, batching, split
and optimizer settings. The manifest uses the decoded model digest as
the revision when no revision was supplied. The state stores F32 factors,
double Adam moments and global epoch and update counters. Warmup continues
from the restored update count. The seeded split and batch order repeat
across epochs. Each epoch flushes a short final accumulation group using
its actual size. The miniature decoder test compares two plus two epochs
with four uninterrupted epochs on the same CPU engine.

The backend estimates F32 base storage, LoRA factors and gradients,
double optimizer buffers, hidden activations and logits before loading
the weights. This estimate excludes temporary copies, native workspaces
and allocator overhead. Keep memory headroom.

## Alignment and tests

`PreferencePair(prompt, chosen, rejected)` takes distinct nonblank
completions and scores them against policy and reference log probabilities.
`DpoLoss` exposes the reward margin and both gradients.
`GrpoTrainer.evaluateGroup` normalizes verified rewards using population
variance and applies clipping and KL regularization. The two-action
`fitPair` reference loop enumerates a group with a frozen uniform reference
and a rank-one logit update. Its experiment test saves the prompt, candidate
texts, rewards, KL, expected reward and parent checkpoint. It requires
increasing expected reward and exact optimizer state after resume.
These checks establish synthetic CPU behavior only.

The reusable `cortexj-train-tck` is a test dependency. CI requires the
loopback worker suite and provider guards on JDK 17, 21 and 25.
From the repository root run

```sh
mvn -B -pl train/train-djl,train/train-remote,examples/north-star -am clean verify
python3 .github/scripts/check-training.py 17
```

On JDK 21 and 25 include `research/research` and use the matching JDK
number in the report check. For the native CPU tests on macOS arm64
with JDK 21 run

```sh
mvn -B -Plive-engine -pl train/train-djl,train/train-remote,examples/north-star,research/research -am clean verify
python3 -B .github/scripts/check-training.py 21 --live
```

For the additional release check, set `CORTEXJ_E2E_MODEL_DIR` to a
compatible local base containing config, safetensors, tokenizer and
`base-q8_0.gguf`. Make llama-server available on PATH or set
`CORTEXJ_LLAMACPP_SERVER`. Rerun the live build and then run
`python3 -B .github/scripts/check-training.py 21 --release`.
A skipped or missing resumed GGUF test fails this check. Promotion and
release remain a separate decision in #224.
