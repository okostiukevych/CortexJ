"""Generate the CPU F32 reference or verify a Java export with safetensors.torch."""
import json
from pathlib import Path
import sys

import torch
from safetensors import safe_open
from safetensors.torch import save_file

torch.set_num_threads(1)
a = torch.tensor([[1., -2., 0.5], [0., 1., 2.]], dtype=torch.float32)
b = torch.tensor([[1., 2.], [-1., 0.5], [2., 0.], [0., -1.]], dtype=torch.float32)
config = dict(peft_type="LORA", r=2, lora_alpha=4, lora_dropout=0.0, target_modules=["v_proj"])
factors = {"adapter.A": a, "adapter.B": b}
if len(sys.argv) == 1:
    path = Path(__file__).with_name("pytorch.safetensors")
    save_file(factors, path, metadata=dict(targetModules="v_proj", alpha="4", config=json.dumps(config)))
    print("Expected delta", ((config["lora_alpha"] / config["r"]) * b @ a).tolist())
else:
    path = Path(sys.argv[1])
with safe_open(path, framework="pt", device="cpu") as file:
    assert set(file.keys()) == set(factors)
    assert json.loads(file.metadata()["config"]) == config
    for key, reference in factors.items():
        torch.testing.assert_close(file.get_tensor(key), reference, rtol=0, atol=0)
