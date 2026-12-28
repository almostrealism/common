"""Tests for extract-crash-reports.sh.

The script runs after the test step of each CI job. A forked JVM that dies
natively leaves its cause in a surefire ``.dumpstream`` and an
``hs_err_pid*.log``; these tests check that the decisive lines of both reach
the job log (stdout), that the excerpt stays bounded, and that the files are
still collected into the crash-reports directory.
"""
import os
import platform
import shutil
import subprocess
import tempfile
import time
import unittest

_CI_DIR = os.path.dirname(os.path.abspath(__file__))
_SCRIPT = os.path.join(_CI_DIR, "extract-crash-reports.sh")
_FIXTURES = os.path.join(_CI_DIR, "testdata", "crash-reports")
_HS_ERR = "hs_err_pid4242.log"
# Stored under another name: the repository ignores hs_err_pid* files.
_HS_ERR_FIXTURE = os.path.join(_FIXTURES, "fatal-error-report.txt")
_DUMPSTREAM = "2026-11-25T10-00-00_000-jvmRun1.dumpstream"


class ExtractCrashReportsTest(unittest.TestCase):
    """Runs the script against a scratch module tree built from the fixtures."""

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="crash-tree-")
        self.out = tempfile.mkdtemp(prefix="crash-out-")
        self.addCleanup(shutil.rmtree, self.root, True)
        self.addCleanup(shutil.rmtree, self.out, True)
        self.reports = os.path.join(self.root, "engine", "target", "surefire-reports")
        os.makedirs(self.reports)
        self.log = os.path.join(self.root, "mvn-engine-test.log")
        with open(self.log, "w") as f:
            f.write("[ERROR] The forked VM terminated without properly saying goodbye.\n"
                    "[ERROR] Process Exit Code: 134\n"
                    "[ERROR] Crashed tests:\n")

    def place_dumpstream(self, hs_err_path="/nonexistent/hs_err_pid4242.log"):
        """Copy the dumpstream fixture into surefire-reports, naming the given hs_err path."""
        with open(os.path.join(_FIXTURES, _DUMPSTREAM)) as f:
            text = f.read().replace("HS_ERR_PATH", hs_err_path)
        with open(os.path.join(self.reports, _DUMPSTREAM), "w") as f:
            f.write(text)

    def run_script(self, **env_overrides):
        """Run the script from the scratch tree and return its stdout."""
        env = dict(os.environ)
        env["CRASH_REPORT_DIR"] = os.path.join(self.out, "crash-reports")
        env.update(env_overrides)
        result = subprocess.run(["bash", _SCRIPT, self.log], cwd=self.root, env=env,
                                capture_output=True, text=True, timeout=60)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def test_hs_err_excerpt_shows_cause(self):
        shutil.copy(_HS_ERR_FIXTURE, os.path.join(self.root, "engine", _HS_ERR))
        self.place_dumpstream()
        out = self.run_script()
        self.assertIn("hs_err: hs_err_pid4242.log", out)
        self.assertIn("#  SIGABRT (0x6) at pc=0x00007f3a1c49eb2c, pid=4242, tid=4251", out)
        self.assertIn("# Problematic frame:\n# C  [libc.so.6+0x9eb2c]  pthread_kill+0x11c", out)
        self.assertIn('Current thread (0x00007f3a14029b60):  JavaThread "main"', out)
        self.assertIn("siginfo: si_signo: 6 (SIGABRT)", out)
        self.assertIn("C  [libc.so.6+0xadd9e]  free+0x6e", out)
        self.assertIn("C  [GeneratedOperation12.so+0x1a40]  apply+0x80", out)
        # The summary header ends at the first section rule; the rest of the
        # report (command line, registers) stays in the artifact.
        self.assertNotIn("Command Line:", out)
        self.assertNotIn("RAX=", out)
        collected = os.path.join(self.out, "crash-reports", "hs_err", _HS_ERR)
        self.assertTrue(os.path.isfile(collected))

    def test_dumpstream_excerpt_shows_glibc_message(self):
        self.place_dumpstream()
        out = self.run_script()
        self.assertIn("dumpstream: engine-" + _DUMPSTREAM, out)
        self.assertIn("Stream 'free(): invalid pointer'", out)
        self.assertIn("# A fatal error has been detected", out)
        self.assertIn("Stream '# C  [libc.so.6+0x9eb2c]  pthread_kill+0x11c'", out)
        self.assertIn("Stream 'Aborted (core dumped)", out)
        self.assertIn("Stream '# /nonexistent/hs_err_pid4242.log'", out)
        # Timestamp lines carry no cause and are left out of the excerpt.
        self.assertNotIn("# Created at", out)

    def test_hs_err_named_by_fatal_banner_is_collected(self):
        elsewhere = tempfile.mkdtemp(prefix="hs-err-elsewhere-")
        self.addCleanup(shutil.rmtree, elsewhere, True)
        hs_err_path = os.path.join(elsewhere, _HS_ERR)
        shutil.copy(_HS_ERR_FIXTURE, hs_err_path)
        self.place_dumpstream(hs_err_path)
        out = self.run_script()
        self.assertIn("hs_err: hs_err_pid4242.log", out)
        self.assertTrue(os.path.isfile(os.path.join(self.out, "crash-reports", "hs_err", _HS_ERR)))

    def test_symlinked_banner_path_is_refused(self):
        """A banner path that is a symlink must not have its target collected."""
        secret_dir = tempfile.mkdtemp(prefix="hs-err-secret-")
        self.addCleanup(shutil.rmtree, secret_dir, True)
        secret = os.path.join(secret_dir, "id_rsa")
        with open(secret, "w") as f:
            f.write("TOP SECRET KEY MATERIAL\n")
        link = os.path.join(secret_dir, _HS_ERR)
        os.symlink(secret, link)
        self.place_dumpstream(link)
        out = self.run_script()
        collected = os.path.join(self.out, "crash-reports", "hs_err", _HS_ERR)
        self.assertFalse(os.path.exists(collected))
        self.assertNotIn("TOP SECRET KEY MATERIAL", out)

    def make_victim_dir(self):
        """Return a directory outside the output tree holding one file a redirected write would clobber."""
        victim = tempfile.mkdtemp(prefix="crash-victim-")
        self.addCleanup(shutil.rmtree, victim, True)
        with open(os.path.join(victim, _HS_ERR), "w") as f:
            f.write("RUNNER FILE\n")
        return victim

    def assert_victim_untouched(self, victim):
        """The victim directory still holds exactly its one original file."""
        self.assertEqual([_HS_ERR], os.listdir(victim))
        with open(os.path.join(victim, _HS_ERR)) as f:
            self.assertEqual("RUNNER FILE\n", f.read())

    def test_symlinked_output_subdirectory_is_replaced(self):
        """A pre-planted symlink at an output subdirectory cannot redirect collected files."""
        victim = self.make_victim_dir()
        out_dir = os.path.join(self.out, "crash-reports")
        os.makedirs(out_dir)
        os.symlink(victim, os.path.join(out_dir, "hs_err"))
        shutil.copy(_HS_ERR_FIXTURE, os.path.join(self.root, "engine", _HS_ERR))
        self.run_script()
        self.assert_victim_untouched(victim)
        hs_err_dir = os.path.join(out_dir, "hs_err")
        self.assertFalse(os.path.islink(hs_err_dir))
        with open(os.path.join(hs_err_dir, _HS_ERR)) as f, open(_HS_ERR_FIXTURE) as fixture:
            self.assertEqual(fixture.read(), f.read())

    def test_symlinked_output_directory_is_replaced(self):
        """A symlink at the output directory itself is removed, never followed."""
        victim = self.make_victim_dir()
        out_dir = os.path.join(self.out, "crash-reports")
        os.symlink(victim, out_dir)
        shutil.copy(_HS_ERR_FIXTURE, os.path.join(self.root, "engine", _HS_ERR))
        self.run_script()
        self.assert_victim_untouched(victim)
        self.assertFalse(os.path.islink(out_dir))
        self.assertTrue(os.path.isfile(os.path.join(out_dir, "crash-summary.txt")))
        self.assertTrue(os.path.isfile(os.path.join(out_dir, "hs_err", _HS_ERR)))

    def test_stale_output_is_discarded(self):
        """Files left in the output directory before the run are not uploaded as crash evidence."""
        stale = os.path.join(self.out, "crash-reports", "hs_err", "hs_err_pid1.log")
        os.makedirs(os.path.dirname(stale))
        with open(stale, "w") as f:
            f.write("planted\n")
        self.place_dumpstream()
        self.run_script()
        self.assertFalse(os.path.exists(stale))
        self.assertTrue(os.path.isfile(
            os.path.join(self.out, "crash-reports", "dumpstreams", "engine-" + _DUMPSTREAM)))

    def test_root_output_directory_is_rejected(self):
        """CRASH_REPORT_DIR naming the filesystem root fails before anything is removed."""
        for value in ("/", "//", "."):
            env = dict(os.environ, CRASH_REPORT_DIR=value)
            result = subprocess.run(["bash", _SCRIPT, self.log], cwd=self.root, env=env,
                                    capture_output=True, text=True, timeout=60)
            self.assertEqual(1, result.returncode, value)
            self.assertIn("unusable CRASH_REPORT_DIR", result.stderr)
        self.assertTrue(os.path.isfile(self.log))

    def run_script_expecting_refusal(self, out_dir):
        """Run with CRASH_REPORT_DIR at out_dir and assert the script refused it."""
        env = dict(os.environ, CRASH_REPORT_DIR=out_dir)
        result = subprocess.run(["bash", _SCRIPT, self.log], cwd=self.root, env=env,
                                capture_output=True, text=True, timeout=60)
        self.assertEqual(1, result.returncode)
        self.assertIn("holds files this script does not write; refusing to remove it", result.stderr)

    def test_shared_output_directory_is_refused(self):
        """A CRASH_REPORT_DIR holding files the script never writes is left intact."""
        self.place_dumpstream()
        shared = os.path.join(self.out, "shared")
        os.makedirs(os.path.join(shared, "hs_err"))
        with open(os.path.join(shared, "unrelated.txt"), "w") as f:
            f.write("RUNNER FILE\n")
        self.run_script_expecting_refusal(shared)
        self.assertEqual(["hs_err", "unrelated.txt"], sorted(os.listdir(shared)))
        with open(os.path.join(shared, "unrelated.txt")) as f:
            self.assertEqual("RUNNER FILE\n", f.read())

    def test_parent_of_output_tree_is_refused(self):
        """A CRASH_REPORT_DIR one level above a previous output tree is refused, not removed."""
        self.place_dumpstream()
        self.run_script()
        parent = os.path.join(self.out, "crash-reports", "..")
        self.run_script_expecting_refusal(parent)
        self.assertTrue(os.path.isfile(os.path.join(self.out, "crash-reports", "crash-summary.txt")))

    def test_regular_file_at_output_path_is_refused(self):
        """A regular file at CRASH_REPORT_DIR is not deleted to make room for the tree."""
        path = os.path.join(self.out, "crash-reports")
        with open(path, "w") as f:
            f.write("RUNNER FILE\n")
        self.run_script_expecting_refusal(path)
        with open(path) as f:
            self.assertEqual("RUNNER FILE\n", f.read())

    def assert_nested_entry_is_refused(self, relative, make_entry):
        """An output-named tree with one foreign entry at relative is refused and kept whole."""
        shared = os.path.join(self.out, "shared")
        shutil.rmtree(shared, True)
        for sub in ("dumpstreams", "hs_err", "replay", "host"):
            os.makedirs(os.path.join(shared, sub))
        with open(os.path.join(shared, "hs_err", "hs_err_pid1.log"), "w") as f:
            f.write("previous run\n")
        target = os.path.join(shared, relative)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        make_entry(target)
        self.run_script_expecting_refusal(shared)
        self.assertTrue(os.path.lexists(target), relative)
        self.assertTrue(os.path.isfile(os.path.join(shared, "hs_err", "hs_err_pid1.log")))

    def test_unrelated_file_in_output_subdirectory_is_refused(self):
        """A file the script never writes, under a subdirectory it does write, blocks the removal."""
        def write(path):
            with open(path, "w") as f:
                f.write("RUNNER FILE\n")
        for relative in ("hs_err/notes.txt", "dumpstreams/build.log", "replay/hs_err_pid2.log",
                         "host/id_rsa", "host/diagnostic-reports/Safari.ips",
                         "hs_err/hs_err_pid3/inner.log"):
            with self.subTest(relative=relative):
                self.assert_nested_entry_is_refused(relative, write)

    def test_symlink_inside_output_subdirectory_is_refused(self):
        """A symlink below a top-level subdirectory is not something the script writes."""
        victim = self.make_victim_dir()
        self.assert_nested_entry_is_refused(
            "hs_err/hs_err_pid5.log", lambda path: os.symlink(os.path.join(victim, _HS_ERR), path))
        self.assert_victim_untouched(victim)

    def test_complete_previous_output_tree_is_replaced(self):
        """Every kind of file the script writes, host evidence included, is recognised as its own."""
        out_dir = os.path.join(self.out, "crash-reports")
        owned = ("crash-summary.txt", "dumpstreams/engine-a.dumpstream", "hs_err/hs_err_pid1.log",
                 "replay/replay_pid1.log", "host/core-dumps.txt", "host/kernel-log.txt",
                 "host/gpu-status.txt", "host/diagnostic-reports/java-2026.ips")
        for relative in owned:
            path = os.path.join(out_dir, relative)
            os.makedirs(os.path.dirname(path), exist_ok=True)
            with open(path, "w") as f:
                f.write("previous run\n")
        self.place_dumpstream()
        self.run_script()
        self.assertFalse(os.path.exists(os.path.join(out_dir, "replay", "replay_pid1.log")))
        self.assertFalse(os.path.exists(os.path.join(out_dir, "hs_err", "hs_err_pid1.log")))
        self.assertEqual(["engine-" + _DUMPSTREAM], os.listdir(os.path.join(out_dir, "dumpstreams")))

    def test_previous_output_tree_is_replaced(self):
        """A directory holding only the script's own entries is a previous run's output and is rebuilt."""
        self.place_dumpstream()
        self.run_script()
        self.run_script()
        out_dir = os.path.join(self.out, "crash-reports")
        self.assertEqual(["crash-summary.txt", "dumpstreams", "host", "hs_err", "replay"],
                         sorted(os.listdir(out_dir)))
        self.assertEqual(["engine-" + _DUMPSTREAM], os.listdir(os.path.join(out_dir, "dumpstreams")))

    def make_linked_parent(self):
        """Return (link, real): a symlink in the scratch output dir pointing at a real directory elsewhere."""
        real = tempfile.mkdtemp(prefix="crash-real-parent-")
        self.addCleanup(shutil.rmtree, real, True)
        link = os.path.join(self.out, "parent-link")
        os.symlink(real, link)
        return link, real

    def test_previous_output_tree_behind_symlinked_parent_is_replaced(self):
        """A previous output tree reached through a symlinked parent is rebuilt in place, the link kept."""
        link, real = self.make_linked_parent()
        stale = os.path.join(real, "crash-reports", "hs_err", "hs_err_pid1.log")
        os.makedirs(os.path.dirname(stale))
        with open(stale, "w") as f:
            f.write("previous run\n")
        self.place_dumpstream()
        self.run_script(CRASH_REPORT_DIR=os.path.join(link, "crash-reports"))
        self.assertTrue(os.path.islink(link))
        self.assertFalse(os.path.exists(stale))
        self.assertEqual(["engine-" + _DUMPSTREAM],
                         os.listdir(os.path.join(real, "crash-reports", "dumpstreams")))

    def test_foreign_tree_behind_symlinked_parent_is_refused(self):
        """A symlinked parent does not let a tree holding unrelated files pass as script output."""
        link, real = self.make_linked_parent()
        victim = os.path.join(real, "crash-reports")
        os.makedirs(os.path.join(victim, "hs_err"))
        with open(os.path.join(victim, "hs_err", "notes.txt"), "w") as f:
            f.write("RUNNER FILE\n")
        self.run_script_expecting_refusal(os.path.join(link, "crash-reports"))
        with open(os.path.join(victim, "hs_err", "notes.txt")) as f:
            self.assertEqual("RUNNER FILE\n", f.read())

    def test_output_path_resolving_to_root_is_refused(self):
        """A CRASH_REPORT_DIR that resolves to the filesystem root through '..' is never removed."""
        self.run_script_expecting_refusal("/tmp/..")
        self.assertTrue(os.path.isdir("/tmp"))

    def make_diagnostic_reports(self):
        """Give the script a HOME whose DiagnosticReports holds one old and one new java report.

        Returns (home, marker): the old report predates the job-start marker,
        as a report an earlier job on a self-hosted runner left would. Both
        lie within the host-log look-back window, so only the marker tells them apart.
        """
        now = time.time()
        home = self.make_outside_dir("crash-home-")
        reports = os.path.join(home, "Library", "Logs", "DiagnosticReports")
        os.makedirs(reports)
        old = os.path.join(reports, "java-earlier-job.ips")
        with open(old, "w") as f:
            f.write("EARLIER JOB REPORT\n")
        os.utime(old, (now - 120, now - 120))
        marker = os.path.join(home, "crash-job-start")
        with open(marker, "w"):
            pass
        os.utime(marker, (now - 60, now - 60))
        with open(os.path.join(reports, "java-this-job.ips"), "w") as f:
            f.write("THIS JOB REPORT\n")
        with open(os.path.join(reports, "Safari-this-job.ips"), "w") as f:
            f.write("OTHER PROCESS\n")
        return home, marker

    def test_only_this_jobs_diagnostic_reports_are_collected(self):
        """A java report older than the job-start marker belongs to another job and is not uploaded."""
        home, marker = self.make_diagnostic_reports()
        self.place_dumpstream()
        self.run_script(HOME=home, CRASH_JOB_START_FILE=marker)
        collected = os.path.join(self.out, "crash-reports", "host", "diagnostic-reports")
        self.assertEqual(["java-this-job.ips"], os.listdir(collected))

    def test_diagnostic_reports_need_a_job_start_marker(self):
        """Without a marker no report can be attributed to this job, so none is collected."""
        home, _ = self.make_diagnostic_reports()
        self.place_dumpstream()
        for marker in ("", os.path.join(home, "missing-marker")):
            with self.subTest(marker=marker):
                self.run_script(HOME=home, CRASH_JOB_START_FILE=marker)
                host = os.path.join(self.out, "crash-reports", "host")
                self.assertFalse(os.path.exists(os.path.join(host, "diagnostic-reports")))
                with open(os.path.join(self.out, "crash-reports", "crash-summary.txt")) as f:
                    self.assertIn("# WARN: no job start marker (CRASH_JOB_START_FILE); "
                                  "DiagnosticReports not collected", f.read())

    def test_native_frames_bounded(self):
        shutil.copy(_HS_ERR_FIXTURE, os.path.join(self.root, "engine", _HS_ERR))
        out = self.run_script(CRASH_LOG_NATIVE_FRAMES="5")
        self.assertIn("Native frames (first 5):", out)
        self.assertIn("C  [libc.so.6+0xa8fe5]  malloc_printerr+0x15", out)
        self.assertNotIn("_int_free_merge_chunk", out)
        self.assertNotIn("SyntheticFrame", out)

    def test_default_native_frame_bound(self):
        shutil.copy(_HS_ERR_FIXTURE, os.path.join(self.root, "engine", _HS_ERR))
        out = self.run_script()
        frames = [line for line in out.splitlines()
                  if line.startswith(("C  [", "j  ", "J "))]
        self.assertEqual(15, len(frames))

    def test_line_count_and_width_bounded(self):
        self.place_dumpstream()
        out = self.run_script(CRASH_LOG_MAX_LINES="3", CRASH_LOG_LINE_WIDTH="80")
        excerpt = out.split("dumpstream: ", 1)[1].splitlines()[1:]
        excerpt = [line for line in excerpt if line]
        self.assertEqual(3, len(excerpt))
        self.assertTrue(all(len(line) <= 80 for line in excerpt))
        # The 900-character tail of the abort line never reaches the log.
        self.assertNotIn("x" * 100, out)

    def test_file_count_bounded(self):
        for pid in range(1, 4):
            shutil.copy(_HS_ERR_FIXTURE,
                        os.path.join(self.root, "engine", "hs_err_pid%d.log" % pid))
        self.place_dumpstream()
        out = self.run_script(CRASH_LOG_MAX_FILES="2")
        self.assertEqual(2, out.count("──── "))
        self.assertIn("further crash files omitted", out)
        # Every file is still collected for the artifact.
        hs_err_dir = os.path.join(self.out, "crash-reports", "hs_err")
        self.assertEqual(3, len(os.listdir(hs_err_dir)))

    def test_no_crash_prints_nothing(self):
        with open(self.log, "w") as f:
            f.write("[INFO] BUILD SUCCESS\n")
        out = self.run_script()
        self.assertEqual("", out)
        self.assertFalse(os.path.exists(os.path.join(self.out, "crash-reports")))

    def test_replay_file_is_collected(self):
        """A JIT compiler crash's replay file travels with its hs_err log."""
        with open(os.path.join(self.root, "engine", "replay_pid4242.log"), "w") as f:
            f.write("JvmtiExport can_access_local_variables 0\n")
        self.run_script()
        collected = os.path.join(self.out, "crash-reports", "replay", "replay_pid4242.log")
        self.assertTrue(os.path.isfile(collected))
        with open(os.path.join(self.out, "crash-reports", "crash-summary.txt")) as f:
            self.assertIn("replay_pid4242.log", f.read())

    def name_replay_in_log(self, path):
        """Append a JIT compiler crash banner naming the given replay file to the Maven log."""
        with open(self.log, "a") as f:
            f.write("# Compiler replay data is saved as:\n# %s\n" % path)

    def make_outside_dir(self, prefix):
        """Create a directory that run_script's CRASH_TEMP_DIRS does not cover."""
        path = tempfile.mkdtemp(prefix=prefix)
        self.addCleanup(shutil.rmtree, path, True)
        return path

    def write_replay(self, directory, content="JvmtiExport can_access_local_variables 0\n"):
        """Write replay_pid4242.log into a directory and return its path."""
        path = os.path.join(directory, "replay_pid4242.log")
        with open(path, "w") as f:
            f.write(content)
        return path

    def test_replay_named_in_log_within_temp_dir_is_collected(self):
        """A replay file the log names in a CRASH_TEMP_DIRS directory is collected."""
        temp_root = self.make_outside_dir("crash-temp-root-")
        self.name_replay_in_log(self.write_replay(temp_root))
        self.run_script(CRASH_TEMP_DIRS=temp_root)
        collected = os.path.join(self.out, "crash-reports", "replay", "replay_pid4242.log")
        self.assertTrue(os.path.isfile(collected))

    def test_replay_named_in_log_outside_roots_is_refused(self):
        """A log-named path outside the workspace and temp directories is not uploaded."""
        temp_root = self.make_outside_dir("crash-temp-root-")
        outside = self.make_outside_dir("crash-unrelated-")
        replay = self.write_replay(outside, "UNRELATED RUNNER DATA\n")
        self.name_replay_in_log(replay)
        out = self.run_script(CRASH_TEMP_DIRS=temp_root)
        self.assertEqual([], os.listdir(os.path.join(self.out, "crash-reports", "replay")))
        self.assertNotIn("UNRELATED RUNNER DATA", out)
        with open(os.path.join(self.out, "crash-reports", "crash-summary.txt")) as f:
            summary = f.read()
        self.assertIn("# WARN: refusing crash path outside the workspace and temp directories: "
                      + replay, summary)
        self.assertNotIn("## JIT compiler replay files collected", summary)

    def test_replay_behind_symlinked_directory_is_refused(self):
        """A symlinked directory inside a root cannot lead the collector outside it."""
        temp_root = self.make_outside_dir("crash-temp-root-")
        outside = self.make_outside_dir("crash-unrelated-")
        self.write_replay(outside, "UNRELATED RUNNER DATA\n")
        os.symlink(outside, os.path.join(temp_root, "escape"))
        self.name_replay_in_log(os.path.join(temp_root, "escape", "replay_pid4242.log"))
        self.run_script(CRASH_TEMP_DIRS=temp_root)
        self.assertEqual([], os.listdir(os.path.join(self.out, "crash-reports", "replay")))

    def test_replay_named_with_parent_segments_is_refused(self):
        """A ".." segment cannot lead a log-named path out of a root."""
        temp_root = self.make_outside_dir("crash-temp-root-")
        outside = self.make_outside_dir("crash-unrelated-")
        self.write_replay(outside, "UNRELATED RUNNER DATA\n")
        escaping = os.path.join(temp_root, "..", os.path.basename(outside), "replay_pid4242.log")
        self.name_replay_in_log(escaping)
        self.run_script(CRASH_TEMP_DIRS=temp_root)
        self.assertEqual([], os.listdir(os.path.join(self.out, "crash-reports", "replay")))

    def test_collected_file_size_bounded(self):
        shutil.copy(_HS_ERR_FIXTURE, os.path.join(self.root, "engine", _HS_ERR))
        self.run_script(CRASH_MAX_FILE_BYTES="200")
        with open(os.path.join(self.out, "crash-reports", "hs_err", _HS_ERR)) as f:
            text = f.read()
        self.assertIn("truncated to 200 of", text)
        self.assertLess(len(text), 300)

    def test_collected_file_count_bounded(self):
        for pid in range(1, 5):
            shutil.copy(_HS_ERR_FIXTURE,
                        os.path.join(self.root, "engine", "hs_err_pid%d.log" % pid))
        self.run_script(CRASH_MAX_COLLECTED="2")
        hs_err_dir = os.path.join(self.out, "crash-reports", "hs_err")
        self.assertEqual(2, len(os.listdir(hs_err_dir)))

    def test_dumpstream_size_bounded(self):
        """A dumpstream is cut to CRASH_MAX_FILE_BYTES like every other crash file."""
        self.place_dumpstream()
        with open(os.path.join(self.reports, _DUMPSTREAM), "a") as f:
            f.write("filler line\n" * 5000)
        original = os.path.getsize(os.path.join(self.reports, _DUMPSTREAM))
        self.run_script(CRASH_MAX_FILE_BYTES="200")
        collected = os.path.join(self.out, "crash-reports", "dumpstreams", "engine-" + _DUMPSTREAM)
        with open(collected) as f:
            text = f.read()
        self.assertIn("truncated to 200 of %d bytes" % original, text)
        self.assertLess(len(text), 300)

    def test_dumpstream_count_bounded(self):
        """At most CRASH_MAX_COLLECTED dumpstreams are collected; the rest are named as skipped."""
        self.place_dumpstream()
        for n in range(2, 5):
            shutil.copy(os.path.join(self.reports, _DUMPSTREAM),
                        os.path.join(self.reports, "2026-11-25T10-00-00_000-jvmRun%d.dumpstream" % n))
        out = self.run_script(CRASH_MAX_COLLECTED="2")
        dump_dir = os.path.join(self.out, "crash-reports", "dumpstreams")
        names = os.listdir(dump_dir)
        self.assertEqual(2, len(names))
        self.assertTrue(all(name.startswith("engine-") for name in names))
        self.assertIn("dumpstream: engine-", out)
        with open(os.path.join(self.out, "crash-reports", "crash-summary.txt")) as f:
            summary = f.read()
        self.assertIn("## Dumpstream files collected: 2", summary)
        self.assertEqual(2, summary.count("collection limit (2) reached"))

    def test_symlinked_dumpstream_is_refused(self):
        """A symlinked dumpstream must not have its target collected.

        The dumpstream search (``find ... -type f``) does not list a symlink at
        all, so this pins that search; collect_crash_file's own symlink refusal
        is pinned by test_symlink_refusal_is_recorded_in_summary.
        """
        secret_dir = tempfile.mkdtemp(prefix="dumpstream-secret-")
        self.addCleanup(shutil.rmtree, secret_dir, True)
        secret = os.path.join(secret_dir, "id_rsa")
        with open(secret, "w") as f:
            f.write("TOP SECRET KEY MATERIAL\n")
        os.symlink(secret, os.path.join(self.reports, _DUMPSTREAM))
        out = self.run_script()
        dump_dir = os.path.join(self.out, "crash-reports", "dumpstreams")
        self.assertEqual([], os.listdir(dump_dir))
        self.assertNotIn("TOP SECRET KEY MATERIAL", out)

    def test_symlink_refusal_is_recorded_in_summary(self):
        """collect_crash_file refuses a symlinked path and names it in the summary.

        A path named by a fatal-error banner is not filtered by find, so a
        symlink there reaches collect_crash_file itself: removing its symlink
        check would collect the target and drop the warning, failing this test.
        """
        secret_dir = tempfile.mkdtemp(prefix="hs-err-secret-")
        self.addCleanup(shutil.rmtree, secret_dir, True)
        secret = os.path.join(secret_dir, "id_rsa")
        with open(secret, "w") as f:
            f.write("TOP SECRET KEY MATERIAL\n")
        link = os.path.join(secret_dir, _HS_ERR)
        os.symlink(secret, link)
        self.place_dumpstream(link)
        self.run_script()
        with open(os.path.join(self.out, "crash-reports", "crash-summary.txt")) as f:
            summary = f.read()
        self.assertIn("# WARN: refusing symlinked crash path: " + link, summary)
        self.assertNotIn("## hs_err files collected", summary)
        self.assertEqual([], os.listdir(os.path.join(self.out, "crash-reports", "hs_err")))

    def test_host_evidence_written_on_crash(self):
        self.place_dumpstream()
        self.run_script()
        host = os.path.join(self.out, "crash-reports", "host")
        with open(os.path.join(host, "core-dumps.txt")) as f:
            self.assertIn("ulimit -c:", f.read())
        self.assertTrue(os.path.isfile(os.path.join(host, "kernel-log.txt")))

    def test_step_summary_names_artifact(self):
        self.place_dumpstream()
        summary = os.path.join(self.out, "step-summary.md")
        self.run_script(GITHUB_STEP_SUMMARY=summary,
                        CRASH_REPORT_ARTIFACT="crash-reports-cl-group-1")
        with open(summary) as f:
            text = f.read()
        self.assertIn("`crash-reports-cl-group-1`", text)
        self.assertIn("- `crash-summary.txt`", text)
        self.assertIn("- `dumpstreams/engine-" + _DUMPSTREAM + "`", text)
        self.assertIn("- `host/core-dumps.txt`", text)

    def path_without_timeout(self, slow_commands):
        """Return a PATH with every host command except timeout and gtimeout,
        where each of ``slow_commands`` is replaced by one that hangs."""
        bin_dir = os.path.join(self.root, "bin")
        os.makedirs(bin_dir)
        excluded = {"timeout", "gtimeout"} | set(slow_commands)
        for directory in os.environ.get("PATH", "").split(os.pathsep):
            if not os.path.isdir(directory):
                continue
            for name in os.listdir(directory):
                target = os.path.join(bin_dir, name)
                source = os.path.join(directory, name)
                if name in excluded or os.path.lexists(target) or not os.access(source, os.X_OK):
                    continue
                os.symlink(source, target)
        for name in slow_commands:
            fake = os.path.join(bin_dir, name)
            with open(fake, "w") as f:
                f.write("#!/bin/bash\necho '%s started'\nexec sleep 300\n" % name)
            os.chmod(fake, 0o755)
        return bin_dir

    def test_slow_host_command_is_cut_off_without_timeout_command(self):
        """A hanging host log capture is cut off even where neither timeout
        nor gtimeout exists, as on stock macOS, so the always() extract step
        cannot stall after a crash. The script captures the kernel log with
        ``log show`` on macOS and ``journalctl``/``dmesg`` elsewhere, so the
        last capture command the section must reach depends on the host."""
        last_capture = "$ log show" if platform.system() == "Darwin" else "$ dmesg"
        self.place_dumpstream()
        path = self.path_without_timeout(["dmesg", "journalctl", "log"])
        start = time.monotonic()
        self.run_script(PATH=path, CRASH_HOST_COMMAND_TIMEOUT="2")
        self.assertLess(time.monotonic() - start, 30)
        with open(os.path.join(self.out, "crash-reports", "host", "kernel-log.txt")) as f:
            self.assertIn(last_capture, f.read())

    def test_no_crash_leaves_step_summary_alone(self):
        with open(self.log, "w") as f:
            f.write("[INFO] BUILD SUCCESS\n")
        summary = os.path.join(self.out, "step-summary.md")
        self.run_script(GITHUB_STEP_SUMMARY=summary,
                        CRASH_REPORT_ARTIFACT="crash-reports-cl-group-1")
        self.assertFalse(os.path.exists(summary))


if __name__ == "__main__":
    unittest.main()
