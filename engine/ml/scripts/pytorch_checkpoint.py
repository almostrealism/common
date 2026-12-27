#!/usr/bin/env python3
"""
Restricted reader for pickled PyTorch checkpoints (``.pth``, ``.pt``, ``.ckpt``, ``.bin``).

A PyTorch checkpoint is a pickle, and a pickle is a program: loading one with the ordinary
unpickler calls whatever functions the file names. This reader never does that. Its unpickler
resolves only the few names a state dictionary of plain tensors is written with, and resolves
each of them to code in this module instead of importing it from anywhere. Any other name is
refused before it is looked up, so nothing the file names is imported or called. What can come
out is tensors (as numpy arrays) inside plain containers and scalars.

The reader opens the one local file it is given. It never accesses the network, never extracts
the archive to disk, and does not need PyTorch.

Only the zip container that ``torch.save`` has written by default since the 1.6 release is read.
A checkpoint in the older container is refused with a message that says so.

Run as a script it converts a checkpoint to the StateDictionary protobuf shards the Java loaders
read. ``--list`` prints what a checkpoint holds, which is how to find the ``--key`` its weights
are nested under::

    python pytorch_checkpoint.py model.pth --list
    python pytorch_checkpoint.py model.pth out/ --key state_dict --strip-prefix module. \\
        --fold-weight-norm

``safetensors_extractor.extract`` reads the same files, so an extractor with its own remap rules
takes a pickled checkpoint wherever it takes a ``.safetensors`` one.
"""

import argparse
import os
import pickle
import sys
import zipfile
from collections import OrderedDict

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))


class CheckpointError(ValueError):
    """The file is not a checkpoint this reader accepts; nothing in it was executed."""


class _Allowed:
    """A name a checkpoint may use, standing for a function of this module.

    The unpickler can call an instance, which is all a checkpoint needs. A pickle can also assign
    attributes to any object it holds; an instance has none and refuses to be given any, so one
    file cannot change how the next is read.
    """

    __slots__ = ("_name", "_function")

    def __init__(self, name, function):
        object.__setattr__(self, "_name", name)
        object.__setattr__(self, "_function", function)

    def __call__(self, *args):
        return self._function(*args)

    def __setattr__(self, name, value):
        raise CheckpointError(f"the checkpoint tries to modify {self._name}")

    def __setstate__(self, state):
        raise CheckpointError(f"the checkpoint tries to modify {self._name}")


class _StorageType:
    """The element type of a tensor storage: how its bytes are read, and as what they are returned."""

    __slots__ = ("name", "dtype", "decode")

    def __init__(self, name, dtype, decode=None):
        object.__setattr__(self, "name", name)
        object.__setattr__(self, "dtype", np.dtype(dtype))
        object.__setattr__(self, "decode", decode)

    def __setattr__(self, name, value):
        raise CheckpointError(f"the checkpoint tries to modify {self.name}")

    def __setstate__(self, state):
        raise CheckpointError(f"the checkpoint tries to modify {self.name}")


class _Contents:
    """An array read from the checkpoint, as the pickle holds it until it has been read completely.

    The pickle never holds the array itself, because numpy arrays have state-restoring code of
    their own that a pickle could call with a state of its choosing.
    """

    __slots__ = ("array",)

    def __init__(self, array):
        self.array = array

    def __setstate__(self, state):
        raise CheckpointError("the checkpoint tries to replace the contents of a tensor")


class _Storage(_Contents):
    """The values of one storage: a one-dimensional array with nothing between its elements."""

    __slots__ = ()


class _Tensor(_Contents):
    """A tensor. It is not a :class:`_Storage`, so no other tensor can be laid over it."""

    __slots__ = ()


def _decode_bfloat16(values):
    """Widen the bit patterns of ``bfloat16`` values, the upper halves of ``float32`` ones."""
    return (values.astype(np.uint32) << 16).view(np.float32)


_STORAGE_TYPES = {storage.name: storage for storage in (
    _StorageType("DoubleStorage", "f8"),
    _StorageType("FloatStorage", "f4"),
    _StorageType("HalfStorage", "f2"),
    _StorageType("BFloat16Storage", "u2", _decode_bfloat16),
    _StorageType("LongStorage", "i8"),
    _StorageType("IntStorage", "i4"),
    _StorageType("ShortStorage", "i2"),
    _StorageType("CharStorage", "i1"),
    _StorageType("ByteStorage", "u1"),
    _StorageType("BoolStorage", "u1", lambda values: values != 0),
)}


def _is_count(value):
    """Whether a value from the pickle is a non-negative integer (and not a boolean)."""
    return type(value) is int and value >= 0


def _rebuild_tensor(storage, offset, size, stride, requires_grad=False, hooks=None, metadata=None):
    """Stand-in for ``torch._utils._rebuild_tensor_v2``: a view of a storage.

    The view is only made once every element it reaches is known to lie inside the storage, so no
    shape, stride or offset in the file can reach other memory. It is read-only, and shares the
    storage as the original did.
    """
    if not isinstance(storage, _Storage):
        raise CheckpointError("a tensor of the checkpoint is not backed by a storage")
    values = storage.array
    if type(size) is not tuple or type(stride) is not tuple or len(size) != len(stride) \
            or not _is_count(offset) or not all(map(_is_count, size + stride)):
        raise CheckpointError(f"a tensor of the checkpoint has a malformed layout: "
                              f"offset {offset!r}, size {size!r}, stride {stride!r}")

    if 0 in size:
        return _Tensor(np.zeros(size, dtype=values.dtype))

    last = offset + sum((n - 1) * step for n, step in zip(size, stride))
    if last >= values.size:
        raise CheckpointError(f"a tensor of the checkpoint reaches element {last} "
                              f"of a storage of {values.size}")

    return _Tensor(np.lib.stride_tricks.as_strided(
        values[offset:], shape=size, strides=tuple(step * values.itemsize for step in stride),
        writeable=False))


def _rebuild_parameter(data, requires_grad=False, hooks=None):
    """Stand-in for ``torch._utils._rebuild_parameter``: the parameter's tensor."""
    if not isinstance(data, _Tensor):
        raise CheckpointError("a parameter of the checkpoint does not hold a tensor")
    return data


def _size(dimensions=()):
    """Stand-in for ``torch.Size``: the dimensions as a plain tuple."""
    return tuple(dimensions)


# Every name a checkpoint may use. Extending this table is the only way to accept another one:
# add a function of this module that builds a tensor or a plain value, never an imported one.
_ALLOWED = {
    ("collections", "OrderedDict"): OrderedDict,
    ("torch", "Size"): _Allowed("torch.Size", _size),
    ("torch._utils", "_rebuild_tensor_v2"): _Allowed("torch._utils._rebuild_tensor_v2", _rebuild_tensor),
    ("torch._utils", "_rebuild_parameter"): _Allowed("torch._utils._rebuild_parameter", _rebuild_parameter),
    **{("torch", name): storage for name, storage in _STORAGE_TYPES.items()},
}


class _RestrictedUnpickler(pickle.Unpickler):
    """An unpickler that resolves only the names of ``_ALLOWED`` and reads storages from the archive."""

    def __init__(self, file, archive, root):
        super().__init__(file)
        self._archive = archive
        self._root = root
        self._storages = {}
        self._order = ">" if self._read_byteorder() == "big" else "<"

    def _read_byteorder(self):
        """The byte order the storages were written in; files that do not say are little-endian."""
        name = f"{self._root}/byteorder"
        if name not in self._archive.namelist():
            return "little"
        order = self._archive.read(name).decode("ascii", "replace").strip()
        if order not in ("little", "big"):
            raise CheckpointError(f"the checkpoint has the unknown byte order {order!r}")
        return order

    def find_class(self, module, name):
        """Resolve an allowed name; refuse any other without importing anything."""
        allowed = _ALLOWED.get((module, name))
        if allowed is None:
            raise CheckpointError(
                f"refusing to load the checkpoint: it refers to {module}.{name}, and only tensors and "
                "plain containers are read. If the file is trusted, save its state dictionary alone "
                "from the program that wrote it")
        return allowed

    def persistent_load(self, pid):
        """Read the storage a tensor refers to from its entry of the archive."""
        if type(pid) is not tuple or len(pid) != 5 or pid[0] != "storage" \
                or not isinstance(pid[1], _StorageType) or type(pid[2]) is not str or not _is_count(pid[4]):
            raise CheckpointError(f"the checkpoint has a malformed storage reference: {pid!r}")

        _, storage_type, key, _, count = pid
        known = self._storages.get(key)
        if known is None:
            known = (storage_type, count, self._read_storage(storage_type, key, count))
            self._storages[key] = known
        elif known[:2] != (storage_type, count):
            raise CheckpointError(f"the checkpoint describes storage {key} in two different ways")
        return known[2]

    def _read_storage(self, storage_type, key, count):
        """The values of one storage, whose entry must hold exactly as many bytes as they take."""
        name = f"{self._root}/data/{key}"
        try:
            entry = self._archive.getinfo(name)
        except KeyError:
            raise CheckpointError(f"the checkpoint has no data for storage {key}") from None

        expected = count * storage_type.dtype.itemsize
        if entry.compress_type != zipfile.ZIP_STORED or entry.file_size != expected:
            raise CheckpointError(f"storage {key} of the checkpoint should be {expected} uncompressed "
                                  f"bytes for {count} values, but holds {entry.file_size}")

        values = np.frombuffer(self._archive.read(entry), storage_type.dtype.newbyteorder(self._order))
        values = values.astype(storage_type.dtype, copy=False)
        if storage_type.decode is not None:
            values = storage_type.decode(values)
        return _Storage(values)


def read_checkpoint(path):
    """Read a pickled PyTorch checkpoint as plain containers of numpy arrays and scalars.

    Every mapping comes back as a ``dict`` in its saved order. Tensors have the element type they
    were saved with, except that ``bfloat16``, which numpy lacks, is widened to ``float32``.

    Raises :class:`CheckpointError` if the file is not a checkpoint in the zip container, is
    malformed, or refers to anything that is not a tensor or a plain container.
    """
    if not zipfile.is_zipfile(path):
        raise CheckpointError(
            f"{path} is not a zip checkpoint. PyTorch releases before 1.6 wrote another container, "
            "which this reader does not read: save the checkpoint again with a current release")

    try:
        with zipfile.ZipFile(path) as archive:
            programs = [name for name in archive.namelist()
                        if name.count("/") == 1 and name.endswith("/data.pkl")]
            if len(programs) != 1:
                raise CheckpointError(f"{path} is not a PyTorch checkpoint: it has "
                                      f"{len(programs)} data.pkl entries where there should be one")
            root = programs[0].split("/")[0]
            with archive.open(programs[0]) as program:
                return _plain(_RestrictedUnpickler(program, archive, root).load(), {})
    except CheckpointError:
        raise
    except Exception as exc:
        raise CheckpointError(f"{path} is malformed: {type(exc).__name__}: {exc}") from exc


def _plain(value, done):
    """Replace every tensor in nested containers by its array and every mapping by a ``dict``.

    ``done`` maps the identity of each container already converted to its result, so one that is
    held many times is converted once. The mapping is read through ``dict`` itself, because a
    pickle can hide an ``OrderedDict``'s own methods behind attributes. A container that holds
    itself exceeds the recursion limit.
    """
    if isinstance(value, _Tensor):
        return value.array
    if id(value) in done:
        return done[id(value)]
    if isinstance(value, dict):
        result = {_plain_scalar(key): _plain(item, done) for key, item in dict.items(value)}
    elif type(value) in (list, tuple):
        result = type(value)([_plain(item, done) for item in value])
    elif type(value) in (set, frozenset):
        result = type(value)([_plain_scalar(item) for item in value])
    else:
        return _plain_scalar(value)
    done[id(value)] = result
    return result


def _plain_scalar(value):
    """Accept a value if it is a plain scalar, as the keys of a checkpoint's mappings are."""
    if value is None or type(value) in (bool, int, float, complex, str, bytes, bytearray):
        return value
    raise CheckpointError(f"the checkpoint holds a {type(value).__name__} where a plain value should be")


def load_pytorch_checkpoint(path, keys=()):
    """Read the state dictionary of a pickled checkpoint as ``dict[str, numpy.ndarray]``.

    ``keys`` are the keys the state dictionary is nested under, outermost first: ``("state_dict",)``
    selects ``checkpoint["state_dict"]``, and none selects the checkpoint itself. Entries of the
    selected mapping that are not tensors are left out, and named on the console.

    Raises :class:`CheckpointError` as :func:`read_checkpoint` does, and also if a key is absent or
    the selected mapping holds no tensor. The message lists the keys there are to choose from.
    """
    state = read_checkpoint(path)
    where = "the checkpoint"
    for key in keys:
        if not isinstance(state, dict) or key not in state:
            raise CheckpointError(f"{where} has no key {key!r}; it holds {_describe(state)}")
        state = state[key]
        where = repr(key)

    tensors = {}
    others = []
    for key, value in state.items() if isinstance(state, dict) else ():
        if isinstance(value, np.ndarray) and isinstance(key, str):
            tensors[key] = value
        else:
            others.append(str(key))
    if not tensors:
        raise CheckpointError(f"{where} is not a state dictionary; it holds {_describe(state)}")
    if others:
        print(f"  Left out {len(others)} entries that are not named tensors: {', '.join(others)}")
    return tensors


def _describe(value):
    """A short description of a value of the checkpoint."""
    if isinstance(value, np.ndarray):
        return f"a {value.dtype} tensor of shape {list(value.shape)}"
    if isinstance(value, dict):
        names = [repr(key) for key in value]
        shown = ", ".join(names[:20]) + (", ..." if len(names) > 20 else "")
        return f"a mapping of {len(names)} keys: {shown}"
    return f"a {type(value).__name__}"


def main(argv=None):
    """Convert a pickled checkpoint to StateDictionary shards, or list what it holds."""
    import safetensors_extractor as core

    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("checkpoint", help="Path to the pickled checkpoint, a local file")
    parser.add_argument("output_dir", nargs="?", help="Directory for the protobuf shards")
    parser.add_argument("--list", action="store_true", help="Print what the checkpoint holds and write nothing")
    parser.add_argument("--key", action="append", default=[],
                        help="Key the state dictionary is nested under; repeat for deeper nesting")
    parser.add_argument("--select-prefix", help="Keep only the tensors whose names start with this")
    parser.add_argument("--strip-prefix", help="Remove this prefix from the names that have it")
    parser.add_argument("--fold-weight-norm", action="store_true",
                        help="Fold weight-normalized pairs, in either naming, into plain weights")
    parser.add_argument("--shard-prefix", default="weights", help="Name of the shards")
    args = parser.parse_args(argv)

    if args.list:
        state = read_checkpoint(args.checkpoint)
        print(f"{args.checkpoint} holds {_describe(state)}")
        for key, value in state.items() if isinstance(state, dict) else ():
            print(f"  {key}: {_describe(value)}")
        return

    if args.output_dir is None:
        parser.error("output_dir is required unless --list is given")

    rules = []
    if args.select_prefix:
        rules.append(core.select_prefix(args.select_prefix))
    if args.strip_prefix:
        rules.append(core.strip_prefix(args.strip_prefix))
    if args.fold_weight_norm:
        rules += [core.rename_weight_norm_parametrizations(), core.fold_weight_norm()]
    core.extract(args.checkpoint, args.output_dir, rules, shard_prefix=args.shard_prefix, keys=args.key)


if __name__ == "__main__":
    main()
