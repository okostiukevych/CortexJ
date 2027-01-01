<a name="cortexj"></a>

<p align="center">
  <a href="https://okostiukevych.github.io/CortexJ-site/">
    <picture>
      <source media="(max-width: 600px)" srcset="assets/readme/compact.png">
      <img src="assets/readme/banner.png" width="100%" alt="CortexJ — Run AI models on the JVM.">
    </picture>
  </a>
</p>

<p align="center">
  <a href="#build"><img src="assets/readme/java.svg" alt="Java 8–25"></a>
  <a href="https://okostiukevych.github.io/CortexJ-maven/#artifacts"><img src="assets/readme/maven.svg" alt="Maven group io.cortexj"></a>
  <a href="#platform-tracks"><img src="assets/readme/tracks.svg" alt="6 stable tracks"></a>
  <a href="LICENSE"><img src="assets/readme/license.svg" alt="Apache License 2.0"></a>
</p>

<p align="center">
  <a href="https://okostiukevych.github.io/CortexJ-site/"><strong>Website</strong></a> ·
  <a href="https://okostiukevych.github.io/CortexJ-site/docs/"><strong>Documentation</strong></a> ·
  <a href="https://okostiukevych.github.io/CortexJ-maven/#install"><strong>Maven &amp; Gradle</strong></a> ·
  <a href="https://okostiukevych.github.io/CortexJ-maven/#artifacts"><strong>Artifact explorer</strong></a> ·
  <a href="https://okostiukevych.github.io/CortexJ-maven/#cli"><strong>CLI downloads</strong></a>
</p>

**CortexJ Runtime** runs local and remote models through one Java API, from Java 8 to Java 25+.
It checks hardware and memory, selects a compatible runtime and explains its choice. Python is optional.

> **[CortexJ 1.0.4](https://okostiukevych.github.io/CortexJ-maven/)** ·
> [Release notes](releases/1.0.4/RELEASE_NOTES.md) · [Migration guide](releases/1.0.4/MIGRATION.md) ·
> [SHA-256 checksums](https://github.com/okostiukevych/CortexJ/releases/download/1.0.4/SHA256SUMS)

**In this README** &nbsp; [Quick start](#quick-start) · [CLI](#cli) · [Runtimes](#runtime-configuration) · [Configuration](#configuration-priority) · [Platform](#platform-tracks) · [Architecture](#architecture) · [Modules](#modules) · [Status](#status) · [Build](#build)

## Quick start

For local generation, [install a matching starter](https://okostiukevych.github.io/CortexJ-maven/#install)
and make `llama-server` available on your path. This example allows model downloads
and disables remote execution. Substitute a smaller compatible GGUF model if needed.

```java
try (CortexJ platform = CortexJ.builder().allowRemoteRuntime(false).build();
     ModelHandle model = platform.models().load(ModelReference.of("Qwen/Qwen3-8B-GGUF"))) {
    GenerationResponse response = model
            .capability(TextGenerationCapability.class)
            .generate(GenerationRequest.prompt("Explain CQRS"));
    System.out.println(response.text());
}
```

### From your build

Choose Java 8, 11, 17, 21 or 25 in the
[setup generator](https://okostiukevych.github.io/CortexJ-maven/#install)
to copy a Maven, Gradle Kotlin DSL or Gradle Groovy DSL configuration.
The [artifact explorer](https://okostiukevych.github.io/CortexJ-maven/#artifacts)
lists the published version, POM and available JAR for each module.

The five LTS starters are `cortexj-starter-java8`,
`cortexj-starter-java11`, `cortexj-starter-java17`, `cortexj-starter-java21`,
`cortexj-starter-java25`. All five support the same application code. If the starter
requires a newer JVM, CortexJ reports the mismatch at startup and tells you which starter to use.

<details>
<summary><strong>Maven · Java 21 starter and BOM</strong></summary>

For Maven on Java 21, merge these sections into your `pom.xml`.

```xml
<repositories>
    <repository>
        <id>cortexj</id>
        <url>https://okostiukevych.github.io/CortexJ-maven/</url>
    </repository>
</repositories>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.cortexj</groupId>
            <artifactId>cortexj-bom</artifactId>
            <version>1.0.4</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <dependency>
        <groupId>io.cortexj</groupId>
        <artifactId>cortexj-starter-java21</artifactId>
    </dependency>
</dependencies>
```

</details>

<details>
<summary><strong>JitPack · explicit dependency versions</strong></summary>

The same tag is built by JitPack under its own group id. There the BOM does
not apply (JitPack rewrites each module's coordinates but not the BOM's
managed entries), so name the version explicitly.

```xml
<repository>
    <id>jitpack.io</id>
    <url>https://jitpack.io</url>
</repository>

<dependency>
    <groupId>com.github.okostiukevych.CortexJ</groupId>
    <artifactId>cortexj-starter-java21</artifactId>
    <version>1.0.4</version>
</dependency>
```

</details>

### Spring Boot auto-configuration

`cortexj-spring-boot-starter` (Spring Boot 4.x, Java 17+) wires the platform and an
auto-loaded `ChatModel` from `cortexj.*` properties. See the [Spring AI guide](https://okostiukevych.github.io/CortexJ-site/docs/integrations/)
and the [tool-calling guide](https://okostiukevych.github.io/CortexJ-site/docs/tool-calling/) for tool-loop usage.

```yaml
cortexj:
  model: qwen3/qwen3-4b
  offline: false
  allow-remote-runtime: true
  remote:
    base-url: https://my-openai-compatible-endpoint/v1
    api-key: sk-...
```

```java
@Service
class AnswerService {
    private final ChatModel model;   // CortexJChatModel auto-wired
    AnswerService(ChatModel model) { this.model = model; }
}
```

Every bean is overridable (`@ConditionalOnMissingBean`). An unresolvable `cortexj.model`
fails the startup with a typed `CORTEXJ-` diagnostic.

### llama.cpp device selection

For CPU execution use `requiredDevice(DevicePreference.CPU)` or set the
`llamacpp` runtime option `gpuLayers` to zero. Both select CPU even on a host
with an accelerator and pass an explicit zero to llama-server. A positive
layer count requires a detected accelerator and conflicts with a CPU request.

[↑ Back to top](#cortexj)

## CLI

Download the [standalone CLI](https://okostiukevych.github.io/CortexJ-maven/#cli)
and check the available runtimes. Planning can fetch model metadata. Review the
memory estimate before downloading the weights with `pull` or `run`.

The planner resolves the model location and revision, compares compatible artifacts
and installed providers, and shows the selected execution path and fallbacks.
Here is a real plan for `Qwen/Qwen3-8B-GGUF`.

![cortexj plan — a real, explainable execution plan for Qwen/Qwen3-8B-GGUF](assets/cortexj-plan.gif)

```bash
# one jar, any JVM 8 → 25
curl -fL -o cortexj.jar https://okostiukevych.github.io/CortexJ-maven/io/cortexj/cortexj-cli/1.0.4/cortexj-cli-1.0.4.jar

java -jar cortexj.jar doctor               # environment, runtimes, recommendations
java -jar cortexj.jar plan Qwen/Qwen3-8B-GGUF   # the explainable plan (shown above)
java -jar cortexj.jar pull Qwen/Qwen3-8B-GGUF   # download exactly the planned artifact
java -jar cortexj.jar run Qwen/Qwen3-8B-GGUF --prompt "Explain CQRS in one sentence"
```

Use `cortexj.jar` from the download above.
The [CLI reference](https://okostiukevych.github.io/CortexJ-site/docs/cli/)
also covers training, evaluation, conversion and serving.

<details>
<summary><strong>CLI commands · inspect, plan, lock, bundle and manage the cache</strong></summary>

```bash
java -jar cortexj.jar doctor
java -jar cortexj.jar runtimes
java -jar cortexj.jar hardware
java -jar cortexj.jar inspect Qwen/Qwen3-8B-GGUF
java -jar cortexj.jar plan ./model.gguf --offline
java -jar cortexj.jar plan Qwen/Qwen3-8B-GGUF --runtime llamacpp
java -jar cortexj.jar pull Qwen/Qwen3-8B-GGUF
java -jar cortexj.jar run Qwen/Qwen3-8B-GGUF --prompt "Explain MVCC"

# reproducible deployments
java -jar cortexj.jar plan Qwen/Qwen3-8B-GGUF --lockfile-out release.lock
java -jar cortexj.jar run Qwen/Qwen3-8B-GGUF --lockfile release.lock

# air-gap bundles
java -jar cortexj.jar bundle create Qwen/Qwen3-8B-GGUF --out ./bundle
java -jar cortexj.jar bundle verify ./bundle

# cache management
java -jar cortexj.jar cache list
java -jar cortexj.jar cache clean
```

</details>

Guides for every supported runtime, adapter and extension point live on the
[project site](https://okostiukevych.github.io/CortexJ-site/).

[↑ Back to top](#cortexj)

## Runtime configuration

Each starter includes ten [runtime providers](https://okostiukevych.github.io/CortexJ-site/docs/concepts/runtimes/).
The CLI adds DJL. Run `java -jar cortexj.jar runtimes` to list the providers
and `java -jar cortexj.jar doctor` to check their prerequisites.

| Runtime ID | Deployment requirements |
|---|---|
| `llamacpp` | Install `llama-server` for GGUF inference or set `CORTEXJ_LLAMACPP_SERVER` to the executable. |
| `onnx` | The bundled CPU runtime supports ONNX embeddings and classification. |
| `openai-remote` | Set `CORTEXJ_REMOTE_BASE_URL` to an OpenAI-compatible endpoint. Use `CORTEXJ_REMOTE_API_KEY` if authentication is required. |
| `ollama` | Serve the model in Ollama. The default endpoint is `http://127.0.0.1:11434`. Override with `CORTEXJ_OLLAMA_HOST`. Runtime options include `model`, `numCtx` and `keepAlive`. |
| `triton` | Set `CORTEXJ_TRITON_URL` and optionally `CORTEXJ_TRITON_API_KEY`. Generation requires the Triton generate extension. The V2 embedding endpoint expects a BYTES input and a dense two-dimensional output. |
| `openvino` | Set `CORTEXJ_OPENVINO_URL` and optionally `CORTEXJ_OPENVINO_API_KEY`. OVMS must already serve the model. The server selects its hardware. |
| `mlx` | Install `mlx_lm.server` on Apple Silicon and set `CORTEXJ_MLX_SERVER` to its executable. Supply the local model bundle or an `MlxServerLauncher`. |
| `onnx-genai` | Supply Microsoft's ONNX Runtime GenAI Java bindings (0.20 API), matching native libraries, and a complete model directory containing the ONNX file and configuration. Discovery checks Java signatures only. |
| `litert` | Set `CORTEXJ_LITERT_BIN` to `litert_lm_main` for CPU text generation. Use a custom `LiteRtRunner` for other model types or command protocols. |
| `executorch` | Set `CORTEXJ_EXECUTORCH_BIN` to a compatible `llama_main` and pass the model's tokenizer in the `tokenizerPath` runtime option. |

The builder permits remote execution by default. Set `allowRemoteRuntime(false)`
to exclude remote HTTP providers, even on localhost, while keeping model downloads available.
Offline mode also excludes remote repositories. Ollama, Triton and OVMS use
models already served on the endpoint. Use a preformatted text prompt with
the default ONNX GenAI, LiteRT and ExecuTorch adapters. Their custom backend
interfaces can implement model-specific chat templates. The two command-line
runners pass the prompt as an argument, which may be visible to local process
inspection. Use the in-process SPI for sensitive inputs.

For a full comparison, see the [runtime matrix](https://okostiukevych.github.io/CortexJ-site/docs/concepts/runtimes/#built-in-runtimes-at-a-glance) and [provider options](https://okostiukevych.github.io/CortexJ-site/docs/reference/runtime-options/).

## Configuration priority

The programmatic builder takes precedence over JVM properties (`cortexj.*`),
which take precedence over environment variables (`CORTEXJ_*`).

| Setting | Property or environment variable |
| --- | --- |
| Offline mode | `cortexj.offline=true` or `CORTEXJ_OFFLINE=1` |
| Remote endpoint | `CORTEXJ_REMOTE_BASE_URL` and `CORTEXJ_REMOTE_API_KEY` |
| Hugging Face token | `CORTEXJ_HF_TOKEN` (never logged) |

[All configuration properties](https://okostiukevych.github.io/CortexJ-site/docs/reference/configuration-properties/)

### Generation policies and telemetry

These APIs are available in Runtime 1.0.4.
Wrap a `TextGenerationCapability` explicitly to enable policies. Use the same
listener as the platform to receive separate `GUARDRAIL_DECISION` events.
The optional `auditParameters` sink accepts `run::parameter` for an Experiment
or `manifestBuilder::parameter` for a ProvenanceManifest. Use a separate
wrapper per run and pass only non-sensitive guard names.

```java
TextGenerationCapability guarded = GuardedTextGeneration.wrap(generator)
        .inputGuard(new TokenBudgetGuard(4096))
        .inputGuard(new PiiRedactionGuard())
        .outputGuard(new PiiRedactionGuard())
        .outputGuard(JsonSchemaOutputGuard.fromSchema(
                "{\"type\":\"object\",\"required\":[\"answer\"]}"))
        .maxRepairRetries(1)
        .eventListener(listener)
        .build();
```

Guards run in order. Put schema validation after redaction. The offline schema
subset supports nested `type`, `properties`, `required`, boolean
`additionalProperties` and `items`. Unsupported keywords fail at configuration
time. Regex policies only detect configured patterns. Supply a tokenizer with
`TokenBudgetGuard.tokens(limit, counter)` for model-specific budgets.
Input policies cover prompt, chat content and tool arguments. Tool definitions
and metadata remain caller-controlled. With output policies, `stream` uses
`generate` and emits one validated response, so first-token latency includes
validation and possible retries. Input-only policies retain native streaming.

The OpenTelemetry listener records GenAI duration, first-chunk latency, token
counts and tool spans. Set opaque `experimentRunId` and `evalCaseId` on the
generation request to correlate spans. A `tool_call` child describes a proposal.
An explicit execution event with `toolName` and `toolCallId` produces an
`execute_tool` child. Runtime events omit prompts, replies and tool arguments.
Only a custom event producer supplying `prompt` or `completion` together with
`new OtelEventListener(telemetry, true)` enables body export.

[↑ Back to top](#cortexj)

## Platform tracks

CortexJ aims to cover the Java AI workflow from experimentation to production.
Runtime is the standalone inference layer. Applications can use it without
bringing Lab, Data, Train or Research into their production dependencies.

BOM `1.0.4` selects Runtime, Data, Tensor, Train and Research 1.0.4,
Experiments and Lab 1.0.5, and incubating Eval 1.0.4-RC1.

| Track and release | Stable scope and guides |
| --- | --- |
| **[Tensor and Autograd 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/tensor-1.0.4)** | F32 CPU and Vector on JDK 21+. See the [Tensor guide](tensor/README.md) for installation, memory ownership and the two-layer training example. LibTorch and HAT remain experimental. |
| **[Train and PEFT 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/train-1.0.4)** | CPU F32 LoRA, checkpoint recovery and verified adapter export. See the [Train guide](train/README.md) for the JDK 17 core, DJL on JDK 21 and the Remote projection worker. |
| **[Research and NN 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/research-1.0.4)** | Cards, citations, verifiable experiment archives and local NN state on JDK 21+. [Replay a measured result](https://okostiukevych.github.io/CortexJ-site/docs/platform/research/) or read the [migration and ownership rules](research/README.md). |
| **[Data 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/data-1.0.4)** | Materialized frames, eight adapters and seeded transforms on JDK 17+. See the [Data guide](data/README.md) for exact numeric conversions, missing values and migration to v2 fingerprints. |
| **[Experiments 1.0.5](https://github.com/okostiukevych/CortexJ/releases/tag/experiments-1.0.5)** | Local capture, verified copies, retention and replay inputs on JDK 17+. [Save a result and reopen it](experiments/README.md) or see the [Train 1.0.4 migration instructions](experiments/README.md#replay-and-migration). |
| **[Lab and Notebook 1.0.5](https://github.com/okostiukevych/CortexJ/releases/tag/lab-1.0.5)** | Trusted JShell sessions, an optional Jupyter 5.3 kernel and Java 17 Maven export. [Run a cell and export it](lab/README.md#export-verification). |

For Parquet datasets, pair the standalone CLI with the optional
[Parquet evaluation add-on](eval/README.md).
See the [Maven release checks](docs/adr/ADR-030-per-track-versioning.md#staging-a-release)
for version selection and consumer tests.

### Platform track contracts

[Lab and Notebook 1.0.5](lab/README.md) supports standalone JShell sessions,
Jupyter displays and Maven export. Runtime also includes optional
Java 17 adapters for [MCP and A2A](protocols/README.md).

See the [Data contracts](data/README.md), [experiment capture and retention](experiments/README.md)
and [Eval CLI guide](eval/README.md). Eval is incubating. Run
`cortexj eval suite.yaml --model <ref> [--baseline <runId>]` on JDK 17+.

See [versioning](docs/adr/ADR-030-per-track-versioning.md) and the
[graduation runbook](docs/adr/ADR-031-graduation-runbook.md). To run an
adapter through the Data TCK, depend on the Data API test JAR and
`cortexj-tck` in test scope. Register the fixture in
`src/test/resources/META-INF/services/io.cortexj.data.tck.DataSourceContract$Adapter`.
Use the CSV module's `registeredAdapters` JUnit entry point once per module.
It discovers all fixtures on that module's test classpath. CI verifies the
Surefire reports for every registered module.

[↑ Back to top](#cortexj)

## Architecture

The direct Java API and framework adapters share the same planning path.
The planner selects a provider using model metadata, available devices, memory
limits and policies. [Read the planner guide](https://okostiukevych.github.io/CortexJ-site/docs/concepts/planner/).

![From the Java API through the execution planner to a local device or remote endpoint](assets/readme/planner.svg)

<details>
<summary><strong>Text diagram · integration points and runtime discovery</strong></summary>

```text
            Direct CortexJ API          Spring AI / LangChain4j / OpenTelemetry adapters
                    │
                 CORTEXJ
   Model Resolver │ Capability/Hardware │ Diagnostics
                    │
             EXECUTION PLANNER
  Candidates │ Policies │ Memory Model │ Explanation
                    │
              Runtime SPI (ServiceLoader)
    ONNX │ llama.cpp │ OpenAI-remote │ custom providers
                    │
              CPU / GPU / NPU
```

</details>

### Layering rules

- `cortexj-api` — shared public contract + SPI packages (`io.cortexj.spi.*`), Java 8 bytecode baseline.
  No framework and no engine dependencies (AP-001, AP-002).
- `cortexj-core` — bootstrap, registries, download manager, lifecycle, fallback. Never depends on a
  concrete runtime (AC-RUNTIME-001).
- Runtimes are plugins discovered via `ServiceLoader`. Planner decisions are driven by descriptors
  and policies, never by provider order (deterministic scoring + tie-breaks).
- LTS-specific behavior lives in `cortexj-platform-java{8,11,17,21,25}` behind the
  `PlatformModule` SPI (virtual threads from Java 21+).

## Modules

Browse the [published artifacts](https://okostiukevych.github.io/CortexJ-maven/#artifacts)
for exact versions, Maven coordinates, POMs and JARs. Expand a group to see what
each module provides.

<details>
<summary><strong>Core, planning and model repositories</strong></summary>

| Module | Purpose |
|---|---|
| `cortexj-api` | Public API, planner types, streaming, diagnostics, errors, SPI contracts |
| `cortexj-spi` | Provider developer kit (contexts, support classes) |
| `cortexj-model` | Artifact inspection: real GGUF binary parser, safetensors header, ONNX probe |
| `cortexj-hardware` | Environment/hardware discovery (safe probes, no shell-outs) |
| `cortexj-cache` | Checksum-safe cache, atomic writes, LRU eviction, path-traversal hardening |
| `cortexj-planner` | Execution planner: hard constraints, scoring policies, memory estimation, explanations |
| `cortexj-core` | Platform bootstrap, ServiceLoader registries, download manager, lifecycle, fallback |
| `cortexj-streaming` | `TokenStream` implementation utilities |
| `cortexj-repository-local` | Local filesystem repository (`cortexj-model.json` manifests) |
| `cortexj-repository-huggingface` | Hugging Face resolver (immutable revisions, offline mode) |
| `cortexj-repository-http` | Plain HTTP(S) URL references (ETag revisions, trust notes) |
| `cortexj-platform-java8..25` | LTS platform modules |
| `cortexj-starter-java8/11/17/21/25` | Maven starters with JVM validation |
| `cortexj-tck` | Technology compatibility kit for runtime/repository providers |

</details>

<details>
<summary><strong>Runtime providers and isolated workers</strong></summary>

| Module | Purpose |
|---|---|
| `cortexj-runtime-remote-openai` | OpenAI-compatible remote provider (vLLM, SGLang, LM Studio, mistral.rs, NVIDIA NIM, gateways) |
| `cortexj-runtime-ollama` | Native Ollama REST provider (`/api/tags`, `/api/chat` NDJSON streaming, `/api/embed`, loopback auto-probe) |
| `cortexj-runtime-triton` | Open Inference Protocol v2 provider (KServe V2 / NVIDIA Triton / TensorRT-LLM / Seldon / Ray Serve) |
| `cortexj-runtime-mlx` | Apple MLX provider for Apple Silicon unified memory (managed `mlx_lm.server` + `MlxServerLauncher` SPI) |
| `cortexj-runtime-openvino` | Intel OpenVINO GenAI / OVMS provider (CPU, Arc GPU, AI PC NPU; `/v3/chat/completions`, `/v3/embeddings`) |
| `cortexj-runtime-onnx` | ONNX Runtime provider (probe, session load, Hf tokenizer, embeddings) |
| `cortexj-runtime-onnx-genai` | Microsoft ONNX Runtime GenAI LLM provider (reflective `ai.onnxruntime.genai.*` bridge + `OnnxGenAiBackend` SPI) |
| `cortexj-runtime-litert` | Google LiteRT / LiteRT-LM edge provider (`.litertlm`, `.tflite`, `.task`; `LiteRtRunner` SPI) |
| `cortexj-runtime-executorch` | Meta ExecuTorch edge provider (`.pte` programs; `ExecuTorchRunner` SPI) |
| `cortexj-runtime-llamacpp` | llama.cpp provider: probe, **managed llama-server process bridge** (blocking + SSE execution), honest diagnostics |
| `cortexj-runtime-djl` | DJL provider (honest engine probe, ONNX embeddings when engine artifacts are added) |
| `cortexj-runtime-jinfer` | Optional JInfer provider on Java 25+ for text generation, embeddings and reranking |
| `cortexj-runtime-isolated` | Isolated native worker mode: child-JVM runtime host for crash isolation, opt-in per runtime |
| `cortexj-worker` | Worker host main: NDJSON stdio protocol bridging a RuntimeProvider inside a child JVM |

</details>

<details>
<summary><strong>Platform tracks and evaluation</strong></summary>

| Module | Purpose |
|---|---|
| `cortexj-data-*` | [Stable Data 1.0.4](docs/adr/ADR-040-data-promotion.md) on JDK 17+, CSV, Parquet, JDBC, Tablesaw, Arrow, JSONL, Tribuo and DuckDB, `DataSourceContract` TCK, v2 fingerprints |
| `cortexj-experiments-*` | [Experiments 1.0.5](experiments/README.md) · local store, verified artifacts, explicit retention and replay inputs |
| `cortexj-eval-api` / `cortexj-eval-runner` | Evaluation & regression harness: deterministic graders, `ToolTrajectoryGrader`, `LlmJudgeGrader`, `RegressionDiff` |
| `cortexj-lab-api` / `cortexj-notebook` | [Lab 1.0.5](lab/README.md) · JShell, optional Jupyter 5.3 kernel, SVG/HTML, manifests and Maven export |
| `cortexj-tensor-api`, `-cpu`, `-vector`, `-tck` and `cortexj-autograd` | [Stable 1.0.4](docs/adr/ADR-035-tensor-autograd-promotion.md) on JDK 21+, including CJTENSOR v1 checkpoints |
| `cortexj-tensor-libtorch` | Experimental native bridge. Babylon/HAT remains a separate proposal. |
| `cortexj-nn` | [Local NN 1.0.4](research/README.md) layers, gradients and validated parameter state on CPU and Vector |
| `cortexj-train-*` | [Training & PEFT/LoRA](train/README.md) 1.0.4 · stable CPU F32 LoRA, recovery and provenance. Distributed training and alignment remain experimental. |
| `cortexj-research` | [Research workflows 1.0.4](research/README.md) with `CardStore` SPI, BibTeX/Markdown rendering, SHA-256 experiment bundles, ADR-028 container isolation profiles |

</details>

<details>
<summary><strong>Integrations, streaming, protocols and guardrails</strong></summary>

| Module | Purpose |
|---|---|
| `cortexj-guardrails` | Optional text generation policies, redaction, structured responses and decision events |
| `cortexj-observability` | OpenTelemetry adapter: platform events to OTel counters/histograms/spans |
| `cortexj-mcp` / `cortexj-a2a` | Interoperability protocols: MCP client/server (stdio + Streamable HTTP/SSE, `ToolDefinition` bridge) & A2A (`AgentCard`, JSON-RPC, SSE) |
| `cortexj-streaming-flow` | Java `Flow.Publisher` streaming adapter (Java 11+) |
| `cortexj-declarative` | Declarative interface API: `@ModelPrompt` + dynamic proxy, `JsonPromptDecoder` |
| `integrations/spring-ai` | Spring AI 2.0.x adapter: `ChatModel` (call + stream + tool loop), `StreamingChatModel`, `EmbeddingModel`, full message/options/usage mapping (Java 17+) |
| `starters/spring-boot` | Spring Boot 4.x auto-configuration: `cortexj.*` properties -> platform + `ChatModel` beans, user-overridable (Java 17+) |
| `integrations/langchain4j` | LangChain4j adapter: `ChatModel`, `StreamingChatModel`, `EmbeddingModel` (Java 17+) |

</details>

<details>
<summary><strong>CLI, server, converters, Maven plugin and examples</strong></summary>

| Module | Purpose |
|---|---|
| `cortexj-cli` | `doctor / runtimes / hardware / inspect / plan / pull / run / server / convert / train / eval / cache list,clean / bundle create,verify` |
| `cortexj-cli-parquet` | Optional [Parquet companion](https://okostiukevych.github.io/CortexJ-maven/#cli) for CLI evaluation on Java 17+. Match the CLI version. |
| `cortexj-server` | Optional OpenAI-compatible embedded server |
| `cortexj-convert-gguf` | Deterministic GGUF F32↔F16 converter (Level C, provenance manifests) |
| `cortexj-convert-safetensors` | Deterministic Safetensors→GGUF re-containerization (config.json metadata, Level C) |
| `cortexj-maven-plugin` | `cortexj:verify` build-time deployment verification |
| `cortexj-examples` | Compilable examples: Java 8 legacy app, plan-before-execution, explicit ONNX, third-party runtime plugin |
| `cortexj-examples-spring-ai` | Spring AI bean wiring example (Java 17+) |

</details>

[↑ Back to top](#cortexj)

## Status

[CortexJ 1.0.4](https://github.com/okostiukevych/CortexJ/releases/tag/1.0.4)
is the stable Runtime release. The six platform tracks have independent versions.
Maven Central publication and self-hosted GPU CI remain pending.

### Delivered

- Model resolution: local filesystem and Hugging Face repositories, immutable
  revisions, checksum-verified cache, offline mode, air-gap bundles.
- Execution planner: deterministic candidates, hard constraints, explainable
  scoring, memory estimates, benchmark hints and enterprise runtime policy.
- [Runtime providers](#runtime-configuration) include ONNX Runtime, llama.cpp,
  OpenAI-compatible endpoints, Ollama, Triton, MLX, OpenVINO Model Server,
  ONNX GenAI, LiteRT and ExecuTorch. DJL, JInfer and isolated workers have
  additional deployment requirements.
- Production surface: lockfiles, conversion subsystem (GGUF F32/F16,
  Safetensors to GGUF), OpenTelemetry adapter, embedded OpenAI-compatible
  server, Maven plugin, CLI, Spring AI 2.0.x and LangChain4j 1.22.x adapters,
  and a Spring Boot 4.x starter.
- Five LTS platform modules (Java 8/11/17/21/25) with wrong-JVM detection and
  an identical API surface across all of them.

### Verification

- The test matrix covers JDK 8, 11, 17, 21 and 25. Native-runtime tests use
  explicit assumptions when optional prerequisites are unavailable.
- JDK 25 additionally runs SpotBugs (`mvn verify -Pspotbugs`) with zero
  findings outside the documented excludes.
- Perf-tagged suites (load, throughput, contention, wide-matrix planning) run
  separately with `mvn test -Pperf`.
- GitHub Actions: JDK 8/11/17/21/25 on Linux and macOS, Windows smoke lanes,
  JPMS lanes, SpotBugs + JaCoCo, and CodeQL. GPU lanes are opt-in on
  self-hosted CUDA/Metal runners.
- The `compat` profile enforces japicmp binary compatibility gating on the
  public API tier (`api`, `spi`, `model`, `planner`) against a released baseline
  (`-Pcompat -Dcortexj.compat.skip=false -Dcortexj.api.baseline=<version>`).
  Runtime, Data, Tensor, Train and Research use 1.0.4. Experiments and Lab
  use 1.0.5. Eval remains outside the stable compatibility gate.
  This check needs network access to fetch the published JARs directly from
  CortexJ Maven, even when a local build has the same version. Run
  `bash .github/scripts/test-compat.sh 1.0.4` to verify that removing a public
  method in a temporary copy triggers a binary incompatibility.

### Known limitations

- llama.cpp and the embedded server currently report tool-call finish reasons
  without executing the tool loop; the OpenAI-compatible remote runtime and
  the Spring AI adapter provide the full tool-calling contract.
- Tool-call streaming through the llama.cpp bridge is partial.
- DJL engine artifacts and the optional JInfer runtime are not bundled;
  providers report their absence honestly.
- GPU execution paths require hardware that is not available on hosted CI.

## Build

Maven activates reactor profiles for the JDK used to build CortexJ.

| Build JDK | Modules built |
|---|---|
| 8 | shared core, platform-java8, starter-java8, providers, TCK |
| 11 | + platform-java11, starter-java11 |
| 17 | + platform-java17, starter-java17 |
| 21 | + platform-java21, starter-java21 |
| 25 | + platform-java25, starter-java25, CLI (fat jar) |

```text
mvn clean install
```

### Multi-JDK verification

- `mvn test` runs the reactor suite for the current JDK. Shared Java 8 code
  uses `-source/-target 8` on JDK 8 and `--release 8` on newer JDKs.
- The single shaded CLI jar runs unchanged on Java 8 through 25, reporting the correct
  JVM each time; newer platform classes are skipped gracefully on older JVMs, and the
  matching `PlatformModule` is selected at runtime (fixed pool on 8–17, virtual threads
  from 21+).
- `cortexj-starter-java25` on a Java 8 JVM fails fast with `CORTEXJ-CONF-0002`
  and the exact remediation: *replace with cortexj-starter-java8*.

Tests cover synthetic planner matrices (determinism, hard
constraints, JVM/quality/offline policies, benchmark hints, enterprise policy rules), provider
TCK (lifecycle, streaming, cancellation, registration, conversion, platform, policy contracts), concurrency/race regression
suite (double-close, cold-load races, close-during-stream, cancellation - tagged `concurrency`),
download integrity + retry matrix, cache safety + amortized eviction, resource-leak assertions
(process exit, executor termination, temp cleanup, handle closure), isolated-worker child-JVM
round-trips (crash, streaming, leaks), SSRF/secret/parser hardening suites, and end-to-end load→plan→execute→close cycles.
Perf-tagged suites (server load, wide-matrix planning, parser fuzz, cache contention, conversion
throughput) run separately with `mvn test -Pperf`.

[↑ Back to top](#cortexj) · [Documentation](https://okostiukevych.github.io/CortexJ-site/docs/) · [Release notes](releases/1.0.4/RELEASE_NOTES.md) · [Apache License 2.0](LICENSE)
