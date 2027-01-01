# CortexJ 1.0.4 release notes

CortexJ 1.0.4 brings Runtime and six stable platform tracks together under
[one Maven BOM](https://okostiukevych.github.io/CortexJ-maven/io/cortexj/cortexj-bom/1.0.4/cortexj-bom-1.0.4.pom).
Applications upgrading from 1.0.3 or a release candidate can follow the
[Migration Guide](https://github.com/okostiukevych/CortexJ/blob/1.0.4/releases/1.0.4/MIGRATION.md).

## What ships together

| Component | BOM selection | Supported use |
| --- | --- | --- |
| Runtime, parent and BOM | 1.0.4 | Inference, planning, integrations and CLI. Starters for Java 8, 11, 17, 21 and 25. |
| [Experiments](https://github.com/okostiukevych/CortexJ/releases/tag/experiments-1.0.5) | 1.0.5 | Local capture, retention and replay inputs on Java 17+. |
| [Lab and Notebook](https://github.com/okostiukevych/CortexJ/releases/tag/lab-1.0.5) | 1.0.5 | JShell, Jupyter 5.3 profile and Maven export on a full JDK 17+. |
| [Data](https://github.com/okostiukevych/CortexJ/releases/tag/data-1.0.4) | 1.0.4 | Materialized frames, eight adapters and v2 fingerprints on Java 17+. |
| [Train and PEFT](https://github.com/okostiukevych/CortexJ/releases/tag/train-1.0.4) | 1.0.4 | CPU F32 LoRA and checkpoint recovery on Java 17+. |
| [Tensor and Autograd](https://github.com/okostiukevych/CortexJ/releases/tag/tensor-1.0.4) | 1.0.4 | F32 CPU, Vector and gradients on Java 21+. |
| [Research and NN](https://github.com/okostiukevych/CortexJ/releases/tag/research-1.0.4) | 1.0.4 | Cards, citations, verified bundles and local NN state on Java 21+. |
| Eval | 1.0.4-RC1 | Incubating evaluation API and runner on Java 17+. |

## Runtime changes since 1.0.3

- The provider set now includes Ollama, Triton, MLX, OpenVINO, ONNX GenAI,
  LiteRT and ExecuTorch. Check the provider's native or server requirements
  with `doctor` before planning a deployment.
- Streaming and cancellation, guardrails, OpenTelemetry events and optional
  MCP and A2A adapters extend the inference path.
- Plans and new locks use the packaged Runtime version. CPU-only llama.cpp
  requests pass zero GPU layers even when an accelerator is present.
  Conflicting CPU and positive GPU layer settings are rejected.
- The standalone CLI supports JSONL evaluation. A matching
  `cortexj-cli-parquet` companion supplies the optional Parquet dependencies.

## Two independent patch releases

**Experiments 1.0.5** records the Runtime API loaded by the application
separately from the platform version in a captured lock. Existing records
retain their original provenance.

**Lab and Notebook 1.0.5** select a compatible BOM when exporting a Java
project after a Runtime upgrade. The explicit BOM overload remains available
for applications that package their own classpath metadata.

## Scope and distribution

LibTorch and HAT remain experimental. Distributed training and alignment
remain outside the stable CPU LoRA contract. The optional Vector backend
requires `--add-modules jdk.incubator.vector`.

The [CortexJ Maven repository](https://okostiukevych.github.io/CortexJ-maven/)
contains 68 new coordinates. Data, Train, Tensor, Research and Eval reuse
their published artifacts. The [SHA-256 manifest](https://github.com/okostiukevych/CortexJ/releases/download/1.0.4/SHA256SUMS)
covers all 195 new JARs, 68 POMs and 67 CycloneDX SBOMs. Paths are relative
to the repository root.

[Compare 1.0.3 with 1.0.4](https://github.com/okostiukevych/CortexJ/compare/1.0.3...1.0.4)
