"""Whether a pull request can be merged, derived for ``github_pr_labels`` and
``github_pr_check_status``.

A ``ci: ...`` label alone cannot answer that question. The labeller writes it
from CI runs, the label may be stale by the time it is read, and a label like
``ci: ready for review`` says nothing about unresolved review threads or a
companion pull request in a dependent repository. Reading a plan's draft PR
as "ready to merge" from its green label alone is the mistake this module
exists to prevent: a draft is a plan awaiting the owner's approval, whatever
its runs say.

:func:`derive` is the rule, a pure function over facts already read;
:func:`assess` reads those facts (the head commit's CI, the unresolved review
threads, each companion PR) through ``server`` so the test suite's patches on
``server._github_request`` and ``server._github_graphql_request`` apply. It is
not a ``*_tools`` module: it registers no tools of its own.

The values of ``merge_readiness``:

- ``merged`` / ``closed`` — the PR is no longer open.
- ``plan_awaiting_launch`` — a draft: a plan awaiting the owner's approval.
  Marking it ready for review approves it and launches the implementation.
- ``implementation_in_progress`` — ``ci: implementing``: an agent is
  implementing the approved plan and has not pushed its first commit.
- ``ci_in_progress`` — not a draft, nothing blocks it, but CI on the head is
  still running, the labeller reports a stage still in progress, or GitHub
  has not yet computed whether the PR merges cleanly.
- ``blocked`` — not a draft, and something a person or agent must act on
  stops the merge: failing, stale or missing CI, an unresolved review thread,
  a merge conflict, the labeller's ``ci: needs attention`` / ``ci: review
  limit`` / ``ci: stalled``, or a companion PR that is a draft, failing or has open threads.
- ``ready_to_merge`` — not a draft, CI passed on the head commit, no
  unresolved review thread on the PR or any companion PR, and no labeller
  stage other than ``ci: ready for review``.

``merge_blockers`` lists, in plain words, every reason the PR is not
``ready_to_merge``; it is empty exactly when it is.
"""

from typing import Optional

import companion_prs
import github_check_status

MERGED = "merged"
CLOSED = "closed"
PLAN_AWAITING_LAUNCH = "plan_awaiting_launch"
IMPLEMENTATION_IN_PROGRESS = "implementation_in_progress"
CI_IN_PROGRESS = "ci_in_progress"
BLOCKED = "blocked"
READY_TO_MERGE = "ready_to_merge"

# The labeller's labels (tools/ci/pr-status-labels.py) this derivation reads.
# ``ci: stalled`` is a stage that overran its time: a person must look.
IMPLEMENTING_LABEL = "ci: implementing"
ATTENTION_LABELS = frozenset({
    "ci: needs attention", "ci: review limit", "ci: stalled"})
IN_PROGRESS_LABELS = frozenset({
    "ci: validating", "ci: auto-review", "ci: full tests", "ci: auto-fix",
    "ci: companion"})
# Draft-only labels: on a PR no longer a draft they mean the labeller has not
# yet run since the PR was marked ready for review.
DRAFT_LABELS = frozenset({"ci: ready to launch", "ci: awaiting approval"})

_THREADS_QUERY = """
query($owner: String!, $repo: String!, $pr: Int!, $cursor: String) {
  repository(owner: $owner, name: $repo) {
    pullRequest(number: $pr) {
      reviewThreads(first: 100, after: $cursor) {
        pageInfo { hasNextPage endCursor }
        nodes { isResolved }
      }
    }
  }
}
"""


def label_names(pr: dict) -> list:
    """The names of a GitHub PR payload's labels."""
    return [label.get("name") for label in (pr.get("labels") or [])
            if isinstance(label, dict)]


def derive(pr: dict, ci_status: Optional[str], unresolved: Optional[int],
           companions: list) -> dict:
    """The merge readiness of one pull request from facts already read.

    Args:
        pr: The GitHub PR payload (``draft``, ``state``, ``merged_at``,
            ``labels`` and, when present, ``mergeable_state`` are read).
        ci_status: The head commit's overall status
            (``github_check_status.overall_status``); ``None`` when it was not
            read, which only happens for a PR that is closed or a draft.
        unresolved: The number of unresolved review threads, or ``None`` when
            they could not be read (which blocks: readiness fails closed).
        companions: One dict per open companion PR, each with ``repo`` and
            ``number`` and either ``error`` or ``draft``, ``ci_status`` and
            ``unresolved``.

    Returns:
        dict with ``merge_readiness`` (one of the module's values) and
        ``merge_blockers`` (a list of reasons; empty only when ready to merge).
    """
    if pr.get("merged_at"):
        return _result(MERGED, ["the pull request is already merged"])
    if pr.get("state") and pr.get("state") != "open":
        return _result(CLOSED, ["the pull request is closed"])
    labels = label_names(pr)
    if IMPLEMENTING_LABEL in labels:
        return _result(IMPLEMENTATION_IN_PROGRESS, [
            "an agent is implementing the approved plan; wait for its commits "
            "and their CI"])
    if pr.get("draft"):
        return _result(PLAN_AWAITING_LAUNCH, [
            "the pull request is a draft: a plan awaiting the owner's approval, "
            "whatever its CI says; marking it ready for review approves it and "
            "launches the implementation"])
    blockers: list = []
    waiting: list = []
    _ci_reason(ci_status, "the head commit", blockers, waiting)
    for label in labels:
        if label in ATTENTION_LABELS:
            blockers.append(f"the labeller reports '{label}'")
        elif label in IN_PROGRESS_LABELS:
            waiting.append(f"the labeller reports '{label}'")
        elif label in DRAFT_LABELS:
            waiting.append(f"the labeller still shows '{label}' from the draft; "
                           "it has not run since the PR was marked ready")
    _thread_reason(unresolved, "this PR", blockers)
    if pr.get("mergeable_state") == "dirty":
        blockers.append("merge conflict with the base branch")
    elif mergeability_unknown(pr):
        waiting.append("GitHub has not yet computed whether the pull request "
                       "merges cleanly")
    for companion in companions:
        name = f"companion PR {companion.get('repo')}#{companion.get('number')}"
        if companion.get("error"):
            blockers.append(f"{name} could not be read: {companion['error']}")
            continue
        if companion.get("draft"):
            blockers.append(f"{name} is a draft")
        _ci_reason(companion.get("ci_status"), name, blockers, waiting)
        _thread_reason(companion.get("unresolved"), name, blockers)
    if blockers:
        return _result(BLOCKED, blockers + waiting)
    if waiting:
        return _result(CI_IN_PROGRESS, waiting)
    return _result(READY_TO_MERGE, [])


def mergeability_unknown(pr: dict) -> bool:
    """Whether GitHub has not yet computed if ``pr`` merges cleanly.

    GitHub computes mergeability lazily: right after a push, or a change to
    the base branch, the PR detail answers ``mergeable: null`` and
    ``mergeable_state: "unknown"``, and that state may hide a conflict. The
    labeller (``mergeability_unknown`` in ``tools/ci/pr-status-labels.py``)
    reads it the same way. A payload without either field (a listing entry)
    is not unknown: it simply does not report mergeability."""
    return pr.get("mergeable_state") == "unknown" or (
        "mergeable" in pr and pr["mergeable"] is None)


def _result(readiness: str, blockers: list) -> dict:
    """The two fields every derivation returns."""
    return {"merge_readiness": readiness, "merge_blockers": blockers}


def _ci_reason(ci_status: Optional[str], subject: str, blockers: list,
               waiting: list) -> None:
    """Append why ``subject``'s CI status keeps the PR from merging, if it
    does: still running is waiting, anything but success is a blocker."""
    if ci_status == "success":
        return
    if ci_status == "pending":
        waiting.append(f"CI is still running on {subject}")
    else:
        blockers.append(f"CI on {subject} is '{ci_status or 'unknown'}', "
                        "not passing")


def _thread_reason(unresolved: Optional[int], subject: str,
                   blockers: list) -> None:
    """Append why ``subject``'s review threads keep the PR from merging."""
    if unresolved is None:
        blockers.append(f"the review threads of {subject} could not be read")
    elif unresolved:
        blockers.append(f"{unresolved} unresolved review thread(s) on {subject}")


def unresolved_thread_count(owner: str, repo: str, number: int) -> Optional[int]:
    """The number of unresolved review threads on a pull request, or ``None``
    when GitHub could not be read.

    Args:
        owner: Repository owner.
        repo: Repository name.
        number: The PR number.

    Returns:
        The count, or ``None`` on any error.
    """
    count = 0
    cursor = None
    while True:
        result = server._github_graphql_request(
            _THREADS_QUERY,
            {"owner": owner, "repo": repo, "pr": number, "cursor": cursor})
        if not isinstance(result, dict) or result.get("errors") \
                or not isinstance(result.get("data"), dict):
            return None
        pull = (result["data"].get("repository") or {}).get("pullRequest")
        if not isinstance(pull, dict):
            return None
        threads = pull.get("reviewThreads") or {}
        count += sum(1 for thread in threads.get("nodes") or []
                     if not thread.get("isResolved"))
        page = threads.get("pageInfo") or {}
        if not page.get("hasNextPage"):
            return count
        cursor = page.get("endCursor")


def _companion_facts(owner: str, repo: str, number: int) -> dict:
    """Read the facts :func:`derive` needs about one companion PR."""
    pr = server._github_request("GET", f"/repos/{owner}/{repo}/pulls/{number}")
    if not isinstance(pr, dict) or pr.get("ok") is False:
        error = pr.get("error") if isinstance(pr, dict) else None
        return {"error": error or "the PR could not be fetched"}
    sha = (pr.get("head") or {}).get("sha", "")
    return {
        "draft": bool(pr.get("draft")),
        "ci_status": github_check_status.read_head(owner, repo, sha)["overall_status"]
        if sha else None,
        "unresolved": unresolved_thread_count(owner, repo, number),
    }


def assess(owner: str, repo: str, pr: dict, workstream_id: str = "",
           org: str = "", ci_status: Optional[str] = None) -> dict:
    """Read what :func:`derive` needs about ``pr`` and derive its readiness.

    Nothing more is read for a PR that is closed, a draft or being
    implemented: its readiness follows from the payload alone. Otherwise the
    head commit's CI is read when ``ci_status`` is not given, then the PR's
    unresolved review threads and, for a workstream with dependent
    repositories, every open companion PR on the same branch (its draft flag,
    its head commit's CI and its unresolved threads).

    Args:
        owner: The PR's repository owner.
        repo: The PR's repository name.
        pr: The GitHub PR payload.
        workstream_id: The workstream whose dependent repositories are the
            companions; empty uses the one bound to the request's token.
        org: The caller's explicit org. A caller that addressed one repository
            explicitly asked about that repository alone, so no companions are
            read.
        ci_status: The head commit's overall status when the caller already
            read it.

    Returns:
        dict with ``merge_readiness``, ``merge_blockers``,
        ``unresolved_threads`` (``None`` when not read or unreadable) and
        ``companion_prs`` (one entry per companion PR read).
    """
    early = derive(pr, ci_status, 0, [])
    if early["merge_readiness"] in (MERGED, CLOSED, PLAN_AWAITING_LAUNCH,
                                    IMPLEMENTATION_IN_PROGRESS):
        return dict(early, unresolved_threads=None, companion_prs=[])
    head = pr.get("head") or {}
    if ci_status is None:
        sha = head.get("sha", "")
        ci_status = github_check_status.read_head(owner, repo, sha)["overall_status"] \
            if sha else None
    unresolved = unresolved_thread_count(owner, repo, pr.get("number"))
    companions = []
    # The pair is explicit when org is: a caller passes org and repo together.
    repos = companion_prs.companion_repos(workstream_id, org, "")
    for entry in companion_prs.find_prs(repos, head.get("ref", "")) if repos else []:
        if entry.get("error"):
            companions.append(dict(entry))
        elif entry.get("found"):
            c_owner, c_name = entry["repo"].split("/", 1)
            facts = companion_prs.in_org(
                c_owner, lambda o=c_owner, n=c_name, num=entry["number"]:
                _companion_facts(o, n, num))
            companions.append(dict(facts, repo=entry["repo"], number=entry["number"]))
    result = derive(pr, ci_status, unresolved, companions)
    return dict(result, unresolved_threads=unresolved, companion_prs=companions)


# Bound last: the helpers above need ``server`` only when called, and
# ``server`` may import this module while it loads (see ``companion_prs``).
import server  # noqa: E402
