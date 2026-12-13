"""Tests for ``scripts/generate-pdsl-samples.py``.

These run without a JVM: they check that the sample list is self-consistent
(every entry names an existing bindings file and an entry the document
declares), that ``--dry-run`` prints the documented ``mvn exec:java`` launch for
each sample, and that the script exits 2 when the ar-tools build is absent. The
JVM-dependent generation is exercised by actually running the script in a
checkout; here the command is never launched.
"""

import importlib.util
import io
import os
import re
import sys
from contextlib import redirect_stdout

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.dirname(
    os.path.abspath(__file__)))))
_SCRIPT = os.path.join(_REPO_ROOT, "scripts", "generate-pdsl-samples.py")
_SAMPLES_DIR = os.path.join(_REPO_ROOT, "docs", "visualise", "pdsl", "samples")


def _load_module():
    """Load ``generate-pdsl-samples.py`` as a module (its name has a dash)."""
    sys.path.insert(0, os.path.join(_REPO_ROOT, "tools", "mcp", "common"))
    spec = importlib.util.spec_from_file_location("generate_pdsl_samples", _SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


GEN = _load_module()
SAMPLES = GEN.load_samples(_REPO_ROOT)


def _document_text(sample):
    """The source text of a sample's document, read from the repository or the
    ml resources (``/pdsl/...`` names a classpath resource)."""
    document = sample["document"]
    if document.startswith("/pdsl/"):
        path = os.path.join(_REPO_ROOT, "engine", "ml", "src", "main", "resources",
                            document.lstrip("/"))
    else:
        path = os.path.join(_REPO_ROOT, document)
    with open(path, encoding="utf-8") as handle:
        return handle.read()


def test_bindings_files_exist():
    """Every sample names a bindings file that exists."""
    for sample in SAMPLES:
        path = GEN.bindings_path(_REPO_ROOT, sample)
        assert os.path.isfile(path), f"{sample['name']}: missing bindings {path}"


def test_entry_is_declared_by_document():
    """Every sample's entry is a layer or model the document declares."""
    for sample in SAMPLES:
        text = _document_text(sample)
        pattern = rf"\b(layer|model)\s+{re.escape(sample['entry'])}\s*\("
        assert re.search(pattern, text), \
            f"{sample['name']}: document does not declare {sample['kind']} {sample['entry']}"


def test_dry_run_prints_exec_java_commands():
    """``--dry-run`` prints one ``mvn exec:java`` command per sample, each naming
    the main class, the document, the entry and the bindings."""
    buffer = io.StringIO()
    with redirect_stdout(buffer):
        code = GEN.generate(_REPO_ROOT, dry_run=True)
    assert code == 0
    lines = [line for line in buffer.getvalue().splitlines() if line.strip()]
    assert len(lines) == len(SAMPLES)
    for sample, line in zip(SAMPLES, lines):
        assert "mvn -q exec:java -pl tools" in line
        assert f"-Dexec.mainClass={GEN.MAIN_CLASS}" in line
        assert f"--document {sample['document']}" in line
        assert f"--entry {sample['entry']}" in line
        assert sample["bindings"] in line


def test_exit_two_when_build_absent(monkeypatch, capsys):
    """Without the ar-tools build the script exits 2 and prints the build hint."""
    monkeypatch.setattr(GEN, "build_present", lambda root: False)
    code = GEN.generate(_REPO_ROOT, dry_run=False)
    assert code == 2
    assert GEN.BUILD_HINT in capsys.readouterr().err
