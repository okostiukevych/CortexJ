# Training contracts on Java 17+

## Selecting an execution path

The existing `TrainingJobs.start(TrainingRequest)` selects the first FULL
provider, optionally constrained by `requireBackend`. A configured generic
remote URL only reports PARTIAL. Language-model jobs retain their native
checkpoint format. The following deterministic contract covers a small
CPU LoRA workload, independently of native model training and deployment.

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
The North Star lockfile demo validates the same schema.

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

For the live CPU test on macOS arm64, add `-Plive-engine` and select
`-Dtest=DjlTrainingBackendContractTest -Dsurefire.failIfNoSpecifiedTests=false`.
The native dependency classifier is platform-specific. Promotion and
release remain a separate decision in #224.
