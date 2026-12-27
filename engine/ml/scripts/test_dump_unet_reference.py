"""Tests of the U-Net loader the Tango and VoiceLDM dump scripts share.

``diffusers`` is replaced by a stub holding one small layer, so the tests need only PyTorch::

    python -m unittest test_dump_unet_reference
"""

import os
import sys
import tempfile
import types
import unittest
from unittest import mock

import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import dump_tango_unet_reference as tango  # noqa: E402
import dump_voiceldm_unet_reference as voiceldm  # noqa: E402


class StubUNet(torch.nn.Module):
    """Stands for ``UNet2DConditionModel``: one linear layer of the configured size."""

    def __init__(self, size):
        super().__init__()
        self.linear = torch.nn.Linear(size, 2)


class LoadUNetTest(unittest.TestCase):

    def setUp(self):
        stub = types.ModuleType("diffusers")
        stub.UNet2DConditionModel = StubUNet
        modules = mock.patch.dict(sys.modules, {"diffusers": stub})
        modules.start()
        self.addCleanup(modules.stop)

        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.path = os.path.join(directory.name, "checkpoint.bin")

        self.source = StubUNet(3)
        self.state = {"unet." + key: value for key, value in self.source.state_dict().items()}
        self.state["text_encoder.weight"] = torch.ones(2)

    def assert_loaded(self, unet):
        """Every tensor of the U-Net equals the one that was saved."""
        for key, expected in self.source.state_dict().items():
            self.assertTrue(torch.equal(unet.state_dict()[key], expected), key)

    def test_both_scripts_load_a_flat_checkpoint(self):
        torch.save(self.state, self.path)
        for script in (tango, voiceldm):
            self.assert_loaded(script.load_unet(self.path, {"size": 3}, "unet."))

    def test_nested_checkpoint(self):
        torch.save({"state_dict": self.state}, self.path)
        self.assert_loaded(tango.load_unet(self.path, {"size": 3}, "unet.", ["state_dict"]))

    def test_missing_prefix_stops_the_script(self):
        torch.save(self.state, self.path)
        with self.assertRaises(SystemExit):
            tango.load_unet(self.path, {"size": 3}, "denoiser.")

    def test_unexpected_tensor_is_rejected(self):
        self.state["unet.extra"] = torch.ones(1)
        torch.save(self.state, self.path)
        with self.assertRaises(RuntimeError):
            tango.load_unet(self.path, {"size": 3}, "unet.")


if __name__ == "__main__":
    unittest.main()
