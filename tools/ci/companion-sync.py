#!/usr/bin/env python3
"""Restart an owning pull request's pipeline when its companion branch moves.

A workstream owned by one repository can list other repositories as dependent
repositories. Its agents may commit to the same-named branch of each, and every
repository then has its own pull request, merged together as a pair. Only the
owning repository's pipeline drives the pair: the dependent (companion)
repository's auto-review submission is skipped by the controller
(``matchedAsDependentRepo``), and the owner's review loop, once it settles, is
what starts the test runs of both pull requests.

That leaves one gap. When an agent working for the owning workstream commits to
a companion branch only, nothing happens on the owning repository: no validate
run, no review, no test run — and the pair waits for ever, the owning pull
request possibly still showing ``ci: ready for review`` earned against older
companion code. This script closes it from the owning repository's side.

For every open pull request of the calling (owning) repository it:

1. finds each companion repository's branch of the same name (a companion
   repository with no such branch is not part of this pair);
2. reads which companion commits the newest run of the pull request's CI built
   against — the ``record_status`` commit status the owning pipeline sets on its
   head commit, whose description lists ``owner/name@sha`` for each companion it
   checked out. When the head commit carries no such record (its pipeline
   predates the record) a companion commit dated after the newest run started
   counts as new;
3. when a companion has a commit newer than that, marks the head commit with
   the ``sync_status`` commit status naming the new companion commits — the
   labeller (``pr-status-labels.py``, its ``companion_status``) treats every run
   that started before that status as stale, so the pull request leaves
   ``ci: ready for review`` — then cancels the head commit's test runs still in
   progress (they test old companion code) and re-runs its newest validate run.
   The re-run validate run builds against the new companion commits and sends
   the review agent, and when the review settles the controller starts the test
   runs of both pull requests, as after any push.

New review feedback restarts the pipeline the same way. A review thread left
on a companion pull request (or on the owning one) after the newest run
started changes nothing on the owning repository either, so no review pass
would ever address it and the pair sat in ``ci: auto-review`` until someone
launched a fix by hand. With ``review_threads`` on (``REVIEW_THREADS``, on
unless set to ``false``) a thread that is unanswered (``review_thread_state``:
only an agent reply ending with the reply marker answers it, never the login)
and whose latest comment is newer than that run counts as movement: the
restart's ``sync=`` key covers the new threads' latest-comment links as well
as the companion commits, so each new comment restarts the pipeline once. The
restarted review is not a repeat for the controller, whose dedupe key holds
the companions' heads and unanswered threads too, so a review pass is sent
and addresses the threads in the dependent checkout. While the temporary
``REVIEW_THREADS_ACCEPT_ANY_REPLY`` switch is exactly ``true``
(``review_thread_state.accepts_any_reply``), any reply answers a thread; the
run logs a warning saying so.

Guards, each recorded as a skip reason in the summary (``restart`` takes an
injected GitHub reader for each repository so they are unit-tested without the
network, ``test_companion_sync.py``):

- a pull request from a **fork** is skipped — the pair is never a fork's;
- a head commit at the per-PR **remediation cap** (the ``remediation-cap``
  failure status) is skipped — the restart would send another review pass;
- a pull request with **no companion branch** is not part of a pair;
- with **no validate run** on the head commit (a conflicted pull request gets
  none) there is nothing to re-run, and one **still running** is left alone:
  the next round reads what it recorded;
- a pull request whose runs already built against every companion's head is
  **current**;
- a restart already made for these very companion commits (the ``sync_status``
  carries the ``sync=`` digest of exactly that commit set — the description is
  cut to 140 characters, so the full list cannot be relied on — and the
  validate run started after it) is never repeated, so a
  pipeline that cannot record its companion commits is restarted once per
  companion commit, not on every round;
- the head commit is read again right before the re-run, so a push that
  supersedes it in the meantime is left to its own pipeline.

The caller's workflow holds the controller credential: without it the restarted
review could not be submitted, so ``main`` acts on nothing (a fork's run, or a
repository with no controller, never restarts anything).
"""
import argparse
import hashlib
import importlib.util
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request

_HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "dispatch_conflict_resolution",
    os.path.join(_HERE, "dispatch-conflict-resolution.py"))
conflict = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(conflict)
_labels_spec = importlib.util.spec_from_file_location(
    "pr_status_labels", os.path.join(_HERE, "pr-status-labels.py"))
labels = importlib.util.module_from_spec(_labels_spec)
_labels_spec.loader.exec_module(labels)
threads = labels.review_threads

# The commit status the owning pipeline sets on its head commit listing the
# companion commits a run built against ("owner/name@sha ...").
RECORD_STATUS = "upstream-commits"

# The commit status this script sets on a head commit whose pipeline it
# restarted because a companion moved; the labeller reads it as the moment
# earlier runs became stale.
SYNC_STATUS = "companion-sync"

CAP_STATUS = conflict.CAP_STATUS_CONTEXT

# The token a ``sync_status`` description starts with, naming the companion
# commit set the restart was made for by a fixed-length digest.
SYNC_KEY_PREFIX = "sync="
SYNC_KEY_LENGTH = 16


class Repository(conflict.GitHub):
    """The GitHub calls made on one repository, owning or companion: the
    conflict dispatcher's reader plus the few reads and writes this script
    adds. Isolated so ``restart`` can run against fakes.

    Every argument but ``accept_any_reply`` (``repo``, ``token``, ``api``) is
    forwarded to ``conflict.GitHub`` unchanged. The keyword-only
    ``accept_any_reply`` is the temporary any-reply switch
    (``review_thread_state.accepts_any_reply``) its thread reads apply."""

    def __init__(self, *args, accept_any_reply=False, **kwargs):
        super().__init__(*args, **kwargs)
        self.accept_any_reply = accept_any_reply

    def branch_head(self, branch):
        """The head commit SHA of ``branch``, or None when the branch does not
        exist."""
        try:
            ref = self._request("git/ref/heads/%s"
                                % urllib.parse.quote(branch, safe="/"))
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return None
            raise
        return ((ref or {}).get("object") or {}).get("sha")

    def commit_date(self, sha):
        """The committer date of ``sha`` (a GitHub timestamp), or None."""
        commit = self._request("commits/%s" % sha)
        return (((commit or {}).get("commit") or {}).get("committer") or {}) \
            .get("date")

    def pull_head(self, number):
        """The current head SHA of pull request ``number``."""
        return ((self.pull_detail(number) or {}).get("head") or {}).get("sha")

    def workflow_runs(self, workflow_file, sha):
        """The runs of ``workflow_file`` on commit ``sha``."""
        return self._request("actions/workflows/%s/runs?head_sha=%s&per_page=50"
                             % (workflow_file, sha)).get("workflow_runs", [])

    def cancel_run(self, run_id):
        """Cancel workflow run ``run_id``."""
        self._request("actions/runs/%d/cancel" % run_id, method="POST")

    def rerun(self, run_id):
        """Re-run every job of workflow run ``run_id`` as a new attempt."""
        self._request("actions/runs/%d/rerun" % run_id, method="POST")

    def graphql(self, query, variables):
        """Post one GraphQL query and return its parsed answer."""
        request = urllib.request.Request(
            "%s/graphql" % self.api, method="POST",
            data=json.dumps({"query": query, "variables": variables}).encode("utf-8"))
        if self.token:
            request.add_header("Authorization", "Bearer %s" % self.token)
        request.add_header("Content-Type", "application/json")
        return json.loads(conflict.flakes.read_with_retry(request).decode("utf-8"))

    def unanswered_threads(self, branch, number=None):
        """The unanswered review threads (``review_thread_state.unanswered``)
        of the open pull request of ``branch`` — pull request ``number`` when
        it is known — an empty list when the branch has no open pull request,
        or None when they cannot all be read."""
        if number is None:
            owner = self.repo.split("/")[0]
            pulls = self._request("pulls?state=open&head=%s"
                                  % urllib.parse.quote("%s:%s" % (owner, branch), safe=""))
            if not isinstance(pulls, list):
                return None
            if not pulls:
                return []
            number = pulls[0].get("number")
        return threads.read_unanswered(self.graphql, self.repo, number,
                                       self.accept_any_reply)


def parse_record(description):
    """The ``{owner/name: sha}`` a record status's description lists. Tokens
    that are not ``owner/name@sha`` are ignored."""
    record = {}
    for token in (description or "").split():
        name, at, sha = token.partition("@")
        if at and "/" in name and sha:
            record[name] = sha
    return record


def format_commits(commits):
    """``owner/name@sha`` for each companion commit, space separated, in a
    stable order — the form both statuses use."""
    return " ".join("%s@%s" % (name, commits[name]) for name in sorted(commits))


def sync_key(commits, waiting=()):
    """A fixed-length digest of the companion commit set ``commits`` and of
    the new unanswered review threads ``waiting`` (each identified by its
    latest comment's link). The ``sync_status`` description is cut to 140
    characters, too short to list three or more companions in full, so the
    restart guard compares this key rather than the listed commits. With no
    thread the key is the commits' alone, as it always was."""
    text = format_commits(commits)
    links = sorted(thread.get("latest_url") or "" for thread in waiting)
    if links:
        text += " threads=" + ",".join(links)
    digest = hashlib.sha256(text.encode("utf-8"))
    return digest.hexdigest()[:SYNC_KEY_LENGTH]


def marker_description(commits, waiting=()):
    """The ``sync_status`` description for a restart made for ``commits`` and
    the new unanswered threads ``waiting``: the ``sync=<key>`` token first, so
    it survives truncation, then what moved for a person reading the status."""
    return "%s%s Restarted: %s" % (SYNC_KEY_PREFIX, sync_key(commits, waiting),
                                   describe_change(commits, waiting))


def describe_change(commits, waiting=()):
    """What a restart is for, for a person: the moved companion commits, then
    how many new unanswered review threads there are."""
    parts = []
    if commits:
        parts.append(format_commits(commits))
    if waiting:
        parts.append("%d new unanswered review thread(s)" % len(waiting))
    return "; ".join(parts)


def new_threads(owner, companions_by_repo, pr, branch, since, log):
    """The unanswered review threads of the owning pull request and of each
    companion pull request on ``branch`` whose latest comment is newer than
    ``since`` (the newest run's start): feedback no review pass has seen yet.
    A pull request whose threads cannot be read contributes none and is
    logged; it is read again on the next round."""
    cutoff = labels.parse_time(since)
    found = []
    readers = [(owner, pr.get("number"))] + [
        (reader, None) for reader in companions_by_repo.values()]
    for reader, number in readers:
        waiting = reader.unanswered_threads(branch, number)
        if waiting is None:
            log("::notice::Could not read the review threads of %s on %s"
                % (reader.repo, branch))
            continue
        found.extend(thread for thread in waiting
                     if cutoff is None
                     or (labels.parse_time(thread.get("latest_at")) or cutoff) > cutoff)
    return found


def marked_key(description):
    """The key a ``sync_status`` description carries, or None."""
    for token in (description or "").split():
        if token.startswith(SYNC_KEY_PREFIX):
            return token[len(SYNC_KEY_PREFIX):]
    return None


def run_start(run):
    """When ``run``'s latest attempt started (a GitHub timestamp)."""
    return run.get("run_started_at") or run.get("created_at")


def moved_companions(companions, record, last_start, commit_date):
    """The companions whose branch head is newer than what the last run built
    against, as ``{owner/name: sha}``.

    ``record`` (from the record status) is exact: a companion it lists at a
    different SHA moved. A companion it does not list — or every companion, when
    the head commit has no record — is judged by date: its head commit moved
    when it was committed after ``last_start``, the newest run's start.
    ``commit_date`` reads a commit's date lazily, as only the fallback needs
    it."""
    moved = {}
    cutoff = labels.parse_time(last_start)
    for name, sha in companions.items():
        if name in record:
            if record[name] != sha:
                moved[name] = sha
            continue
        when = labels.parse_time(commit_date(name, sha))
        if cutoff is None or (when is not None and when > cutoff):
            moved[name] = sha
    return moved


def restart(owner, companions_by_repo, config, log=print, dry_run=False):
    """Restart the pipeline of every open pull request of ``owner`` whose
    companion branch moved past what its last run built against, applying every
    guard. ``companions_by_repo`` maps ``owner/name`` to that companion
    repository's reader. Returns a summary dict: ``restarted`` (branches) and
    ``skipped`` (``{branch, reason}`` entries)."""
    summary = {"restarted": [], "skipped": []}

    def skip(branch, reason):
        summary["skipped"].append({"branch": branch, "reason": reason})
        log("::notice::Skipping %s: %s" % (branch, reason))

    for pr in owner.open_pulls():
        branch = (pr.get("head") or {}).get("ref") or "(unknown)"
        if config.get("branch") and branch != config["branch"]:
            continue
        try:
            _restart_one(owner, companions_by_repo, config, pr, branch, skip,
                         summary, log, dry_run)
        except (urllib.error.URLError, OSError, ValueError) as error:
            skip(branch, "github-error")
            log("::notice::GitHub error handling %s: %s" % (branch, error))
    return summary


def _restart_one(owner, companions_by_repo, config, pr, branch, skip, summary,
                 log, dry_run):
    """Apply every guard to one pull request and, unless one skips it, restart
    its pipeline."""
    if conflict.is_fork(pr, owner.repo):
        skip(branch, "fork")
        return
    sha = (pr.get("head") or {}).get("sha")
    statuses = owner.statuses(sha)
    if conflict.has_status(statuses, CAP_STATUS, states=("failure",)):
        skip(branch, "remediation-cap")
        return

    companions = {}
    for name, reader in companions_by_repo.items():
        head = reader.branch_head(branch)
        if head:
            companions[name] = head
    if not companions:
        skip(branch, "no-companion")
        return

    runs = [run for run in owner.workflow_runs(config["workflow_file"], sha)
            if run.get("head_branch") == branch]
    validate = labels.newest(
        [run for run in runs if run.get("event") == config["validate_event"]])
    tests = [run for run in runs if run.get("event") == config["test_event"]]
    if validate is None:
        skip(branch, "no-validate-run")
        return
    if validate.get("status") != "completed":
        skip(branch, "validate-in-progress")
        return

    record_status = labels.newest_status(statuses, config["record_status"])
    record = parse_record(record_status.get("description")) \
        if record_status else {}
    starts = [run_start(run) for run in [validate] + tests if run_start(run)]
    last_start = max(starts, key=labels.parse_time) if starts else None
    moved = moved_companions(
        companions, record, last_start,
        lambda name, commit: companions_by_repo[name].commit_date(commit))
    waiting = new_threads(owner, companions_by_repo, pr, branch, last_start, log) \
        if config.get("review_threads") else []
    if not moved and not waiting:
        skip(branch, "current")
        return

    commits = describe_change(moved, waiting)
    sync = labels.newest_status(statuses, config["sync_status"])
    already_marked = sync is not None \
        and marked_key(sync.get("description")) == sync_key(moved, waiting)
    if already_marked and not labels.started_before(validate,
                                                    sync.get("created_at")):
        skip(branch, "already-restarted")
        return

    if dry_run:
        log("::notice::[dry-run] would restart %s for %s" % (branch, commits))
        summary["restarted"].append(branch)
        return

    if owner.pull_head(pr["number"]) != sha:
        skip(branch, "superseded")
        return
    if not already_marked:
        owner.set_status(sha, config["sync_status"], "success",
                         marker_description(moved, waiting), config.get("run_url", ""))
    for run in tests:
        if run.get("status") != "completed":
            owner.cancel_run(run["id"])
            log("::notice::Cancelled test run %s of %s: it tests older "
                "companion code" % (run["id"], branch))
    owner.rerun(validate["id"])
    summary["restarted"].append(branch)
    log("::notice::Restarted %s's pipeline (validate run %s) for %s"
        % (branch, validate["id"], commits))


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Restart owning pull requests whose companion branch moved.")
    parser.add_argument("--dry-run", action="store_true",
                        help="report what would be restarted, change nothing")
    args = parser.parse_args(argv)

    repo = os.environ.get("REPO", "")
    token = os.environ.get("GH_TOKEN", "")
    names = [name.strip() for name in
             os.environ.get("COMPANION_REPOS", "").split(",") if name.strip()]
    workflow_file = os.environ.get("WORKFLOW_FILE", "")
    if not repo or not token or not names or not workflow_file:
        sys.stderr.write("REPO, GH_TOKEN, COMPANION_REPOS and WORKFLOW_FILE "
                         "are required\n")
        return 1
    if not os.environ.get("CF_ACCESS_CLIENT_SECRET"):
        print("::notice::No controller credentials in this run — a restarted "
              "review could not be submitted, so nothing is restarted.")
        return 0

    run_url = ""
    if os.environ.get("GITHUB_RUN_ID") and os.environ.get("GITHUB_REPOSITORY"):
        run_url = "%s/%s/actions/runs/%s" % (
            os.environ.get("GITHUB_SERVER_URL", "https://github.com"),
            os.environ["GITHUB_REPOSITORY"], os.environ["GITHUB_RUN_ID"])
    config = {
        "review_threads": os.environ.get("REVIEW_THREADS", "true").strip().lower() != "false",
        "workflow_file": workflow_file,
        "validate_event": os.environ.get("VALIDATE_EVENT") or "pull_request",
        "test_event": os.environ.get("TEST_EVENT") or "deployment",
        "record_status": os.environ.get("RECORD_STATUS") or RECORD_STATUS,
        "sync_status": os.environ.get("SYNC_STATUS") or SYNC_STATUS,
        "branch": os.environ.get("BRANCH", ""),
        "run_url": run_url,
    }
    any_reply = threads.accepts_any_reply(
        os.environ.get(threads.ACCEPT_ANY_REPLY_VARIABLE))
    if any_reply:
        print("::warning::Any reply answers a review thread: the review-thread "
              "marker check is disabled by %s" % threads.ACCEPT_ANY_REPLY_VARIABLE)
    companion_token = os.environ.get("COMPANION_TOKEN") or token
    owner = Repository(repo, token, accept_any_reply=any_reply)
    companions = {name: Repository(name, companion_token,
                                   accept_any_reply=any_reply)
                  for name in names}
    summary = restart(owner, companions, config, dry_run=args.dry_run)

    for branch in summary["restarted"]:
        print("  - %s: restarted" % branch)
    for entry in summary["skipped"]:
        print("  - %s: skipped (%s)" % (entry["branch"], entry["reason"]))
    print("Restarted %d pull request(s); skipped %d."
          % (len(summary["restarted"]), len(summary["skipped"])))
    return 0


if __name__ == "__main__":
    sys.exit(main())
