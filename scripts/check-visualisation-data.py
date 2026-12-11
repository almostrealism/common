#!/usr/bin/env python3
"""
check-visualisation-data.py — Fail when the visualisation data no longer
matches the source tree.

Regenerates the concept-graph envelope in memory (nothing is written; the
git-ignored ``docs/visualise/data/`` may be stale and is left alone), validates
it against ``docs/visualise/schema/``, and checks that every type the concept
maps name — the orientation map's spine and family members
(``docs/internals/concept-map.md``) and the consult map's canonical types
(``docs/internals/consult-concept-map.md``) — is declared in the source tree.
Supertypes that do not resolve to a node are reported, not failed on, so an
unrelated unresolved import cannot wedge the check.

It also checks the PDSL visualiser samples: when the ar-tools build is present
it regenerates them into a temporary directory and validates each trace; when
the build is absent it reports that the PDSL samples were skipped and does not
fail, since the samples need a compiled ``PdslTraceCommand``.

It is deliberately not wired into any CI workflow on this branch; run it
directly:

    python3 scripts/check-visualisation-data.py

Exit status is ``0`` when the export is valid and every concept-map type is
declared, ``1`` for a schema-invalid export or an undeclared concept-map type
(or a family the map parser could not read), and ``2`` when a required input
document is missing.
"""

import importlib.util
import os
import sys
import tempfile

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(_REPO_ROOT, "tools", "mcp", "common"))

from concept_graph import build_concept_graph, unresolved_concept_types  # noqa: E402
from concept_map import ALIGNMENT_MAP_RELATIVE, AlignmentMap, ConceptMap  # noqa: E402
from visualise_schema import ENVELOPE_SCHEMA, schema_dir, validate_envelope  # noqa: E402


def _pdsl_samples_module():
    """``generate-pdsl-samples.py`` loaded as a module (its name has a dash)."""
    path = os.path.join(_REPO_ROOT, "scripts", "generate-pdsl-samples.py")
    spec = importlib.util.spec_from_file_location("generate_pdsl_samples", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def check_pdsl(root: str) -> int:
    """Check the PDSL visualiser samples of the repository at ``root``.

    When the ar-tools build is present, regenerates every sample into a
    temporary directory (never touching the working tree) and validates each
    trace. When it is absent, reports that the samples were skipped and does not
    fail, since they need a compiled ``PdslTraceCommand``.

    Args:
        root: The repository root.

    Returns:
        ``0`` when the samples validate or are skipped, ``1`` when one fails.
    """
    generate = _pdsl_samples_module()
    if not generate.build_present(root):
        print("PDSL samples skipped: ar-tools not built")
        return 0
    with tempfile.TemporaryDirectory(prefix="pdsl-samples-") as data_dir:
        code = generate.generate(root, data_dir=data_dir)
    if code == 0:
        print("PDSL samples OK")
        return 0
    print("the PDSL samples do not regenerate and validate", file=sys.stderr)
    return 1


def check(root: str) -> int:
    """Check the visualisation data of the repository at ``root``.

    Args:
        root: The repository root.

    Returns:
        The process exit status (0 ok, 1 invalid, 2 input missing).
    """
    alignment = AlignmentMap.load(root)
    if alignment is None:
        print(f"orientation map not found at {ALIGNMENT_MAP_RELATIVE}", file=sys.stderr)
        return 2
    consult_path = os.path.join(root, "docs", "internals", "consult-concept-map.md")
    concept_map = ConceptMap.load(consult_path)
    if concept_map is None:
        print(f"consult concept map not found at {consult_path}", file=sys.stderr)
        return 2
    if not os.path.isfile(schema_dir(root) / ENVELOPE_SCHEMA):
        print(f"schema not found in {schema_dir(root)}", file=sys.stderr)
        return 2

    failed = False
    for problem in alignment.problems:
        print(problem, file=sys.stderr)
        failed = True

    envelope = build_concept_graph(root, alignment=alignment)
    problems = validate_envelope(envelope, root)
    for problem in problems[:50]:
        print(f"schema: {problem}", file=sys.stderr)
    if problems:
        print(f"the concept-graph export fails its schema ({len(problems)} problem(s))",
              file=sys.stderr)
        failed = True

    missing = unresolved_concept_types(root, alignment, concept_map)
    for where, name in missing:
        print(f"{where}: names {name}, which the source tree does not declare",
              file=sys.stderr)
    if missing:
        print(f"\n{len(missing)} concept-map type(s) do not resolve. Update the map "
              "to the current type name (and package), or remove the stale name.",
              file=sys.stderr)
        failed = True

    dropped = envelope["payload"]["dropped_edges"]
    print(f"concept graph: {len(envelope['nodes'])} nodes, {len(envelope['edges'])} edges; "
          f"{dropped['external']} external and {dropped['unresolved']} unresolved "
          "supertypes left out (reported, not failed on)")

    if check_pdsl(root) != 0:
        failed = True

    if not failed:
        print("visualisation data OK")
    return 1 if failed else 0


if __name__ == "__main__":
    raise SystemExit(check(_REPO_ROOT))
