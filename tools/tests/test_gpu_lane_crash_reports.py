"""Guard: every test lane in analysis.yaml collects the evidence of a JVM crash.

A forked test JVM that dies natively (a SIGABRT or SIGSEGV in a GPU driver, a
JIT compiler crash) produces no surefire XML; its cause is in the Maven console
output, the surefire ``.dumpstream``, the JVM's ``hs_err_pid*.log`` and replay
file, and the host's kernel log. ``tools/ci/extract-crash-reports.sh`` gathers
those from the teed Maven logs. Only the CPU lanes ran it at first, so a crash
on the OpenCL lane left nothing to read. These checks hold every lane to the
same wiring:

- every Maven test step runs under ``pipefail`` and tees its output to
  ``${{ runner.temp }}/mvn-*.log``, where the extraction step finds it;
- an ``always()`` extraction step names the artifact it fills, so the job
  summary can name it too;
- an upload of a ``crash-reports-*`` artifact with that name and a short
  retention, run only when the extraction succeeded: the script exits 1 and
  leaves ``CRASH_REPORT_DIR`` untouched when it holds files the script did not
  write, and that directory must not be published.

The ``auto-resolve`` job downloads every ``crash-reports-*`` artifact into its own
directory, so one lane's ``crash-summary.txt`` cannot overwrite another's.
"""

import os
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")

_GPU_LANE_ARTIFACTS = {
    "test-mac": "crash-reports-mac-group-${{ matrix.group }}",
    "test-media-mac": "crash-reports-media-mac-group-${{ matrix.group }}",
    "test-cl": "crash-reports-cl-group-${{ matrix.group }}",
    "test-media-cl": "crash-reports-media-cl-group-${{ matrix.group }}",
    "test-cuda": "crash-reports-cuda-group-${{ matrix.group }}",
    "test-media-cuda": "crash-reports-media-cuda-group-${{ matrix.group }}",
}

# The CPU lanes keep their crash reports longer, but name them in the job
# summary the same way.
_CPU_LANE_ARTIFACTS = {
    "test": "crash-reports-cpu",
    "test-media": "crash-reports-media",
}

# The lanes on self-hosted macOS runners, whose DiagnosticReports outlive a job.
_MACOS_LANES = ("test-mac", "test-media-mac")

# The condition every crash-report upload runs under.
_UPLOAD_IF = "always() && steps.extract-crash-reports.outcome == 'success'"

# The longest retention a GPU lane's crash reports may have, in days.
_MAX_RETENTION_DAYS = 3


def _jobs():
    with open(_WORKFLOW) as f:
        return yaml.safe_load(f)["jobs"]


def _step(job, name):
    """The job's single step with the given name."""
    matches = [s for s in job["steps"] if s.get("name") == name]
    if len(matches) != 1:
        raise AssertionError("expected one %r step, found %d" % (name, len(matches)))
    return matches[0]


class GpuLaneCrashReportsTest(unittest.TestCase):
    def setUp(self):
        self.jobs = _jobs()

    def test_every_maven_test_step_is_teed(self):
        for job_name in _GPU_LANE_ARTIFACTS:
            for step in self.jobs[job_name]["steps"]:
                run = step.get("run", "")
                if "mvn test" not in run:
                    continue
                with self.subTest(job=job_name, step=step["name"]):
                    self.assertIn("set -o pipefail", run)
                    self.assertRegex(run, r'2>&1 \| tee "\$\{\{ runner\.temp \}\}/mvn-[a-z-]+-test\.log"')

    def test_crash_reports_are_extracted_and_uploaded(self):
        for job_name, artifact in _GPU_LANE_ARTIFACTS.items():
            job = self.jobs[job_name]
            with self.subTest(job=job_name):
                extract = _step(job, "Extract crash reports")
                self.assertEqual("always()", extract["if"])
                self.assertEqual("extract-crash-reports", extract["id"])
                self.assertIn("./tools/ci/extract-crash-reports.sh", extract["run"])
                self.assertIn('"${{ runner.temp }}"/mvn-*.log', extract["run"])
                self.assertEqual(artifact, extract["env"]["CRASH_REPORT_ARTIFACT"])
                crash_dir = extract["env"]["CRASH_REPORT_DIR"]

                upload = _step(job, "Upload Crash Reports")
                self.assertEqual(_UPLOAD_IF, upload["if"])
                self.assertEqual("actions/upload-artifact@v4", upload["uses"])
                self.assertEqual(artifact, upload["with"]["name"])
                self.assertEqual(crash_dir + "/", upload["with"]["path"])
                self.assertTrue(upload["with"]["overwrite"])
                self.assertEqual("ignore", upload["with"]["if-no-files-found"])
                self.assertLessEqual(upload["with"]["retention-days"], _MAX_RETENTION_DAYS)

                names = [s.get("name") for s in job["steps"]]
                last_test = max(i for i, s in enumerate(job["steps"])
                                if "mvn test" in s.get("run", ""))
                self.assertLess(last_test, names.index("Extract crash reports"))
                self.assertLess(names.index("Extract crash reports"),
                                names.index("Upload Crash Reports"))

    def test_macos_lanes_mark_the_job_start_before_testing(self):
        """A macOS lane collects only the DiagnosticReports newer than a marker touched before its tests."""
        for job_name in _MACOS_LANES:
            job = self.jobs[job_name]
            with self.subTest(job=job_name):
                mark = _step(job, "Mark job start")
                marker = _step(job, "Extract crash reports")["env"]["CRASH_JOB_START_FILE"]
                self.assertEqual('touch "%s"' % marker, mark["run"].strip())
                self.assertTrue(marker.startswith("${{ runner.temp }}/"))
                self.assertNotIn("if", mark)
                first_test = min(i for i, s in enumerate(job["steps"])
                                 if "mvn test" in s.get("run", ""))
                self.assertLess(job["steps"].index(mark), first_test)

    def test_cpu_lanes_name_their_artifact_in_the_summary(self):
        for job_name, artifact in _CPU_LANE_ARTIFACTS.items():
            job = self.jobs[job_name]
            with self.subTest(job=job_name):
                extract = _step(job, "Extract crash reports")
                self.assertEqual("always()", extract["if"])
                self.assertEqual(artifact, extract["env"]["CRASH_REPORT_ARTIFACT"])
                upload = _step(job, "Upload Crash Reports")
                self.assertEqual(artifact, upload["with"]["name"])
                self.assertEqual(extract["env"]["CRASH_REPORT_DIR"] + "/", upload["with"]["path"])

    def test_upload_skips_a_refused_output_dir(self):
        """No lane publishes the output dir when extraction failed, e.g. refused a foreign directory."""
        for job_name in list(_GPU_LANE_ARTIFACTS) + list(_CPU_LANE_ARTIFACTS):
            job = self.jobs[job_name]
            with self.subTest(job=job_name):
                extract = _step(job, "Extract crash reports")
                upload = _step(job, "Upload Crash Reports")
                self.assertIn("steps.%s.outcome == 'success'" % extract["id"], upload["if"])

    def test_analysis_keeps_each_artifact_apart(self):
        download = _step(self.jobs["auto-resolve"], "Download Crash Reports")
        self.assertEqual("crash-reports-*", download["with"]["pattern"])
        self.assertFalse(download["with"]["merge-multiple"])


if __name__ == "__main__":
    unittest.main()
