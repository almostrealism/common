"""
Validation of the visualisation data envelope against its JSON Schemas.

The schemas live in ``docs/visualise/schema/`` (``envelope.schema.json`` for
the shared envelope, one ``<kind>.schema.json`` per payload kind referencing it
by ``allOf``). The exporter validates what it writes and the upkeep check
validates what it regenerates; both go through :func:`validate_envelope`.

The visualisation tooling runs with no build and no installed packages, so
rather than depend on a JSON Schema library this module implements the subset
of Draft 2020-12 the schemas use: ``type``, ``const``, ``enum``, ``required``,
``properties``, ``additionalProperties``, ``items``, ``prefixItems``,
``minItems``/``maxItems``, ``minLength``, ``pattern``, ``minimum``,
``allOf``/``anyOf``, ``$defs`` and ``$ref`` (local ``#/...`` pointers and
sibling schema files). A schema that uses any other keyword is rejected
loudly (:class:`UnsupportedKeyword`) instead of being half-checked.

JSON Schema cannot say that every id is unique or that every reference names an
existing node or group, so :func:`envelope_integrity` checks those separately.
"""

import json
import os
import re
from pathlib import Path
from typing import Optional

SCHEMA_RELATIVE_DIR = "docs/visualise/schema"
ENVELOPE_SCHEMA = "envelope.schema.json"

_ANNOTATIONS = frozenset({"$schema", "$id", "$comment", "title", "description",
                          "default", "examples", "$defs"})
_TYPES = {
    "object": lambda v: isinstance(v, dict),
    "array": lambda v: isinstance(v, list),
    "string": lambda v: isinstance(v, str),
    "integer": lambda v: isinstance(v, int) and not isinstance(v, bool),
    "number": lambda v: isinstance(v, (int, float)) and not isinstance(v, bool),
    "boolean": lambda v: isinstance(v, bool),
    "null": lambda v: v is None,
}


_KEYWORDS = {
    "$ref": "_k_ref", "type": "_k_type", "const": "_k_const", "enum": "_k_enum",
    "required": "_k_required", "properties": "_k_properties",
    "additionalProperties": "_k_additional_properties", "items": "_k_items",
    "prefixItems": "_k_prefix_items", "minItems": "_k_min_items",
    "maxItems": "_k_max_items", "minLength": "_k_min_length",
    "pattern": "_k_pattern", "minimum": "_k_minimum", "allOf": "_k_all_of",
    "anyOf": "_k_any_of",
}


class UnsupportedKeyword(ValueError):
    """A schema uses a keyword this validator does not implement."""


def schema_dir(root: Optional[str] = None) -> Path:
    """The schema directory of the repository at ``root`` (this checkout when
    omitted)."""
    base = Path(root) if root else Path(__file__).resolve().parents[3]
    return base / SCHEMA_RELATIVE_DIR


def _load(path: Path) -> dict:
    """The JSON document at ``path``."""
    with open(path, encoding="utf-8") as handle:
        return json.load(handle)


class _Validator:
    """Validates instances against a schema file and the files it references."""

    def __init__(self, directory: Path):
        self.directory = directory
        self.documents: dict = {}

    def document(self, name: str) -> dict:
        """The schema file ``name`` in the schema directory, loaded once."""
        if name not in self.documents:
            self.documents[name] = _load(self.directory / name)
        return self.documents[name]

    def resolve(self, ref: str, current: str) -> tuple:
        """The ``(schema, document name)`` a ``$ref`` names."""
        name, _, pointer = ref.partition("#")
        name = name or current
        node = self.document(name)
        for part in [p for p in pointer.split("/") if p]:
            node = node[part.replace("~1", "/").replace("~0", "~")]
        return node, name

    def errors(self, instance, schema, document: str, where: str) -> list:
        """Every violation of ``schema`` by ``instance``, as messages."""
        if schema is True or schema == {}:
            return []
        if schema is False:
            return [f"{where}: no value is allowed here"]
        found: list = []
        for key, value in schema.items():
            if key in _ANNOTATIONS:
                continue
            if key not in _KEYWORDS:
                raise UnsupportedKeyword(f"{document}: keyword '{key}' is not supported")
            check = getattr(self, _KEYWORDS[key])
            found.extend(check(instance, value, schema, document, where))
        return found

    def _k_ref(self, instance, ref, schema, document, where):
        target, name = self.resolve(ref, document)
        return self.errors(instance, target, name, where)

    def _k_type(self, instance, expected, schema, document, where):
        names = expected if isinstance(expected, list) else [expected]
        if any(_TYPES[n](instance) for n in names):
            return []
        return [f"{where}: expected {'/'.join(names)}, got {type(instance).__name__}"]

    def _k_const(self, instance, expected, schema, document, where):
        return [] if instance == expected else [f"{where}: must be {expected!r}"]

    def _k_enum(self, instance, options, schema, document, where):
        return [] if instance in options else [f"{where}: {instance!r} not in {options}"]

    def _k_required(self, instance, names, schema, document, where):
        if not isinstance(instance, dict):
            return []
        return [f"{where}: missing '{n}'" for n in names if n not in instance]

    def _k_properties(self, instance, props, schema, document, where):
        if not isinstance(instance, dict):
            return []
        found: list = []
        for name, sub in props.items():
            if name in instance:
                found.extend(self.errors(instance[name], sub, document, f"{where}.{name}"))
        return found

    def _k_additional_properties(self, instance, sub, schema, document, where):
        if not isinstance(instance, dict):
            return []
        known = set(schema.get("properties", {}))
        found: list = []
        for name in sorted(set(instance) - known):
            if sub is False:
                found.append(f"{where}: unexpected property '{name}'")
            else:
                found.extend(self.errors(instance[name], sub, document, f"{where}.{name}"))
        return found

    def _k_items(self, instance, sub, schema, document, where):
        if not isinstance(instance, list):
            return []
        start = len(schema.get("prefixItems", []))
        found: list = []
        for i, item in enumerate(instance[start:], start):
            found.extend(self.errors(item, sub, document, f"{where}[{i}]"))
        return found

    def _k_prefix_items(self, instance, subs, schema, document, where):
        if not isinstance(instance, list):
            return []
        found: list = []
        for i, (item, sub) in enumerate(zip(instance, subs)):
            found.extend(self.errors(item, sub, document, f"{where}[{i}]"))
        return found

    def _k_min_items(self, instance, count, schema, document, where):
        ok = not isinstance(instance, list) or len(instance) >= count
        return [] if ok else [f"{where}: fewer than {count} items"]

    def _k_max_items(self, instance, count, schema, document, where):
        ok = not isinstance(instance, list) or len(instance) <= count
        return [] if ok else [f"{where}: more than {count} items"]

    def _k_min_length(self, instance, count, schema, document, where):
        ok = not isinstance(instance, str) or len(instance) >= count
        return [] if ok else [f"{where}: shorter than {count} characters"]

    def _k_pattern(self, instance, pattern, schema, document, where):
        ok = not isinstance(instance, str) or re.search(pattern, instance)
        return [] if ok else [f"{where}: {instance!r} does not match {pattern}"]

    def _k_minimum(self, instance, bound, schema, document, where):
        ok = not _TYPES["number"](instance) or instance >= bound
        return [] if ok else [f"{where}: below {bound}"]

    def _k_all_of(self, instance, subs, schema, document, where):
        found: list = []
        for sub in subs:
            found.extend(self.errors(instance, sub, document, where))
        return found

    def _k_any_of(self, instance, subs, schema, document, where):
        results = [self.errors(instance, sub, document, where) for sub in subs]
        if any(not r for r in results):
            return []
        return [f"{where}: matches none of the alternatives ({results[0][0]})"]


def validate(instance, schema_name: str, root: Optional[str] = None) -> list:
    """The violations of the schema file ``schema_name`` by ``instance``.

    Args:
        instance: The decoded JSON value.
        schema_name: A file in the schema directory, e.g.
            ``concept-graph.schema.json``.
        root: The repository root holding the schemas; this checkout when
            omitted.

    Returns:
        Violation messages; empty when the instance is valid.

    Raises:
        UnsupportedKeyword: When a schema uses a keyword not implemented here.
    """
    validator = _Validator(schema_dir(root))
    return validator.errors(instance, validator.document(schema_name), schema_name, "$")


def envelope_integrity(envelope: dict) -> list:
    """The referential faults JSON Schema cannot express: duplicate group or
    node ids, a group parent or node group that names no group, and an edge
    end that names no node or group."""
    problems: list = []
    group_ids: set = set()
    for group in envelope.get("groups", []):
        if group["id"] in group_ids:
            problems.append(f"duplicate group id {group['id']}")
        group_ids.add(group["id"])
    node_ids: set = set()
    for node in envelope.get("nodes", []):
        if node["id"] in node_ids or node["id"] in group_ids:
            problems.append(f"duplicate node id {node['id']}")
        node_ids.add(node["id"])
        if node.get("group") not in group_ids:
            problems.append(f"node {node['id']} names unknown group {node.get('group')}")
    for group in envelope.get("groups", []):
        if group.get("parent") is not None and group["parent"] not in group_ids:
            problems.append(f"group {group['id']} names unknown parent {group['parent']}")
    known = group_ids | node_ids
    for edge in envelope.get("edges", []):
        for end in ("from", "to"):
            if edge.get(end) not in known:
                problems.append(f"edge {edge.get('from')} -> {edge.get('to')} "
                                f"names unknown {end} {edge.get(end)}")
    return problems


def validate_envelope(envelope: dict, root: Optional[str] = None) -> list:
    """Every problem with ``envelope``: schema violations of the schema its
    ``kind`` selects, then referential faults. A valid ``kind`` whose schema
    file is missing is itself a problem: its payload cannot be checked.

    Args:
        envelope: The decoded envelope.
        root: The repository root holding the schemas; this checkout when
            omitted.

    Returns:
        Problem messages; empty when the envelope is valid.
    """
    kind = envelope.get("kind") if isinstance(envelope, dict) else None
    name = f"{kind}.schema.json" if isinstance(kind, str) else ENVELOPE_SCHEMA
    if not os.path.isfile(schema_dir(root) / name):
        problems = validate(envelope, ENVELOPE_SCHEMA, root)
        return problems or [f"$.kind: no schema for kind '{kind}' "
                            f"({name} is missing from {schema_dir(root)})"]
    problems = validate(envelope, name, root)
    if problems:
        return problems
    return envelope_integrity(envelope)
