# Training contracts on Java 17+

## Selecting an execution path

[Train and PEFT 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/train-1.0.4)
is stable for CPU F32 LoRA, recovery and verified export under
[ADR-036](../docs/adr/ADR-036-train-peft-promotion.md).
Use [CortexJ Maven](https://okostiukevych.github.io/CortexJ-maven/) with
`io.cortexj:cortexj-train-api:1.0.4` and `io.cortexj:cortexj-train-peft:1.0.4`.
The optional `io.cortexj:cortexj-bom:1.0.4` manages Data, Tensor, Train and Research
at 1.0.4 and Experiments and Lab at 1.0.5. The core requires JDK 17+. Distributed training, GRPO, DPO, GPU,
QLoRA and general remote job submission remain outside the stable contract.

Choose `cortexj-train-djl` with the DJL PyTorch engine and native CPU library,
or `cortexj-train-remote` with an explicit projection worker. The native
decoder was verified with JDK 21 on macOS arm64, DJL 0.39.0 and PyTorch
2.7.1. Add `cortexj-train-experiments` for the metrics bridge. Applications
using `LocalExperimentStore` also need `cortexj-experiments-local`. The
listener receives step events during training. The store publishes the
completed record when the experiment closes. With the published Train 1.0.4
listener, copy the model ID from the completed manifest before closing
to make the record eligible for replay. See the
[Experiments migration guide](../experiments/README.md#replay-and-migration).

`TrainingJobs.start(TrainingRequest)` selects the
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
with four uninterrupted epochs on the same CPU engine. The provisioned
test compares two plus three with five, including every reported step loss
and the digest of each exported file. Keep CPU thread settings fixed
between the resumed run and its control.

For `decoder.v2`, `TrainingContracts.verifyArtifacts` checks the model and
data digest formats, LoRA targets, numeric settings and resume counters.
A fresh run starts at epoch and step zero with no parent. A resumed run
references one checkpoint digest and starts at a completed epoch boundary.
Keep the trusted manifest and parent checkpoint alongside your inputs.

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
export OMP_NUM_THREADS=4
mvn -B -Plive-engine '-DargLine=-Xmx2500m -Dai.djl.pytorch.num_threads=4' \
  -pl train/train-djl,train/train-remote,train/train-experiments,train/train-multinode,examples/north-star,research/research \
  -am clean verify
python3 -B .github/scripts/check-training.py 21 --live
```

For the release check, provision a local copy of
[SmolLM2-135M](https://huggingface.co/HuggingFaceTB/SmolLM2-135M/tree/93efa2f097d58c2a74874c7e644dbc9b0cee75a2)
with `config.json`, `model.safetensors` and `tokenizer.json`. Convert the same
weights and tokenizer to llama.cpp F16 `reference.gguf`, then quantize that
file with `llama-quantize reference.gguf base-q8_0.gguf Q8_0 2`. Keep both
files next to the original weights. Prebuilt GGUFs can use a different
revision even when their model names match. See [ADR-036](../docs/adr/ADR-036-train-peft-promotion.md)
for the fixture and the scope of the evidence.

Set these variables **before** repeating the live build above.

```sh
export CORTEXJ_E2E_MODEL_DIR=/absolute/path/to/smollm2-135m
export CORTEXJ_PARITY_MODEL_DIR="$CORTEXJ_E2E_MODEL_DIR"
export CORTEXJ_TEST_TOKENIZER_JSON="$CORTEXJ_E2E_MODEL_DIR/tokenizer.json"
export CORTEXJ_LLAMACPP_SERVER="$(command -v llama-server)"
export CORTEXJ_LLAMA_SERVER_BIN="$CORTEXJ_LLAMACPP_SERVER"
```

After the build run `python3 -B .github/scripts/check-training.py 21 --release`.
This requires a real tokenizer, frozen decoder parity and resumed GGUF
deployment in addition to the live contracts. Missing or skipped cases fail
the check. Run one build at a time on a laptop. The heap limit applies only
to the test JVM. PyTorch and llama.cpp also allocate native memory.
See the [API stability tiers](https://okostiukevych.github.io/CortexJ-site/docs/reference/api-stability/) for the supported surface.

## LoRA interchange preview

The proposed [ADR-038](../docs/adr/ADR-038-lora-runtime-interchange.md) profile
targets the development branch. For a base decoder loaded through the
managed llama.cpp provider, pass the raw training prompt explicitly.

```java
GenerationRequest request = GenerationRequest.builder()
        .prompt("Say the magic word.")
        .runtimeOptions(RuntimeOptions.forRuntime("llamacpp").put("rawPrompt", true).build())
        .temperature(0).maxTokens(32).seed(1).build();
String text = generator.generate(request).text();
```

Here `generator` is the loaded `TextGenerationCapability`. Use
`io.cortexj.inference.GenerationRequest` and `io.cortexj.planner.RuntimeOptions`.
Chat remains the default. Raw mode accepts a plain prompt without messages
or tools. The [complete deployment example](train-djl/src/test/java/io/cortexj/train/djl/EndToEndLiveTest.java)
checks the exported files, maps V and output projections to GGUF, merges,
and generates through the same API on both models.

To reproduce the CPU check, use the exact files and environment above,
JDK 21 and `bash .github/scripts/verify-interop.sh` from the repository root.
The script checks all input digests before training. It caps the test heap
at 2500 MiB and uses two threads for the training engine and generation.
The deployment test needs no Python model conversion or manual edits.

For an independent reverse check after the Maven tests, use a Python
environment with torch, NumPy and safetensors.

```sh
python3 train/train-peft/src/test/resources/interop/fixture.py \
  train/train-peft/target/interop/adapter_model.safetensors
```

Omitting the argument regenerates the small test input in the source tree.
The fixture uses CortexJ tensor names. Generic PEFT checkpoint names require
an explicit conversion outside this profile.
