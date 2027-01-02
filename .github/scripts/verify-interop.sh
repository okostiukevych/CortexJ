#!/usr/bin/env bash
# Run on a provisioned CPU host. No model downloads or changes to the input directory.
set -euo pipefail
: "${CORTEXJ_E2E_MODEL_DIR:?Set the path to the SmolLM2-135M fixture from ADR-038}"
: "${CORTEXJ_LLAMACPP_SERVER:?Set the absolute path to llama-server}"
test -x "$CORTEXJ_LLAMACPP_SERVER"
if ! mvn -version | grep -E '^Java version: 21[.,]'; then
  echo "The interop contract requires Maven running on JDK 21" >&2
  exit 1
fi
export CORTEXJ_PARITY_MODEL_DIR="$CORTEXJ_E2E_MODEL_DIR"
export CORTEXJ_TEST_TOKENIZER_JSON="$CORTEXJ_E2E_MODEL_DIR/tokenizer.json"
export CORTEXJ_LLAMA_SERVER_BIN="$CORTEXJ_LLAMACPP_SERVER"
export OMP_NUM_THREADS=2 LLAMA_ARG_THREADS=2 LLAMA_ARG_CTX_SIZE=512 LLAMA_ARG_N_PARALLEL=1
(
  cd "$CORTEXJ_E2E_MODEL_DIR"
  shasum -a 256 -c - <<'HASHES'
1d556eab73b69c7f11f64c557a2f9c6f440bd4c6b89bb2584a6b498c92603843  config.json
9ca9acddb6525a194ec8ac7a87f24fbba7232a9a15ffa1af0c1224fcd888e47c  tokenizer.json
80521b40281d6ce74e35c9282c22539e75aa0ac8578892b2a59955ef78d55da1  model.safetensors
d43f09e617cc188823b932877bf8333a72cc92d02247446d4d3146776f4403cc  reference.gguf
8e2f80a0c4eb913068d843cd203fb73f21c5f577af584683104d8a376da266fc  base-q8_0.gguf
HASHES
)
mvn -B -Plive-engine '-DargLine=-Xmx2500m -Dai.djl.pytorch.num_threads=2' \
  -pl train/train-djl,train/train-remote,train/train-experiments,train/train-multinode,examples/north-star,research/research \
  -am clean verify
python3 -B .github/scripts/check-training.py 21 --release
