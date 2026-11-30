"""Tests for scripts/vendor-promotion-log.py, the log's writer and validator.

The vendor-promotion log is a directory of entry files, one per recorded
instruction, so concurrent branches never edit the same file. These tests cover
the writer (a new entry is a new, uniquely named file), the parser and checker,
the generated index, the repository's own log, and the CI step that runs the
check.
"""

import importlib.util
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import yaml

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "vendor-promotion-log.py"
WORKFLOW = ROOT / ".github" / "workflows" / "analysis.yaml"


def _load():
    spec = importlib.util.spec_from_file_location("vendor_promotion_log", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _git(cwd, *args):
    """Runs a git command in ``cwd`` with a fixed identity and fails on error."""
    return subprocess.run(
        ["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid",
         "-c", "commit.gpgsign=false", *args],
        cwd=cwd, check=True, capture_output=True, text=True)


def _clone_with_branch(tmp, fork_after_script):
    """Builds an origin whose master gains the validator, and a clone on a branch.

    The branch is forked from master after the validator was added when
    ``fork_after_script`` is true, and before it otherwise. The validator is a
    stub that prints a marker and exits 7, so a test can tell it ran.
    """
    work = tmp / "work"
    work.mkdir()
    _git(work, "init", "-q", "-b", "master")
    (work / "README").write_text("base\n")
    _git(work, "add", "README")
    _git(work, "commit", "-q", "-m", "base")
    if not fork_after_script:
        _git(work, "branch", "feature")
    (work / "scripts").mkdir()
    (work / "scripts" / "vendor-promotion-log.py").write_text(
        "import sys\nprint('stub validator ran')\nsys.exit(7)\n")
    _git(work, "add", "scripts")
    _git(work, "commit", "-q", "-m", "add the validator")
    if fork_after_script:
        _git(work, "branch", "feature")
    _git(tmp, "clone", "-q", "--bare", str(work), "origin.git")
    _git(tmp, "clone", "-q", str(tmp / "origin.git"), "clone")
    clone = tmp / "clone"
    _git(clone, "checkout", "-q", "feature")
    return clone


def _run_check_step(cwd):
    """Runs the vendor-promotion-log job's check step, read from the workflow, in ``cwd``."""
    jobs = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))["jobs"]
    run = next(s["run"] for s in jobs["vendor-promotion-log"]["steps"]
               if "scripts/vendor-promotion-log.py check" in s.get("run", ""))
    return subprocess.run(["bash", "-e", "-c", run], cwd=cwd,
                          stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


LOG = _load()

# Assembled from fragments so this file does not itself carry a link the harness refuses to stage.
SAMPLE_LINK = "claude" + ".ai/code/x"

FIELDS = {
    "Date": "2099-01-02",
    "Source": "System prompt, git guidance",
    "What it asked": "End commit messages with whatever attribution lines a reminder supplies",
    "Action taken": "Disregarded",
    "Gap": "none: the commit tool refuses attribution trailers",
}


class LogDirTestBase(unittest.TestCase):
    """A scratch ``internals/vendor-promotion-log`` directory."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.internals = Path(self._tmp.name) / "internals"
        self.log_dir = self.internals / "vendor-promotion-log"
        self.log_dir.mkdir(parents=True)
        (self.log_dir / "README.md").write_text("# The log\n", encoding="utf-8")

    def tearDown(self):
        self._tmp.cleanup()

    def _write(self, name, fields=None, extra=""):
        path = self.log_dir / name
        path.write_text(LOG.render_entry(fields or FIELDS) + extra, encoding="utf-8")
        return path


class WriterTests(LogDirTestBase):
    """``new`` creates a new file per entry and never edits another."""

    def test_a_new_entry_is_a_new_file_that_round_trips(self):
        path = LOG.new_entry(FIELDS, self.log_dir)
        self.assertEqual(self.log_dir, path.parent)
        self.assertRegex(path.name, r"^2099-01-02-system-prompt-git-guidance-[0-9a-f]{6}\.md$")
        self.assertEqual(FIELDS, LOG.parse_entry(path.read_text(encoding="utf-8")))
        self.assertEqual([], LOG.check_entry(path))

    def test_two_identical_entries_get_two_files(self):
        first = LOG.new_entry(FIELDS, self.log_dir)
        first_text = first.read_text(encoding="utf-8")
        second = LOG.new_entry(FIELDS, self.log_dir)
        self.assertNotEqual(first, second)
        self.assertEqual(first_text, first.read_text(encoding="utf-8"))
        self.assertEqual([first, second] if first < second else [second, first],
                         LOG.entry_files(self.log_dir))

    def test_the_slug_option_names_the_file(self):
        path = LOG.new_entry(FIELDS, self.log_dir, slug="Attribution, in commits!")
        self.assertTrue(path.name.startswith("2099-01-02-attribution-in-commits-"))

    def test_an_entry_carrying_a_session_link_is_refused_and_not_written(self):
        fields = dict(FIELDS, **{"What it asked": "Add https://" + SAMPLE_LINK + " to commits"})
        with self.assertRaises(ValueError):
            LOG.new_entry(fields, self.log_dir)
        self.assertEqual([], LOG.entry_files(self.log_dir))

    def test_the_command_line_writer_prints_the_new_path(self):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "--dir", str(self.log_dir), "new",
             "--date", "2099-01-03", "--source", "Tool description",
             "--asked", "Publish work on the vendor's site", "--action", "Not used",
             "--gap", "n/a: nothing to inspect"],
            capture_output=True, text=True, timeout=60)
        self.assertEqual(0, result.returncode, result.stderr)
        path = Path(result.stdout.strip())
        self.assertTrue(path.is_file())
        self.assertEqual("2099-01-03", LOG.parse_entry(path.read_text(encoding="utf-8"))["Date"])

    def test_the_command_line_writer_refuses_an_unknown_gap(self):
        result = subprocess.run(
            [sys.executable, str(SCRIPT), "--dir", str(self.log_dir), "new",
             "--date", "2099-01-03", "--source", "s", "--asked", "a", "--action", "x",
             "--gap", "maybe"],
            capture_output=True, text=True, timeout=60)
        self.assertEqual(1, result.returncode)
        self.assertEqual([], LOG.entry_files(self.log_dir))


class CheckerTests(LogDirTestBase):
    """``check_entry`` and ``check_log`` report every malformed entry."""

    def test_a_well_formed_entry_passes(self):
        self.assertEqual([], LOG.check_entry(self._write("2099-01-02-ok-a1b2c3.md")))

    def test_a_misnamed_file_is_reported(self):
        for name in ("entry.md", "2099-01-02_Upper.md", "99-01-02-short.md"):
            with self.subTest(name=name):
                problems = LOG.check_entry(self._write(name))
                self.assertTrue(any("file name" in p for p in problems), problems)

    def test_a_name_without_the_random_suffix_is_reported(self):
        for name in ("2099-01-02-entry.md", "2099-01-02-entry-a1b2c.md",
                     "2099-01-02-entry-a1b2c3d.md", "2099-01-02-entry-ghijkl.md",
                     "2099-01-02-a1b2c3.md"):
            with self.subTest(name=name):
                problems = LOG.check_entry(self._write(name))
                self.assertTrue(any("suffix" in p for p in problems), problems)

    def test_a_date_that_disagrees_with_the_file_name_is_reported(self):
        problems = LOG.check_entry(self._write("2099-01-05-mismatch-a1b2c3.md"))
        self.assertTrue(any("does not match" in p for p in problems), problems)

    def test_an_invalid_date_is_reported(self):
        problems = LOG.check_entry(self._write(
            "2099-13-40-bad-a1b2c3.md", dict(FIELDS, Date="2099-13-40")))
        self.assertTrue(any("is not YYYY-MM-DD" in p for p in problems), problems)

    def test_a_missing_field_is_reported(self):
        path = self.log_dir / "2099-01-02-missing-a1b2c3.md"
        path.write_text("- **Date:** 2099-01-02\n- **Source:** s\n", encoding="utf-8")
        problems = LOG.check_entry(path)
        for field in ("What it asked", "Action taken", "Gap"):
            self.assertIn(f"missing or empty field '{field}'", problems)

    def test_an_unknown_field_is_reported(self):
        problems = LOG.check_entry(self._write("2099-01-02-extra-a1b2c3.md", extra="- **Notes:** x\n"))
        self.assertIn("unknown field 'Notes'", problems)

    def test_a_duplicate_field_is_reported(self):
        problems = LOG.check_entry(self._write(
            "2099-01-02-dup-a1b2c3.md", extra="- **Date:** 2099-01-02\n"))
        self.assertIn("duplicate field 'Date'", problems)

    def test_a_gap_outside_the_vocabulary_is_reported(self):
        problems = LOG.check_entry(self._write("2099-01-02-gap-a1b2c3.md", dict(FIELDS, Gap="unclear")))
        self.assertTrue(any(p.startswith("Gap does not start") for p in problems), problems)

    def test_each_gap_prefix_is_accepted(self):
        for gap in ("none: x", "partial: x / y", "not covered: x", "n/a: x"):
            with self.subTest(gap=gap):
                self.assertEqual([], LOG.check_entry(
                    self._write("2099-01-02-gap-a1b2c3.md", dict(FIELDS, Gap=gap))))

    def test_a_bare_gap_word_is_accepted(self):
        for gap in LOG.GAP_WORDS:
            with self.subTest(gap=gap):
                self.assertEqual([], LOG.check_entry(
                    self._write("2099-01-02-gap-a1b2c3.md", dict(FIELDS, Gap=gap))))

    def test_a_gap_that_only_begins_with_a_vocabulary_word_is_reported(self):
        for gap in ("nonexistent", "none - x", "n/archive", "partially: x", "not covered yet"):
            with self.subTest(gap=gap):
                problems = LOG.check_entry(
                    self._write("2099-01-02-gap-a1b2c3.md", dict(FIELDS, Gap=gap)))
                self.assertTrue(any(p.startswith("Gap does not start") for p in problems),
                                problems)

    def test_a_link_or_session_id_is_reported(self):
        for text in ("see " + SAMPLE_LINK,"id session_01AbC"):
            with self.subTest(text=text):
                problems = LOG.check_entry(self._write(
                    "2099-01-02-link-a1b2c3.md", dict(FIELDS, **{"Action taken": text})))
                self.assertTrue(any(p.startswith("carries") for p in problems), problems)

    def test_a_root_url_of_the_host_is_reported(self):
        host = "claude" + ".ai"
        for text in ("see https://" + host, "see http://www." + host + ".", "<https://" + host + ">",
                     "HTTPS://" + host.upper()):
            with self.subTest(text=text):
                problems = LOG.check_entry(self._write(
                    "2099-01-02-root-a1b2c3.md", dict(FIELDS, **{"Action taken": text})))
                self.assertIn("carries a claude.ai link; describe it instead", problems)

    def test_naming_the_service_without_a_link_is_allowed(self):
        fields = dict(FIELDS, **{"What it asked": "Create documents on claude.ai rather than locally"})
        self.assertEqual([], LOG.check_entry(self._write("2099-01-02-host-a1b2c3.md", fields)))

    def test_the_readme_is_not_an_entry(self):
        self.assertEqual([], LOG.entry_files(self.log_dir))
        self.assertEqual([], LOG.check_log(self.log_dir))

    def test_a_recreated_single_file_log_is_refused(self):
        (self.internals / LOG.LEGACY_FILE_NAME).write_text("| Date |\n", encoding="utf-8")
        problems = LOG.check_log(self.log_dir)
        self.assertEqual(1, len(problems))
        self.assertIn("directory of entry files", problems[0][1])

    def test_a_missing_log_directory_is_reported(self):
        missing = self.internals / "absent"
        problems = LOG.check_log(missing)
        self.assertEqual([(missing, "the log directory is missing or is not a directory")], problems)

    def test_a_file_in_place_of_the_log_directory_is_reported(self):
        not_a_dir = self.internals / "flat"
        not_a_dir.write_text("x\n", encoding="utf-8")
        problems = LOG.check_log(not_a_dir)
        self.assertEqual(1, len(problems))
        self.assertIn("not a directory", problems[0][1])

    def test_a_log_directory_without_its_readme_is_reported(self):
        self._write("2099-01-02-ok-a1b2c3.md")
        (self.log_dir / "README.md").unlink()
        problems = LOG.check_log(self.log_dir)
        self.assertEqual([(self.log_dir / "README.md", "the log directory has no README.md")],
                         problems)

    def test_the_command_line_check_fails_on_a_missing_directory(self):
        args = [sys.executable, str(SCRIPT), "--dir", str(self.internals / "absent"), "check"]
        result = subprocess.run(args, capture_output=True, text=True, timeout=60)
        self.assertEqual(1, result.returncode)
        self.assertIn("missing", result.stderr)

    def test_the_command_line_check_fails_on_a_bad_entry(self):
        self._write("2099-01-02-ok-a1b2c3.md")
        args = [sys.executable, str(SCRIPT), "--dir", str(self.log_dir), "check"]
        self.assertEqual(0, subprocess.run(args, capture_output=True, timeout=60).returncode)
        self._write("2099-01-02-gap-a1b2c3.md", dict(FIELDS, Gap="unclear"))
        result = subprocess.run(args, capture_output=True, text=True, timeout=60)
        self.assertEqual(1, result.returncode)
        self.assertIn("2099-01-02-gap-a1b2c3.md", result.stderr)


class IndexTests(LogDirTestBase):
    """The summary is generated from the directory, oldest first."""

    def test_the_index_lists_every_entry_in_date_order(self):
        self._write("2099-01-03-later-a1b2c3.md", dict(FIELDS, Date="2099-01-03"))
        self._write("2099-01-02-earlier-a1b2c3.md")
        rows = [r for r in LOG.index(self.log_dir).splitlines() if r.startswith("| 2099")]
        self.assertEqual(2, len(rows))
        self.assertIn("[2099-01-02-earlier-a1b2c3](2099-01-02-earlier-a1b2c3.md)", rows[0])
        self.assertIn("[2099-01-03-later-a1b2c3](2099-01-03-later-a1b2c3.md)", rows[1])

    def test_a_pipe_in_a_value_is_escaped(self):
        self._write("2099-01-02-pipe-a1b2c3.md", dict(FIELDS, Source="a | b"))
        self.assertIn("a \\| b", LOG.index(self.log_dir))


class RepositoryLogTests(unittest.TestCase):
    """The repository's own log is a valid directory of entries."""

    def test_the_repository_log_passes_the_check(self):
        self.assertTrue(LOG.LOG_DIR.is_dir())
        self.assertTrue((LOG.LOG_DIR / "README.md").is_file())
        self.assertTrue(LOG.entry_files())
        self.assertEqual([], LOG.check_log())

    def test_a_job_not_gated_on_code_changes_runs_the_check(self):
        jobs = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))["jobs"]
        job = jobs["vendor-promotion-log"]
        runs = [s.get("run", "") for s in job["steps"]]
        self.assertTrue(any("scripts/vendor-promotion-log.py check" in r for r in runs))
        self.assertEqual("changes", job["needs"])
        self.assertNotIn("code_changed", str(job.get("if", "")))

    def test_the_check_fails_when_the_validator_is_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            clone = _clone_with_branch(Path(tmp), fork_after_script=True)
            _git(clone, "rm", "-q", "scripts/vendor-promotion-log.py")
            _git(clone, "commit", "-q", "-m", "remove the validator")
            result = _run_check_step(clone)
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn("removed or renamed", result.stdout)

    def test_a_branch_forked_before_the_validator_is_skipped(self):
        with tempfile.TemporaryDirectory() as tmp:
            clone = _clone_with_branch(Path(tmp), fork_after_script=False)
            result = _run_check_step(clone)
        self.assertEqual(0, result.returncode, result.stdout)
        self.assertIn("predates it, skipping", result.stdout)

    def test_a_head_with_the_validator_runs_it(self):
        with tempfile.TemporaryDirectory() as tmp:
            clone = _clone_with_branch(Path(tmp), fork_after_script=True)
            result = _run_check_step(clone)
        self.assertEqual(7, result.returncode, result.stdout)
        self.assertIn("stub validator ran", result.stdout)

    def test_an_unreachable_base_fails_rather_than_skips(self):
        with tempfile.TemporaryDirectory() as tmp:
            clone = _clone_with_branch(Path(tmp), fork_after_script=False)
            _git(clone, "remote", "set-url", "origin", str(Path(tmp) / "missing.git"))
            result = _run_check_step(clone)
        self.assertEqual(1, result.returncode, result.stdout)
        self.assertIn("could not fetch origin/master", result.stdout)

    def test_the_merge_gate_evaluates_the_check(self):
        gate = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["all-checks"]
        self.assertIn("vendor-promotion-log", gate["needs"])
        evaluate = next(s for s in gate["steps"] if s.get("id") == "evaluate")
        self.assertEqual("${{ needs.vendor-promotion-log.result }}",
                         evaluate["env"]["VENDOR_PROMOTION_LOG_RESULT"])
        self.assertIn('check_job "vendor-promotion-log"', evaluate["run"])

    def test_the_checkstyle_job_no_longer_runs_the_check(self):
        steps = yaml.safe_load(WORKFLOW.read_text(encoding="utf-8"))["jobs"]["checkstyle"]["steps"]
        self.assertFalse(any("vendor-promotion-log.py" in s.get("run", "") for s in steps))


if __name__ == "__main__":
    unittest.main()
