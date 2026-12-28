"""Guard: self-hosted CI jobs use the runner's installed JDK, never setup-java.

The self-hosted runners are ephemeral, so ``actions/setup-java`` downloaded a
JDK from the internet on every job even though the runner images and hosts
already ship one; those downloads were timing out (mostly on the AMD/OpenCL
lane). The self-hosted jobs now run the image's or host's JDK and verify its
major version instead. These tests keep a new or copied self-hosted job from
re-introducing ``setup-java``, and keep the expected version defined once.

The macOS fleet's ``fleet.sh install`` preflight is held to the same exact
major runner.sh enforces, so install refuses a host its runner would refuse.

Hosted (``ubuntu-latest``) jobs are exempt: the hosted image serves the JDK
from its tool cache, so they keep ``setup-java``.
"""

import os
import re
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")
# The self-hosted lanes select and verify the JDK through one shared composite
# action rather than an inline run step duplicated per job, so the robust
# parsing and the JAVA_HOME export cannot drift between copies.
_SELECT_JDK_ACTION = "./.github/actions/select-jdk"
_ACTION = os.path.join(_REPO_ROOT, ".github", "actions", "select-jdk", "action.yml")


def _workflow():
    with open(_WORKFLOW) as f:
        return yaml.safe_load(f)


def _jobs():
    return _workflow()["jobs"]


def _runs_on(job):
    labels = job.get("runs-on", [])
    return [labels] if isinstance(labels, str) else list(labels)


def _is_self_hosted(job):
    return "self-hosted" in _runs_on(job)


def _steps_using(job, action):
    return [s for s in job.get("steps", []) if str(s.get("uses", "")).startswith(action)]


# `build` is the one dual-mode job: its runner is chosen by the
# select-build-runner job (which asks the controller), so its runs-on is an
# opaque expression that _is_self_hosted cannot classify, and it carries BOTH
# setup-java (hosted) and select-jdk (self-hosted), each guarded by
# runner.environment. The hosted-only guards below exempt it;
# BuildJobJdkSelectionTest pins its environment-keyed JDK wiring.
_VARIABLE_RUNNER_JOBS = {"build"}


class SelfHostedJdkTest(unittest.TestCase):
    def test_at_least_one_self_hosted_job_exists(self):
        """A smoke check so a refactor that renamed every lane cannot make the
        rules below pass vacuously."""
        self.assertTrue([n for n, j in _jobs().items() if _is_self_hosted(j)])

    def test_expected_jdk_major_is_defined_once_at_workflow_level(self):
        """The expected major is declared as a workflow-level env value and
        nowhere else, so a JDK upgrade is a single edit. This asserts the value
        is present and a bare major number without hard-coding which one, so an
        intentional upgrade needs no edit here; and that no job redefines it,
        so there is a single source of truth."""
        env = _workflow().get("env") or {}
        major = str(env.get("EXPECTED_JDK_MAJOR", ""))
        self.assertRegex(major, r"^\d+$",
                         "workflow-level env.EXPECTED_JDK_MAJOR must be a bare major number")
        for name, job in _jobs().items():
            with self.subTest(job=name):
                self.assertNotIn("EXPECTED_JDK_MAJOR", (job.get("env") or {}),
                                 f"{name} must not redefine EXPECTED_JDK_MAJOR; "
                                 "it is defined once at the workflow level")

    def test_no_self_hosted_job_uses_setup_java(self):
        for name, job in _jobs().items():
            if not _is_self_hosted(job):
                continue
            with self.subTest(job=name):
                self.assertEqual([], _steps_using(job, "actions/setup-java"))

    def test_every_self_hosted_job_verifies_the_jdk_against_the_expected_major(self):
        """Each self-hosted lane must select and verify its JDK through the one
        shared composite action, passing the workflow-level EXPECTED_JDK_MAJOR.
        Inlining the JDK handling per job is what let the previous shape break —
        it parsed the first line of `java -version`, which on these runners is the
        `Picked up _JAVA_OPTIONS:` notice, and it never exported JAVA_HOME, so the
        macOS Maven launcher ran on a different JDK. Routing every lane through one
        action keeps the robust parsing and the JAVA_HOME export from drifting, and
        the action's own behaviour is pinned by SelectJdkActionTest below. A lane
        that re-inlined its own `run` step would bypass the fix, so this also fails
        on any self-hosted job that carries an inline JDK-probing run step."""
        for name, job in _jobs().items():
            if not _is_self_hosted(job):
                continue
            with self.subTest(job=name):
                uses = [s for s in job.get("steps", [])
                        if str(s.get("uses", "")).rstrip("/") == _SELECT_JDK_ACTION]
                self.assertEqual(1, len(uses),
                                 f"{name} must use the shared {_SELECT_JDK_ACTION} action exactly once")
                major = str(uses[0].get("with", {}).get("expected-major", ""))
                self.assertIn("env.EXPECTED_JDK_MAJOR", major,
                              f"{name} must pass expected-major from env.EXPECTED_JDK_MAJOR")
                inline = [s for s in job.get("steps", [])
                          if "java -version" in str(s.get("run", ""))]
                self.assertEqual([], inline,
                                 f"{name} must not inline a JDK probe; use the shared action")

    def test_setup_java_only_appears_on_hosted_jobs(self):
        for name, job in _jobs().items():
            if name in _VARIABLE_RUNNER_JOBS:
                continue  # dual-mode: setup-java is guarded by runner.environment
            if _steps_using(job, "actions/setup-java"):
                with self.subTest(job=name):
                    self.assertEqual(["ubuntu-latest"], _runs_on(job))

    def test_hosted_setup_java_consumes_the_workflow_level_major(self):
        """Hosted jobs keep setup-java, but its java-version must come from the
        workflow-level EXPECTED_JDK_MAJOR rather than a second hard-coded value.
        Otherwise an intentional JDK upgrade (which this file documents as a
        single edit to that env value plus a runner image rebuild) would leave
        the hosted build/check lanes pinned to the old major while the
        self-hosted lanes moved, so the single-version contract would be a
        fiction. At least one hosted setup-java step must exist for this guard
        to mean anything."""
        seen = 0
        for name, job in _jobs().items():
            for step in _steps_using(job, "actions/setup-java"):
                seen += 1
                version = str(step.get("with", {}).get("java-version", ""))
                with self.subTest(job=name):
                    self.assertIn("env.EXPECTED_JDK_MAJOR", version,
                                  f"{name} setup-java must take java-version from "
                                  "env.EXPECTED_JDK_MAJOR, not a hard-coded major")
        self.assertGreater(seen, 0,
                           "expected at least one hosted setup-java step to guard")

    def test_hosted_maven_jobs_get_jdk_and_cache_from_setup_java(self):
        """A hosted runner starts clean and is not provisioned like the
        self-hosted images, so a hosted job that runs Maven must take its JDK
        from setup-java, and must not use the self-hosted select-jdk action,
        which only selects a JDK the runner already carries. Moving a lane from
        self-hosted to hosted (as test-media was) without swapping these steps
        would fail to find the JDK.

        It takes its dependency cache from the shared restore-maven-cache action
        (the deliberately-built repository the maven-cache job produces), NOT
        from setup-java's ``cache: maven``. setup-java's cache saved a partial
        repository on a miss from whichever hosted job finished first — one that
        did not need jacoco — and re-downloaded jacoco from Maven Central every
        run; the restore action is read-only against a cache built on purpose.
        See test_hosted_maven_cache.py for the rest of that wiring."""
        seen = 0
        for name, job in _jobs().items():
            if _is_self_hosted(job) or name in _VARIABLE_RUNNER_JOBS:
                continue  # build is dual-mode; BuildJobJdkSelectionTest pins it
            runs_mvn = any(re.search(r"(^|\s)mvn\s", str(s.get("run", "")))
                           for s in job.get("steps", []))
            if not runs_mvn:
                continue
            seen += 1
            with self.subTest(job=name):
                self.assertEqual([], [s for s in job.get("steps", [])
                                      if str(s.get("uses", "")).rstrip("/") == _SELECT_JDK_ACTION],
                                 f"{name} is hosted and must not use {_SELECT_JDK_ACTION}")
                setup = _steps_using(job, "actions/setup-java")
                self.assertEqual(1, len(setup),
                                 f"{name} is hosted and runs Maven, so it needs one setup-java step")
                self.assertNotEqual("maven", str(setup[0].get("with", {}).get("cache", "")),
                                    f"{name} setup-java must NOT use cache: maven; it restores the "
                                    "deliberately-built cache via restore-maven-cache instead")
                restore = [s for s in job.get("steps", [])
                           if str(s.get("uses", "")).rstrip("/") == "./.github/actions/restore-maven-cache"]
                self.assertEqual(1, len(restore),
                                 f"{name} is hosted and runs Maven, so it must restore the Maven "
                                 "cache via ./.github/actions/restore-maven-cache exactly once")
        self.assertGreater(seen, 0, "expected at least one hosted Maven job to guard")

    def test_test_media_runs_hosted_while_test_stays_self_hosted(self):
        """The CPU lane is split across fleets: test-media fits a hosted runner
        and runs there, while test does not fit one (engine/utils ran for hours
        on 4 vCPUs) and stays on the self-hosted ar-ci fleet. test-media still
        follows test, so the lane keeps its two-stage order."""
        jobs = _jobs()
        self.assertEqual(["ubuntu-latest"], _runs_on(jobs["test-media"]))
        self.assertEqual(["self-hosted", "linux", "ar-ci"], _runs_on(jobs["test"]))
        self.assertIn("test", jobs["test-media"].get("needs", []))

    def test_no_step_name_hard_codes_a_jdk_major(self):
        """A step name such as 'Set up JDK 17' would keep advertising the old
        major in the run log after EXPECTED_JDK_MAJOR is upgraded, so names
        that mention a JDK major must derive it from the env value too."""
        for name, job in _jobs().items():
            for step in job.get("steps", []):
                with self.subTest(job=name, step=step.get("name")):
                    self.assertNotRegex(str(step.get("name", "")), r"JDK\s+\d",
                                        f"{name} has a step name with a hard-coded "
                                        "JDK major; use ${{ env.EXPECTED_JDK_MAJOR }}")


class BuildJobJdkSelectionTest(unittest.TestCase):
    """`build` runs on a hosted OR a self-hosted runner (chosen by the
    select-build-runner job), so it keeps both JDK paths, each guarded by
    runner.environment: setup-java on a GitHub-hosted runner, the shared
    select-jdk action on a self-hosted one — exactly what the test lanes use.
    This pins that both exist and are correctly guarded, since the all-jobs
    guards above exempt build (its selector-driven runs-on cannot be
    classified)."""

    def _step(self, name):
        for s in _jobs()["build"]["steps"]:
            if s.get("name") == name:
                return s
        self.fail("build has no step named %r" % name)

    def test_hosted_uses_setup_java_guarded_on_the_environment(self):
        setup = self._step("Set up JDK ${{ env.EXPECTED_JDK_MAJOR }}")
        self.assertTrue(str(setup.get("uses", "")).startswith("actions/setup-java"))
        self.assertIn("runner.environment == 'github-hosted'", str(setup.get("if", "")))
        self.assertIn("env.EXPECTED_JDK_MAJOR", str(setup.get("with", {}).get("java-version", "")))

    def test_self_hosted_uses_the_shared_select_jdk_action_guarded(self):
        select = self._step("Select and verify JDK")
        self.assertEqual(_SELECT_JDK_ACTION, str(select.get("uses", "")).rstrip("/"))
        self.assertIn("runner.environment == 'self-hosted'", str(select.get("if", "")))
        self.assertIn("env.EXPECTED_JDK_MAJOR",
                      str(select.get("with", {}).get("expected-major", "")))

    def test_build_does_not_inline_a_jdk_probe(self):
        inline = [s for s in _jobs()["build"]["steps"]
                  if "java -version" in str(s.get("run", ""))]
        self.assertEqual([], inline, "build must not inline a JDK probe; use the shared action")


def _action():
    with open(_ACTION) as f:
        return yaml.safe_load(f)


def _action_run():
    steps = _action()["runs"]["steps"]
    return "\n".join(str(s.get("run", "")) for s in steps)


class SelectJdkActionTest(unittest.TestCase):
    """The shared composite action every self-hosted lane uses. These pin the
    two properties the inline step got wrong: the major version is read robustly
    (never from the first line of `java -version`, which is the `Picked up
    _JAVA_OPTIONS:` notice on these runners), and JAVA_HOME is exported so the
    Maven launcher — on macOS especially, where it otherwise falls back to the
    newest /usr/libexec/java_home — runs on exactly the verified JDK."""

    def test_is_a_composite_action_taking_the_expected_major(self):
        action = _action()
        self.assertEqual("composite", action["runs"]["using"],
                         "select-jdk must be a composite action")
        self.assertIn("expected-major", action.get("inputs", {}),
                      "select-jdk must take an expected-major input")
        self.assertTrue(action["inputs"]["expected-major"].get("required"),
                        "expected-major must be required")

    def test_does_not_parse_the_first_line_of_java_version(self):
        """head -1 of `java -version` is the bug being fixed: it is the
        `Picked up _JAVA_OPTIONS:` line when that variable is set."""
        run = _action_run()
        self.assertNotIn("-version 2>&1 | head -1", run,
                         "must not read the first line of java -version")

    def test_reads_the_version_robustly(self):
        """The major comes from the JDK's release metadata or the reported
        java.specification.version, with the `version \"` line (selected by
        content, not position) as the only `java -version` fallback."""
        run = _action_run()
        self.assertIn("java.specification.version", run,
                      "should read java.specification.version from -XshowSettings")
        self.assertIn('version "', run,
                      "the java -version fallback must select the line containing 'version \"'")

    def test_resolves_macos_java_home_for_the_expected_major(self):
        run = _action_run()
        self.assertIn('/usr/libexec/java_home -v "${expected}"', run,
                      "macOS must resolve the JDK via java_home for the expected major")

    def test_exports_java_home_and_path_so_the_launcher_uses_the_jdk(self):
        run = _action_run()
        self.assertIn('>> "${GITHUB_ENV}"', run, "must export JAVA_HOME to GITHUB_ENV")
        self.assertIn("JAVA_HOME=", run, "must export JAVA_HOME")
        self.assertIn('>> "${GITHUB_PATH}"', run, "must prepend the JDK bin to GITHUB_PATH")

    def test_prints_the_maven_banner(self):
        self.assertIn("mvn -v", _action_run(),
                      "must print the Maven version banner so the log shows the JDK")

    def test_fails_naming_the_runner_when_no_matching_jdk(self):
        run = _action_run()
        self.assertIn("exit 1", run, "must fail when no JDK of the expected major is found")
        self.assertIn("RUNNER_NAME", run, "the failure message must name the runner")


def _fake_jdk_home(parent, major):
    """A stand-in JDK home whose `release` metadata reports the given major.
    The action reads `release` before invoking any `java`, so a bare directory
    with this one file is a complete candidate for the selection logic."""
    home = os.path.join(parent, "jdk-%s" % major)
    os.makedirs(os.path.join(home, "bin"), exist_ok=True)
    with open(os.path.join(home, "release"), "w") as f:
        f.write('JAVA_VERSION="%s.0.2"\n' % major)
    return home


class SelectJdkActionBehaviorTest(unittest.TestCase):
    """Execute the composite action's shell program, not just grep its text.
    The structural tests above pin the shape of the script; these run it against
    stand-in JDK homes and a real JDK and assert what it actually does: which
    home it selects, the JAVA_HOME and PATH it writes to GITHUB_ENV/GITHUB_PATH,
    and that a missing expected major exits non-zero without exporting anything.
    A real JDK of the expected major is required to exercise the success paths
    (the final `mvn -v` banner runs on the selected JDK), so those cases skip
    when the test host does not carry one."""

    @classmethod
    def setUpClass(cls):
        # The action's success path ends in `mvn -v` on the selected JDK, so the
        # behavioural success cases need a real JDK home whose major we know and
        # a Maven on PATH. Resolve them from the host; skip the success cases
        # (not the mismatch case) when either is absent.
        cls._real_home = os.environ.get("JAVA_HOME", "")
        cls._real_major = ""
        release = os.path.join(cls._real_home, "release") if cls._real_home else ""
        if release and os.path.isfile(release):
            with open(release) as f:
                match = re.search(r'JAVA_VERSION="?(\d+)', f.read())
                if match:
                    cls._real_major = match.group(1)
        cls._has_mvn = any(
            os.access(os.path.join(d, "mvn"), os.X_OK)
            for d in os.environ.get("PATH", "").split(os.pathsep) if d
        )

    def _run(self, expected, java_home=None, runner_os="Linux", path_dirs=None):
        """Run the extracted action script in a clean environment and return
        the process result together with the GITHUB_ENV and GITHUB_PATH files
        the action writes. PATH carries /usr/bin:/bin for the script's coreutils
        plus any explicitly requested directories (e.g. a real JDK's bin), so no
        unexpected `java` leaks in from the host."""
        with tempfile.TemporaryDirectory() as workdir:
            github_env = os.path.join(workdir, "github_env")
            github_path = os.path.join(workdir, "github_path")
            open(github_env, "w").close()
            open(github_path, "w").close()
            env = {
                "EXPECTED_JDK_MAJOR": expected,
                "RUNNER_NAME": "test-runner",
                "RUNNER_OS": runner_os,
                "GITHUB_ENV": github_env,
                "GITHUB_PATH": github_path,
                "PATH": os.pathsep.join((path_dirs or []) + ["/usr/bin", "/bin"]),
            }
            if java_home is not None:
                env["JAVA_HOME"] = java_home
            result = subprocess.run(["/bin/bash", "-c", _action_run()],
                                    env=env, capture_output=True, text=True, timeout=120)
            with open(github_env) as f:
                env_out = f.read()
            with open(github_path) as f:
                path_out = f.read()
            return result, env_out, path_out

    def test_selects_the_matching_java_home_and_exports_it(self):
        """When JAVA_HOME already points at a JDK of the expected major, the
        action selects it and exports that home and its bin."""
        if not (self._real_major and self._has_mvn):
            self.skipTest("needs a real JDK home (JAVA_HOME with release) and mvn on PATH")
        result, env_out, path_out = self._run(self._real_major, java_home=self._real_home)
        self.assertEqual(0, result.returncode,
                         "a matching JAVA_HOME must be accepted: %s" % result.stderr)
        self.assertIn("JAVA_HOME=%s" % self._real_home, env_out,
                      "the selected home must be exported to GITHUB_ENV")
        self.assertIn("%s/bin" % self._real_home, path_out,
                      "the selected home's bin must be prepended to GITHUB_PATH")
        self.assertIn("selected JDK major %s" % self._real_major, result.stdout)

    def test_selects_the_java_on_path_when_java_home_is_the_wrong_major(self):
        """A JAVA_HOME of the wrong major must not be accepted; the action falls
        back to the java.home of the `java` on PATH and selects that instead.
        This is the candidate-parsing path the structural tests cannot reach."""
        if not (self._real_major and self._has_mvn):
            self.skipTest("needs a real JDK home (JAVA_HOME with release) and mvn on PATH")
        other = "17" if self._real_major != "17" else "21"
        with tempfile.TemporaryDirectory() as parent:
            wrong_home = _fake_jdk_home(parent, other)
            result, env_out, path_out = self._run(
                self._real_major, java_home=wrong_home,
                path_dirs=[os.path.join(self._real_home, "bin")])
        self.assertEqual(0, result.returncode,
                         "the PATH java of the expected major must be selected: %s" % result.stderr)
        self.assertIn("JAVA_HOME=%s" % self._real_home, env_out,
                      "the PATH java's home, not the mismatched JAVA_HOME, must be exported")
        self.assertNotIn("JAVA_HOME=%s" % wrong_home, env_out,
                         "the wrong-major JAVA_HOME must never be selected")

    def test_fails_nonzero_without_exporting_when_no_jdk_of_the_expected_major(self):
        """With no JDK of the expected major anywhere — not in JAVA_HOME, nor the
        java on PATH — the action exits non-zero, names the runner, and writes
        nothing to GITHUB_ENV/GITHUB_PATH so no later step runs on an unverified
        JDK. The expected major is an impossible one (999) so that the host's own
        `java` on /usr/bin:/bin (which `_run` always leaves on PATH for coreutils)
        can never accidentally satisfy the match and hide the no-match branch."""
        with tempfile.TemporaryDirectory() as parent:
            wrong_home = _fake_jdk_home(parent, "21")
            result, env_out, path_out = self._run("999", java_home=wrong_home)
        self.assertNotEqual(0, result.returncode,
                            "a run with no JDK of the expected major must fail")
        self.assertIn("test-runner", result.stdout + result.stderr,
                      "the failure must name the runner")
        self.assertEqual("", env_out.strip(),
                         "nothing must be exported to GITHUB_ENV on failure")
        self.assertEqual("", path_out.strip(),
                         "nothing must be exported to GITHUB_PATH on failure")


_FLEET = os.path.join(_REPO_ROOT, "tools", "ci", "macos", "fleet.sh")


def _fleet_jdk_preflight():
    """The bash program `fleet.sh install` runs as the runner account to check
    the daemon PATH's tools and JDK, cut from the script so it can be run
    against a stand-in java."""
    with open(_FLEET) as f:
        text = f.read()
    match = re.search(r"missing=\"\$\(sudo .*?/bin/bash -c '(.*?)' _ \$\{REQUIRED_TOOLS\}",
                      text, re.S)
    if match is None:
        raise AssertionError("fleet.sh install no longer has the daemon-PATH tool preflight")
    return match.group(1)


class FleetJdkPreflightTest(unittest.TestCase):
    """`fleet.sh install` must refuse exactly the JDKs runner.sh refuses. A
    looser preflight (it once accepted any major >= 17) passes a host whose
    runner then exits at start-up, so install waits for a registration that
    never arrives instead of reporting the wrong JDK."""

    def _missing(self, version_line, expected):
        with tempfile.TemporaryDirectory() as bindir:
            java = os.path.join(bindir, "java")
            with open(java, "w") as f:
                f.write("#!/bin/sh\necho '%s' >&2\n" % version_line)
            os.chmod(java, 0o755)
            env = {"PATH": bindir + ":/usr/bin:/bin", "EXPECTED_JDK_MAJOR": expected}
            result = subprocess.run(["/bin/bash", "-c", _fleet_jdk_preflight(), "_", "java"],
                                    env=env, capture_output=True, text=True, timeout=30)
            return result.stdout

    def test_matching_major_passes(self):
        self.assertEqual("", self._missing('openjdk version "17.0.12" 2024-07-16', "17"))

    def test_newer_major_is_refused(self):
        missing = self._missing('openjdk version "21.0.2" 2024-01-16', "17")
        self.assertIn("jdk17 exactly", missing)
        self.assertIn('"21.0.2"', missing)

    def test_older_major_is_refused(self):
        self.assertIn("jdk17 exactly", self._missing('openjdk version "11.0.20" 2023-07-18', "17"))

    def test_major_follows_the_configured_expectation(self):
        self.assertEqual("", self._missing('openjdk version "21.0.2" 2024-01-16', "21"))
        self.assertIn("jdk21 exactly", self._missing('openjdk version "17.0.12" 2024-07-16', "21"))

    def test_unparseable_version_is_refused(self):
        self.assertIn("jdk17 exactly", self._missing("no java here", "17"))

    def test_preflight_receives_the_configured_major(self):
        """The preflight runs under `env -i`, so the expectation must be passed
        into that clean environment explicitly, and derived from the env file
        with the same default runner.sh applies."""
        with open(_FLEET) as f:
            text = f.read()
        self.assertIn('EXPECTED_JDK_MAJOR="${ENV_EXPECTED_JDK_MAJOR:-17}"', text)
        self.assertRegex(text, r'env -i [^\n]*\\\n\s+EXPECTED_JDK_MAJOR="\$\{EXPECTED_JDK_MAJOR\}" /bin/bash -c')
        self.assertNotIn("-ge 17", text)


_RUNNER = os.path.join(_REPO_ROOT, "tools", "ci", "macos", "runner.sh")


def _runner_java_home_block():
    """The JAVA_HOME block of runner.sh, from its comment to its export."""
    with open(_RUNNER) as f:
        text = f.read()
    match = re.search(r"^# Maven runs on the JDK JAVA_HOME.*?^export JAVA_HOME$", text,
                      re.MULTILINE | re.DOTALL)
    if match is None:
        raise AssertionError("runner.sh no longer has its JAVA_HOME block")
    return match.group(0)


def _runner_java_version_functions():
    """runner.sh's java_version_line and java_major, which the JAVA_HOME block calls."""
    with open(_RUNNER) as f:
        text = f.read()
    match = re.search(r"^java_version_line\(\) \{.*?^java_major\(\) \{.*?^\}$", text,
                      re.MULTILINE | re.DOTALL)
    if match is None:
        raise AssertionError("runner.sh no longer defines java_version_line and java_major")
    return match.group(0)


class RunnerJavaHomeTest(unittest.TestCase):
    """runner.sh must hand every job a JAVA_HOME naming the JDK it checked.
    Homebrew's mvn ignores the java on PATH and, with JAVA_HOME unset, runs on
    Homebrew's newest openjdk, whose forked javac then fails a build with no
    message but `Compilation failure`. These run the block against stand-in
    JDK homes, so no real JDK is needed."""

    def _jdk(self, root, name, major, notice=""):
        """A stand-in JDK home whose java reports MAJOR and its own home, after
        NOTICE when one is given (as a JVM prints `Picked up _JAVA_OPTIONS:`)."""
        home = os.path.join(root, name)
        os.makedirs(os.path.join(home, "bin"))
        java = os.path.join(home, "bin", "java")
        with open(java, "w") as f:
            f.write("#!/bin/sh\n"
                    "[ -n '%s' ] && echo '%s' >&2\n"
                    "[ \"$1\" = -XshowSettings:properties ] && echo '    java.home = %s' >&2\n"
                    "echo 'openjdk version \"%s.0.1\" 2026-01-01' >&2\n"
                    % (notice, notice, home, major))
        os.chmod(java, 0o755)
        return home

    def _run(self, on_path, java_home=None):
        env = {"PATH": os.path.join(on_path, "bin") + ":/usr/bin:/bin",
               "EXPECTED_JDK_MAJOR": "17"}
        if java_home is not None:
            env["JAVA_HOME"] = java_home
        script = ("set -euo pipefail\n" + _runner_java_version_functions() + "\n"
                  + _runner_java_home_block() + '\nprintf "%s" "$JAVA_HOME"\n')
        return subprocess.run(["/bin/bash", "-c", script], env=env,
                              capture_output=True, text=True, timeout=30)

    def test_unset_java_home_becomes_the_jdk_on_path(self):
        with tempfile.TemporaryDirectory() as root:
            jdk17 = self._jdk(root, "jdk17", "17")
            result = self._run(jdk17)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertEqual(jdk17, result.stdout)

    def test_a_java_home_of_the_expected_major_is_kept(self):
        with tempfile.TemporaryDirectory() as root:
            on_path = self._jdk(root, "path17", "17")
            chosen = self._jdk(root, "chosen17", "17")
            result = self._run(on_path, java_home=chosen)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertEqual(chosen, result.stdout)

    def test_a_java_home_of_another_major_is_refused(self):
        with tempfile.TemporaryDirectory() as root:
            on_path = self._jdk(root, "path17", "17")
            newer = self._jdk(root, "jdk27", "27")
            result = self._run(on_path, java_home=newer)
            self.assertEqual(1, result.returncode)
            self.assertIn("is not a JDK 17", result.stdout)

    def test_a_java_options_notice_before_the_version_is_skipped(self):
        """With _JAVA_OPTIONS set the JVM's first line is the `Picked up` notice;
        the major must come from the `version \"` line, so the JDK is accepted."""
        notice = 'Picked up _JAVA_OPTIONS: -Xmx4g -Dbuild.id="9"'
        with tempfile.TemporaryDirectory() as root:
            jdk17 = self._jdk(root, "jdk17", "17", notice=notice)
            result = self._run(jdk17)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            self.assertEqual(jdk17, result.stdout)

    def test_a_missing_java_home_java_is_reported_not_aborted(self):
        """A JAVA_HOME with no java must reach the error message, not end the
        script silently through set -e and pipefail."""
        with tempfile.TemporaryDirectory() as root:
            on_path = self._jdk(root, "path17", "17")
            result = self._run(on_path, java_home=os.path.join(root, "nowhere"))
            self.assertEqual(1, result.returncode)
            self.assertIn("is not a JDK 17", result.stdout)


if __name__ == "__main__":
    unittest.main()
