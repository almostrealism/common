"""Tests for the ar-docs MCP server's documentation index.

Mirrors the assertions in tools/mcp/common's test_docs_retriever — both
servers index the same standalone (non-Maven-layer) doc roots and both
need a guard that catches accidental removal of those roots. The
specific failure mode this prevents: a future refactor of MODULES drops
flowtree, and queries about pushed tools / workspace secrets / HMAC
token minting silently return empty results despite the docs being
present on disk.
"""

import importlib.util
import os
import sys
import types
import unittest

_DIR = os.path.dirname(os.path.abspath(__file__))


def _stub_mcp_imports():
    """The ar-docs server.py builds its tools on ``schema_bound.SchemaBoundMCP``,
    which needs the ``mcp`` package. None of that is needed to test the
    indexing logic; stub the registration so the import succeeds in a plain
    Python environment."""
    schema_bound = types.ModuleType("schema_bound")

    class _SchemaBoundMCP:
        def __init__(self, *a, **kw):
            pass

        def tool(self, *a, **kw):
            return lambda f: f

    schema_bound.SchemaBoundMCP = _SchemaBoundMCP
    sys.modules.setdefault("schema_bound", schema_bound)


_stub_mcp_imports()
_spec = importlib.util.spec_from_file_location("ar_docs_server", os.path.join(_DIR, "server.py"))
server = importlib.util.module_from_spec(_spec)
sys.modules["ar_docs_server"] = server
_spec.loader.exec_module(server)


class TestStandaloneRootExpansion(unittest.TestCase):

    def test_every_md_root_resolves_to_something(self):
        for entry in server.STANDALONE_MD_ROOTS:
            files = server._expand_standalone_roots([entry], ".md")
            self.assertTrue(
                files,
                f"STANDALONE_MD_ROOTS entry {entry!r} resolved to no files.",
            )

    def test_every_html_root_resolves_to_something(self):
        for entry in server.STANDALONE_HTML_ROOTS:
            files = server._expand_standalone_roots([entry], ".html")
            self.assertTrue(
                files,
                f"STANDALONE_HTML_ROOTS entry {entry!r} resolved to no files.",
            )


class TestModulesRegistry(unittest.TestCase):

    def test_flowtree_module_is_listed(self):
        # Without this, read_ar_module('flowtree') rejects with
        # "Unknown module", even though flowtree/runtime/README.md and
        # flowtree/runtime/docs/ both exist on disk.
        self.assertIn("flowtree", server.MODULES)

    def test_flowtree_module_has_docs_on_disk(self):
        # The read_ar_module fallback chain looks for
        # COMMON_DIR/{module_dir}/README.md and COMMON_DIR/{module_dir}/docs/,
        # where module_dir is MODULES['flowtree']['path'] = 'flowtree/runtime'.
        # Without those files this test would pass while the tool fails.
        module_dir = server.COMMON_DIR / server.MODULES["flowtree"]["path"]
        self.assertEqual("flowtree/runtime", server.MODULES["flowtree"]["path"])
        self.assertTrue((module_dir / "README.md").is_file())
        self.assertTrue((module_dir / "docs").is_dir())


if __name__ == "__main__":
    unittest.main()
