#!/usr/bin/env python3
"""Dispatch a conflict-resolution agent for each open pull request that
conflicts with its base.

A pull request whose branch conflicts with master (GitHub reports its
``mergeable_state`` as ``dirty``) cannot merge until someone resolves the
conflict, and GitHub fires no ``pull_request`` run for it — there is no
trial-merge commit to build — so the pipeline never dispatched anything and the
pull request waited for a person. This finds every such pull request of this
repository and submits a coding-agent job to its workstream to merge the base in
and resolve the conflict, the same automatic handling the pipeline already gives
a failing test or a staged remediation.

GitHub computes ``mergeable`` lazily: a pull request's detail reports it as
``null`` until GitHub has worked it out, so each candidate is polled a bounded
number of times and, if still unknown, left for the next scheduled round rather
than guessed at.

Every guard that keeps this from dispatching the wrong job, or the same job
twice, lives in :func:`dispatch`, which takes an injected GitHub reader and
controller client so the selection and each guard can be unit-tested without the
network (``test_dispatch_conflict_resolution.py``):

- a pull request from a **fork** is skipped — its workstream is not this
  repository's to resolve, and its code is untrusted;
- a **draft** is skipped — it is not offered for merge yet;
- a pull request **targeting a base other than** the configured base branch is
  skipped — resolving it against the wrong base would add unrelated changes
  without fixing the reported conflict;
- when the caller asks for **registered workstreams only**
  (``REGISTERED_WORKSTREAMS_ONLY=true``), a pull request whose branch has no
  live workstream registered for this repository is skipped, rather than having
  a workstream created for it — for a repository that wants only branches the
  controller already knows about handled automatically (off by default, where
  every dirty branch is registered on demand);
- a pull request whose branch belongs to a **workstream another repository
  owns** (the controller's ``matchedAsDependentRepo``: a companion branch) is
  worked through that owning workstream and no other: its in-flight check below
  is made on the owner, and the controller dispatches the submission on the
  owner, with this repository as the job's checkout. Nothing is registered for
  this repository, and when the controller cannot name one owner it refuses the
  registration and the pull request is skipped (``register-failed``);
- a workstream that already has a **job pending or running**
  (``workstream-idle.sh``) is skipped, so a second agent is not started beside
  the first;
- a head commit already carrying the **remediation cap** status
  (``RemediationBudgetGuard``) is skipped — the per-PR pass limit is reached;
- a head commit already carrying the **conflict-resolution** status is skipped,
  so the same head SHA is never dispatched twice; and
- a submission is only recorded once it succeeds, and it is submitted
  ``automated`` so the controller's accept-automated-jobs switch still governs
  it (the run is gated on that switch up front, too).

The network and controller layers are thin, injected wrappers separated from
``dispatch`` so the pure selection can be driven with recorded-shaped payloads.
"""
import argparse
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request

_HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "collect_observed_flakes", os.path.join(_HERE, "collect-observed-flakes.py"))
flakes = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(flakes)

# GitHub reports a pull request with a merge conflict in this mergeable state.
DIRTY = "dirty"

# The commit-status context this dispatcher sets on a head commit it dispatched
# a conflict-resolution job for. The same context is read back to dedupe a
# second dispatch for the same head SHA, and the pull request labeller reads it
# to show the pull request as a fix in progress rather than needing attention.
CONFLICT_STATUS_CONTEXT = "conflict-resolution"

# The commit-status context the controller sets when it refuses a remediation
# pass because the per-PR cap is reached (submit-agent-job.sh / the labeller's
# RemediationBudgetGuard). A head carrying it has spent its budget.
CAP_STATUS_CONTEXT = "remediation-cap"

# An explicit User-Agent for every controller request. The controller sits
# behind Cloudflare Access, whose bot check rejects urllib's default
# ``Python-urllib/<version>`` agent (typically a 403) where curl — the agent the
# shell scripts automated-intake.sh and register-workstream.sh use — passes.
# Without this the accept-automated-jobs check and the registration both failed
# the moment they reached the tunnel, and a controller that was in fact
# accepting jobs read as closed. Any non-default agent clears the check; this
# names the caller so the controller's access log attributes the request.
CONTROLLER_USER_AGENT = "ar-conflict-resolution-dispatcher"


def controller_error_detail(error):
    """A short, credential-free description of a failed controller request, for
    a log line: the HTTP status of an :class:`urllib.error.HTTPError`, otherwise
    the connection reason (or the exception text when it carries none). The
    Cloudflare Access service-token headers are never part of it, so the detail
    is safe to print."""
    if isinstance(error, urllib.error.HTTPError):
        return "HTTP %s" % error.code
    reason = getattr(error, "reason", None)
    return str(reason) if reason is not None else str(error)


class GitHub:
    """The GitHub REST calls the dispatcher makes, through the shared transient
    retry (:func:`collect_observed_flakes.read_with_retry`). Isolated so
    ``dispatch`` can run against a fake in the unit tests."""

    def __init__(self, repo, token, api="https://api.github.com"):
        self.repo = repo
        self.token = token
        self.api = api.rstrip("/")

    def _request(self, path, method="GET", body=None):
        url = "%s/repos/%s/%s" % (self.api, self.repo, path)
        data = json.dumps(body).encode("utf-8") if body is not None else None
        request = urllib.request.Request(url, data=data, method=method)
        request.add_header("Accept", "application/vnd.github+json")
        request.add_header("X-GitHub-Api-Version", "2022-11-28")
        if self.token:
            request.add_header("Authorization", "Bearer %s" % self.token)
        if data is not None:
            request.add_header("Content-Type", "application/json")
        raw = flakes.read_with_retry(request)
        if not raw:
            return {}
        return json.loads(raw.decode("utf-8"))

    def get_all(self, path):
        """Every item of a repository-relative list endpoint, following its
        pages 100 at a time."""
        separator = "&" if "?" in path else "?"
        items = []
        page = 1
        while True:
            batch = self._request("%s%sper_page=100&page=%d"
                                  % (path, separator, page))
            if not isinstance(batch, list):
                return items
            items.extend(batch)
            if len(batch) < 100:
                return items
            page += 1

    def open_pulls(self):
        """The repository's open pull requests (list form, each with ``head``,
        ``draft`` and ``number``; ``mergeable`` is only on the detail)."""
        return self.get_all("pulls?state=open")

    def pull_detail(self, number):
        """One pull request's detail, which carries ``mergeable`` and
        ``mergeable_state`` (``mergeable`` is ``null`` until GitHub computes
        it)."""
        return self._request("pulls/%d" % number)

    def statuses(self, sha):
        """The commit statuses on a head SHA, newest first."""
        return self.get_all("commits/%s/statuses" % sha)

    def set_status(self, sha, context, state, description, target_url=""):
        """Set a commit status on a head SHA."""
        body = {"state": state, "context": context,
                "description": description[:140]}
        if target_url:
            body["target_url"] = target_url
        self._request("statuses/%s" % sha, method="POST", body=body)


class Controller:
    """The controller operations the dispatcher performs. The in-flight check
    and the submission run the existing CI scripts (``workstream-idle.sh``,
    ``submit-agent-job.sh``), so they behave exactly as every other dispatch path
    does; the accept-automated-jobs check and the registration call the
    controller directly over HTTP, through :meth:`_controller_json`, which sends
    the explicit User-Agent and the transient retry those two need to clear the
    Cloudflare Access tunnel and match the shell scripts' behaviour. Isolated
    behind this class so ``dispatch`` can run against a fake."""

    def __init__(self, repo_url, base_branch, run_url="", env=None, log=print):
        self.repo_url = repo_url
        self.base_branch = base_branch
        self.run_url = run_url
        self.env = dict(os.environ if env is None else env)
        self.log = log

    def _controller_base(self):
        url = self.env.get("CONTROLLER_URL", "").rstrip("/")
        if url:
            return url
        host = self.env.get("CONTROLLER_HOST", "localhost")
        port = self.env.get("CONTROLLER_PORT", "7780")
        return "http://%s:%s" % (host, port)

    def _cf_headers(self):
        cid = self.env.get("CF_ACCESS_CLIENT_ID", "")
        secret = self.env.get("CF_ACCESS_CLIENT_SECRET", "")
        if cid and secret:
            return {"CF-Access-Client-Id": cid, "CF-Access-Client-Secret": secret}
        return {}

    @property
    def registered_only(self):
        """Whether only branches that already have a registered workstream are
        considered (``REGISTERED_WORKSTREAMS_ONLY=true``). Off by default, where
        :meth:`register` finds or creates the branch's workstream."""
        return self.env.get("REGISTERED_WORKSTREAMS_ONLY", "").strip().lower() \
            == "true"

    def _controller_json(self, path, method="GET", body=None, expect=dict):
        """Send one request to the controller and return its parsed JSON body.

        Sends the explicit :data:`CONTROLLER_USER_AGENT` so the Cloudflare
        Access bot check in front of the controller does not reject the request
        the way it rejects urllib's default agent, attaches the Cloudflare Access
        service-token headers, and retries a transient failure through the shared
        :func:`collect_observed_flakes.read_with_retry` — the same transient-retry
        contract the other controller-facing scripts carry. Raises
        :class:`urllib.error.HTTPError` for a non-2xx answer, a connection error
        (``URLError``/``OSError``/timeout) when the controller is unreachable, and
        :class:`ValueError` when the body is not JSON — or is JSON of a type
        other than ``expect`` (an object unless the caller reads a list), which
        the callers would otherwise trip over with ``.get`` — so the caller can
        tell the three outcomes apart rather than raising
        :class:`AttributeError` past the fail-closed warning path."""
        request = urllib.request.Request(
            "%s%s" % (self._controller_base(), path),
            data=json.dumps(body).encode("utf-8") if body is not None else None,
            method=method)
        request.add_header("Accept", "application/json")
        request.add_header("User-Agent", CONTROLLER_USER_AGENT)
        if body is not None:
            request.add_header("Content-Type", "application/json")
        for key, value in self._cf_headers().items():
            request.add_header(key, value)
        attempts = int(self.env.get("GITHUB_API_RETRY_ATTEMPTS",
                                    flakes.REQUEST_RETRY_ATTEMPTS))
        delay = float(self.env.get("GITHUB_API_RETRY_DELAY",
                                   flakes.REQUEST_RETRY_DELAY_SECONDS))
        raw = flakes.read_with_retry(request, attempts=attempts, delay=delay)
        if not raw:
            return expect()
        parsed = json.loads(raw.decode("utf-8"))
        if not isinstance(parsed, expect):
            raise ValueError(
                "controller answer was not a JSON %s (got %s)"
                % ("object" if expect is dict else expect.__name__,
                   type(parsed).__name__))
        return parsed

    def accepts_automated(self):
        """Whether the controller is accepting automated jobs. Fails closed — no
        job is dispatched unless the controller answers an explicit ``true`` —
        the same contract as automated-intake.sh, but it tells the three failing
        outcomes apart instead of reporting every one as a closed intake: a
        genuine ``false`` is a notice, while an unreachable or rejecting
        controller and a malformed answer are warnings that name the HTTP status
        or the exception (never the service-token credential; a malformed value
        the controller supplied is logged with those values redacted)."""
        try:
            payload = self._controller_json(
                "/api/config/accept-automated-jobs")
        except urllib.error.HTTPError as error:
            self.log("::warning::The controller rejected the "
                     "accept-automated-jobs check (%s) — dispatching no "
                     "conflict-resolution job." % controller_error_detail(error))
            return False
        except (urllib.error.URLError, OSError) as error:
            self.log("::warning::Could not reach the controller for the "
                     "accept-automated-jobs check (%s) — dispatching no "
                     "conflict-resolution job." % controller_error_detail(error))
            return False
        except ValueError as error:
            self.log("::warning::The controller's accept-automated-jobs answer "
                     "was not valid JSON (%s) — dispatching no "
                     "conflict-resolution job." % error)
            return False
        accept = payload.get("acceptAutomatedJobs")
        if accept is True:
            return True
        if accept is False:
            self.log("::notice::The controller is not accepting automated jobs "
                     "— dispatching no conflict-resolution job.")
            return False
        self.log("::warning::The controller's accept-automated-jobs answer was "
                 "malformed (acceptAutomatedJobs=%s) — dispatching no "
                 "conflict-resolution job." % self._redact(repr(accept)))
        return False

    def registered(self, branch):
        """Whether a live (not archived) workstream is already registered for
        ``branch`` on this repository, without creating one. Returns None, with
        a warning naming the HTTP status or the exception (never the
        service-token credential), when the controller could not be asked, so
        the caller skips the branch this round rather than guessing."""
        path = "/api/workstreams?repoUrl=%s" % urllib.parse.quote(
            self.repo_url, safe="")
        try:
            listing = self._controller_json(path, expect=list)
        except (urllib.error.URLError, OSError, ValueError) as error:
            self.log("::warning::Could not look up the workstream for %s (%s) "
                     "— skipping it this round."
                     % (branch, controller_error_detail(error)))
            return None
        return any(isinstance(entry, dict)
                   and entry.get("defaultBranch") == branch
                   for entry in listing)

    def register(self, branch):
        """Find-or-create the branch's workstream, returning
        ``(workstream_id, matched_as_dependent)``. ``matched_as_dependent`` is
        true when the branch's workstream is owned by another repository and
        this one only lists it as a dependent — the workstream id is then the
        owner's, through which the branch is worked; an owner answered without a
        usable id gives ``(None, True)``, which dispatches nothing. Returns
        ``(None, False)`` when the controller could not be
        reached or answered an error, and reports why with a warning (the HTTP
        status or the exception, never the service-token credential) rather than
        skipping the pull request silently. The answer is read strictly so a
        malformed one fails closed: ``ok`` must be the JSON boolean ``true``, the
        workstream id a non-empty string (unless the branch matched as a
        dependent repository), and any controller-supplied text in a warning has
        the service-token values redacted."""
        body = {"defaultBranch": branch, "baseBranch": self.base_branch,
                "repoUrl": self.repo_url,
                "settledCiTrigger": self.env.get("SETTLED_CI_TRIGGER",
                                                  "deployment:test")}
        try:
            payload = self._controller_json(
                "/api/workstreams", method="POST", body=body)
        except urllib.error.HTTPError as error:
            self.log("::warning::The controller rejected registration of %s (%s) "
                     "— skipping it this round." % (branch,
                                                    controller_error_detail(error)))
            return (None, False)
        except (urllib.error.URLError, OSError) as error:
            self.log("::warning::Could not reach the controller to register %s "
                     "(%s) — skipping it this round." % (branch,
                                                    controller_error_detail(error)))
            return (None, False)
        except ValueError as error:
            self.log("::warning::The controller's registration answer for %s was "
                     "not valid JSON (%s) — skipping it this round."
                     % (branch, error))
            return (None, False)
        if payload.get("ok") is not True:
            detail = payload.get("error") or payload.get("reason")
            self.log("::warning::The controller did not register %s (%s) — "
                     "skipping it this round."
                     % (branch, self._redact(
                         detail if detail
                         else "ok=%r in its answer" % (payload.get("ok"),))))
            return (None, False)
        workstream_id = payload.get("workstreamId")
        if not isinstance(workstream_id, str) or not workstream_id.strip():
            workstream_id = None
        matched = payload.get("matchedAsDependentRepo") is True
        if workstream_id is None and not matched:
            self.log("::warning::The controller reported %s registered but gave "
                     "no workstream id it could use (workstreamId=%s) — skipping it "
                     "this round."
                     % (branch, self._redact(repr(payload.get("workstreamId")))))
            return (None, False)
        return (workstream_id, matched)

    def _redact(self, text):
        """``text`` as a string with the configured Cloudflare Access
        service-token values replaced by ``***``, so a controller-supplied
        message that echoes the credential is safe to log."""
        text = str(text)
        for key in ("CF_ACCESS_CLIENT_SECRET", "CF_ACCESS_CLIENT_ID"):
            value = self.env.get(key, "")
            if value:
                text = text.replace(value, "***")
        return text

    def idle(self, workstream_id):
        """Whether the workstream has no job pending or running, via
        workstream-idle.sh. That script fails open (an unreachable controller
        reads as idle), so a controller blip does not block a legitimate
        dispatch — the in-flight check is a courtesy, and the controller's own
        stale-submission guard stands behind it."""
        result = self._run_script(
            "workstream-idle.sh",
            extra_env={"WORKSTREAM_ID": workstream_id},
            capture_output=True)
        if result is None:
            return True
        for line in result.splitlines():
            if line.strip() == "inflight=true":
                return False
        return True

    def submit(self, branch, head_sha):
        """Build the conflict-resolution prompt and submit it with
        submit-agent-job.sh. Returns true only when a job was actually created —
        submit-agent-job.sh exits 0 on a skip too (intake closed, the per-PR cap
        refused), so its ``submitted=`` output is read rather than its exit
        code, to avoid recording a conflict-resolution status for a submission
        the controller refused."""
        prompt_fd, prompt_path = tempfile.mkstemp(prefix="resolve-conflicts-",
                                                  suffix=".txt")
        os.close(prompt_fd)
        output_fd, output_path = tempfile.mkstemp(prefix="submit-output-",
                                                  suffix=".txt")
        os.close(output_fd)
        try:
            build = self._run_script(
                "prompts/build-resolve-conflicts-prompt.sh",
                args=[prompt_path],
                extra_env={"BRANCH": branch, "BASE_BRANCH": self.base_branch},
                capture_output=False)
            if build is False:
                return False
            submit_env = {
                "BRANCH": branch,
                "BASE_BRANCH": self.base_branch,
                "REPO_URL": self.repo_url,
                "DESCRIPTION": "Resolve merge conflict with %s" % self.base_branch,
                "REMEDIATION_PASS": "true",
                "OBJECT_ORIENTED_REVIEW_ENABLED": "false",
                "AUTO_CREATE_PR": "false",
                "PROTECT_TEST_FILES": "false",
                "CAP_STATUS_SHA": head_sha,
                "GITHUB_OUTPUT": output_path,
            }
            ran = self._run_script(
                "submit-agent-job.sh", args=[prompt_path],
                extra_env=submit_env, capture_output=False)
            if ran is False:
                return False
            with open(output_path, encoding="utf-8") as handle:
                for line in handle:
                    if line.strip() == "submitted=true":
                        return True
            return False
        finally:
            for path in (prompt_path, output_path):
                try:
                    os.unlink(path)
                except OSError:
                    pass

    def _run_script(self, relative, args=None, extra_env=None,
                    capture_output=False):
        """Run a CI script under ``tools/ci`` with the controller environment
        plus ``extra_env``. Returns the stdout string when ``capture_output``,
        otherwise True on exit 0; returns None/False on failure so the caller
        can fall back (idle fails open, submit fails closed)."""
        command = ["bash", os.path.join(_HERE, relative)] + list(args or [])
        env = dict(self.env)
        env.update(extra_env or {})
        try:
            completed = subprocess.run(
                command, env=env, capture_output=True, text=True, check=False)
        except OSError:
            return None if capture_output else False
        if completed.stdout:
            sys.stderr.write(completed.stdout)
        if completed.stderr:
            sys.stderr.write(completed.stderr)
        if capture_output:
            return completed.stdout if completed.returncode == 0 else None
        return completed.returncode == 0


def is_fork(pr, repo):
    """Whether the pull request's head is a fork rather than a branch in this
    repository. A head with no resolvable repository is treated as a fork — a
    workstream for it would be unusable."""
    full_name = ((pr.get("head") or {}).get("repo") or {}).get("full_name")
    return full_name != repo


def has_status(statuses, context, states=None):
    """Whether the newest status of ``context`` is present and, when ``states``
    is given, in one of those states. Statuses are newest-first and only the
    newest of a context counts, so a status later reset no longer matches."""
    for status in statuses:
        if status.get("context") == context:
            if states is None:
                return True
            return status.get("state") in states
    return False


def _resolve_mergeable(github, pr, poll_attempts, sleep):
    """The pull request's detail once GitHub has computed ``mergeable``, or None
    when it is still unknown after the bounded polling. GitHub computes it
    lazily, so a ``null`` is re-fetched up to ``poll_attempts`` times."""
    detail = github.pull_detail(pr["number"])
    attempt = 1
    while detail.get("mergeable") is None and attempt < poll_attempts:
        sleep()
        detail = github.pull_detail(pr["number"])
        attempt += 1
    if detail.get("mergeable") is None:
        return None
    return detail


def dispatch(github, controller, repo, poll_attempts=3, sleep=None,
             log=print, dry_run=False):
    """Find every open pull request of ``repo`` that conflicts with its base and
    dispatch a conflict-resolution job for it, applying each guard in turn.
    Returns a summary dict: ``dispatched`` (branches a job was submitted for) and
    ``skipped`` (a list of ``{branch, reason}``)."""
    summary = {"dispatched": [], "skipped": [], "intake_open": True}

    # accepts_automated() has already logged why intake is not open — a notice
    # for a genuine ``false``, a warning for an unreachable or malformed answer —
    # so the gate only records the decision here and dispatches nothing.
    if not controller.accepts_automated():
        summary["intake_open"] = False
        return summary

    sleep = sleep or (lambda: time.sleep(3))

    def skip(branch, reason):
        summary["skipped"].append({"branch": branch, "reason": reason})
        log("::notice::Skipping %s: %s" % (branch, reason))

    # A GitHub read or write for one pull request is isolated so its failure
    # skips only that pull request (reason ``github-error``) and the round
    # carries on to the rest, rather than aborting every later dirty pull
    # request until the next scheduled tick. ``read_with_retry`` has already
    # exhausted its transient retries before raising, so the error is treated as
    # this pull request's and no more.
    for pr in github.open_pulls():
        branch = (pr.get("head") or {}).get("ref") or "(unknown)"
        try:
            _dispatch_one(github, controller, repo, pr, branch, poll_attempts,
                          sleep, skip, summary, log, dry_run)
        except (urllib.error.URLError, OSError, ValueError) as error:
            skip(branch, "github-error")
            log("::notice::GitHub error handling %s: %s" % (branch, error))

    return summary


def _dispatch_one(github, controller, repo, pr, branch, poll_attempts, sleep,
                  skip, summary, log, dry_run):
    """Apply every guard to one pull request and, unless a guard skips it,
    dispatch its conflict-resolution job. Guards record a skip through ``skip``
    and return; a dispatch appends to ``summary['dispatched']``. Raised GitHub
    errors propagate to :func:`dispatch`, which isolates them per pull request."""
    if is_fork(pr, repo):
        skip(branch, "fork")
        return
    if pr.get("draft"):
        skip(branch, "draft")
        return
    base_ref = (pr.get("base") or {}).get("ref")
    if base_ref and base_ref != controller.base_branch:
        skip(branch, "wrong-base")
        return

    detail = _resolve_mergeable(github, pr, poll_attempts, sleep)
    if detail is None:
        skip(branch, "mergeable-unknown")
        return
    if detail.get("mergeable_state") != DIRTY:
        skip(branch, "not-dirty")
        return

    sha = (detail.get("head") or {}).get("sha") \
        or (pr.get("head") or {}).get("sha")
    statuses = github.statuses(sha)
    if has_status(statuses, CONFLICT_STATUS_CONTEXT):
        skip(branch, "already-dispatched")
        return
    if has_status(statuses, CAP_STATUS_CONTEXT, states=("failure",)):
        skip(branch, "remediation-cap")
        return

    if getattr(controller, "registered_only", False):
        known = controller.registered(branch)
        if known is None:
            skip(branch, "lookup-failed")
            return
        if not known:
            skip(branch, "unregistered")
            return

    # A companion branch is worked through its owning workstream: the in-flight
    # check is on the owner, and the controller dispatches the job there.
    workstream_id, matched_dependent = controller.register(branch)
    if workstream_id is None:
        skip(branch, "register-failed")
        return
    if matched_dependent:
        log("::notice::%s belongs to workstream %s of another repository; "
            "conflict resolution goes through it" % (branch, workstream_id))
    if not controller.idle(workstream_id):
        skip(branch, "in-flight")
        return

    if dry_run:
        log("::notice::[dry-run] would dispatch conflict resolution for %s"
            % branch)
        summary["dispatched"].append(branch)
        return

    if not controller.submit(branch, sha):
        skip(branch, "submit-failed")
        return

    # The pending status is the dedupe mark, written after a successful submit,
    # so a failed write re-dispatches on the next idle tick. Nothing moves it to
    # a terminal state once the job ends; that lifecycle is tracked separately.
    github.set_status(
        sha, CONFLICT_STATUS_CONTEXT, "pending",
        "Resolving merge conflict with %s" % controller.base_branch,
        controller.run_url)
    summary["dispatched"].append(branch)
    log("::notice::Dispatched conflict resolution for %s" % branch)


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Dispatch conflict-resolution jobs for dirty pull requests.")
    parser.add_argument("--repo", default=os.environ.get("REPO", ""),
                        help="owner/name (default: $REPO)")
    parser.add_argument("--dry-run", action="store_true",
                        help="report what would be dispatched, submit nothing")
    parser.add_argument("--poll-attempts", type=int,
                        default=int(os.environ.get("MERGEABLE_POLL_ATTEMPTS", "3")))
    args = parser.parse_args(argv)

    repo = args.repo
    token = os.environ.get("GH_TOKEN", "")
    if not repo or not token:
        sys.stderr.write("REPO and GH_TOKEN are required\n")
        return 1

    repo_url = os.environ.get("REPO_URL", "git@github.com:%s.git" % repo)
    base_branch = os.environ.get("BASE_BRANCH", "master")
    run_url = ""
    if os.environ.get("GITHUB_RUN_ID") and os.environ.get("GITHUB_REPOSITORY"):
        run_url = "%s/%s/actions/runs/%s" % (
            os.environ.get("GITHUB_SERVER_URL", "https://github.com"),
            os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_RUN_ID"])

    github = GitHub(repo, token)
    controller = Controller(repo_url, base_branch, run_url=run_url)
    summary = dispatch(github, controller, repo,
                       poll_attempts=args.poll_attempts, dry_run=args.dry_run)

    if not summary["intake_open"]:
        # accepts_automated() already said, accurately, why intake is not open.
        print("Intake is not open; no pull requests were considered.")
        return 0

    considered = len(summary["dispatched"]) + len(summary["skipped"])
    print("Considered %d open pull request(s):" % considered)
    for branch in summary["dispatched"]:
        print("  - %s: dispatched" % branch)
    for entry in summary["skipped"]:
        print("  - %s: skipped (%s)" % (entry["branch"], entry["reason"]))
    print("Dispatched %d conflict-resolution job(s); skipped %d pull request(s)."
          % (len(summary["dispatched"]), len(summary["skipped"])))
    return 0


if __name__ == "__main__":
    sys.exit(main())
