#!/usr/bin/env python3
"""
export-concept-graph.py — Write the concept-graph envelope the visualisation
apps load.

Indexes every layered module (``base`` through ``studio``), reads the concept
map, lays the graph out deterministically and writes
``docs/visualise/data/concept-graph.json`` (git-ignored), or the path given by
``--out``. The export is validated against its JSON Schema before it is
written, and nothing is written when it does not satisfy it.

    python3 scripts/export-concept-graph.py [--out PATH]

Exit status is ``0`` when the export was written and ``1`` when it failed its
own schema.
"""

import argparse
import os
import sys
import time

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(_REPO_ROOT, "tools", "mcp", "common"))

from concept_graph import DEFAULT_OUTPUT, build_concept_graph, write_envelope  # noqa: E402
from visualise_schema import validate_envelope  # noqa: E402


def main(argv=None, root: str = _REPO_ROOT) -> int:
    """Export the concept graph of the repository at ``root``.

    Args:
        argv: Command-line arguments (``--out PATH``).
        root: The repository root to export.

    Returns:
        The process exit status.
    """
    parser = argparse.ArgumentParser(description="Export the concept graph.")
    parser.add_argument("--out", default=os.path.join(root, DEFAULT_OUTPUT),
                        help="output path (default: %(default)s)")
    args = parser.parse_args(argv)
    started = time.monotonic()
    envelope = build_concept_graph(root)
    problems = validate_envelope(envelope, root)
    if problems:
        for problem in problems[:50]:
            print(f"schema: {problem}", file=sys.stderr)
        print(f"export does not satisfy its schema ({len(problems)} problem(s)); "
              "nothing written", file=sys.stderr)
        return 1
    write_envelope(envelope, args.out)
    dropped = envelope["payload"]["dropped_edges"]
    print(f"wrote {args.out}: {len(envelope['groups'])} groups, "
          f"{len(envelope['nodes'])} nodes, {len(envelope['edges'])} edges "
          f"({dropped['external']} external and {dropped['unresolved']} unresolved "
          f"supertypes left out) in {time.monotonic() - started:.1f}s")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
