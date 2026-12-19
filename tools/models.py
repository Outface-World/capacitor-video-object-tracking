#!/usr/bin/env python3
"""Converts a YOLOX checkpoint into the files the plugin loads, and fetches the test model.

    npm run models:convert -- --checkpoint my.pth --variant s --labels labels.json --size 640 --out out/ --name my-model
    npm run models:fetch
    npm run models:check

`convert` writes `<name>.tflite` (Android) and `<name>.mlpackage` (iOS), each carrying the
`detector` metadata entry the plugin reads: `{"outputType": "yolox", "labels": [...],
"inputSize": {"width": W, "height": H}}`. `--labels` is a JSON list of the model's class names,
in its class order; it defaults to COCO's 80. `--variant` is the YOLOX size the checkpoint was
trained as: nano, tiny, s, m, l or x.

`fetch` downloads the YOLOX-Nano checkpoint and the YOLOX source named in `tools/sources.json`,
checks each against its SHA-256, converts the checkpoint at 416 × 416, and writes
`models/android/yolox_nano.tflite` and `models/ios/yolox_nano.mlpackage`, with copies in
`example-app/src/public/models/`. Downloads and the converted files are kept in `models/cache/`,
so a second run converts nothing.

`check` converts a stand-in with YOLOX's tensors and no checkpoint, checks both files
(`tools/test_models.py`), and writes them as `models/android/bright.tflite` and
`models/ios/bright.mlpackage` for the on-device tests, and beside the test model in the example
app.

The first run makes a virtual environment in `tools/.venv` from `tools/requirements.txt`, whose
versions are pinned, and runs again inside it. Python 3.12 on macOS or Linux.
"""

import argparse
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
VENV = TOOLS / ".venv"
CACHE = ROOT / "models" / "cache"
EXAMPLE_MODELS = ROOT / "example-app" / "src" / "public" / "models"
ENTRY = "detector"

# YOLOX's sizes: depth and width multipliers, and whether its convolutions are depthwise.
VARIANTS = {
    "nano": (0.33, 0.25, True),
    "tiny": (0.33, 0.375, False),
    "s": (0.33, 0.50, False),
    "m": (0.67, 0.75, False),
    "l": (1.0, 1.0, False),
    "x": (1.33, 1.25, False),
}

COCO = [
    "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat", "traffic light",
    "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat", "dog", "horse", "sheep", "cow",
    "elephant", "bear", "zebra", "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
    "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove", "skateboard", "surfboard",
    "tennis racket", "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
    "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
    "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse", "remote", "keyboard",
    "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator", "book", "clock", "vase",
    "scissors", "teddy bear", "hair drier", "toothbrush",
]


def in_venv():
    """Runs this script again inside `tools/.venv`, made and filled first if it is missing or stale."""
    python = VENV / "bin" / "python"
    if Path(sys.prefix).resolve() == VENV.resolve():
        return
    requirements = TOOLS / "requirements.txt"
    stamp = VENV / "requirements.sha256"
    wanted = hashlib.sha256(requirements.read_bytes()).hexdigest()
    if not python.exists() or not stamp.exists() or stamp.read_text().strip() != wanted:
        subprocess.run([sys.executable, "-m", "venv", "--clear", str(VENV)], check=True)
        subprocess.run([str(python), "-m", "pip", "install", "--quiet", "--upgrade", "pip"], check=True)
        # The file pins every package, so no resolver runs: onnx2tf's own exact pins (onnx among them)
        # would otherwise hold back versions that carry security fixes.
        subprocess.run([str(python), "-m", "pip", "install", "--quiet", "--no-deps", "-r", str(requirements)], check=True)
        stamp.write_text(wanted + "\n")
    os.execv(str(python), [str(python), "-I", str(Path(__file__).resolve()), *sys.argv[1:]])


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        for block in iter(lambda: file.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def download(source):
    """The file `source` names, downloaded once into the cache and checked against its SHA-256."""
    target = CACHE / source["file"]
    if not target.exists() or sha256(target) != source["sha256"]:
        CACHE.mkdir(parents=True, exist_ok=True)
        part = target.with_suffix(target.suffix + ".part")
        with urllib.request.urlopen(source["url"]) as response, open(part, "wb") as out:
            shutil.copyfileobj(response, out)
        found = sha256(part)
        if found != source["sha256"]:
            part.unlink()
            sys.exit(f"{source['url']} has SHA-256 {found}, not {source['sha256']}")
        part.replace(target)
    return target


def yolox_source(source):
    """The YOLOX source, unpacked into the cache. Only its model code is imported."""
    archive = download(source)
    unpacked = CACHE / f"YOLOX-{source['commit']}"
    if not unpacked.exists():
        with tarfile.open(archive) as tar:
            tar.extractall(CACHE, filter="data")
    return unpacked


def build_model(source_dir, variant, labels):
    """YOLOX of `variant` for `labels`, as its own experiment files build it, in eval mode."""
    sys.path.insert(0, str(source_dir))
    import torch.nn as nn
    from yolox.models import YOLOPAFPN, YOLOX, YOLOXHead
    from yolox.models.network_blocks import SiLU
    from yolox.utils import replace_module

    depth, width, depthwise = VARIANTS[variant]
    in_channels = [256, 512, 1024]
    backbone = YOLOPAFPN(depth, width, in_channels=in_channels, act="silu", depthwise=depthwise)
    head = YOLOXHead(len(labels), width, in_channels=in_channels, act="silu", depthwise=depthwise)
    model = YOLOX(backbone, head)
    # YOLOX trains with these batch-norm settings, which a checkpoint does not carry.
    for module in model.modules():
        if isinstance(module, nn.BatchNorm2d):
            module.eps = 1e-3
            module.momentum = 0.03
    return model, replace_module, SiLU


def load_weights(model, checkpoint):
    import torch

    # weights_only: a checkpoint is a pickle, and this refuses one that holds more than tensors.
    state = torch.load(checkpoint, map_location="cpu", weights_only=True)
    if isinstance(state, dict) and "model" in state:
        state = state["model"]
    model.load_state_dict(state)


def description(labels, width, height):
    return {"outputType": "yolox", "labels": labels, "inputSize": {"width": width, "height": height}}


def to_coreml(model, width, height, meta, target):
    """`target`.mlpackage: channels-first float32 input `images`, float32 output `output`."""
    import coremltools as ct
    import torch

    example = torch.zeros(1, 3, height, width)
    traced = torch.jit.trace(model, example)
    mlmodel = ct.convert(
        traced,
        inputs=[ct.TensorType(name="images", shape=example.shape)],
        outputs=[ct.TensorType(name="output")],
        convert_to="mlprogram",
        minimum_deployment_target=ct.target.iOS15,
    )
    mlmodel.user_defined_metadata[ENTRY] = json.dumps(meta, separators=(",", ":"))
    mlmodel.short_description = f"YOLOX at {width} × {height}, {len(meta['labels'])} labels"
    if target.exists():
        shutil.rmtree(target)
    mlmodel.save(str(target))


def to_tflite(model, width, height, meta, target):
    """`target`.tflite: channels-last float32 input, float32 output, through ONNX and onnx2tf."""
    import onnx2tf
    import torch

    with tempfile.TemporaryDirectory() as work:
        onnx_path = Path(work) / "model.onnx"
        torch.onnx.export(
            model,
            torch.zeros(1, 3, height, width),
            str(onnx_path),
            input_names=["images"],
            output_names=["output"],
            opset_version=11,
            dynamo=False,
        )
        out = Path(work) / "tf"
        onnx2tf.convert(input_onnx_file_path=str(onnx_path), output_folder_path=str(out), non_verbose=True)
        made = (out / "model_float32.tflite").read_bytes()
        rows = sum((width // s) * (height // s) for s in (8, 16, 32))
        # onnx2tf takes the final [0, 2, 1] transpose for a layout change and leaves it out.
        ran = output_shape(made)
        if ran == [1, 5 + len(meta["labels"]), rows]:
            made = with_transposed_output(made, ran)
        target.write_bytes(with_metadata(made, ENTRY, json.dumps(meta, separators=(",", ":"))))


def output_shape(model_bytes):
    """The first output's shape after a run, which onnx2tf's declared shape can differ from."""
    import numpy as np
    from ai_edge_litert.interpreter import Interpreter

    interpreter = Interpreter(model_content=model_bytes)
    interpreter.allocate_tensors()
    detail = interpreter.get_input_details()[0]
    interpreter.set_tensor(detail["index"], np.zeros(detail["shape"], dtype=np.float32))
    interpreter.invoke()
    return list(interpreter.get_tensor(interpreter.get_output_details()[0]["index"]).shape)


def with_transposed_output(model_bytes, shape):
    """The model with a TRANSPOSE of its 3-D output's last two axes appended, as its output.
    `shape`: the output's shape after a run, set in place of the one declared."""
    import flatbuffers
    import numpy as np
    from tensorflow.lite.python import schema_py_generated as schema

    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(model_bytes, 0))
    graph = model.subgraphs[0]
    old = graph.outputs[0]
    graph.tensors[old].shape = list(shape)
    graph.tensors[old].shapeSignature = list(shape)

    codes = [c.builtinCode for c in model.operatorCodes]
    if schema.BuiltinOperator.TRANSPOSE in codes:
        code = codes.index(schema.BuiltinOperator.TRANSPOSE)
    else:
        op_code = schema.OperatorCodeT()
        op_code.builtinCode = schema.BuiltinOperator.TRANSPOSE
        op_code.deprecatedBuiltinCode = schema.BuiltinOperator.TRANSPOSE
        op_code.version = 1
        model.operatorCodes.append(op_code)
        code = len(model.operatorCodes) - 1

    def tensor(name, dims, kind, data=None):
        buffer = schema.BufferT()
        if data is not None:
            buffer.data = list(data)
        model.buffers.append(buffer)
        made = schema.TensorT()
        made.name = name
        made.shape = dims
        made.type = kind
        made.buffer = len(model.buffers) - 1
        graph.tensors.append(made)
        return len(graph.tensors) - 1

    perm = tensor("output_perm", [3], schema.TensorType.INT32, np.array([0, 2, 1], dtype="<i4").tobytes())
    new = tensor("output", [shape[0], shape[2], shape[1]], schema.TensorType.FLOAT32)
    graph.tensors[new].shapeSignature = [shape[0], shape[2], shape[1]]
    graph.tensors[old].name = "output_before_transpose"
    operator = schema.OperatorT()
    operator.opcodeIndex = code
    operator.inputs = [old, perm]
    operator.outputs = [new]
    operator.builtinOptionsType = schema.BuiltinOptions.TransposeOptions
    operator.builtinOptions = schema.TransposeOptionsT()
    graph.operators.append(operator)
    graph.outputs = [new]
    for signature in model.signatureDefs or []:
        for item in signature.outputs or []:
            if item.tensorIndex == old:
                item.tensorIndex = new
    builder = flatbuffers.Builder(1024)
    builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
    return bytes(builder.Output())


def with_metadata(model_bytes, name, text):
    """The model with a metadata entry `name` whose buffer holds `text`, as the plugin reads it."""
    import flatbuffers
    from tensorflow.lite.python import schema_py_generated as schema

    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(model_bytes, 0))
    buffer = schema.BufferT()
    buffer.data = list(text.encode("utf-8"))
    model.buffers.append(buffer)
    entry = schema.MetadataT()
    entry.name = name
    entry.buffer = len(model.buffers) - 1
    # The object API reads names as bytes.
    model.metadata = [m for m in (model.metadata or []) if m.name not in (name, name.encode())] + [entry]
    builder = flatbuffers.Builder(1024)
    builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
    return bytes(builder.Output())


def check(tflite, mlpackage, meta):
    """Each file carries the metadata and the tensors the plugin expects."""
    from ai_edge_litert.interpreter import Interpreter

    width = meta["inputSize"]["width"]
    height = meta["inputSize"]["height"]
    rows = sum((width // s) * (height // s) for s in (8, 16, 32))
    interpreter = Interpreter(model_path=str(tflite))
    inputs = [list(d["shape"]) for d in interpreter.get_input_details()]
    outputs = [list(d["shape"]) for d in interpreter.get_output_details()]
    if outputs:
        outputs[0] = output_shape(tflite.read_bytes()) if outputs[0] == [1, rows, 5 + len(meta["labels"])] else outputs[0]
    if inputs != [[1, height, width, 3]] or outputs != [[1, rows, 5 + len(meta["labels"])]]:
        sys.exit(f"{tflite} has inputs {inputs} and outputs {outputs}")

    import coremltools as ct

    spec = ct.utils.load_spec(str(mlpackage))
    if json.loads(spec.description.metadata.userDefined[ENTRY]) != meta:
        sys.exit(f"{mlpackage} lacks its {ENTRY} metadata")


def convert(checkpoint, variant, labels, size, out, name, source_dir):
    width, height = size
    if width % 32 or height % 32:
        sys.exit(f"The input size must be a multiple of 32, not {width} × {height}")
    model, replace_module, SiLU = build_model(source_dir, variant, labels)
    load_weights(model, checkpoint)
    import torch.nn as nn

    model = replace_module(model, nn.SiLU, SiLU)
    model.eval()
    # The raw grid output, which the plugin decodes.
    model.head.decode_in_inference = False
    meta = description(labels, width, height)
    out.mkdir(parents=True, exist_ok=True)
    tflite = out / f"{name}.tflite"
    mlpackage = out / f"{name}.mlpackage"
    to_tflite(model, width, height, meta, tflite)
    to_coreml(model, width, height, meta, mlpackage)
    check(tflite, mlpackage, meta)
    print(f"Wrote {tflite} and {mlpackage}")


def place(made, targets):
    for target in targets:
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists():
            shutil.rmtree(target) if target.is_dir() else target.unlink()
        (shutil.copytree if made.is_dir() else shutil.copyfile)(made, target)


def place_both(made, name):
    """Puts `name`'s two files where the on-device tests and the example app read them."""
    for platform, suffix in (("android", ".tflite"), ("ios", ".mlpackage")):
        place(made / f"{name}{suffix}", [ROOT / "models" / platform / f"{name}{suffix}", EXAMPLE_MODELS / f"{name}{suffix}"])


def fetch(sources):
    test = sources["testModel"]
    checkpoint = download(test["checkpoint"])
    source_dir = yolox_source(sources["yolox"])
    # Converted again only when the checkpoint, the YOLOX source or this script changes.
    key = hashlib.sha256(
        (test["checkpoint"]["sha256"] + sources["yolox"]["sha256"] + sha256(__file__)).encode()
    ).hexdigest()[:16]
    made = CACHE / f"converted-{key}"
    name = test["name"]
    if not (made / f"{name}.tflite").exists() or not (made / f"{name}.mlpackage").exists():
        convert(checkpoint, test["variant"], COCO, (test["inputSize"], test["inputSize"]), made, name, source_dir)
    place_both(made, name)
    print(f"The test model is in {ROOT / 'models'} and {EXAMPLE_MODELS}")


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("fetch", help="download and convert the test model")
    commands.add_parser("check", help="convert a stand-in model with no checkpoint and check the files (tools/test_models.py)")
    run = commands.add_parser("convert", help="convert a YOLOX checkpoint")
    run.add_argument("--checkpoint", required=True, type=Path, help="the .pth file")
    run.add_argument("--variant", required=True, choices=sorted(VARIANTS), help="the YOLOX size it was trained as")
    run.add_argument("--labels", type=Path, help="a JSON list of its class names, in class order; COCO's by default")
    run.add_argument("--size", default="416", help="the input size, WIDTHxHEIGHT or one number; a multiple of 32")
    run.add_argument("--out", required=True, type=Path, help="the folder to write to")
    run.add_argument("--name", required=True, help="the files' name, without an extension")
    args = parser.parse_args()

    in_venv()
    sources = json.loads((TOOLS / "sources.json").read_text())
    if args.command == "fetch":
        fetch(sources)
        return
    if args.command == "check":
        tested = subprocess.run([sys.executable, "-I", str(TOOLS / "test_models.py")])
        if tested.returncode:
            sys.exit(tested.returncode)
        made = CACHE / "stand-in"
        subprocess.run([sys.executable, "-I", str(TOOLS / "test_models.py"), "--keep", str(made)], check=True)
        place_both(made, "bright")
        print(f"The stand-in is in {ROOT / 'models'} and {EXAMPLE_MODELS}")
        return
    labels = json.loads(args.labels.read_text()) if args.labels else COCO
    if not isinstance(labels, list) or not labels or not all(isinstance(label, str) for label in labels):
        sys.exit("--labels must hold a JSON list of at least one string")
    parts = [int(p) for p in args.size.lower().split("x")]
    size = (parts[0], parts[-1])
    convert(args.checkpoint, args.variant, labels, size, args.out, args.name, yolox_source(sources["yolox"]))


if __name__ == "__main__":
    main()
