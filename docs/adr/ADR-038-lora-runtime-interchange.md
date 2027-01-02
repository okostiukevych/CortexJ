# ADR-038 — LoRA interchange and deployment through Runtime

**Proposed for [#229](https://github.com/okostiukevych/CortexJ/issues/229).** The
maintainer reviews this scope before promotion. PyTorch interoperability stays
incubating until a release publishes the implementation and its evidence.
[ADR-036](ADR-036-train-peft-promotion.md) remains the Train 1.0.4 contract.

## Decision

Support the CortexJ F32 LoRA layout with a safetensors reader and writer on
Java 17. Qualify offline merge and generation on one pinned CPU decoder.
The user supplies a matching base model and a mapping from each trained
projection to its GGUF tensor. The pipeline must accept the exported files
unchanged. Python is only needed to independently reproduce the exchange test.

### Exchange boundary

- The file starts with an eight-byte little-endian JSON header length. The
  tensor payload is contiguous little-endian F32 in row-major order.
  `adapter.A` has shape `[rank, input]` and `adapter.B` has shape
  `[output, rank]`. Offsets count bytes from the payload start. A starts
  at zero, B immediately follows A and ends at the file boundary.
- New exports include string metadata `targetModules` (the current projection),
  `alpha` and `config`. The JSON in `config` records `peft_type=LORA`, rank
  `r`, `lora_alpha`, `lora_dropout` and `target_modules`. Use positive rank
  and alpha, finite factors and a dropout in [0, 1). Merge computes
  `W + (alpha / rank) * B @ A`. GGUF dimensions are `[input, output]`.
- A standalone export pairs `adapter_model.safetensors` with a matching
  `adapter_config.json`. A decoder writes one
  `adapter_layers_<layer>_self_attn_<projection>.safetensors` per projection
  with one shared configuration. Verify the trusted training manifest against
  the complete directory before conversion. The profile excludes legacy
  files missing configuration, arbitrary Hugging Face PEFT tensor names,
  implicit transpose, QLoRA, mixed dtypes and multi-adapter composition.
- Reject malformed dimensions, invalid offsets, non-finite factors and
  unsupported layouts. The caller must establish base revision and projection
  identity. Matching dimensions alone cannot identify the right base or layer.

### Deployment boundary

Use the [ADR-036 fixture](ADR-036-train-peft-promotion.md#provisioned-cpu-smoke),
SmolLM2-135M with rank 8 and alpha 16. Map `o_proj` to
`blk.<layer>.attn_output.weight` and `v_proj` to `blk.<layer>.attn_v.weight`.
The [deployment test](../../train/train-djl/src/test/java/io/cortexj/train/djl/EndToEndLiveTest.java)
uses [ADR-029](ADR-029-gguf-lora-merge.md) with `QuantPolicy.SAME` on Q8_0.
Other model layouts, especially rotary Q/K row permutations, need their own
qualification. The five SHA-256 values in the [verification script](../../.github/scripts/verify-interop.sh)
bind the configuration, tokenizer, BF16 source and both GGUF files.

A plain prompt to the managed llama.cpp provider normally uses its chat
template. Opt into `llamacpp.rawPrompt` on a generation request for a base
decoder trained on plain text. Both `generate` and `stream` use
`/v1/completions` with that flag. Messages and tools conflict with raw mode.
The default remains `/v1/chat/completions`. There is no change to the public SPI.

### Evidence required for promotion

1. Run the [PyTorch exchange tests](../../train/train-peft/src/test/java/io/cortexj/train/peft/LoRASafetensorsInteropTest.java)
   on every supported Train build. The checked-in fixture was written with
   PyTorch 2.16.0 and safetensors 0.8.0. A non-square example checks orientation
   and scale. The reverse check opens the Java export with safetensors.torch
   and compares both factors exactly. See the [Train guide](../../train/README.md#lora-interchange-preview).
2. Require portable bridge, merge and negative tests in hosted CI. On the
   provisioned JDK 21 CPU host run `bash .github/scripts/verify-interop.sh`.
   The optional CI dispatch `interop` uses a trusted `cortexj-interop` runner
   on main. A missing fixture, incorrect digest or skipped required test
   fails this check. A regular hosted run alone gives no real-model evidence.
3. Replay two epochs plus three against five uninterrupted epochs. Compare
   all 20 step losses and 61 artifact hashes. Load base and merged GGUFs
   sequentially, call `TextGenerationCapability.generate` for a trained
   prompt and an unrelated prompt on each, and close each model and runtime.
   Only the merged model on the trained prompt may emit the learned marker.
   This measures deployment fidelity on a toy task. General answer quality,
   cross-device determinism and throughput are outside scope.
4. Check binary compatibility against the published Runtime and Train
   baselines. Keep the existing maturity labels through review. Update
   release documentation and the site together at the approved tag.

## Native boundary and follow-ups

The DJL CPU PyTorch engine trains the decoder. The optional JDK 25
`tensor-libtorch` shim is independent of safetensors exchange and deployment.
Its live comparison covers add, mul, matmul and ReLU only when provisioned.
It remains experimental under [#288](https://github.com/okostiukevych/CortexJ/issues/288).
HAT remains a separate [experiment](ADR-034-babylon-hat-gpu-kernel-spike.md).
No new native dependency enters Runtime or the Java adapter reader.

## Local verification on 2027-01-01

On macOS arm64 with JDK 21.0.8 the live Maven verification and
`check-training.py 21 --release` passed with two engine threads and a
2500 MiB test heap. The PyTorch reader accepted the Java re-export.
The 20 replay steps and all 61 hashes matched the uninterrupted run.
Runtime generation emitted `cortexj-rocks` only for the trained prompt
on the merged model. Additional text after the marker was incoherent.
This test cannot establish general response quality. The frozen model
parity test matched 9 of 10 continuations. The same “Cats are” prompt
as in ADR-036 diverged within the existing tolerance. The deployment
test also passed on JDK 25.0.4. Hosted CI and release approval remain
separate checks.
