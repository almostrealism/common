"""Guard: an auto-resolve for a GPU-lane failure is pinned to a Node with that GPU.

An agent asked to fix a ``test-mac`` or ``test-media-mac`` failure on a Node
without Metal, or a ``test-cuda`` or ``test-media-cuda`` failure on a Node
without CUDA, cannot run the failing tests, so it can only guess. Nothing
reports that: the submission succeeds and the agent works, on the wrong
machine. ``tools/ci/remediation-required-labels.sh`` decides the labels from
the run's job list; these tests run it against a stub ``gh`` that serves a
fixed list, and check the wiring in ``auto-resolve-submit.yaml``.
"""

import os
import shutil
import stat
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "remediation-required-labels.sh")
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "auto-resolve-submit.yaml")
_ANALYSIS = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")


def _named_lanes(lane="test-mac"):
    """The exact job ids the script's ``case`` branch for LANE pins.

    Parses the ``case`` pattern line in ``remediation-required-labels.sh``
    that names LANE and returns the alternatives that name a job id exactly
    (the glob entries covering matrix suffixes are anchored on these same
    ids, so they are left out).
    """
    with open(_SCRIPT) as f:
        lines = f.read().splitlines()
    pattern = next(line for line in lines
                   if lane in line and line.rstrip().endswith(")")
                   and "case" not in line)
    pattern = pattern.strip().rstrip(")")
    lanes = set()
    for token in pattern.split("|"):
        token = token.strip().strip('"')
        if token and "*" not in token:
            lanes.add(token)
    return lanes


def _named_metal_lanes():
    """The exact job ids the script's ``case`` pins to macOS."""
    return _named_lanes("test-mac")


def _job_ids_running_on(marker):
    """Job ids in analysis.yaml one of whose ``runs-on`` labels contains MARKER."""
    with open(_ANALYSIS) as f:
        jobs = yaml.safe_load(f)["jobs"]
    ids = set()
    for job_id, job in jobs.items():
        runs_on = job.get("runs-on")
        labels = runs_on if isinstance(runs_on, list) else [runs_on]
        if any(marker in str(label).lower() for label in labels):
            ids.add(job_id)
    return ids


def _macos_job_ids():
    """Job ids in analysis.yaml whose ``runs-on`` targets macOS."""
    return _job_ids_running_on("macos")

_MACOS = '{"platform":"macos"}'
_CUDA = '{"gpu":"cuda"}'


class RemediationRequiredLabelsTests(unittest.TestCase):
    """End-to-end runs of the script against a stub ``gh``."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def _labels(self, failed_jobs, gh_fails=False, github_output=None, drop=()):
        """Runs the script with ``gh`` reporting ``failed_jobs`` as failed.

        The stub prints the names as the real ``gh api --jq`` call would after
        its filter, so it exercises the script's own name matching.
        ``github_output`` is a path exported as ``GITHUB_OUTPUT``; ``drop``
        names required variables to leave unset.
        """
        gh = os.path.join(self.tmp, "gh")
        with open(gh, "w") as f:
            f.write("#!/usr/bin/env bash\n")
            if gh_fails:
                f.write("exit 1\n")
            else:
                for name in failed_jobs:
                    f.write("echo %s\n" % repr(name))
        os.chmod(gh, os.stat(gh).st_mode | stat.S_IEXEC)

        env = dict(os.environ)
        env.update({
            "PATH": self.tmp + os.pathsep + env["PATH"],
            "REPO": "owner/repo",
            "RUN_ID": "1",
            "RUN_ATTEMPT": "3",
        })
        env.pop("GITHUB_OUTPUT", None)
        if github_output is not None:
            env["GITHUB_OUTPUT"] = github_output
        for name in drop:
            env.pop(name, None)
        result = subprocess.run(["bash", _SCRIPT], env=env,
                                capture_output=True, text=True)
        out = [line for line in result.stdout.splitlines()
               if line.startswith("required_labels=")]
        return result.returncode, out[0].split("=", 1)[1] if out else None

    def test_a_test_mac_failure_requires_macos(self):
        self.assertEqual((0, _MACOS), self._labels(["test-mac"]))

    def test_a_test_media_mac_failure_requires_macos(self):
        self.assertEqual((0, _MACOS), self._labels(["test-media-mac"]))

    def test_a_matrix_entry_of_a_metal_lane_requires_macos(self):
        self.assertEqual((0, _MACOS), self._labels(["test (1)", "test-mac (2)"]))

    def test_other_lanes_leave_the_node_open(self):
        self.assertEqual((0, ""),
                         self._labels(["test (0)", "test-media", "test-cl",
                                       "test-media-cl", "test-flowtree"]))

    def test_no_failures_leave_the_node_open(self):
        self.assertEqual((0, ""), self._labels([]))

    def test_an_unlistable_run_is_an_error_not_an_unpinned_submission(self):
        code, labels = self._labels([], gh_fails=True)
        self.assertNotEqual(0, code)
        self.assertIsNone(labels)

    def test_a_lane_merely_named_like_mac_is_not_a_metal_lane(self):
        self.assertEqual((0, ""), self._labels(["test-machine", "mac-test"]))

    def test_only_the_named_metal_lanes_count(self):
        """A lane whose name merely ends in "mac" is not a Metal lane."""
        self.assertEqual((0, ""),
                         self._labels(["test-hmac", "test-cl-mac",
                                       "test-cl-mac (1)", "test-macos",
                                       "xtest-mac"]))

    def test_the_decision_is_written_to_github_output(self):
        out = os.path.join(self.tmp, "output")
        self.assertEqual((0, _MACOS),
                         self._labels(["test-media-mac (1)"], github_output=out))
        with open(out) as f:
            self.assertEqual("required_labels=" + _MACOS + "\n", f.read())

    def test_an_open_decision_is_written_to_github_output_as_empty(self):
        out = os.path.join(self.tmp, "output")
        self.assertEqual((0, ""), self._labels(["test"], github_output=out))
        with open(out) as f:
            self.assertEqual("required_labels=\n", f.read())

    def test_a_missing_run_attempt_is_an_error(self):
        code, labels = self._labels(["test-mac"], drop=("RUN_ATTEMPT",))
        self.assertNotEqual(0, code)
        self.assertIsNone(labels)

    def test_a_test_cuda_failure_requires_cuda(self):
        self.assertEqual((0, _CUDA), self._labels(["test-cuda"]))

    def test_a_matrix_entry_of_a_cuda_lane_requires_cuda(self):
        self.assertEqual((0, _CUDA), self._labels(["test (1)", "test-media-cuda (2)"]))

    def test_a_lane_merely_named_like_cuda_is_not_a_cuda_lane(self):
        self.assertEqual((0, ""), self._labels(["test-cudax", "xtest-cuda", "cuda-test"]))

    def test_metal_wins_when_both_kinds_failed_and_says_so(self):
        """One agent runs on one Node; the Metal lanes keep the pin they always had."""
        self.assertEqual((0, _MACOS), self._labels(["test-cuda (1)", "test-mac"]))
        self.assertEqual((0, _MACOS), self._labels(["test-media-mac", "test-media-cuda"]))

    def test_a_cuda_failure_alongside_metal_is_reported_as_unreproducible(self):
        env = dict(os.environ, REPO="owner/repo", RUN_ID="1", RUN_ATTEMPT="3")
        env.pop("GITHUB_OUTPUT", None)
        gh = os.path.join(self.tmp, "gh")
        with open(gh, "w") as f:
            f.write("#!/usr/bin/env bash\necho test-mac\necho 'test-cuda (0)'\n")
        os.chmod(gh, 0o755)
        env["PATH"] = self.tmp + os.pathsep + env["PATH"]
        result = subprocess.run(["bash", _SCRIPT], env=env, capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("::warning::CUDA lane failed too (test-cuda (0))", result.stdout)


class AutoResolveSubmitWiringTests(unittest.TestCase):
    """The decided labels must reach the submission."""

    def test_the_submission_carries_the_decided_labels(self):
        with open(_WORKFLOW) as f:
            steps = yaml.safe_load(f)["jobs"]["submit"]["steps"]
        names = [s["name"] for s in steps]
        decide = next(i for i, s in enumerate(steps)
                      if "remediation-required-labels.sh" in s.get("run", ""))
        submit = next(i for i, s in enumerate(steps)
                      if "submit-staged-request.sh" in s.get("run", ""))
        self.assertLess(decide, submit, names)
        self.assertEqual(
            "${{ steps.%s.outputs.required_labels }}" % steps[decide]["id"],
            steps[submit]["env"]["REQUIRED_LABELS"])

    def test_the_labels_are_chosen_only_when_a_request_was_staged(self):
        """A run with nothing to submit must not fail on the jobs query."""
        with open(_WORKFLOW) as f:
            steps = yaml.safe_load(f)["jobs"]["submit"]["steps"]
        decide = next(s for s in steps
                      if "remediation-required-labels.sh" in s.get("run", ""))
        self.assertIn("auto-resolve-request/submit.env", decide["if"])


class MetalLaneWiringTests(unittest.TestCase):
    """The script's Metal lane names must track the macOS jobs in analysis.yaml.

    The script matches jobs by the display name the GitHub API reports, which
    equals the job id when the job sets no ``name:``. These tests derive the
    lanes the script names and the macOS jobs the workflow defines and require
    them to be the same set, so renaming (or giving a ``name:`` to) either
    Metal job fails CI here instead of silently submitting an unpinned job.
    """

    def test_the_named_metal_lanes_are_the_macos_jobs(self):
        self.assertEqual(_named_metal_lanes(), _macos_job_ids())

    def test_each_named_lane_is_a_macos_job_with_no_display_name(self):
        with open(_ANALYSIS) as f:
            jobs = yaml.safe_load(f)["jobs"]
        for lane in _named_metal_lanes():
            self.assertIn(lane, jobs,
                          "%s is matched by the script but is not a job id" % lane)
            runs_on = jobs[lane].get("runs-on")
            labels = runs_on if isinstance(runs_on, list) else [runs_on]
            self.assertTrue(
                any("macos" in str(label).lower() for label in labels),
                "%s does not run on macOS: %r" % (lane, runs_on))
            self.assertIsNone(
                jobs[lane].get("name"),
                "%s sets a display name, so the API name no longer equals the "
                "job id the script matches" % lane)


class CudaLaneWiringTests(unittest.TestCase):
    """The script's CUDA lane names must track the ar-ci-cuda jobs in analysis.yaml."""

    def test_the_named_cuda_lanes_are_the_cuda_jobs(self):
        self.assertEqual(_named_lanes("test-cuda"), _job_ids_running_on("ar-ci-cuda"))
        self.assertTrue(_named_lanes("test-cuda"))

    def test_each_named_cuda_lane_has_no_display_name(self):
        with open(_ANALYSIS) as f:
            jobs = yaml.safe_load(f)["jobs"]
        for lane in _named_lanes("test-cuda"):
            self.assertIn(lane, jobs, "%s is matched by the script but is not a job id" % lane)
            self.assertIsNone(jobs[lane].get("name"),
                              "%s sets a display name the script would not match" % lane)


if __name__ == "__main__":
    unittest.main()
