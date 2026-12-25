"""Unit tests for ar-test-runner reliability fixes.

Covers:
- Fix 1 (durable monitor): the external watcher subprocess updates
  metadata.json with a terminal status when the python parent dies
  before the in-process daemon thread can run.
- Fix 1 (atexit fallback): the atexit handler marks active runs as
  ``abandoned`` when the python process exits cleanly.
- Fix 3 (default timeout): start_test_run defaults to ``timeout_minutes=15``.
"""

import asyncio
import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta
from pathlib import Path
from unittest.mock import MagicMock, patch

_SERVER_DIR = Path(__file__).resolve().parent
if str(_SERVER_DIR) not in sys.path:
    sys.path.insert(0, str(_SERVER_DIR))

# Not `import server`: that name is claimed by several MCP server
# directories at once. See server_under_test for why.
from server_under_test import server  # noqa: E402
import reports  # noqa: E402
import watcher  # noqa: E402


def _write_metadata(metadata_path: Path, **fields) -> None:
    metadata = {
        "run_id": "test0001",
        "config": {},
        "status": "running",
        "started_at": datetime.now().isoformat(),
        "completed_at": None,
        "exit_code": None,
        "pid": 0,
        "command": "",
    }
    metadata.update(fields)
    metadata_path.parent.mkdir(parents=True, exist_ok=True)
    with open(metadata_path, "w") as f:
        json.dump(metadata, f)


class DefaultTimeoutTest(unittest.TestCase):
    """Fix 3: timeout_minutes default is 15, not 30."""

    def test_default_timeout_is_15(self):
        self.assertEqual(15, server.DEFAULT_TIMEOUT)

    def test_runconfig_default_matches_constant(self):
        config = server.RunConfig()
        self.assertEqual(server.DEFAULT_TIMEOUT, config.timeout_minutes)
        self.assertEqual(15, config.timeout_minutes)

    def test_start_test_run_path_uses_default_timeout(self):
        """The MCP call_tool dispatch reads ``DEFAULT_TIMEOUT`` from server."""
        # Verify the constant the dispatch falls back to is 15.
        # (start_test_run dispatch passes ``arguments.get("timeout_minutes",
        # DEFAULT_TIMEOUT)`` to RunConfig.)
        self.assertEqual(15, server.DEFAULT_TIMEOUT)


class RemainingTimeoutBudgetTest(unittest.TestCase):
    """``_remaining_timeout_seconds`` subtracts preflight's elapsed time from
    the run's configured timeout, so the test process's own timer does not
    re-grant the full budget on top of what preflight already spent.
    Regression coverage for the fix: ``start_run`` used to pass
    ``config.timeout_minutes * 60`` to preflight AND then arm the test
    process's timer with the same full value again, letting a run capped
    at 40 minutes occupy the runner for close to 80.
    """

    def test_no_timeout_minutes_returns_none(self):
        self.assertIsNone(server._remaining_timeout_seconds(None, 5.0))

    def test_zero_timeout_minutes_returns_none(self):
        self.assertIsNone(server._remaining_timeout_seconds(0, 5.0))

    def test_no_preflight_time_returns_full_budget(self):
        self.assertEqual(2400.0, server._remaining_timeout_seconds(40, 0.0))

    def test_preflight_time_subtracted_from_budget(self):
        # 40 minutes total, 5 minutes (300s) spent on preflight -> 35 minutes left.
        self.assertEqual(2100.0, server._remaining_timeout_seconds(40, 300.0))

    def test_preflight_time_exceeding_budget_clamped_to_zero(self):
        # Preflight itself is capped at the same budget by start_run, but a
        # run this close to the ceiling must still arm a (near-instant)
        # timer rather than a negative one or none at all.
        self.assertEqual(0.0, server._remaining_timeout_seconds(40, 5000.0))

    def test_preflight_time_exactly_equal_to_budget_clamped_to_zero(self):
        self.assertEqual(0.0, server._remaining_timeout_seconds(40, 2400.0))


class JmxMonitoringJvmArgsTest(unittest.TestCase):
    """jmx_monitoring must not inject startup JVM flags.

    Both -XX:StartFlightRecording and -XX:NativeMemoryTracking break this
    project's surefire-forked JVM (the former corrupts the surefire channel
    by writing to stdout; the latter aborts the JVM when the JNI hardware
    library loads). jmx_monitoring's only job is to enable forked-PID
    discovery so ar-jmx tools can attach at runtime via jcmd.
    """

    def setUp(self):
        self._runner = server.TestRunner()
        self._tmpdir = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self._tmpdir, ignore_errors=True)

    def _arg_line(self, cmd):
        for arg in cmd:
            if arg.startswith("-DargLine="):
                return arg
        return ""

    def test_jmx_monitoring_injects_no_startup_flags(self):
        config = server.RunConfig(module="utils", jmx_monitoring=True)
        cmd = self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="r1")
        arg_line = self._arg_line(cmd)
        self.assertNotIn("StartFlightRecording", arg_line)
        self.assertNotIn("NativeMemoryTracking", arg_line)

    def test_jmx_monitoring_off_injects_no_startup_flags(self):
        config = server.RunConfig(module="utils", jmx_monitoring=False)
        cmd = self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="r2")
        arg_line = self._arg_line(cmd)
        self.assertNotIn("StartFlightRecording", arg_line)
        self.assertNotIn("NativeMemoryTracking", arg_line)

    def test_explicit_jvm_args_still_forwarded(self):
        config = server.RunConfig(
            module="utils", jmx_monitoring=True, jvm_args=["-Xmx4g"])
        cmd = self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="r3")
        self.assertIn("-Xmx4g", self._arg_line(cmd))

    def test_test_group_injects_group_properties(self):
        config = server.RunConfig(module="engine/utils", test_group=5, test_groups=7)
        cmd = self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="g1")
        self.assertIn("-DAR_TEST_GROUP=5", cmd)
        self.assertIn("-DAR_TEST_GROUPS=7", cmd)

    def test_test_group_suppresses_test_filter(self):
        # A group run must run the whole module so grouped classes share a JVM;
        # a -Dtest filter would defeat that, so it is omitted when test_group is set.
        config = server.RunConfig(
            module="engine/utils", test_group=5, test_groups=7,
            test_classes=["org.example.FooTest"])
        cmd = self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="g2")
        self.assertFalse(any(part.startswith("-Dtest=") for part in cmd))

    def test_no_group_properties_when_unset(self):
        config = server.RunConfig(module="engine/utils")
        cmd = self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="g3")
        self.assertFalse(any("AR_TEST_GROUP" in part for part in cmd))

    def _dtest(self, cmd):
        for part in cmd:
            if part.startswith("-Dtest="):
                return part[len("-Dtest="):]
        return None

    def test_test_classes_and_methods_merge_into_one_dtest(self):
        # The validator permits a bounded mix of test_classes and test_methods,
        # so the command builder must merge both into one -Dtest rather than
        # letting one silently drop the other.
        config = server.RunConfig(
            module="engine/utils",
            test_classes=["FooTest", "BarTest"],
            test_methods=[{"class": "BazTest", "method": "qux"}])
        cmd = self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="m1")
        dtest_parts = [p for p in cmd if p.startswith("-Dtest=")]
        self.assertEqual(1, len(dtest_parts))
        selectors = self._dtest(cmd).split(",")
        self.assertEqual(["FooTest", "BarTest", "BazTest#qux"], selectors)


class JvmArgsReachForkTest(unittest.TestCase):
    """Every jvm_args entry must reach the forked JVM, in order.

    Regression for the defect where only the first jvm_args entry reached the
    forked surefire JVM's argLine and every later entry silently became a
    separate Maven -D property that never influenced the test JVM. The fix is
    structural: build_maven_command space-joins all entries into a single
    ``-DargLine=`` element, and start_run passes the command to
    subprocess.Popen as a list (no shell), so that element reaches Maven whole
    and surefire's argLine carries every entry. These tests pin that the
    command carries exactly one argLine element holding every entry in order,
    that no entry leaks as its own command token, and that arg_line_value --
    the value start_run records in run metadata -- reports that same set.
    """

    def setUp(self):
        self._runner = server.TestRunner()
        self._tmpdir = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self._tmpdir, ignore_errors=True)

    def _build(self, jvm_args):
        config = server.RunConfig(
            module="engine/utils", jvm_args=jvm_args,
            test_classes=["FooTest"])
        return self._runner.build_maven_command(
            config, run_dir=Path(self._tmpdir), run_id="j1")

    def test_all_jvm_args_join_into_one_argline_in_order(self):
        jvm_args = ["-Xmx4g", "-XX:+UseZGC", "-Dfoo=bar"]
        cmd = self._build(jvm_args)
        argline_parts = [p for p in cmd if p.startswith(server.ARG_LINE_PREFIX)]
        self.assertEqual(1, len(argline_parts))
        self.assertEqual(
            server.ARG_LINE_PREFIX + "-Xmx4g -XX:+UseZGC -Dfoo=bar",
            argline_parts[0])

    def test_no_jvm_arg_leaks_as_a_separate_token(self):
        # The exact symptom of the bug: a later entry appearing as its own
        # command token, which Maven reads as a separate -D property/goal that
        # never reaches the fork. Every entry must live inside the one argLine.
        jvm_args = ["-Xmx4g", "-XX:+UseZGC", "-Dfoo=bar"]
        cmd = self._build(jvm_args)
        argline = server.TestRunner.arg_line_value(cmd)
        for part in cmd:
            if part == server.ARG_LINE_PREFIX + argline:
                continue
            self.assertNotIn(
                part, jvm_args,
                f"jvm_arg {part!r} leaked as its own command token")

    def test_arg_line_value_reports_every_entry(self):
        # arg_line_value is what start_run records in run metadata, so a caller
        # can confirm each entry reached the fork. It must report the full
        # joined set, not just the first entry.
        jvm_args = ["-Xmx4g", "-XX:+UseZGC", "-Dfoo=bar"]
        cmd = self._build(jvm_args)
        self.assertEqual(
            "-Xmx4g -XX:+UseZGC -Dfoo=bar",
            server.TestRunner.arg_line_value(cmd))

    def test_arg_line_value_empty_without_jvm_args(self):
        cmd = self._build([])
        self.assertFalse(any(p.startswith(server.ARG_LINE_PREFIX) for p in cmd))
        self.assertEqual("", server.TestRunner.arg_line_value(cmd))

    def test_run_metadata_carries_arg_line_field(self):
        # The field must exist (defaulting to empty) so every metadata record
        # start_run writes can report the effective fork arguments.
        metadata = server.RunMetadata(
            run_id="r", config={}, status="running",
            started_at=datetime.now().isoformat())
        self.assertEqual("", metadata.arg_line)


class StartTestRunArgLineResponseTest(unittest.TestCase):
    """The start_test_run dispatch response always carries ``arg_line``.

    ``JvmArgsReachForkTest`` pins ``build_maven_command``/``arg_line_value``
    directly, but the value a caller actually reads back is the ``arg_line``
    field of the dispatch response, which the ``start_test_run`` handler
    computes itself as ``" ".join(jvm_args)`` from the validated arguments --
    a separate code path from metadata. These tests exercise that path
    through ``call_tool`` so a regression that drops or miscomputes
    ``response["arg_line"]`` is caught, for both populated and empty
    ``jvm_args``. ``start_run`` and ``in_flight`` are mocked so no Maven
    process is spawned; the field is derived before ``start_run`` runs and
    is independent of its return value.
    """

    def _dispatch(self, arguments):
        with patch.object(server.runner, "start_run",
                          return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            result = asyncio.run(server.call_tool("start_test_run", arguments))
            mock_start.assert_called_once()
        return json.loads(result[0].text)

    def test_populated_jvm_args_are_joined_in_order(self):
        response = self._dispatch({
            "module": "engine/utils",
            "test_classes": ["FooTest#bar"],
            "jvm_args": ["-Xmx4g", "-XX:+UseZGC", "-Dfoo=bar"],
        })
        self.assertEqual("-Xmx4g -XX:+UseZGC -Dfoo=bar", response["arg_line"])

    def test_single_jvm_arg_is_reported_verbatim(self):
        response = self._dispatch({
            "module": "engine/utils",
            "test_classes": ["FooTest#bar"],
            "jvm_args": ["-Xmx4g"],
        })
        self.assertEqual("-Xmx4g", response["arg_line"])

    def test_empty_jvm_args_yield_empty_string_not_missing_field(self):
        # The field must be present and empty -- not absent -- so a caller has
        # one stable response shape and never has to special-case the no-args
        # run. A regression that only set arg_line when jvm_args was truthy
        # would fail the presence assertion here.
        response = self._dispatch({
            "module": "engine/utils",
            "test_classes": ["FooTest#bar"],
        })
        self.assertIn("arg_line", response)
        self.assertEqual("", response["arg_line"])

    def test_arg_line_matches_metadata_arg_line_value(self):
        # The response's arg_line and the command's recorded arg_line_value are
        # two independent computations of the same set; they must agree, since
        # a caller comparing the response against the run's metadata relies on
        # it. Build the command the same way the dispatch does and confirm the
        # join matches arg_line_value.
        jvm_args = ["-Xmx4g", "-XX:+UseZGC", "-Dfoo=bar"]
        response = self._dispatch({
            "module": "engine/utils",
            "test_classes": ["FooTest#bar"],
            "jvm_args": jvm_args,
        })
        config = server.RunConfig(module="engine/utils", jvm_args=jvm_args,
                                  test_classes=["FooTest"])
        tmpdir = tempfile.mkdtemp()
        try:
            cmd = server.TestRunner().build_maven_command(
                config, run_dir=Path(tmpdir), run_id="a1")
            self.assertEqual(
                server.TestRunner.arg_line_value(cmd), response["arg_line"])
        finally:
            shutil.rmtree(tmpdir, ignore_errors=True)


class DegradedConfigTest(unittest.TestCase):
    """Retrying without JMX must change only whether JMX is on.

    The retry runs Maven in the project the caller asked for, so a rebuilt
    configuration that lost the project would direct generated output into a
    different checkout than the one being built. That is what happened while
    the two retry paths each restated the configuration by hand.
    """

    def setUp(self):
        self._runner = server.TestRunner()
        self._tmpdir = tempfile.mkdtemp()

    def tearDown(self):
        shutil.rmtree(self._tmpdir, ignore_errors=True)

    def _config(self):
        return server.RunConfig(
            depth=3,
            project="../elsewhere",
            module="app",
            test_classes=["FooTest"],
            test_methods=[{"class": "FooTest", "method": "bar"}],
            timeout_minutes=7,
            jvm_args=["-Xmx4g"],
            profile="pipeline",
            jmx_monitoring=True,
            jfr_settings="profile",
            repetitions=4,
            test_group=2,
            test_groups=8,
        )

    def test_only_jmx_monitoring_differs(self):
        original = self._config()
        degraded = original.without_jmx()

        self.assertFalse(degraded.jmx_monitoring)
        self.assertTrue(original.jmx_monitoring, "the original must not be mutated")

        for field_name in ("depth", "project", "module", "test_classes",
                           "test_methods", "timeout_minutes", "jvm_args",
                           "profile", "jfr_settings", "repetitions",
                           "test_group", "test_groups"):
            self.assertEqual(getattr(original, field_name),
                             getattr(degraded, field_name),
                             f"{field_name} was not carried across")

    def test_mutable_fields_are_copied(self):
        """The retry must not be able to alter the configuration it came from."""
        original = self._config()
        degraded = original.without_jmx()

        degraded.test_classes.append("BarTest")
        degraded.jvm_args.append("-Xms1g")

        self.assertEqual(["FooTest"], original.test_classes)
        self.assertEqual(["-Xmx4g"], original.jvm_args)

    def test_retry_command_targets_the_original_project(self):
        """The generated-output directory must sit under the project being built.

        A root that is resolved rather than invented, because resolution
        rejects a directory that holds no pom.xml.
        """
        elsewhere = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, elsewhere, True)
        (elsewhere / "pom.xml").write_text("<project/>")

        original = server.RunConfig(project=str(elsewhere), module="app",
                                    jmx_monitoring=True)
        degraded = original.without_jmx()
        cmd = self._runner.build_maven_command(
            degraded, run_dir=Path(self._tmpdir), run_id="d1")

        output_dir = next(part for part in cmd
                          if part.startswith("-DAR_INSTRUCTION_SET_OUTPUT_DIR="))

        self.assertEqual(
            "-DAR_INSTRUCTION_SET_OUTPUT_DIR="
            + str(elsewhere.resolve() / "app" / "results" / "d1"),
            output_dir)


class WatchCompletionSignatureTest(unittest.TestCase):
    """Finalising a run reads the project it targeted, so the config is required.

    The JMX retry previously started its watcher without one. Nothing failed
    until the retried tests had finished and the watcher went to collect their
    reports, at which point it raised and the reports were never gathered.
    """

    def test_config_and_run_dir_are_required(self):
        import inspect

        parameters = inspect.signature(server.TestRunner._watch_completion).parameters

        for name in ("config", "run_dir"):
            self.assertIs(parameters[name].default, inspect.Parameter.empty,
                          f"{name} must be required so a caller cannot omit it")


class WatcherInferStatusTest(unittest.TestCase):
    """Fix 1: watcher.infer_exit_status reads BUILD SUCCESS / BUILD FAILURE."""

    def setUp(self):
        self._tmpdir = tempfile.mkdtemp()
        self._output = Path(self._tmpdir) / "output.txt"

    def tearDown(self):
        shutil.rmtree(self._tmpdir, ignore_errors=True)

    def test_build_success_returns_completed(self):
        self._output.write_text("...maven output...\nBUILD SUCCESS\nTotal time: 3 s\n")
        self.assertEqual("completed", watcher.infer_exit_status(self._output))

    def test_build_failure_returns_failed(self):
        self._output.write_text("...maven output...\nBUILD FAILURE\nTotal time: 3 s\n")
        self.assertEqual("failed", watcher.infer_exit_status(self._output))

    def test_missing_file_returns_failed(self):
        self.assertEqual("failed", watcher.infer_exit_status(self._output))

    def test_neither_marker_returns_failed(self):
        self._output.write_text("ambiguous output, no markers\n")
        self.assertEqual("failed", watcher.infer_exit_status(self._output))


class WatcherProcessTest(unittest.TestCase):
    """Fix 1: the watcher subprocess writes terminal metadata after the
    fake-maven PID dies, simulating ar-test-runner being killed mid-run.
    """

    def setUp(self):
        self._tmpdir = Path(tempfile.mkdtemp())
        self._run_dir = self._tmpdir / "runs" / "fakerun1"
        self._run_dir.mkdir(parents=True)
        self._metadata = self._run_dir / "metadata.json"
        self._output = self._run_dir / "output.txt"
        self._reports = self._run_dir / "reports"

    def tearDown(self):
        shutil.rmtree(self._tmpdir, ignore_errors=True)

    def test_watcher_finalizes_metadata_after_maven_exits(self):
        """Spawn a short-lived process; wait for the watcher to finalize."""
        # Start a fake maven that exits in 1 second.
        fake_maven = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(1)"]
        )
        try:
            self._output.write_text("[fake maven output]\nBUILD SUCCESS\n")
            _write_metadata(self._metadata, pid=fake_maven.pid)

            # Spawn the watcher as the test does in production: detached.
            watcher_proc = subprocess.Popen(
                [sys.executable, str(_SERVER_DIR / "watcher.py"),
                 str(fake_maven.pid), str(self._metadata), str(self._output),
                 str(self._reports), str(self._tmpdir), "module-x"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                start_new_session=True,
            )

            # Wait for the fake maven to finish, then for the watcher to
            # update metadata. The grace window is 5s; allow a generous
            # margin for slow CI machines.
            fake_maven.wait()
            deadline = time.monotonic() + 30.0
            final_status = None
            while time.monotonic() < deadline:
                with open(self._metadata) as f:
                    metadata = json.load(f)
                if metadata.get("status") in ("completed", "failed", "timeout", "cancelled"):
                    final_status = metadata.get("status")
                    break
                time.sleep(0.5)

            watcher_proc.wait(timeout=15)
            self.assertEqual("completed", final_status,
                             f"watcher did not finalize metadata: {metadata}")
            self.assertEqual("watcher_process", metadata.get("completion_source"))
        finally:
            if fake_maven.poll() is None:
                fake_maven.terminate()

    def test_watcher_bails_when_pid_changes(self):
        """If metadata.pid no longer matches maven_pid, the watcher must not write."""
        fake_maven = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(1)"]
        )
        try:
            self._output.write_text("BUILD SUCCESS\n")
            # Metadata records a DIFFERENT pid than what the watcher is given.
            _write_metadata(self._metadata, pid=fake_maven.pid + 999_999)

            watcher_proc = subprocess.Popen(
                [sys.executable, str(_SERVER_DIR / "watcher.py"),
                 str(fake_maven.pid), str(self._metadata), str(self._output),
                 str(self._reports), str(self._tmpdir), "module-x"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            fake_maven.wait()
            watcher_proc.wait(timeout=30)

            # Status must remain "running" because the watcher should have bailed.
            with open(self._metadata) as f:
                metadata = json.load(f)
            self.assertEqual("running", metadata.get("status"))
            self.assertNotIn("completion_source", metadata)
        finally:
            if fake_maven.poll() is None:
                fake_maven.terminate()

    def test_watcher_does_nothing_if_thread_already_finalized(self):
        """If the in-process daemon thread already wrote terminal status, the
        watcher must observe and exit without overwriting."""
        fake_maven = subprocess.Popen(
            [sys.executable, "-c", "import time; time.sleep(1)"]
        )
        try:
            self._output.write_text("BUILD SUCCESS\n")
            _write_metadata(self._metadata, pid=fake_maven.pid,
                            status="completed",
                            completed_at=datetime.now().isoformat(),
                            exit_code=0)

            watcher_proc = subprocess.Popen(
                [sys.executable, str(_SERVER_DIR / "watcher.py"),
                 str(fake_maven.pid), str(self._metadata), str(self._output),
                 str(self._reports), str(self._tmpdir), "module-x"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            fake_maven.wait()
            watcher_proc.wait(timeout=30)

            with open(self._metadata) as f:
                metadata = json.load(f)
            # No mutation: completion_source must NOT be set.
            self.assertEqual("completed", metadata.get("status"))
            self.assertEqual(0, metadata.get("exit_code"))
            self.assertNotIn("completion_source", metadata)
        finally:
            if fake_maven.poll() is None:
                fake_maven.terminate()


class AbandonRunningRunsTest(unittest.TestCase):
    """Fix 1 (Option B): the atexit-style abandon_running_runs sweep marks
    running runs as ``abandoned`` and leaves terminal runs untouched.
    """

    def setUp(self):
        self._tmpdir = Path(tempfile.mkdtemp())
        self._patcher = patch.object(server, "RUNS_DIR", self._tmpdir)
        self._patcher.start()
        self._runner = server.TestRunner()

    def tearDown(self):
        self._patcher.stop()
        shutil.rmtree(self._tmpdir, ignore_errors=True)

    def _make_run(self, run_id: str, status: str) -> Path:
        run_dir = self._tmpdir / run_id
        run_dir.mkdir(parents=True)
        _write_metadata(run_dir / "metadata.json", run_id=run_id, status=status)
        return run_dir

    def test_running_run_becomes_abandoned(self):
        self._make_run("ab000001", "running")
        result = self._runner.abandon_running_runs()
        self.assertEqual(["ab000001"], result)
        with open(self._tmpdir / "ab000001" / "metadata.json") as f:
            metadata = json.load(f)
        self.assertEqual("abandoned", metadata["status"])
        self.assertIn("abandoned_at", metadata)
        self.assertIn("abandoned_reason", metadata)

    def test_pending_run_becomes_abandoned(self):
        self._make_run("ab000002", "pending")
        result = self._runner.abandon_running_runs()
        self.assertEqual(["ab000002"], result)

    def test_terminal_run_left_alone(self):
        for i, status in enumerate(("completed", "failed", "timeout", "cancelled")):
            self._make_run(f"ab1000{i:02d}", status)
        result = self._runner.abandon_running_runs()
        self.assertEqual([], result)
        # All four run metadata files remain at their original status.
        for i, status in enumerate(("completed", "failed", "timeout", "cancelled")):
            with open(self._tmpdir / f"ab1000{i:02d}" / "metadata.json") as f:
                metadata = json.load(f)
            self.assertEqual(status, metadata["status"])

    def test_already_abandoned_left_alone(self):
        self._make_run("ab000003", "abandoned")
        result = self._runner.abandon_running_runs()
        self.assertEqual([], result)


class GetRunStatusBlockingTest(unittest.TestCase):
    """get_run_status block=true waits for a terminal state before responding."""

    def _dispatch(self, arguments):
        """Invoke the MCP get_run_status dispatch and return the parsed JSON."""
        result = asyncio.run(server.call_tool("get_run_status", arguments))
        return json.loads(result[0].text)

    def test_non_blocking_returns_immediately(self):
        """Without block, the dispatch returns the current (running) status once."""
        calls = []

        def fake_status(run_id):
            calls.append(run_id)
            return {"status": "running"}

        with patch.object(server.runner, "get_run_status", side_effect=fake_status):
            status = self._dispatch({"run_id": "abc"})

        self.assertEqual("running", status["status"])
        self.assertEqual(["abc"], calls)

    def test_blocking_waits_for_terminal_status(self):
        """With block=true, the dispatch polls until a terminal state appears."""
        seq = ["running", "running", "completed"]
        calls = []

        def fake_status(run_id):
            calls.append(run_id)
            return {"status": seq[min(len(calls) - 1, len(seq) - 1)]}

        # Patch sleep so the test does not actually wait between polls.
        async def no_sleep(_seconds):
            return None

        with patch.object(server.runner, "get_run_status", side_effect=fake_status), \
                patch.object(server.asyncio, "sleep", side_effect=no_sleep):
            status = self._dispatch({"run_id": "abc", "block": True, "timeout_seconds": 30})

        self.assertEqual("completed", status["status"])
        self.assertEqual(3, len(calls))

    def test_blocking_unknown_run_reports_error(self):
        """A blocking call on an unknown run still returns the not-found error."""
        with patch.object(server.runner, "get_run_status", return_value=None):
            status = self._dispatch({"run_id": "missing", "block": True})
        self.assertIn("error", status)


class StartTestRunLimitsTest(unittest.TestCase):
    """start_test_run rejects a CI-shard run (test_group) and a timeout over
    the 2400s (40-minute) ceiling before touching Maven or the run store --
    both checks return before ``runner.start_run`` is ever reached, so no
    real process is spawned by these tests. See
    tools/mcp/manager/execution_limits.py for the sibling rule enforced
    at ar-manager job submission; there is no bypass for either.
    """

    def _dispatch(self, arguments):
        result = asyncio.run(server.call_tool("start_test_run", arguments))
        return json.loads(result[0].text)

    def test_test_group_is_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({"module": "engine/utils", "test_group": 2, "test_groups": 8})
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("CI shard", response["error"])

    def test_test_group_alone_is_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({"module": "engine/utils", "test_group": 0})
        mock_start.assert_not_called()
        self.assertIn("error", response)

    def test_test_groups_alone_is_rejected(self):
        # test_groups (plural) is the shard-count field that always
        # accompanies test_group in a real CI-shard invocation, but a caller
        # could pass it alone -- only checking "test_group" let this through
        # and silently discarded the field instead of rejecting the request.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({"module": "engine/utils", "test_groups": 8})
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("CI shard", response["error"])

    def test_timeout_minutes_over_max_is_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest#bar"],
                "timeout_minutes": 60,
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn(str(server.MAX_TIMEOUT_MINUTES), response["error"])

    def test_timeout_minutes_at_max_is_accepted(self):
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest#bar"],
                "timeout_minutes": server.MAX_TIMEOUT_MINUTES,
            })
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])

    def test_default_timeout_is_accepted(self):
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({"module": "engine/utils", "test_classes": ["FooTest#bar"]})
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])

    def test_timeout_minutes_zero_is_rejected(self):
        # timeout_minutes=0 is falsy in Python, so a check written as
        # "if timeout_minutes and timeout_minutes > MAX" silently skips the
        # ceiling for it -- and downstream "if config.timeout_minutes:" then
        # arms no timer at all, running the test with no timeout whatsoever.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest#bar"],
                "timeout_minutes": 0,
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("must be positive", response["error"])

    def test_timeout_minutes_negative_is_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest#bar"],
                "timeout_minutes": -5,
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("must be positive", response["error"])

    def test_no_selector_is_rejected(self):
        # With neither test_classes nor test_methods set, RunConfig would
        # receive empty filters and build_maven_command would fall through to
        # "mvn test -pl <module>" -- an entire module's suite, exactly the
        # broad run this MCP surface exists to prevent.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({"module": "engine/utils"})
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("test_classes or test_methods is required", response["error"])

    def test_empty_selector_lists_are_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": [],
                "test_methods": [],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("test_classes or test_methods is required", response["error"])

    def test_test_methods_alone_is_accepted(self):
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({
                "module": "engine/utils",
                "test_methods": [{"class": "FooTest", "method": "bar"}],
            })
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])

    def test_multiple_test_classes_is_rejected(self):
        # A few classes are now a bounded run and accepted (see
        # test_multiple_test_classes_within_cap_accepted); what stays rejected
        # is a selection with no ceiling. Six classes exceed the 5-class cap,
        # so they still join into one broad invocation this surface prevents.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": [f"FooTest{i}" for i in range(6)],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("test classes", response["error"])

    def test_multiple_test_methods_is_rejected(self):
        # A bounded list of methods is accepted now; 41 methods exceed the
        # 40-method cap, so the selection is still rejected.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_methods": [{"class": "FooTest", "method": f"m{i}"} for i in range(41)],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("test methods", response["error"])

    def test_one_class_and_one_method_together_is_rejected(self):
        # test_classes and test_methods are now honoured together (see
        # test_mixed_classes_and_methods_accepted), but the combined selection
        # must still fit the caps: five classes plus a method naming a sixth
        # distinct class exceeds the 5-class cap.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": [f"FooTest{i}" for i in range(5)],
                "test_methods": [{"class": "BarTest", "method": "baz"}],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("test classes", response["error"])

    def test_bare_test_classes_entry_is_rejected(self):
        # A single bare class is now a bounded run and accepted (see
        # test_bare_test_classes_entry_accepted); six bare classes exceed the
        # 5-class cap, so the selection is still rejected.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": [f"FooTest{i}" for i in range(6)],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("test classes", response["error"])

    def test_bare_test_classes_entry_with_jmx_monitoring_is_still_rejected(self):
        # jmx_monitoring is caller-controlled and never buys an exemption from
        # the caps -- an over-cap selection is rejected whether or not it is
        # set, so a caller cannot widen a run past the caps with
        # jmx_monitoring:true.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": [f"FooTest{i}" for i in range(6)],
                "jmx_monitoring": True,
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("test classes", response["error"])

    def test_test_methods_entry_missing_method_field_is_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_methods": [{"class": "FooTest"}],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("class", response["error"])

    def test_test_methods_entry_as_bare_string_is_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_methods": ["FooTest#bar"],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)

    def test_test_classes_entry_with_comma_separated_selectors_is_rejected(self):
        # A single entry may name only one exact selector: its own text naming
        # multiple Class#method patterns joined by a comma packs an unbounded
        # list into one entry -- build_maven_command emits that text verbatim
        # as -Dtest, so Maven runs them all in one invocation.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest#first,BarTest#second"],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("comma", response["error"])

    def test_test_methods_entry_with_comma_in_method_field_is_rejected(self):
        # A comma embedded in the method field alone is enough to inject a
        # second Surefire pattern into the comma-joined -Dtest value, even
        # though the entry is schema-valid (an object with non-empty class
        # and method fields) -- each entry must name a single exact selector.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_methods": [{"class": "FooTest", "method": "first,BarTest#second"}],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("comma", response["error"])

    def test_test_methods_entry_with_comma_in_class_field_is_rejected(self):
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_methods": [{"class": "FooTest,BarTest", "method": "bar"}],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("comma", response["error"])

    def test_jvm_args_with_ar_test_group_is_rejected(self):
        # jvm_args flows straight into Maven's argLine, so a caller could set
        # the same TestDepthRule shard properties test_group/test_groups are
        # rejected for, just through a different argument.
        with patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest#bar"],
                "jvm_args": ["-DAR_TEST_GROUP=2", "-DAR_TEST_GROUPS=8"],
            })
        mock_start.assert_not_called()
        self.assertIn("error", response)
        self.assertIn("AR_TEST_GROUP", response["error"])

    def test_jvm_args_without_ar_test_group_is_accepted(self):
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest#bar"],
                "jvm_args": ["-Xmx4g"],
            })
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])

    def test_bare_test_classes_entry_accepted(self):
        # A single bare class names a bounded number of cases, so it is a
        # bounded run accepted under the relaxed class/method caps.
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest"],
            })
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])

    def test_multiple_test_classes_within_cap_accepted(self):
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": [f"FooTest{i}" for i in range(5)],
            })
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])

    def test_multiple_test_methods_within_cap_accepted(self):
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({
                "module": "engine/utils",
                "test_methods": [{"class": "FooTest", "method": f"m{i}"} for i in range(40)],
            })
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])

    def test_mixed_classes_and_methods_accepted(self):
        # The validator now honours test_classes and test_methods together, and
        # build_maven_command merges both into one -Dtest rather than dropping
        # either, so a bounded mix of the two is accepted.
        with patch.object(server.runner, "start_run", return_value=("run-1", "mvn test")) as mock_start, \
                patch.object(server.build_tree, "in_flight", return_value=[]):
            response = self._dispatch({
                "module": "engine/utils",
                "test_classes": ["FooTest", "BarTest"],
                "test_methods": [{"class": "BazTest", "method": "qux"}],
            })
        mock_start.assert_called_once()
        self.assertEqual("run-1", response["run_id"])


class InvocationReportCopyTest(unittest.TestCase):
    """Per-invocation report collection must ignore reports left by earlier runs.

    Maven overwrites the report for a class it runs and leaves every other report in
    place, so ``target/surefire-reports`` accumulates results from earlier runs of other
    classes. Copying the directory wholesale attributed those stale classes to the current
    run, which inflated the reported test count and silently corrupted any comparison
    between runs.
    """

    def setUp(self):
        self._tmp = tempfile.mkdtemp()
        tmp = Path(self._tmp)

        self.module = "engine/utils"
        self.project_root = tmp
        self.reports_src = tmp / self.module / "target" / "surefire-reports"
        self.reports_src.mkdir(parents=True)
        self.runs_dir = tmp / "runs"
        self.runs_dir.mkdir()

        self._patches = [
            patch.object(server, "RUNS_DIR", self.runs_dir),
        ]
        for p in self._patches:
            p.start()

    def tearDown(self):
        for p in self._patches:
            p.stop()
        shutil.rmtree(self._tmp, ignore_errors=True)

    def _write_report(self, class_name: str, tests: int, mtime: float):
        path = self.reports_src / f"TEST-{class_name}.xml"
        path.write_text(
            f'<?xml version="1.0" encoding="UTF-8"?>\n'
            f'<testsuite name="{class_name}" tests="{tests}" '
            f'failures="0" errors="0" skipped="0"></testsuite>\n')
        os.utime(path, (mtime, mtime))
        return path

    def test_stale_reports_from_other_classes_are_not_counted(self):
        """Only reports written during the invocation contribute to its counts."""
        invocation_start = datetime.now()

        # Three classes left behind by earlier runs, plus the one this invocation ran.
        stale = invocation_start.timestamp() - 600
        self._write_report("com.example.AlphaTest", 5, stale)
        self._write_report("com.example.BetaTest", 4, stale)
        self._write_report("com.example.GammaTest", 5, stale)
        self._write_report("com.example.TargetTest", 44, invocation_start.timestamp() + 1)

        server.runner._copy_surefire_reports_to_invocation(
                "run1", self.module, 1, self.project_root, invocation_start)

        inv_dir = self.runs_dir / "run1" / "reports" / "invocation_1"
        copied = sorted(p.name for p in inv_dir.glob("TEST-*.xml"))
        self.assertEqual(["TEST-com.example.TargetTest.xml"], copied)

        counts = reports.SurefireReports(inv_dir).counts()
        self.assertEqual(44, counts["tests_run"],
                         "stale reports from other classes must not inflate the count")

    def test_reports_written_during_the_invocation_are_all_kept(self):
        """A run covering several classes keeps every report it actually produced."""
        invocation_start = datetime.now()
        fresh = invocation_start.timestamp() + 1

        self._write_report("com.example.OneTest", 3, fresh)
        self._write_report("com.example.TwoTest", 7, fresh)
        self._write_report("com.example.OldTest", 99, invocation_start.timestamp() - 600)

        server.runner._copy_surefire_reports_to_invocation(
                "run2", self.module, 2, self.project_root, invocation_start)

        inv_dir = self.runs_dir / "run2" / "reports" / "invocation_2"
        counts = reports.SurefireReports(inv_dir).counts()
        self.assertEqual(10, counts["tests_run"])


class CompletionReportOrderingTest(unittest.TestCase):
    """A finished run must already carry all of its reports.

    ``get_run_status`` recomputes the counts from the run's report directory on
    every call, and a blocking caller reads them the instant the status turns
    terminal. Marking the run finished before the reports were copied therefore
    handed that caller whichever fraction of the copy had landed — a real run of
    1319 tests was reported as 1217, low enough to look plausible and wrong
    enough to misrepresent the result.
    """

    def setUp(self):
        self._tmp = tempfile.mkdtemp()
        tmp = Path(self._tmp)

        self.module = "engine/utils"
        self.project_root = tmp
        self.reports_src = tmp / self.module / "target" / "surefire-reports"
        self.reports_src.mkdir(parents=True)
        # RunConfig.project_root() rejects a directory with no reactor pom.
        (tmp / "pom.xml").write_text("<project/>\n")
        self.runs_dir = tmp / "runs"
        (self.runs_dir / "run1").mkdir(parents=True)

        # RUNS_DIR is read directly for the report directory, while the
        # metadata store binds its own copy at construction; both have to
        # point at the temporary directory for a run to be self-consistent.
        self._patches = [
            patch.object(server, "RUNS_DIR", self.runs_dir),
            patch.object(server.runner, "store",
                         server.run_store.RunStore(self.runs_dir)),
        ]
        for p in self._patches:
            p.start()

        server.runner._save_metadata_dict("run1", {
            "run_id": "run1",
            "status": "running",
            "started_at": (datetime.now() - timedelta(seconds=10)).isoformat(),
            "repetitions": 1,
        })

        path = self.reports_src / "TEST-com.example.OneTest.xml"
        path.write_text(
            '<?xml version="1.0" encoding="UTF-8"?>\n'
            '<testsuite name="com.example.OneTest" tests="7" '
            'failures="0" errors="0" skipped="0"></testsuite>\n')

    def tearDown(self):
        for p in self._patches:
            p.stop()
        shutil.rmtree(self._tmp, ignore_errors=True)

    def test_reports_are_collected_before_the_status_turns_terminal(self):
        """The copy must happen while the run still reads as running."""
        observed = []
        original = server.runner._copy_surefire_reports

        def recording_copy(run_id, module, project_root):
            observed.append(server.runner._load_metadata(run_id)["status"])
            return original(run_id, module, project_root)

        process = MagicMock()
        process.wait.return_value = 0
        config = server.RunConfig(module=self.module, project=str(self.project_root))

        with patch.object(server.runner, "_copy_surefire_reports", recording_copy):
            server.runner._watch_completion(
                "run1", process, self.module, config, self.runs_dir / "run1")

        self.assertEqual(["running"], observed,
                         "reports must be copied before the run is marked finished")

    def test_a_completed_run_reports_its_full_count(self):
        """Once terminal, the counts read back complete.

        An end-to-end check rather than a guard on the ordering — the copy is
        synchronous here, so this passes either way. The test above is the one
        that fails if the ordering regresses.
        """
        process = MagicMock()
        process.wait.return_value = 0
        config = server.RunConfig(module=self.module, project=str(self.project_root))

        server.runner._watch_completion(
            "run1", process, self.module, config, self.runs_dir / "run1")

        status = server.runner.get_run_status("run1")
        self.assertEqual("completed", status["status"])
        self.assertEqual(7, status["tests_run"])

    def test_a_failed_collection_still_finishes_the_run(self):
        """Collecting results must not decide whether a run is reported done.

        The reorder above put the copy on the path to the terminal status, so
        an exception there would strand the run at "running" and hang every
        caller blocking on it — a worse failure than the incomplete counts the
        reorder was fixing.
        """
        process = MagicMock()
        process.wait.return_value = 0
        config = server.RunConfig(module=self.module, project=str(self.project_root))

        def failing_copy(run_id, module, project_root):
            raise OSError("surefire directory vanished")

        with patch.object(server.runner, "_copy_surefire_reports", failing_copy):
            server.runner._watch_completion(
                "run1", process, self.module, config, self.runs_dir / "run1")

        status = server.runner.get_run_status("run1")
        self.assertEqual("completed", status["status"])
        self.assertEqual(0, status["exit_code"])


class StartTestRunContractTest(unittest.TestCase):
    """The published ``start_test_run`` schema and its error result shape."""

    def _dispatch(self, arguments):
        result = asyncio.run(server.call_tool("start_test_run", arguments))
        return json.loads(result[0].text)

    def test_test_methods_items_describe_class_and_method(self):
        tools = {tool.name: tool for tool in asyncio.run(server.mcp.list_tools())}
        schema = tools["start_test_run"].inputSchema["properties"]["test_methods"]
        arrays = [branch for branch in schema["anyOf"] if branch.get("type") == "array"]
        self.assertEqual(1, len(arrays))
        self.assertEqual(server.TEST_METHOD_ITEM_SCHEMA, arrays[0]["items"])
        self.assertNotIn("items", schema)

    def test_missing_project_is_reported_as_an_error_result(self):
        with tempfile.TemporaryDirectory() as tmp, \
                patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({
                "project": os.path.join(tmp, "absent"),
                "test_classes": ["FooTest"],
            })
        mock_start.assert_not_called()
        self.assertEqual({"error"}, set(response))
        self.assertIn("absent", response["error"])

    def test_project_without_reactor_pom_is_reported_as_an_error_result(self):
        with tempfile.TemporaryDirectory() as tmp, \
                patch.object(server.runner, "start_run") as mock_start:
            response = self._dispatch({"project": tmp, "test_classes": ["FooTest"]})
        mock_start.assert_not_called()
        self.assertIn("error", response)


if __name__ == "__main__":
    unittest.main()
