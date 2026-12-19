"""Checks tools/models.py's conversion with no checkpoint: a small stand-in with YOLOX's tensors
goes through the same `to_tflite`, `to_coreml` and `check`, and the files must carry the metadata.

    tools/.venv/bin/python -I tools/test_models.py [--keep DIR]

The stand-in marks every 32-pixel cell whose mean is over 128 as a subject of its first label, a
cell's size, and nothing else. With `--keep`, its files are written to DIR, for trying the plugin's
plumbing on a device with no trained model: on the object clips it finds the bright cut-out.
"""

import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("models", HERE / "models.py")
models = importlib.util.module_from_spec(spec)
spec.loader.exec_module(models)

import torch  # noqa: E402
import torch.nn.functional as F  # noqa: E402
from torch import nn  # noqa: E402

LABELS = ["bright", "dark"]
WIDTH = 416
HEIGHT = 416


class Bright(nn.Module):
    """YOLOX's output layout: rows `[tx, ty, tw, th, objectness, scores...]` for strides 8, 16, 32."""

    def forward(self, images):
        # Scaled to 0–1 first: Core ML's float16 would overflow summing a 32-pixel cell of 0–255.
        grey = images.mean(dim=1, keepdim=True) / 255
        rows = []
        for stride in (8, 16, 32):
            cells = F.avg_pool2d(grey, stride)
            zero = cells * 0
            objectness = torch.sigmoid((cells - 0.5) * 64) if stride == 32 else zero
            parts = [zero + 0.5, zero + 0.5, zero, zero, objectness, zero + 1, zero]
            rows.append(torch.cat(parts, dim=1).flatten(start_dim=2))
        return torch.cat(rows, dim=2).permute(0, 2, 1)


def make(out, name="bright"):
    meta = models.description(LABELS, WIDTH, HEIGHT)
    model = Bright().eval()
    tflite = out / f"{name}.tflite"
    mlpackage = out / f"{name}.mlpackage"
    models.to_tflite(model, WIDTH, HEIGHT, meta, tflite)
    models.to_coreml(model, WIDTH, HEIGHT, meta, mlpackage)
    models.check(tflite, mlpackage, meta)
    return tflite, mlpackage, meta


def entry(tflite_bytes, name):
    """The metadata entry `name` of a LiteRT model, read with the schema, not the plugin's reader."""
    from tensorflow.lite.python import schema_py_generated as schema

    model = schema.Model.GetRootAsModel(tflite_bytes, 0)
    for i in range(model.MetadataLength()):
        if model.Metadata(i).Name().decode() == name:
            return bytes(model.Buffers(model.Metadata(i).Buffer()).DataAsNumpy()).decode()
    return None


class ConversionTest(unittest.TestCase):
    def test_both_files_carry_the_description_and_yolox_tensors(self):
        with tempfile.TemporaryDirectory() as work:
            tflite, mlpackage, meta = make(Path(work))
            self.assertEqual(json.loads(entry(tflite.read_bytes(), models.ENTRY)), meta)
            self.assertTrue((mlpackage / "Manifest.json").exists())

    def test_the_tflite_file_gives_what_the_model_gives(self):
        import numpy as np
        from ai_edge_litert.interpreter import Interpreter

        with tempfile.TemporaryDirectory() as work:
            tflite, _, _ = make(Path(work))
            interpreter = Interpreter(model_path=str(tflite))
            interpreter.allocate_tensors()
            image = np.full((1, HEIGHT, WIDTH, 3), 50, dtype=np.float32)
            image[0, 96:192, 64:160, :] = 220
            interpreter.set_tensor(interpreter.get_input_details()[0]["index"], image)
            interpreter.invoke()
            got = interpreter.get_tensor(interpreter.get_output_details()[0]["index"])
            want = Bright().eval()(torch.from_numpy(image).permute(0, 3, 1, 2)).detach().numpy()
            self.assertEqual(got.shape, want.shape)
            self.assertLess(float(np.abs(got - want).max()), 1e-3)

    @unittest.skipUnless(sys.platform == "darwin", "Core ML runs a model on macOS only")
    def test_the_core_ml_package_gives_what_the_model_gives(self):
        import coremltools as ct
        import numpy as np

        with tempfile.TemporaryDirectory() as work:
            _, mlpackage, _ = make(Path(work))
            image = np.full((1, 3, HEIGHT, WIDTH), 50, dtype=np.float32)
            image[0, :, 96:192, 64:160] = 220
            got = ct.models.MLModel(str(mlpackage)).predict({"images": image})["output"]
            want = Bright().eval()(torch.from_numpy(image)).detach().numpy()
            self.assertEqual(got.shape, want.shape)
            self.assertLess(float(np.abs(got - want).max()), 1e-2)

    def test_metadata_written_again_replaces_the_entry(self):
        with tempfile.TemporaryDirectory() as work:
            tflite, _, _ = make(Path(work))
            again = models.with_metadata(tflite.read_bytes(), models.ENTRY, '{"labels":["x"]}')
            self.assertEqual(entry(again, models.ENTRY), '{"labels":["x"]}')


if __name__ == "__main__":
    if "--keep" in sys.argv:
        at = sys.argv.index("--keep")
        keep = Path(sys.argv[at + 1])
        del sys.argv[at : at + 2]
        keep.mkdir(parents=True, exist_ok=True)
        print(make(keep)[:2])
    else:
        unittest.main()
