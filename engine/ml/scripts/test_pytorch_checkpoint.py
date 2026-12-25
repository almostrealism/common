#!/usr/bin/env python3
"""
Unit tests for the restricted PyTorch checkpoint reader (``pytorch_checkpoint.py``).

Every checkpoint is written by the test itself, with small synthetic tensors, in the layout
``torch.save`` uses: a zip archive holding the pickle, which refers to each storage by a persistent
id, and one uncompressed entry of raw values per storage. Neither PyTorch nor the network is
needed. Run with::

    cd engine/ml/scripts && python -m pytest test_pytorch_checkpoint.py -v
"""

import io
import os
import pickle
import sys
import types
import zipfile
from collections import OrderedDict

import numpy as np
import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import pytorch_checkpoint as reader
import safetensors_extractor as core

try:
    import collections_pb2  # noqa: F401
    HAVE_COLLECTIONS_PB2 = True
except ImportError:
    HAVE_COLLECTIONS_PB2 = False

requires_protobuf = pytest.mark.skipif(
    not HAVE_COLLECTIONS_PB2,
    reason="collections_pb2.py not generated; run generate_protobuf_python.sh")

STORAGE_OF_DTYPE = {"f8": "DoubleStorage", "f4": "FloatStorage", "f2": "HalfStorage",
                    "i8": "LongStorage", "i4": "IntStorage", "i2": "ShortStorage",
                    "i1": "CharStorage", "u1": "ByteStorage", "b1": "BoolStorage"}


# ---------------------------------------------------------------------------
# Writing checkpoints the way torch.save does
# ---------------------------------------------------------------------------

class Storage:
    """A storage to be written: its key in the archive, element type and raw values."""

    def __init__(self, key, type_name, values):
        self.key = key
        self.type_name = type_name
        self.values = values


class Tensor:
    """A tensor to be written: a view of a storage, optionally wrapped as a parameter."""

    def __init__(self, storage, offset, size, stride, parameter=False):
        self.storage = storage
        self.layout = (offset, size, stride)
        self.parameter = parameter


class Call:
    """An object whose pickle calls ``function`` with ``args`` when it is loaded."""

    def __init__(self, function, *args, state=None):
        self.reduced = (function, args) if state is None else (function, args, state)

    def __reduce__(self):
        return self.reduced


def tensor(key, array, parameter=False):
    """A contiguous tensor with a storage of its own."""
    array = np.asarray(array)
    storage = Storage(key, STORAGE_OF_DTYPE[array.dtype.str[1:]], array.ravel())
    stride = tuple(int(np.prod(array.shape[axis + 1:])) for axis in range(array.ndim))
    return Tensor(storage, 0, array.shape, stride, parameter)


@pytest.fixture
def save(monkeypatch, tmp_path):
    """A function writing an object as a checkpoint and returning the path.

    The pickler can only write a reference to a name it can import, so stand-ins for the names
    PyTorch writes are importable while a checkpoint is written and gone again before it is read.
    """
    torch = types.ModuleType("torch")
    torch._utils = types.ModuleType("torch._utils")
    names = [(torch, name) for name in [*reader._STORAGE_TYPES, "Size", "Generator"]]
    names += [(torch._utils, "_rebuild_tensor_v2"), (torch._utils, "_rebuild_parameter")]
    for module, name in names:
        stand_in = type(name, (), {"__module__": module.__name__})
        setattr(module, name, stand_in)

    class Pickler(pickle.Pickler):
        def __init__(self, file):
            super().__init__(file, protocol=2)
            self.storages = {}

        def persistent_id(self, obj):
            if not isinstance(obj, Storage):
                return None
            self.storages[obj.key] = obj
            return ("storage", getattr(torch, obj.type_name), obj.key, "cpu", len(obj.values))

        def reducer_override(self, obj):
            if not isinstance(obj, Tensor):
                return NotImplemented
            if obj.parameter:
                bare = Tensor(obj.storage, *obj.layout)
                return torch._utils._rebuild_parameter, (bare, True, OrderedDict())
            return torch._utils._rebuild_tensor_v2, (obj.storage, *obj.layout, False, OrderedDict())

    def write(obj, name="model.pth", byteorder="little", compression=zipfile.ZIP_STORED, truncate=0):
        path = tmp_path / name
        program = io.BytesIO()
        with monkeypatch.context() as patch:
            patch.setitem(sys.modules, "torch", torch)
            patch.setitem(sys.modules, "torch._utils", torch._utils)
            pickler = Pickler(program)
            pickler.dump(obj)
        with zipfile.ZipFile(path, "w", compression) as archive:
            archive.writestr("archive/data.pkl", program.getvalue())
            archive.writestr("archive/byteorder", byteorder)
            for storage in pickler.storages.values():
                order = ">" if byteorder == "big" else "<"
                values = storage.values.astype(storage.values.dtype.newbyteorder(order)).tobytes()
                archive.writestr(f"archive/data/{storage.key}", values[:len(values) - truncate])
            archive.writestr("archive/version", "3\n")
        return str(path)

    return write


# ---------------------------------------------------------------------------
# Tensors
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("byteorder", ["little", "big"])
def test_every_element_type_reads_exactly(save, byteorder):
    values = {code: np.array([[0, 1, 2], [3, 100, 1]]).astype(code) for code in STORAGE_OF_DTYPE}
    state = {code: tensor(str(i), array) for i, (code, array) in enumerate(values.items())}

    loaded = reader.load_pytorch_checkpoint(save(state, byteorder=byteorder))
    assert list(loaded) == list(values)
    for code, expected in values.items():
        assert loaded[code].dtype == expected.dtype, code
        np.testing.assert_array_equal(loaded[code], expected)


def test_bfloat16_is_widened_exactly(save):
    expected = np.array([1.5, -2.0, 0.25, 3.0], dtype=np.float32)
    storage = Storage("0", "BFloat16Storage", (expected.view(np.uint32) >> 16).astype(np.uint16))
    loaded = reader.load_pytorch_checkpoint(save({"w": Tensor(storage, 0, (2, 2), (2, 1))}))
    assert loaded["w"].dtype == np.float32
    np.testing.assert_array_equal(loaded["w"], expected.reshape(2, 2))


def test_views_of_a_shared_storage(save):
    """Transposed, offset, broadcast, scalar and empty tensors over one storage, as tied weights are saved."""
    values = np.arange(12, dtype=np.float32)
    storage = Storage("0", "FloatStorage", values)
    loaded = reader.load_pytorch_checkpoint(save(OrderedDict(
        plain=Tensor(storage, 0, (3, 4), (4, 1), parameter=True),
        transposed=Tensor(storage, 0, (4, 3), (1, 4)),
        row=Tensor(storage, 8, (4,), (1,)),
        broadcast=Tensor(storage, 5, (2, 3), (0, 0)),
        scalar=Tensor(storage, 11, (), ()),
        empty=Tensor(storage, 0, (0, 4), (4, 1)))))

    np.testing.assert_array_equal(loaded["plain"], values.reshape(3, 4))
    np.testing.assert_array_equal(loaded["transposed"], values.reshape(3, 4).T)
    np.testing.assert_array_equal(loaded["row"], values[8:])
    np.testing.assert_array_equal(loaded["broadcast"], np.full((2, 3), 5.0))
    assert loaded["scalar"].shape == () and loaded["scalar"] == 11.0
    assert loaded["empty"].shape == (0, 4)


# ---------------------------------------------------------------------------
# Selecting the state dictionary
# ---------------------------------------------------------------------------

def test_nested_state_dictionary(save, capsys):
    weights = OrderedDict(w=tensor("0", np.ones((2, 2), np.float32)), step=7)
    path = save({"epoch": 3, "model": {"ema": weights}, "lr": [0.1, None]})

    loaded = reader.load_pytorch_checkpoint(path, ["model", "ema"])
    assert list(loaded) == ["w"]
    assert "step" in capsys.readouterr().out

    with pytest.raises(reader.CheckpointError, match="'epoch', 'model', 'lr'"):
        reader.load_pytorch_checkpoint(path)
    with pytest.raises(reader.CheckpointError, match="no key 'state_dict'.*'model'"):
        reader.load_pytorch_checkpoint(path, ["state_dict"])


def test_module_metadata_is_ignored(save):
    """``Module.state_dict`` returns an ``OrderedDict`` with a ``_metadata`` attribute."""
    state = OrderedDict(w=tensor("0", np.ones(2, np.float32)))
    state._metadata = OrderedDict([("", {"version": 1})])
    assert list(reader.load_pytorch_checkpoint(save(state))) == ["w"]


# ---------------------------------------------------------------------------
# Refusals
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("function, args", [
    (os.system, ("true",)), (eval, ("1",)), (getattr, (OrderedDict, "fromkeys")),
    (__import__, ("os",)), (np.zeros, (1,)), (types.SimpleNamespace, ())])
def test_other_names_are_refused_without_being_called(save, function, args):
    path = save({"w": tensor("0", np.ones(2, np.float32)), "x": Call(function, *args)})
    with pytest.raises(reader.CheckpointError, match="refusing to load the checkpoint: it refers to "):
        reader.read_checkpoint(path)


def test_refused_code_does_not_run(save, tmp_path):
    marker = tmp_path / "executed"
    path = save({"x": Call(os.mkdir, str(marker))})
    pickled = zipfile.ZipFile(path).read("archive/data.pkl")
    with pytest.raises(reader.CheckpointError):
        reader.read_checkpoint(path)
    assert not marker.exists()

    pickle.loads(pickled)
    assert marker.exists(), "the checkpoint must be one that an ordinary unpickler would execute"


def test_refused_module_is_not_imported(save, tmp_path, monkeypatch):
    (tmp_path / "planted_module.py").write_text("class Thing:\n    pass\n")
    monkeypatch.syspath_prepend(str(tmp_path))
    import planted_module
    path = save({"x": planted_module.Thing()})
    del sys.modules["planted_module"]
    with pytest.raises(reader.CheckpointError, match="planted_module.Thing"):
        reader.read_checkpoint(path)
    assert "planted_module" not in sys.modules


@pytest.mark.parametrize("program, message", [
    # a storage's contents replaced through the state restorer numpy arrays have
    (b"(X\x07\x00\x00\x00storagectorch\nFloatStorage\nX\x01\x00\x00\x000X\x03\x00\x00\x00cpuK\x02tQ}b.",
     "replace the contents"),
    # an attribute assigned to an allowed function, and one to a storage type
    (b"ctorch._utils\n_rebuild_tensor_v2\n}X\x01\x00\x00\x00aK\x01sb.", "tries to modify"),
    (b"ctorch\nFloatStorage\nN}X\x04\x00\x00\x00nameK\x01s\x86b.", "tries to modify"),
    # an allowed function, and a storage type, left where a value belongs
    (b"ctorch._utils\n_rebuild_tensor_v2\n.", "plain value"),
    (b"}X\x01\x00\x00\x00actorch\nFloatStorage\ns.", "plain value"),
    # a persistent id that is not a storage reference, and one that leaves the archive's data
    (b"X\x01\x00\x00\x00aQ.", "malformed storage reference"),
    (b"(X\x07\x00\x00\x00storagectorch\nFloatStorage\nX\x07\x00\x00\x00../../aX\x03\x00\x00\x00cpuK\x02tQ.",
     "no data for storage"),
    # a list that holds itself, and a program that ends early
    (b"]q\x00h\x00a.", "malformed"),
    (b"}", "malformed"),
])
def test_hostile_programs_are_refused(tmp_path, program, message):
    path = tmp_path / "hostile.pth"
    with zipfile.ZipFile(path, "w") as archive:
        archive.writestr("archive/data.pkl", program)
        archive.writestr("archive/data/0", np.ones(2, "<f4").tobytes())
    with pytest.raises(reader.CheckpointError, match=message):
        reader.read_checkpoint(str(path))


@pytest.mark.parametrize("offset, size, stride, message", [
    (0, (3, 4), (5, 1), "reaches element 13 of a storage of 12"),
    (12, (1,), (1,), "reaches element 12 of a storage of 12"),
    (-1, (2,), (1,), "malformed layout"),
    (0, (2,), (-1,), "malformed layout"),
    (0, (2, 2), (1,), "malformed layout"),
    (0, (2.0,), (1,), "malformed layout")])
def test_views_outside_their_storage_are_refused(save, offset, size, stride, message):
    storage = Storage("0", "FloatStorage", np.arange(12, dtype=np.float32))
    with pytest.raises(reader.CheckpointError, match=message):
        reader.read_checkpoint(save({"w": Tensor(storage, offset, size, stride)}))


def test_storage_of_the_wrong_length_is_refused(save):
    state = {"w": tensor("0", np.ones(4, np.float32))}
    with pytest.raises(reader.CheckpointError, match="should be 16 uncompressed bytes"):
        reader.read_checkpoint(save(state, truncate=4))
    with pytest.raises(reader.CheckpointError, match="uncompressed"):
        reader.read_checkpoint(save(state, compression=zipfile.ZIP_DEFLATED))


def test_other_containers_are_refused(tmp_path):
    legacy = tmp_path / "legacy.pth"
    legacy.write_bytes(pickle.dumps(0x1950a86a20f9469cfc6c, protocol=2))
    with pytest.raises(reader.CheckpointError, match="not a zip checkpoint"):
        reader.read_checkpoint(str(legacy))

    unrelated = tmp_path / "unrelated.pth"
    with zipfile.ZipFile(unrelated, "w") as archive:
        archive.writestr("readme.txt", "text")
    with pytest.raises(reader.CheckpointError, match="0 data.pkl entries"):
        reader.read_checkpoint(str(unrelated))


# ---------------------------------------------------------------------------
# Conversion
# ---------------------------------------------------------------------------

def _weight_norm_pair():
    """A magnitude, a direction, and the weight they stand for."""
    rng = np.random.default_rng(4)
    direction = rng.standard_normal((3, 2, 5)).astype(np.float32)
    magnitude = rng.uniform(0.5, 2.0, (3, 1, 1)).astype(np.float32)
    norm = np.sqrt((direction ** 2).sum(axis=(1, 2), keepdims=True))
    return magnitude, direction, magnitude * direction / norm


@pytest.mark.parametrize("names", [
    ("weight_g", "weight_v"),
    ("parametrizations.weight.original0", "parametrizations.weight.original1")])
def test_weight_norm_folds_in_either_naming(save, names):
    magnitude, direction, weight = _weight_norm_pair()
    path = save({"conv." + names[0]: tensor("0", magnitude), "conv." + names[1]: tensor("1", direction),
                 "conv.bias": tensor("2", np.ones(3, np.float32))})
    state = core.remap(core.load_checkpoint(path), [
        core.rename_weight_norm_parametrizations(), core.fold_weight_norm(),
        core.check_shapes({"conv.weight": (3, 2, 5), "conv.bias": (3,)})])
    assert set(state) == {"conv.weight", "conv.bias"}
    np.testing.assert_allclose(state["conv.weight"], weight, rtol=1e-5)


@pytest.mark.parametrize("names", [
    ("weight_g", "weight_v"),
    ("parametrizations.weight.original0", "parametrizations.weight.original1")])
def test_weight_norm_folds_a_pair_with_no_module_prefix(save, names):
    magnitude, direction, weight = _weight_norm_pair()
    path = save({names[0]: tensor("0", magnitude), names[1]: tensor("1", direction),
                 "bias": tensor("2", np.ones(3, np.float32))})
    state = core.remap(core.load_checkpoint(path), [
        core.rename_weight_norm_parametrizations(), core.fold_weight_norm()])
    assert set(state) == {"weight", "bias"}
    np.testing.assert_allclose(state["weight"], weight, rtol=1e-5)


def test_weight_norm_leaves_an_unpaired_root_magnitude():
    magnitude, _, _ = _weight_norm_pair()
    state = core.fold_weight_norm()({"weight_g": magnitude, "conv.weight_v": magnitude})
    assert set(state) == {"weight_g", "conv.weight_v"}


def test_weight_norm_root_fold_collides_with_an_existing_weight():
    magnitude, direction, _ = _weight_norm_pair()
    with pytest.raises(ValueError, match="collided on key: weight"):
        core.fold_weight_norm()({"weight_g": magnitude, "weight_v": direction, "weight": direction})


def test_parametrization_rename_leaves_other_names():
    renamed = core.rename_weight_norm_parametrizations()({
        "parametrizations.weight.original1": 0, "a.parametrizations.bias.original0": 1,
        "a.parametrizations.weight.original10": 2, "xparametrizations.weight.original0": 3})
    assert list(renamed) == ["weight_v", "a.parametrizations.bias.original0",
                             "a.parametrizations.weight.original10", "xparametrizations.weight.original0"]


def test_load_checkpoint_upcasts_and_rejects_keys_for_safetensors(save):
    path = save({"state_dict": {"w": tensor("0", np.array([0.5, -1.25], np.float16))}}, name="model.ckpt")
    loaded = core.load_checkpoint(path, ["state_dict"])
    assert loaded["w"].dtype == np.float32
    np.testing.assert_array_equal(loaded["w"], [0.5, -1.25])
    with pytest.raises(ValueError, match="no nested keys"):
        core.load_checkpoint("model.safetensors", ["state_dict"])


def test_listing_writes_nothing(save, capsys, tmp_path):
    path = save({"state_dict": {"w": tensor("0", np.ones((2, 3), np.float32))}, "epoch": 3})
    before = sorted(os.listdir(tmp_path))
    reader.main([path, "--list"])
    out = capsys.readouterr().out
    assert "state_dict: a mapping of 1 keys: 'w'" in out and "epoch: a int" in out
    assert sorted(os.listdir(tmp_path)) == before


@requires_protobuf
def test_pickled_checkpoint_converts_to_state_dictionary(save, tmp_path):
    """The whole path: a nested, prefixed, weight-normalized checkpoint to protobuf shards and back."""
    magnitude, direction, weight = _weight_norm_pair()
    matrix = np.arange(6, dtype=np.float32).reshape(2, 3)
    path = save({"epoch": 1, "state_dict": OrderedDict([
        ("module.conv.parametrizations.weight.original0", tensor("0", magnitude, parameter=True)),
        ("module.conv.parametrizations.weight.original1", tensor("1", direction, parameter=True)),
        ("module.linear.weight", tensor("2", matrix)),
        ("optimizer.moment", tensor("3", matrix))])})

    out_dir = str(tmp_path / "weights")
    reader.main([path, out_dir, "--key", "state_dict", "--select-prefix", "module.",
                 "--strip-prefix", "module.", "--fold-weight-norm"])

    converted = core.read_state_dictionary(out_dir)
    assert set(converted) == {"conv.weight", "linear.weight"}
    np.testing.assert_allclose(converted["conv.weight"], weight, rtol=1e-5)
    np.testing.assert_array_equal(converted["linear.weight"], matrix)
