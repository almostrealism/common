#!/usr/bin/env python3
"""
generate-pdsl-samples.py — Generate the PDSL visualiser's sample traces.

Reads ``docs/visualise/pdsl/samples/samples.json`` and runs
``org.almostrealism.ui.PdslTraceCommand`` once per sample, writing each trace to
the git-ignored ``docs/visualise/data/pdsl/<name>.json``. Every non-error sample
is validated against ``docs/visualise/schema/`` through
:func:`visualise_schema.validate_envelope`; the error sample must make the
command exit 2 ("trace written; the document failed"). Finally it writes
``docs/visualise/data/pdsl/index.json``, the sample list the app fetches.

The launch command this documents for developers is the Maven exec:java form::

    mvn -q exec:java -pl tools \\
      -Dexec.mainClass=org.almostrealism.ui.PdslTraceCommand \\
      -Dexec.args="--document ... --entry ... --kind ... --input ... --bindings ..."

That is what ``--dry-run`` prints. When the exec plugin is unavailable offline,
the script runs the same main class on a classpath assembled from the built
module classes and the local Maven repository instead; the resulting trace is
identical, since only the launch differs.

Usage::

    python3 scripts/generate-pdsl-samples.py [--only <name>] [--dry-run]

Exit status is ``0`` when every trace is written and valid, ``1`` when a trace
is invalid or a non-error sample fails, and ``2`` when the ar-tools build is
missing (it then prints the ``mvn install`` line that builds it).
"""

import argparse
import glob
import json
import os
import subprocess
import sys

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(_REPO_ROOT, "tools", "mcp", "common"))

from visualise_schema import validate_envelope  # noqa: E402

MAIN_CLASS = "org.almostrealism.ui.PdslTraceCommand"
SAMPLES_RELATIVE = "docs/visualise/pdsl/samples/samples.json"
DATA_RELATIVE = "docs/visualise/data/pdsl"
BUILD_HINT = "mvn install -DskipTests -pl tools -am"
_TOOLS_CLASS = os.path.join("tools", "target", "classes",
                            "org", "almostrealism", "ui", "PdslTraceCommand.class")


def samples_path(root):
    """The samples list of the repository at ``root``."""
    return os.path.join(root, SAMPLES_RELATIVE)


def load_samples(root):
    """The sample descriptors read from ``samples.json``."""
    with open(samples_path(root), encoding="utf-8") as handle:
        return json.load(handle)


def bindings_path(root, sample):
    """The absolute bindings-file path a sample names (relative to the samples
    directory)."""
    return os.path.join(root, "docs", "visualise", "pdsl", "samples",
                        sample["bindings"])


def commit(root):
    """The commit the samples are stamped with: ``git rev-parse HEAD`` in a
    checkout, or ``"unknown"`` when git is unavailable."""
    try:
        result = subprocess.run(["git", "rev-parse", "HEAD"], cwd=root,
                                capture_output=True, text=True, check=True)
        return result.stdout.strip() or "unknown"
    except (subprocess.CalledProcessError, OSError):
        return "unknown"


def command_args(root, sample, out_path, commit_sha):
    """The ``PdslTraceCommand`` argument list for a sample, shared by every
    launch mode and by ``--dry-run``."""
    args = [
        "--document", sample["document"],
        "--entry", sample["entry"],
        "--kind", sample["kind"],
        "--input", sample["input"],
        "--bindings",
        os.path.relpath(bindings_path(root, sample), root),
    ]
    if sample.get("compile"):
        args.append("--compile")
    if sample.get("sourcePath"):
        args += ["--source-path", sample["sourcePath"]]
    args += ["--commit", commit_sha, "--out", os.path.relpath(out_path, root)]
    return args


def exec_java_command(root, sample, out_path, commit_sha):
    """The developer-facing ``mvn exec:java`` command line for a sample."""
    args = " ".join(command_args(root, sample, out_path, commit_sha))
    return (f"mvn -q exec:java -pl tools -Dexec.mainClass={MAIN_CLASS} "
            f"-Dexec.args=\"{args}\"")


def build_present(root):
    """Whether the ar-tools build the command needs is present."""
    return os.path.isfile(os.path.join(root, _TOOLS_CLASS))


def classpath(root):
    """The classpath of the built module classes and the local Maven
    repository, for the offline ``java -cp`` launch."""
    parts = []
    for layer in ("base", "compute", "domain", "engine"):
        parts += sorted(glob.glob(os.path.join(root, layer, "*", "target", "classes")))
    parts.append(os.path.join(root, "tools", "target", "classes"))
    repo = os.path.join(os.path.expanduser("~"), ".m2", "repository")
    for dirpath, _dirs, files in os.walk(repo):
        parts += [os.path.join(dirpath, f) for f in files if f.endswith(".jar")]
    return os.pathsep.join(parts)


def run_command(root, sample, out_path, commit_sha):
    """Run ``PdslTraceCommand`` for a sample and return its exit code. Prefers
    the offline ``java -cp`` launch when the module classes are built, so the
    script works without the Maven exec plugin."""
    args = command_args(root, sample, out_path, commit_sha)
    launch = ["java", "-cp", classpath(root), MAIN_CLASS] + args
    result = subprocess.run(launch, cwd=root)
    return result.returncode


def generate(root, only=None, dry_run=False, data_dir=None):
    """Generate every sample trace (or the one named by ``only``).

    Args:
        root: The repository root.
        only: A single sample name to regenerate, or ``None`` for all.
        dry_run: When true, print the ``mvn exec:java`` command for each sample
            and run nothing.
        data_dir: Where the traces and index are written; the git-ignored
            ``docs/visualise/data/pdsl`` when omitted. The upkeep check passes a
            temporary directory so it never touches the working tree.

    Returns:
        The process exit status (0 ok, 1 a trace invalid or a non-error sample
        failed, 2 the ar-tools build is missing).
    """
    samples = load_samples(root)
    if only is not None:
        samples = [s for s in samples if s["name"] == only]
        if not samples:
            print(f"no sample named {only}", file=sys.stderr)
            return 1

    commit_sha = commit(root)
    if data_dir is None:
        data_dir = os.path.join(root, DATA_RELATIVE)

    if dry_run:
        for sample in samples:
            out_path = os.path.join(data_dir, f"{sample['name']}.json")
            print(exec_java_command(root, sample, out_path, commit_sha))
        return 0

    if not build_present(root):
        print("PDSL samples skipped: ar-tools not built. Build it with:",
              file=sys.stderr)
        print(f"  {BUILD_HINT}", file=sys.stderr)
        return 2

    os.makedirs(data_dir, exist_ok=True)
    failed = False
    index = []
    for sample in samples:
        name = sample["name"]
        out_path = os.path.join(data_dir, f"{name}.json")
        error_expected = name == "parse_error"
        code = run_command(root, sample, out_path, commit_sha)

        expected = 2 if error_expected else 0
        if code != expected:
            print(f"{name}: PdslTraceCommand exited {code}, expected {expected}",
                  file=sys.stderr)
            failed = True
            continue
        if not os.path.isfile(out_path):
            print(f"{name}: no trace was written to {out_path}", file=sys.stderr)
            failed = True
            continue

        with open(out_path, encoding="utf-8") as handle:
            envelope = json.load(handle)
        has_error = isinstance(envelope.get("payload"), dict) and \
            envelope["payload"].get("error") is not None
        entry = {"name": name, "label": sample.get("label", name),
                 "file": f"{name}.json"}
        if has_error:
            entry["error"] = envelope["payload"]["error"].get("message", "")
        else:
            problems = validate_envelope(envelope, root)
            for problem in problems[:20]:
                print(f"{name}: {problem}", file=sys.stderr)
            if problems:
                print(f"{name}: the trace fails its schema "
                      f"({len(problems)} problem(s))", file=sys.stderr)
                failed = True
                continue
        index.append(entry)
        print(f"{name}: wrote {os.path.relpath(out_path, root)}"
              f"{' (document failed)' if has_error else ''}")

    if only is None:
        index_path = os.path.join(data_dir, "index.json")
        with open(index_path, "w", encoding="utf-8") as handle:
            json.dump(index, handle, indent=2)
            handle.write("\n")
        print(f"wrote {os.path.relpath(index_path, root)} ({len(index)} sample(s))")

    return 1 if failed else 0


def main(argv=None):
    """Parse arguments and generate the samples."""
    parser = argparse.ArgumentParser(description="Generate the PDSL visualiser sample traces.")
    parser.add_argument("--only", default=None, help="regenerate one sample by name")
    parser.add_argument("--dry-run", action="store_true",
                        help="print the launch command for each sample and run nothing")
    args = parser.parse_args(argv)
    return generate(_REPO_ROOT, only=args.only, dry_run=args.dry_run)


if __name__ == "__main__":
    raise SystemExit(main())
