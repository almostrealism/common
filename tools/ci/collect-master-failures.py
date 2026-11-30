#!/usr/bin/env python3
"""Find the tests failing on master, for the round that fixes them.

A master run is never retried and no branch's agent is charged with it, so
before this round a failure on master was seen only when someone happened to
look. "Master Failure Dispatch" fires when a master "Build and Test" run fails,
asks this script whether a fix round should start, and, when one starts, uses
the same script as the round's leads-script so the agent begins from the
failures themselves.

The failures are read from the most recent *completed* master push run that
was not cancelled (a later merge cancels a run before its tests finish): newer
evidence supersedes older, and a master that has since gone green has nothing
left to fix. For that run, every failed test-lane job's log is read for the
Surefire ``<<< FAILURE!`` / ``<<< ERROR!`` lines, giving each failing
``Class#method`` and the lanes it failed on. The lane, log parsing and GitHub
client come from ``collect-observed-flakes.py``, which reads the same runs for
the flaky round.

A round starts only when all of these hold (``--gate``):

  - the most recent completed master run failed, and at least one test in a
    test lane failed in it. A failure with no failing test (a setup step, a
    runner lost mid-job) is the fleet's, not something a coding agent can fix;
  - that run's commit contains the merge of the most recent master-fix pull
    request, if any. Master runs take hours, so after a fix merges the newest
    completed run is often still one that started before it; dispatching from
    it would send a second agent after a failure that is already fixed;
  - at least one failing test is not already being handled. A master-fix round
    that cannot fix a failure in-round records it, and the only record this
    gate can read is a pull request: a fix an earlier round opened, or — once
    the round escalates a backlog task into the ``ready`` stage (see
    ``prompts/master-fix.txt``) — the task-planning round's branch. This gate
    runs in CI with only a ``GITHUB_TOKEN``; the FlowTree controller exposes no
    tracker search, so a tracker task on its own is invisible here and the
    escalation step is what turns it into a pull request this gate then sees.
    When every failing test in the newest run is named by an open pull request
    on one of those branches (``TRACKING_BRANCH_PREFIXES``; any other pull
    request that mentions the test is not a round working on it), the round
    would only repeat the last one, so it does not start. An open
    pull request is unmerged by definition, and the gate reads the newest
    completed run, so a fix that had merged would show in a greener run instead:
    a test still failing here with an open pull request naming it is a known
    failure that nothing has merged a fix for since.

How many rounds may be open at once is not decided here: the round's
cadence gate (``qa-cadence.sh``, one round per branch prefix) holds every
further round off while one is in progress. Together these are the cap: at
most one master-fix branch at a time, started only for a failure that is
current.

Usage:
    collect-master-failures.py [--gate] [--repo owner/name] [--max-runs N]

Reads ``GITHUB_TOKEN`` (and ``GITHUB_REPOSITORY`` when ``--repo`` is omitted)
from the environment. Without ``--gate`` it prints a Markdown leads section.
With ``--gate`` it prints ``dispatch=true|false``, ``run_id=<id>``,
``failing_count=<N>`` and ``required_labels=<JSON object, or empty>``, one per
line, for the workflow to append to ``$GITHUB_OUTPUT``, and a ``::notice::``
line saying why. ``required_labels`` pins the round to macOS only when a test
failed on a Metal lane (see ``required_labels()``); empty lets any Node take
it.
"""
import argparse
import importlib.util
import json
import os
import re
import sys


_CI_DIR = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "collect_observed_flakes", os.path.join(_CI_DIR, "collect-observed-flakes.py"))
flakes = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(flakes)

# The branch whose failures this round fixes, and the prefix of the round's
# branches (the branch-prefix "Master Failure Dispatch" passes to qa-round).
MASTER = "master"
ROUND_BRANCH_PREFIX = "qa/master-fix-"
# Branches whose open pull requests record a failure as handled: a master-fix
# round's own, and a task-planning round's (the branch "Task Planning" creates
# for a task an escalation raised to ``ready``).
TRACKING_BRANCH_PREFIXES = (ROUND_BRANCH_PREFIX, "project/task-")
# Conclusions of a completed run that did not test the merged commit.
NOT_A_RESULT = ("cancelled", "skipped")
# The lanes that run on Metal, and the labels that place a round on a Node with
# it. Named exactly, like remediation-required-labels.sh: a new Metal lane is
# added here deliberately (test_collect_master_failures.py keeps this set and
# analysis.yaml's macOS jobs in step).
METAL_LANES = frozenset(("test-mac", "test-media-mac"))
MACOS_LABELS = {"platform": "macos"}


def latest_completed_master_run(runs):
    """The newest completed push run on master in ``runs`` (newest first), or
    ``None``. A pull-request or deployment run on master's head is not a master
    result: only a push run tests what was merged. Nor is a cancelled or
    skipped run: one is cancelled when a later merge supersedes it, before its
    tests finish, so it says nothing about master. Counting it would let every
    merge that lands while a failing run is still going hide that failure."""
    for run in runs:
        if (run.get("head_branch") == MASTER and run.get("event") == "push"
                and run.get("status") == "completed"
                and run.get("conclusion") not in NOT_A_RESULT):
            return run
    return None


def failing_tests(jobs, job_log):
    """Map each failing ``Class#method`` to the sorted lanes it failed on.

    ``jobs`` are one attempt's jobs; ``job_log`` returns a job's log text. Only
    a failed test-lane job is read."""
    lanes = {}
    for job in jobs:
        if job.get("conclusion") != "failure" or not flakes.is_test_lane(job.get("name", "")):
            continue
        lane = flakes.lane_of(job["name"])
        for name in flakes.surefire_failures(job_log(job["id"])):
            lanes.setdefault(name, set()).add(lane)
    return {name: sorted(found) for name, found in lanes.items()}


def required_labels(failures):
    """The Node labels the round must run on, as a compact JSON object, or
    ``""`` when any Node will do.

    A failure on a Metal lane can only be reproduced where Metal is available,
    so when any failing test failed on one the round is pinned to macOS. Every
    other lane runs on Linux (CPU, OpenCL, CUDA), which the macOS host cannot
    reproduce either, so pinning such a round only queues it behind the other
    macOS-pinned rounds; it is left for whichever Node is free."""
    if any(lane in METAL_LANES for found in failures.values() for lane in found):
        return json.dumps(MACOS_LABELS, separators=(",", ":"), sort_keys=True)
    return ""


def latest_fix_merge(pulls):
    """The merge commit of the most recently merged master-fix pull request in
    ``pulls``, or ``None``."""
    merged = [pull for pull in pulls
              if pull.get("merged_at")
              and str((pull.get("head") or {}).get("ref", "")).startswith(ROUND_BRANCH_PREFIX)]
    if not merged:
        return None
    return max(merged, key=lambda pull: pull["merged_at"]).get("merge_commit_sha")


def _pr_names_test(text, test, allow_simple=True):
    """Whether ``text`` names the failing test ``pkg.Class#method``.

    Matched conservatively, on the ``Class#method`` or ``Class.method`` form a
    round writes when it names a test (fully-qualified or simple class), never
    on the bare method name, and only as a whole token: ``FooTest#computesSum``
    does not match ``FooTest#computesSumHelper`` or ``other.FooTest#computesSum``.
    A false match would wrongly hold a round off and leave master red, so an
    uncertain match counts as not named.

    ``allow_simple`` is ``False`` when another failing test shares this test's
    simple ``Class#method`` under a different package: the simple form is then
    ambiguous between them, so only the fully-qualified name may match."""
    pkg_class, _, method = test.partition("#")
    if not method:
        return False
    names = {pkg_class}
    if allow_simple:
        names.add(pkg_class.rsplit(".", 1)[-1])
    alternation = "|".join(re.escape(name) for name in names)
    pattern = r"(?<![\w.$])(?:%s)[#.]%s(?![\w$])" % (alternation, re.escape(method))
    return re.search(pattern, text) is not None


def _ambiguous_simple_names(failures):
    """The failing tests whose simple ``Class#method`` is shared by another
    failing test in a different package.

    When ``org.one.FooTest#checks`` and ``org.two.FooTest#checks`` both fail, a
    pull request naming only ``FooTest#checks`` cannot tell which it tracks, so
    neither may be matched on the simple form (only on its fully-qualified
    name). Returned as a set of the test keys that must suppress the fallback."""
    by_simple = {}
    for test in failures:
        pkg_class, _, method = test.partition("#")
        if not method:
            continue
        simple = pkg_class.rsplit(".", 1)[-1]
        by_simple.setdefault((simple, method), set()).add(test)
    return {test for tests in by_simple.values() if len(tests) > 1 for test in tests}


def _is_same_repo(pull):
    """Whether ``pull`` originates from the base repository rather than a fork.

    A fork pull request can carry any head branch name, so a ``qa/master-fix-``
    head branch only marks a trusted round when its head repository is the base
    repository. ``head.repo`` is ``None`` when the fork was deleted, which is
    likewise not this repository."""
    head_repo = (pull.get("head") or {}).get("repo") or {}
    base_repo = (pull.get("base") or {}).get("repo") or {}
    head_name = head_repo.get("full_name")
    base_name = base_repo.get("full_name")
    return bool(head_name) and head_name == base_name


def tracked_by_open_pr(failures, open_pulls):
    """Map each failing test named by an open tracking pull request to the
    references of the pull requests that name it (``#<number>``, else the head
    branch).

    Only a pull request from this repository (not a fork) whose head branch
    starts with one of ``TRACKING_BRANCH_PREFIXES`` counts: an unrelated pull
    request that merely mentions a failing test is not a round working on it,
    and counting it could hold the only repair round off and leave master red.
    A branch name is not tied to this repository — a fork pull request may use
    a ``qa/master-fix-`` head branch and name the test — so the head repository
    must match the base repository (as CI's pull-request-entry guards require)
    before the branch-prefix marker is trusted. A failing test with no tracking
    pull request naming it is absent from the map, so a round is held off only
    when every failing test is present.

    For a test whose simple name is shared by another failing test in a
    different package, only its fully-qualified name is matched, so a pull
    request naming the ambiguous simple form tracks neither (see
    ``_ambiguous_simple_names``)."""
    ambiguous = _ambiguous_simple_names(failures)
    tracked = {}
    for pull in open_pulls:
        head = pull.get("head") or {}
        branch = str(head.get("ref") or "")
        if not branch.startswith(TRACKING_BRANCH_PREFIXES):
            continue
        if not _is_same_repo(pull):
            continue
        text = "%s\n%s" % (pull.get("title") or "", pull.get("body") or "")
        number = pull.get("number")
        ref = "#%s" % number if number else branch
        for test in failures:
            if _pr_names_test(text, test, test not in ambiguous):
                tracked.setdefault(test, []).append(ref)
    return tracked


def decide(run, failures, contains_fix, tracked=None):
    """Whether a fix round should start, and why: ``(dispatch, reason)``.

    ``contains_fix`` is whether the run's commit contains the latest fix merge
    (``True`` when there has been none). ``tracked`` maps a failing test to the
    open pull requests that name it (see ``tracked_by_open_pr``); a round is
    held off when every failing test is already being handled by a pull request
    in flight."""
    tracked = tracked or {}
    if run is None:
        return False, "no completed master push run was found"
    if run.get("conclusion") != "failure":
        return False, "the most recent completed master run (%s) concluded %s" % (
            run.get("id"), run.get("conclusion"))
    if not failures:
        return False, "master run %s failed without a failing test in a test lane" % run.get("id")
    if not contains_fix:
        return False, ("master run %s is for a commit that predates the latest master-fix "
                       "merge; its failures may already be fixed" % run.get("id"))
    if all(test in tracked for test in failures):
        refs = sorted({ref for found in tracked.values() for ref in found if ref})
        return False, ("master run %s has %d known failure(s), tracked by %s; a round would "
                       "only repeat the last one" % (
                           run.get("id"), len(failures),
                           ", ".join(refs) if refs else "an open pull request"))
    return True, "master run %s has %d failing test(s)" % (run.get("id"), len(failures))


def render(run, failures):
    """The Markdown leads section for the round's prompt."""
    if run is None or not failures:
        return "_No failing test was found on the most recent completed master run._\n"
    lines = [
        "Master run [%s](%s) (commit `%s`, attempt %s) failed these tests:"
        % (run.get("id"), run.get("html_url", ""), str(run.get("head_sha", ""))[:12],
           run.get("run_attempt", 1)),
        "",
    ]
    for name in sorted(failures):
        lanes = ", ".join(flakes.lane_label(lane) for lane in failures[name])
        lines.append("- `%s` on %s" % (name, lanes))
    lines.append("")
    return "\n".join(lines)


def _contains(client, base_sha, head_sha):
    """Whether ``head_sha`` contains ``base_sha``. A failed comparison counts as
    containing it: the check only exists to avoid a duplicate round, so it must
    never be what stops a round for a real failure."""
    if not base_sha:
        return True
    try:
        comparison = client.compare(base_sha, head_sha)
    except (OSError, ValueError) as error:
        # URLError and HTTPError are OSErrors; a malformed body is a ValueError.
        sys.stderr.write("compare %s...%s failed: %s\n" % (base_sha, head_sha, error))
        return True
    return comparison.get("status") in ("ahead", "identical")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--gate", action="store_true")
    parser.add_argument("--max-runs", type=int, default=30)
    parser.add_argument("--repo", default=os.environ.get("GITHUB_REPOSITORY", ""))
    args = parser.parse_args(list(sys.argv[1:] if argv is None else argv))

    if not args.repo:
        sys.stderr.write("ERROR: --repo or GITHUB_REPOSITORY is required.\n")
        return 1

    client = flakes.GitHubClient(args.repo, os.environ.get("GITHUB_TOKEN", ""))
    run = latest_completed_master_run(
        client.list_workflow_runs(args.max_runs, branch=MASTER))
    failures = {}
    if run is not None and run.get("conclusion") == "failure":
        failures = failing_tests(
            client.list_attempt_jobs(run["id"], int(run.get("run_attempt", 1))),
            client.job_log)

    if not args.gate:
        sys.stdout.write(render(run, failures))
        return 0

    contains_fix = True
    tracked = {}
    if failures:
        contains_fix = _contains(client, latest_fix_merge(client.list_closed_pulls(MASTER)),
                                 run.get("head_sha", ""))
        try:
            tracked = tracked_by_open_pr(failures, client.list_open_pulls(MASTER))
        except (OSError, ValueError) as error:
            # Like _contains: an unavailable tracking check must never be what
            # stops a round for a real failure, so a failed lookup leaves the
            # map empty and the round dispatches.
            sys.stderr.write("listing open pull requests failed: %s\n" % error)
    dispatch, reason = decide(run, failures, contains_fix, tracked)
    print("::notice::%s — %s" % ("starting a master-fix round" if dispatch else "no round", reason))
    print("dispatch=%s" % ("true" if dispatch else "false"))
    print("run_id=%s" % ((run or {}).get("id", "")))
    print("failing_count=%d" % len(failures))
    print("required_labels=%s" % required_labels(failures))
    return 0


if __name__ == "__main__":
    sys.exit(main())
