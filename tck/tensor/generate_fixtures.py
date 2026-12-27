"""Regenerate the F32 TCK corpus with NumPy 2.4.6. No runtime Python dependency."""
from pathlib import Path

import numpy as np

rows = ["id\top\tdtype\ta_shape\ta\tb_shape\tb\targs\tout_shape\texpected\tatol"]


def csv(values):
    return ",".join(format(x, ".12g") for x in values)


def case(name, op, a, expected, b=None, args=(), atol=0):
    out = np.atleast_1d(expected)
    rows.append("\t".join([name, op, "F32", csv(a.shape), csv(a.flat),
                           csv(b.shape) if b is not None else "",
                           csv(b.flat) if b is not None else "", csv(args),
                           csv(out.shape), csv(out.flat), str(atol)]))


x = np.arange(-3, 3, dtype=np.float64).reshape(2, 3)
case("create", "create", x, x)
case("zeros", "zeros", x, np.zeros_like(x))
case("fill", "fill", x, np.full_like(x, -3.25), args=(-3.25,))
for layout, y in [("same", x), ("scalar", np.array([2.])), ("row", x[0]),
                  ("column", x[:, :1]), ("rank4", x.reshape(3, 1, 2, 1))]:
    case("add-" + layout, "add", x, x + y, y)
    case("mul-" + layout, "mul", x, x * y, y)
a = np.arange(15).reshape(5, 3) / 4
b = np.arange(51).reshape(3, 17) / 8
case("rectangular-tail", "matmul", a, a @ b, b)
case("identity", "matmul", x, x @ np.eye(3), np.eye(3))
u = np.stack([x, x + 1])
v = u.transpose(0, 2, 1)
case("batch", "batchMatmul", u, u @ v, v)
case("sum-tail", "sum", b, b.sum())
case("mean", "mean", x, x.mean())
case("relu", "relu", x, np.maximum(x, 0))
case("sigmoid", "sigmoid", x, 1 / (1 + np.exp(-x)), atol=1e-6)
case("tanh", "tanh", x, np.tanh(x), atol=1e-6)
case("gelu", "gelu", x, .5 * x * (1 + np.tanh(np.sqrt(2 / np.pi) *
                                               (x + .044715 * x**3))), atol=1e-6)
for name, z in [("vector", x[0]), ("rows", x + [[1000], [-1000]]),
                ("constant", np.ones_like(x))]:
    shift = z - z.max(axis=-1, keepdims=True)
    total = np.exp(shift).sum(axis=-1, keepdims=True)
    case("softmax-" + name, "softmax", z, np.exp(shift) / total, atol=1e-6)
    case("log-" + name, "logSoftmax", z, shift - np.log(total), atol=1e-6)
    norm = (z - z.mean(axis=-1, keepdims=True)) / np.sqrt(z.var(axis=-1, keepdims=True) + 1e-5)
    case("norm-" + name, "layerNorm", z, norm, args=(1e-5,), atol=1e-6)
idx = [2, 0, 2]
case("gather", "gather", a, a[idx], args=idx)
dst = np.zeros_like(a)
np.add.at(dst, idx, a[:3])
case("scatter-add", "scatter", a[:3], dst, args=idx)
case("transpose", "transpose", x, x.T)
case("reshape", "reshape", x, x.reshape(3, 2))
case("slice", "slice", a, a[1:4], args=(1, 4))
# Composed training ops use the same SPI and corpus as the primitive cases.
case("square", "square", x, x**2)
case("mse", "mse", x, np.mean(x**2), atol=1e-6)
case("dot", "dot", x, (x * x[::-1]).sum(), x[::-1])
case("gram", "gram", x, x @ x.T)
case("linear-relu", "linearRelu", a, np.maximum(a @ b, 0), b)
path = Path(__file__).parent / "src/main/resources/io/cortexj/tensor/tck/golden-v1.tsv"
path.parent.mkdir(parents=True, exist_ok=True)
path.write_bytes(("\n".join(rows) + "\n").encode("ascii"))

# A two-stage pipeline: Y = W X + b, L = sum(Y * G). Each column is a micro-batch.
w = np.array([[.25, -.75], [1., .5]])
features = x[:2, :2] / 2
bias = np.array([[.125], [-.25]])
g = np.array([[.5, -.25], [1.25, .75]])
y = w @ features + bias
reference = [w, features, bias, g, y, g @ features.T, w.T @ g, g.sum(axis=1)]
nn_path = Path(__file__).resolve().parents[2] / "research/nn/src/test/resources/linear-v1.tsv"
nn_path.parent.mkdir(parents=True, exist_ok=True)
nn_path.write_bytes(("\n".join(csv(t.flat) for t in reference) + "\n").encode("ascii"))
