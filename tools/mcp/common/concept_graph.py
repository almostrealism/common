"""
The concept-graph export: the layered modules as a graph of types.

:func:`build_concept_graph` indexes the ``src/main/java`` trees of every
layered module (``base`` through ``studio``) with :mod:`snapshot_index`, reads
the orientation map with :class:`concept_map.AlignmentMap`, and returns a
``concept-graph`` envelope (the shared format of ``docs/visualise/schema/``):

- **groups** — one per layer (in builds-on order), module and package. A
  package group's id carries its module (``package:engine/ml/org.almostrealism.ml``)
  because one Java package can be split across modules.
- **nodes** — one per hand-written type, id = qualified name, positioned by
  :func:`graph_layout.layout`. The generated classes
  (:data:`GENERATED_PACKAGE`) stay in the index, so their number is known, and
  are collapsed here into a single ``aggregate`` node carrying ``attrs.count``.
- **edges** — ``extends``/``implements`` to every supertype that resolves to a
  node (same enclosing type, same package, the declaring file's imports, then
  a unique global match), and ``gap`` edges between the types a concept-map gap
  concerns. Supertypes that do not resolve are counted, never guessed.
- **payload** — the concept map's spine, families and layers with their types
  resolved to node ids.

Building returns the envelope in memory; :func:`write_envelope` writes it. The
export script writes to ``docs/visualise/data/`` (or ``--out``), and the upkeep
check validates the in-memory result without writing anything.
"""

import json
import os
import re
import subprocess
from datetime import datetime, timezone
from typing import Optional

from concept_map import AlignmentMap
from graph_layout import layout
from snapshot_index import SnapshotIndex, build

SCHEMA_MARKER = "almostrealism-visualise"
LAYER_DIRS = ("base", "compute", "domain", "engine", "extern", "studio")
GENERATED_PACKAGE = "org.almostrealism.generated"
DEFAULT_OUTPUT = "docs/visualise/data/concept-graph.json"
_SOURCE_ROOT = "src/main/java"
_ARTIFACT = re.compile(r"<artifactId>\s*(ar-[\w.-]+)\s*</artifactId>")
_IMPORT = re.compile(r"^\s*import\s+([\w.]+?)(\.\*)?\s*;", re.MULTILINE)


def layered_modules(root: str, layers: list) -> dict:
    """The modules of each layer directory that have a Java source tree.

    Args:
        root: The repository root.
        layers: Layer directory names, in builds-on order.

    Returns:
        ``{layer: [module path such as "base/relation", ...]}``, modules sorted.
    """
    found: dict = {}
    for layer in layers:
        layer_dir = os.path.join(root, layer)
        modules = []
        if os.path.isdir(layer_dir):
            for name in sorted(os.listdir(layer_dir)):
                if os.path.isdir(os.path.join(layer_dir, name, _SOURCE_ROOT)):
                    modules.append(f"{layer}/{name}")
        found[layer] = modules
    return found


def module_dependencies(root: str, modules: list) -> dict:
    """Which of ``modules`` each module's ``pom.xml`` names as a dependency.

    A module's own artifact id is the first ``ar-*`` artifact id in its pom
    after the parent block; any other ``ar-*`` artifact id it mentions that
    belongs to one of ``modules`` is a dependency.

    Returns:
        ``{module: [module, ...]}`` for modules whose pom names any.
    """
    own: dict = {}
    texts: dict = {}
    for module in modules:
        path = os.path.join(root, module, "pom.xml")
        try:
            with open(path, encoding="utf-8") as handle:
                text = handle.read()
        except OSError:
            continue
        body = re.sub(r"<parent>.*?</parent>", "", text, flags=re.DOTALL)
        match = _ARTIFACT.search(body)
        if match:
            own[match.group(1)] = module
            texts[module] = body[match.end():]
    deps: dict = {}
    for module, text in texts.items():
        named = sorted({own[a] for a in _ARTIFACT.findall(text) if a in own} - {module})
        if named:
            deps[module] = named
    return deps


def git_commit(root: str) -> str:
    """The checkout's ``HEAD`` commit, or ``unknown`` outside a checkout."""
    try:
        result = subprocess.run(["git", "-C", root, "rev-parse", "HEAD"],
                                capture_output=True, text=True, timeout=30,
                                check=False)
    except (OSError, subprocess.SubprocessError):
        return "unknown"
    commit = result.stdout.strip()
    return commit if result.returncode == 0 and re.fullmatch(r"[0-9a-f]{7,40}", commit) \
        else "unknown"


def _layer_order(alignment: Optional[AlignmentMap]) -> list:
    """The layer directories in builds-on order: the concept map's layer table
    order when it covers every layer, else :data:`LAYER_DIRS`."""
    if alignment is not None:
        named = [entry.layer for entry in alignment.layers]
        if sorted(named) == sorted(LAYER_DIRS):
            return named
    return list(LAYER_DIRS)


class _Resolver:
    """Resolves type names, as source or the concept map writes them, to the
    qualified names of hand-written types in the index."""

    def __init__(self, facts: dict, root: str):
        self.facts = facts
        self.root = root
        self.by_simple: dict = {}
        for qualified, fact in facts.items():
            self.by_simple.setdefault(fact["simple"], []).append(qualified)
        self._imports: dict = {}

    def imports(self, path: str) -> tuple:
        """The ``(single-type imports by simple name, wildcard packages)`` of the
        source file at ``path``, read once."""
        if path not in self._imports:
            try:
                with open(os.path.join(self.root, path), encoding="utf-8",
                          errors="replace") as handle:
                    text = handle.read()
            except OSError:
                text = ""
            single: dict = {}
            wildcard: list = []
            for name, star in _IMPORT.findall(text):
                if star:
                    wildcard.append(name)
                else:
                    single[name.rsplit(".", 1)[-1]] = name
            self._imports[path] = (single, wildcard)
        return self._imports[path]

    def supertype(self, name: str, fact: dict) -> tuple:
        """The qualified name ``name`` denotes in the declaration ``fact``, as
        ``(qualified or None, reason)``; reason is ``external`` when the file
        imports the name from outside the index, else ``unresolved``."""
        package = fact["package"]
        if name in self.facts:
            return name, ""
        head = name.split(".", 1)[0]
        outer = fact.get("outer", "")
        scopes = []
        while outer:
            scopes.append(f"{package}.{outer}")
            outer = outer.rsplit(".", 1)[0] if "." in outer else ""
        scopes.append(package)
        for scope in scopes:
            candidate = f"{scope}.{name}" if scope else name
            if candidate in self.facts:
                return candidate, ""
        single, wildcard = self.imports(fact["path"])
        if head in single:
            candidate = single[head] + name[len(head):]
            return (candidate, "") if candidate in self.facts else (None, "external")
        for pkg in wildcard:
            if f"{pkg}.{name}" in self.facts:
                return f"{pkg}.{name}", ""
        matches = self.by_simple.get(name, [])
        if len(matches) == 1:
            return matches[0], ""
        return None, "unresolved"

    def concept(self, name: str, prefer_path: str = "") -> Optional[str]:
        """The qualified name a concept-map type name denotes: itself when
        qualified, else the unique type with that simple name, preferring
        those under ``prefer_path`` when several share it, then top-level types
        over nested ones. A name still shared by several types is ambiguous
        and denotes nothing (``None``), as an ambiguous supertype does.

        A qualified name (one carrying a package) denotes only its exact match:
        a stale ``org.old.Circle`` whose exact fact is absent stays unresolved
        rather than collapsing to its simple name and resolving to an unrelated
        ``Circle`` in another package. The simple-name search runs only for an
        unqualified name, the only form that names a type by its bare name."""
        if name in self.facts:
            return name
        if "." in name:
            return None
        matches = self.by_simple.get(name, [])
        if prefer_path and len(matches) > 1:
            narrowed = [q for q in matches if self.facts[q]["path"].startswith(prefer_path)]
            matches = narrowed or matches
        if len(matches) > 1:
            top_level = [q for q in matches if not self.facts[q].get("outer")]
            matches = top_level or matches
        return matches[0] if len(matches) == 1 else None


def _module_of(path: str, modules: list) -> Optional[str]:
    """The module whose source tree holds ``path``."""
    for module in modules:
        if path.startswith(module + "/"):
            return module
    return None


def _docs_for(qualified: str, fact: dict, module: str, root: str,
              layer_docs: dict, family_docs: dict) -> list:
    """The documentation links of a type node: its module README, the
    per-layer map section naming it, and the concept-map families it is in.

    ``layer_docs`` maps a qualified name to the ``(layer, anchor)`` of the
    per-layer map section that names the type, so a type that merely shares a
    simple name with a mapped one gets no link; ``family_docs`` maps a
    qualified name to ``(label, anchor)`` pairs."""
    docs: list = []
    readme = f"{module}/README.md"
    if os.path.isfile(os.path.join(root, readme)):
        docs.append({"label": f"{module} README", "path": readme})
    if qualified in layer_docs:
        layer, anchor = layer_docs[qualified]
        docs.append({"label": f"{layer} concept map", "path": anchor})
    for label, path in family_docs.get(qualified, []):
        docs.append({"label": label, "path": path})
    return docs


def build_concept_graph(root: str, commit: Optional[str] = None,
                        generated_at: str = "",
                        alignment: Optional[AlignmentMap] = None) -> dict:
    """The ``concept-graph`` envelope for the repository at ``root``.

    Args:
        root: The repository root.
        commit: The source commit; read from git when ``None``.
        generated_at: The ISO-8601 UTC generation time; now when empty.
        alignment: The orientation map; loaded from ``root`` when ``None``.
            When the document is absent the payload is empty but the graph is
            still built.

    Returns:
        The envelope, ready to validate and serialise.
    """
    alignment = alignment if alignment is not None else AlignmentMap.load(root)
    layer_order = _layer_order(alignment)
    modules_by_layer = layered_modules(root, layer_order)
    modules = [m for layer in layer_order for m in modules_by_layer[layer]]
    index = SnapshotIndex(build(root, roots=[f"{m}/{_SOURCE_ROOT}" for m in modules]))
    all_facts = index.data.get("type_facts", {})
    generated = {q: f for q, f in all_facts.items()
                 if f["package"] == GENERATED_PACKAGE
                 or f["package"].startswith(GENERATED_PACKAGE + ".")}
    facts = {q: f for q, f in all_facts.items() if q not in generated}
    resolver = _Resolver(facts, root)

    groups: list = []
    for layer in layer_order:
        groups.append({"id": f"layer:{layer}", "label": layer, "kind": "layer",
                       "parent": None})
    for module in modules:
        groups.append({"id": f"module:{module}", "label": module.split("/", 1)[1],
                       "kind": "module", "parent": f"layer:{module.split('/')[0]}"})
    package_groups: dict = {}

    def _package_group(module: str, package: str, kind: str = "package") -> str:
        key = (module, package)
        if key not in package_groups:
            group_id = f"package:{module}/{package}"
            package_groups[key] = group_id
            groups.append({"id": group_id, "label": package or "(default package)",
                           "kind": kind, "parent": f"module:{module}"})
        return package_groups[key]

    layer_docs: dict = {}
    if alignment is not None:
        for layer, entries in alignment.layer_maps.items():
            for entry in entries:
                qualified = resolver.concept(entry.type, f"{layer}/")
                if qualified is not None:
                    layer_docs.setdefault(qualified, (layer, entry.anchor))
    family_docs: dict = {}
    families_payload: list = []
    map_dir = os.path.dirname(alignment.path) if alignment is not None else ""
    gap_edges: list = []
    if alignment is not None:
        for family in alignment.families:
            anchor = f"{map_dir}/{family.anchor}" if map_dir else family.anchor
            members = [m.qualified for m in family.members if m.qualified in facts]
            for qualified in members:
                family_docs.setdefault(qualified, []).append(
                    (f"Family {family.number}: {family.name}", anchor))
            gaps = []
            for gap in family.gaps:
                ids = [r for r in (resolver.concept(t) for t in gap.types) if r]
                ids = list(dict.fromkeys(ids))
                gap_anchor = f"{map_dir}/{gap.anchor}" if map_dir else gap.anchor
                gaps.append({"text": gap.text, "types": ids, "anchor": gap_anchor})
                for other in ids[1:]:
                    gap_edges.append({"from": ids[0], "to": other, "kind": "gap",
                                      "attrs": {"family": family.number,
                                                "anchor": gap_anchor}})
            families_payload.append({"number": family.number, "name": family.name,
                                     "anchor": anchor, "members": members, "gaps": gaps})

    nodes: list = []
    for qualified in sorted(facts):
        fact = facts[qualified]
        module = _module_of(fact["path"], modules)
        if module is None:
            continue
        nodes.append({
            "id": qualified, "label": fact["simple"], "kind": fact["kind"],
            "group": _package_group(module, fact["package"]),
            "position": [0.0, 0.0, 0.0], "attrs": {},
            "docs": _docs_for(qualified, fact, module, root, layer_docs, family_docs),
            "source": {"path": fact["path"], "line": fact["line"]},
        })
    if generated:
        first = generated[min(generated)]
        module = _module_of(first["path"], modules)
        if module is not None:
            nodes.append({
                "id": f"aggregate:{GENERATED_PACKAGE}",
                "label": f"generated classes ({len(generated)})",
                "kind": "aggregate",
                "group": _package_group(module, GENERATED_PACKAGE, "aggregate"),
                "position": [0.0, 0.0, 0.0], "attrs": {"count": len(generated)},
                "docs": [], "source": None,
            })
    node_ids = {n["id"] for n in nodes}

    edges: list = []
    dropped = {"external": 0, "unresolved": 0}
    for qualified in sorted(facts):
        if qualified not in node_ids:
            continue
        fact = facts[qualified]
        for relation in ("extends", "implements"):
            for name in fact[relation]:
                target, reason = resolver.supertype(name, fact)
                if target is None or target not in node_ids:
                    dropped[reason or "unresolved"] += 1
                    continue
                edges.append({"from": qualified, "to": target, "kind": relation})
    edges.extend(e for e in gap_edges if e["from"] in node_ids and e["to"] in node_ids)

    supertypes: dict = {}
    subtypes: dict = {}
    for edge in edges:
        if edge["kind"] in ("extends", "implements"):
            supertypes[edge["from"]] = supertypes.get(edge["from"], 0) + 1
            subtypes[edge["to"]] = subtypes.get(edge["to"], 0) + 1
    for node in nodes:
        if node["kind"] != "aggregate":
            node["attrs"] = {"supertypeCount": supertypes.get(node["id"], 0),
                             "subtypeCount": subtypes.get(node["id"], 0),
                             "package": facts[node["id"]]["package"]}

    module_deps = {f"module:{m}": [f"module:{d}" for d in ds]
                   for m, ds in module_dependencies(root, modules).items()}
    positions = layout(groups, nodes, module_deps)
    for node in nodes:
        node["position"] = positions[node["id"]]

    spine_payload: list = []
    layers_payload: list = []
    if alignment is not None:
        for entry in alignment.spine:
            ids = [r for r in (resolver.concept(t, entry.where) for t in entry.types) if r]
            spine_payload.append({"id": ids[0] if ids else None, "ids": ids,
                                  "concept": entry.concept, "where": entry.where,
                                  "what": entry.what, "ref": entry.ref})
        for entry in alignment.layers:
            layers_payload.append({"id": f"layer:{entry.layer}",
                                   "builds_on": [f"layer:{b}" for b in entry.builds_on],
                                   "concepts": entry.concepts,
                                   "map": entry.per_layer_map_path})

    return {
        "schema": SCHEMA_MARKER,
        "kind": "concept-graph",
        "generated": {
            "commit": commit if commit is not None else git_commit(root),
            "at": generated_at or datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "by": "export-concept-graph.py",
        },
        "groups": groups,
        "nodes": nodes,
        "edges": edges,
        "payload": {"spine": spine_payload, "families": families_payload,
                    "layers": layers_payload, "dropped_edges": dropped},
    }


def unresolved_concept_types(root: str, alignment: AlignmentMap,
                             concept_map=None) -> list:
    """The concept-map type names the layered source tree does not declare.

    Covers the orientation map's spine and family members (members by their
    qualified name, so a moved type is caught) and, when given, the consult
    map's canonical types.

    Args:
        root: The repository root.
        alignment: The parsed orientation map.
        concept_map: The parsed consult map (:class:`concept_map.ConceptMap`),
            or ``None`` to skip it.

    Returns:
        ``(where, name)`` pairs.
    """
    modules = [m for layer in _layer_order(alignment)
               for m in layered_modules(root, [layer])[layer]]
    index = SnapshotIndex(build(root, roots=[f"{m}/{_SOURCE_ROOT}" for m in modules]))
    qualified = set(index.qualified_names())
    missing = alignment.unresolved(index.declares_type, qualified.__contains__)
    if concept_map is not None:
        whole = SnapshotIndex(build(root))
        for entry, names in concept_map.undeclared_types(whole.declares_type):
            missing.extend((f"{concept_map.path}:{entry.start} concept '{entry.name}'", n)
                           for n in names)
    return missing


def write_envelope(envelope: dict, path: str) -> None:
    """Write ``envelope`` to ``path`` as compact, key-ordered JSON, creating
    the directory."""
    os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(envelope, handle, separators=(",", ":"), sort_keys=True)
        handle.write("\n")

