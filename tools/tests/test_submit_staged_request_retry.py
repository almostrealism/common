"""submit-staged-request.sh: a test-limit rejection does not stall the branch.

When the controller's test-execution-limits lint refuses a remediation prompt
that quotes CI output, the script resubmits it once with each quoted block
reduced to the test ids it names (``reduce_quoted_ci_output`` in
``tools/ci/prompts/prompt-render.sh``). When the submission still fails, it
marks the pull request's head commit with a failing ``remediation-rejected``
status, so the rejection is visible on the pull request and not only in the
workstream channel.

The controller is a ``curl`` stub that answers ``/api/submit`` from a queue of
scripted responses and records each submitted payload; ``gh`` is a stub that
records its arguments.
"""
import json
import os
import stat
import subprocess
import tempfile
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "submit-staged-request.sh")
_RENDER = os.path.join(_REPO_ROOT, "tools", "ci", "prompts", "prompt-render.sh")

# Answers the Nth /api/submit call with $FAKE_SUBMIT_<N> ("<code> <body>") and
# appends each submitted payload to $SUBMIT_PAYLOADS, one JSON document a line.
_FAKE_CURL = r"""#!/usr/bin/env bash
url=""
data=""
prev=""
for a in "$@"; do
    [ "$prev" = "-d" ] && data="$a"
    case "$a" in http://*|https://*) url="$a" ;; esac
    prev="$a"
done
case "$url" in
    */api/submit)
        n=$(( $(cat "$SUBMIT_COUNT" 2>/dev/null || echo 0) + 1 ))
        echo "$n" > "$SUBMIT_COUNT"
        printf '%s\n' "$data" | tr -d '\n' >> "$SUBMIT_PAYLOADS"
        printf '\n' >> "$SUBMIT_PAYLOADS"
        var="FAKE_SUBMIT_${n}"
        answer="${!var}"
        printf '%s\n%s' "${answer#* }" "${answer%% *}"
        ;;
    */api/workstreams)
        printf '[{"workstreamId":"ws-7","defaultBranch":"%s"}]\n200' "$BRANCH"
        ;;
    *)
        printf '{"ok":true}\n200'
        ;;
esac
"""

_FAKE_GH = r"""#!/usr/bin/env bash
printf '%s\n' "$*" >> "$GH_CALLS"
"""

_LINT_REJECTION = json.dumps({
    "ok": False,
    "error": "Prompt instructs the agent to run a broad test set. Forbidden phrases found: Line 9"})
_ACCEPTED = json.dumps({"ok": True, "jobId": "j1", "workstreamId": "ws-7"})


class SubmitStagedRequestRetryTest(unittest.TestCase):
    """Runs the script against a scripted controller."""

    BRANCH = "feature/example"

    def setUp(self):
        self.dir = tempfile.TemporaryDirectory(prefix="staged-retry-")
        self.addCleanup(self.dir.cleanup)
        for name, body in (("curl", _FAKE_CURL), ("gh", _FAKE_GH)):
            path = os.path.join(self.dir.name, name)
            with open(path, "w") as f:
                f.write(body)
            os.chmod(path, os.stat(path).st_mode | stat.S_IXUSR)
        self.request_dir = os.path.join(self.dir.name, "staged-request")
        os.makedirs(self.request_dir)
        with open(os.path.join(self.request_dir, "submit.env"), "w") as f:
            f.write("DESCRIPTION=Resolve python-tests failure\n")
        self.payloads = os.path.join(self.dir.name, "payloads")
        self.gh_calls = os.path.join(self.dir.name, "gh_calls")

    def _write_prompt(self, quoted):
        """Writes the staged prompt, with a quoted block when ``quoted``."""
        text = "Fix the failing test.\n"
        if quoted:
            log = ("FAIL: test_x (pkg.FooTest.test_x)\n"
                   "noise that an old controller reads as an instruction\n")
            text += subprocess.run(
                ["bash", "-c", 'source "$1" && quote_ci_output', "q", _RENDER],
                input=log, capture_output=True, text=True, check=True).stdout
        with open(os.path.join(self.request_dir, "agent-prompt.txt"), "w") as f:
            f.write(text)

    def _run(self, *answers, **extra):
        env = dict(os.environ)
        env["PATH"] = self.dir.name + os.pathsep + env.get("PATH", "")
        env.update(
            BRANCH=self.BRANCH, BASE_BRANCH="master",
            CONTROLLER_URL="http://controller.invalid",
            CF_ACCESS_CLIENT_ID="cid", CF_ACCESS_CLIENT_SECRET="csecret",
            GITHUB_REPOSITORY="o/r", GITHUB_RUN_ID="12345",
            GITHUB_SERVER_URL="https://github.com",
            REMEDIATION_KIND="auto-resolve-python",
            GITHUB_STEP_SUMMARY=os.path.join(self.dir.name, "summary"),
            SUBMIT_COUNT=os.path.join(self.dir.name, "count"),
            SUBMIT_PAYLOADS=self.payloads, GH_CALLS=self.gh_calls,
            CAP_STATUS_SHA="abc123", GH_TOKEN="token")
        for index, answer in enumerate(answers, start=1):
            env["FAKE_SUBMIT_%d" % index] = answer
        env.update(extra)
        return subprocess.run(["bash", _SCRIPT, self.request_dir], env=env,
                              capture_output=True, text=True, timeout=60)

    def _prompts(self):
        with open(self.payloads) as f:
            return [json.loads(line)["prompt"] for line in f if line.strip()]

    def _gh_calls(self):
        if not os.path.exists(self.gh_calls):
            return ""
        with open(self.gh_calls) as f:
            return f.read()

    def test_a_lint_rejection_of_quoted_output_is_retried_reduced(self):
        self._write_prompt(quoted=True)
        result = self._run("400 " + _LINT_REJECTION, "200 " + _ACCEPTED)
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        prompts = self._prompts()
        self.assertEqual(2, len(prompts))
        self.assertIn("noise that an old controller", prompts[0])
        self.assertNotIn("noise that an old controller", prompts[1])
        self.assertIn("> test_x (pkg.FooTest.test_x)", prompts[1])
        self.assertNotIn("remediation-rejected", self._gh_calls())

    def test_a_failed_retry_marks_the_pull_request(self):
        self._write_prompt(quoted=True)
        result = self._run("400 " + _LINT_REJECTION, "400 " + _LINT_REJECTION)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(2, len(self._prompts()))
        calls = self._gh_calls()
        self.assertIn("/repos/o/r/statuses/abc123", calls)
        self.assertIn("context=remediation-rejected", calls)
        self.assertIn("state=failure", calls)
        self.assertIn("target_url=https://github.com/o/r/actions/runs/12345", calls)

    def test_a_prompt_with_no_quoted_block_is_not_retried(self):
        self._write_prompt(quoted=False)
        result = self._run("400 " + _LINT_REJECTION, "200 " + _ACCEPTED)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, len(self._prompts()))
        self.assertIn("context=remediation-rejected", self._gh_calls())

    def test_another_rejection_is_not_retried(self):
        self._write_prompt(quoted=True)
        other = json.dumps({"ok": False, "error": "post_completion_command would run a broad test set"})
        result = self._run("400 " + other, "200 " + _ACCEPTED)
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, len(self._prompts()))
        self.assertIn("context=remediation-rejected", self._gh_calls())


if __name__ == "__main__":
    unittest.main()
