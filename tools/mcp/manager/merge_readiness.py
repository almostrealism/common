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
  still running, the labeller reports a stage still in progress (or has not
  reported a ``ci:`` stage at all yet), or GitHub
  has not yet computed (or the payload does not report) whether the PR
  merges cleanly.
- ``blocked`` — not a draft, and something a person or agent must act on
  stops the merge: a payload that does not say whether the PR is open or a
  draft, or whose labels cannot be read, failing, stale, missing or only partly readable CI,
  CI whose pass cannot be confirmed (a skipped or missing required check when
  only the workflow jobs could be read), an
  unresolved review thread, a merge conflict, GitHub's ``blocked`` mergeable
  state (an unmet branch-protection requirement) or ``mergeable: false``
  in any other computed state, the labeller's ``ci: needs
  attention`` / ``ci: review limit`` / ``ci: stalled`` / ``ci: owner action``,
  or a companion PR that
  is a draft, failing, has open threads, or is itself blocked in any of
  those ways, or a dependent repository whose companion PR could not be
  looked up or read at all, or a workstream whose dependent repositories
  could not be read.
- ``ready_to_merge`` — not a draft, CI passed on the head commit, no
  unresolved review thread on the PR or any companion PR, and no labeller
  stage other than ``ci: ready for review``.

``merge_blockers`` lists, in plain words, every reason the PR is not
``ready_to_merge``; it is empty exactly when it is.
"""

from typing import Optional

import companion_prs
import github_check_status

# The status :func:`head_ci_status` reports for a head commit whose CI could
# only be partly read: some GitHub request failed, so a pass cannot be trusted.
INCOMPLETE = "incomplete"

# The error :func:`assess` records for a dependent repository it left unread
# because the caller's workspace scope could not confirm its org.
UNCONFIRMED_SCOPE = ("its org is not confirmed as named by the workstream's "
                     "own workspace alone, so it was not inspected")

# The ``repo`` :func:`assess` records for the companion entry that stands for
# every dependent repository when the workstream itself could not be read.
UNREAD_DEPENDENTS = "the workstream's dependent repositories"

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
    "ci: needs attention", "ci: review limit", "ci: stalled",
    "ci: owner action"})
IN_PROGRESS_LABELS = frozenset({
    "ci: validating", "ci: auto-review", "ci: full tests", "ci: auto-fix",
    "ci: companion"})
# Draft-only labels: on a PR no longer a draft they mean the labeller has not
# yet run since the PR was marked ready for review.
DRAFT_LABELS = frozenset({"ci: ready to launch", "ci: awaiting approval"})
READY_LABEL = "ci: ready for review"
# Every label the labeller owns starts with this prefix; one not listed above
# is a stage this reader does not know, so it blocks rather than being ignored.
STAGE_LABEL_PREFIX = "ci: "

# The ``mergeable_state`` values GitHub reports. Any other value is not a
# computed result, so :func:`mergeability_unknown` reads it as unknown.
MERGEABLE_STATES = frozenset({
    "behind", "blocked", "clean", "dirty", "draft", "has_hooks", "unknown",
    "unstable"})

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


def label_names(pr: dict) -> Optional[list]:
    """The names of a GitHub PR payload's labels, or ``None`` when they cannot
    be read.

    GitHub always reports ``labels`` as a list of objects, each with a string
    ``name``. A payload that does not (``labels`` missing, a string, an
    object, an entry that is not an object or has no non-empty string name)
    may be hiding a blocking label such as ``ci: needs attention``, so it is
    reported as unreadable rather than as no labels: readiness fails closed.

    Args:
        pr: A GitHub PR detail or listing payload.

    Returns:
        The label names in order, or ``None``.
    """
    labels = pr.get("labels")
    if not isinstance(labels, list):
        return None
    names = [label.get("name") if isinstance(label, dict) else None
             for label in labels]
    if any(not isinstance(name, str) or not name for name in names):
        return None
    return names


def derive(pr: dict, ci_status: Optional[str], unresolved: Optional[int],
           companions: list, ci_details: Optional[list] = None) -> dict:
    """The merge readiness of one pull request from facts already read.

    Args:
        pr: The GitHub PR detail payload (``draft``, ``state``,
            ``merged_at``, ``labels``, ``mergeable`` and ``mergeable_state``
            are read). Labels carrying no ``ci:`` stage at all mean the
            labeller has not reported on the PR yet, so it is still waiting.
            A payload missing either mergeability field, such as
            a pull-request listing entry, never reads as ready to merge. Only
            ``state`` ``"closed"`` is closed; any ``state`` other than
            ``"open"`` (missing, ``null``, unrecognised) blocks, as do
            labels :func:`label_names` cannot read.
        ci_status: The head commit's status from :func:`head_ci_status`;
            ``None`` when it was not read, which only happens for a PR that is
            closed or a draft.
        unresolved: The number of unresolved review threads, or ``None`` when
            they could not be read (which blocks: readiness fails closed).
        companions: One dict per open companion PR, each with ``repo``, and
            either ``error`` (``number`` too when the PR was found) or
            ``number``, ``draft``, ``labels`` (names; ``None`` when
            unreadable, which blocks),
            ``mergeable``, ``mergeable_state``, ``ci_status``,
            ``ci_details`` (optional) and ``unresolved``.
        ci_details: The head commit's :func:`head_ci_reasons`, carried into
            a CI blocker so it names its cause.

    Returns:
        dict with ``merge_readiness`` (one of the module's values) and
        ``merge_blockers`` (a list of reasons; empty only when ready to merge).
    """
    if pr.get("merged_at"):
        return _result(MERGED, ["the pull request is already merged"])
    state = pr.get("state")
    if state == "closed":
        return _result(CLOSED, ["the pull request is closed"])
    if state != "open":
        return _result(BLOCKED, [
            "GitHub did not report whether this PR is open (state "
            f"{state!r}), so it cannot be confirmed ready to merge"])
    labels = label_names(pr)
    if labels is not None and IMPLEMENTING_LABEL in labels:
        return _result(IMPLEMENTATION_IN_PROGRESS, [
            "an agent is implementing the approved plan; wait for its commits "
            "and their CI"])
    if pr.get("draft") is True:
        return _result(PLAN_AWAITING_LAUNCH, [
            "the pull request is a draft: a plan awaiting the owner's approval, "
            "whatever its CI says; marking it ready for review approves it and "
            "launches the implementation"])
    blockers: list = []
    waiting: list = []
    _draft_reason(pr.get("draft"), "this PR", blockers)
    _ci_reason(ci_status, "the head commit", blockers, waiting, ci_details)
    _stage_reasons(labels, "this PR", blockers, waiting)
    _thread_reason(unresolved, "this PR", blockers)
    _mergeability_reason(pr, "this PR", blockers, waiting)
    for companion in companions:
        name = (f"companion PR {companion.get('repo')}#{companion['number']}"
                if companion.get("number") else
                f"the companion PR in {companion.get('repo')}")
        if companion.get("error"):
            blockers.append(f"{name} could not be read: {companion['error']}")
            continue
        _draft_reason(companion.get("draft"), name, blockers)
        _ci_reason(companion.get("ci_status"), name, blockers, waiting,
                   companion.get("ci_details"))
        _stage_reasons(companion.get("labels"), name, blockers, waiting)
        _thread_reason(companion.get("unresolved"), name, blockers)
        _mergeability_reason(companion, name, blockers, waiting)
    if blockers:
        return _result(BLOCKED, blockers + waiting)
    if waiting:
        return _result(CI_IN_PROGRESS, waiting)
    return _result(READY_TO_MERGE, [])


# The ``ci_source`` values that observe every job of the head commit, so the
# status derived from them stands even when another sub-request failed.
CONFIRMING_SOURCES = frozenset({github_check_status.SOURCE_CHECK_RUNS,
                                github_check_status.SOURCE_WORKFLOW_JOBS})


def head_ci_status(head: dict) -> str:
    """The CI status readiness reads from ``github_check_status.read_head``.

    ``read_head`` folds whatever it could read into ``overall_status``, says
    which signal that was under ``ci_source`` and lists the sub-requests that
    failed under ``errors``. The status stands when every request succeeded,
    or when it was derived from a source that observes every job of the head
    (the check runs, or the workflow runs and their jobs) and every other
    failure was GitHub refusing a request for lack of a token permission: a
    refused endpoint hides nothing the confirming source did not see, while
    a listing that was read but came back incomplete or malformed may be
    hiding a failure. A failed read of the base branch's required checks is
    not counted here: the job fallback, the only reader of them, reports
    :data:`github_check_status.UNCONFIRMED` rather than a pass whenever the
    required checks are unknown. Otherwise a pass derived from only part of the signals cannot
    be trusted, so readiness fails closed: the status is :data:`INCOMPLETE`,
    unless what was read already shows a failure.

    Args:
        head: The ``read_head`` result for one head commit.

    Returns:
        ``overall_status``, or :data:`INCOMPLETE`.
    """
    overall = head.get("overall_status")
    errors = head.get("errors") or {}
    if not errors or overall == "failure":
        return overall
    unexplained = [key for key, error in errors.items()
                   if key != "required_checks_error"
                   and not (isinstance(error, dict) and error.get("permission_error"))]
    if head.get("ci_source") in CONFIRMING_SOURCES and not unexplained:
        return overall
    return INCOMPLETE


def head_ci_reasons(head: dict) -> list:
    """The details behind a head's CI status that a blocker should carry.

    The reasons a pass could not be confirmed (``unconfirmed``) and every
    failed sub-request that was refused for lack of a token permission, which
    names the permission, the endpoint and the repository: that is a setting
    to change once, not a failure to retry.

    Args:
        head: The ``read_head`` result for one head commit.

    Returns:
        the detail strings, possibly empty.
    """
    reasons = list(head.get("unconfirmed") or [])
    for error in (head.get("errors") or {}).values():
        if isinstance(error, dict) and error.get("permission_error"):
            reasons.append(f"the token lacks '{error.get('missing_permission')}' "
                           f"for {error.get('endpoint')} on {error.get('repository')}")
    return reasons


def mergeability_unknown(pr: dict) -> bool:
    """Whether ``pr`` does not say if it merges cleanly.

    GitHub computes mergeability lazily: right after a push, or a change to
    the base branch, the PR detail answers ``mergeable: null`` and
    ``mergeable_state: "unknown"``, and that state may hide a conflict. The
    labeller (``mergeability_unknown`` in ``tools/ci/pr-status-labels.py``)
    reads ``unknown`` and ``null`` the same way. A payload missing either field (a pull-request
    listing entry carries neither) does not fully report mergeability, which
    is unknown too: readiness fails closed rather than trusting a conflict or
    a branch-protection block it never saw. So is a field of the wrong type
    (a ``mergeable`` that is not a boolean) or a ``mergeable_state`` outside
    :data:`MERGEABLE_STATES` (``null``, a number, an empty or unrecognised
    string): it is not a result GitHub computed."""
    mergeable = pr.get("mergeable")
    state = pr.get("mergeable_state")
    if not isinstance(mergeable, bool) or not isinstance(state, str) \
            or state not in MERGEABLE_STATES:
        return True
    return state == "unknown"


def _result(readiness: str, blockers: list) -> dict:
    """The two fields every derivation returns."""
    return {"merge_readiness": readiness, "merge_blockers": blockers}


def _stage_reasons(labels: Optional[list], subject: str, blockers: list,
                   waiting: list) -> None:
    """Append why the labeller's stage on ``subject`` keeps the PR from
    merging, if it does: an attention label blocks, a stage still running or
    a draft label left after the PR was marked ready is waiting, and a
    ``ci:`` label this reader does not know blocks (it fails closed when the
    labeller's vocabulary drifts). Labels that
    could not be read (``None``, or anything but a list of non-empty strings)
    block, since they may hide an attention label. The labeller gives every
    open PR a ``ci:`` stage, so labels with none (an empty list included) mean
    it has not reported yet: waiting, never ready."""
    if not isinstance(labels, list) \
            or any(not isinstance(label, str) or not label for label in labels):
        blockers.append(f"the labels of {subject} could not be read, so the "
                        "labeller's stage cannot be confirmed")
        return
    # A companion repo without the labeller workflow never reads ready here;
    # tracked follow-up: "a companion PR in a repo without the PR Status
    # Labels workflow holds the pair at ci_in_progress forever".
    if not any(label.startswith(STAGE_LABEL_PREFIX) for label in labels):
        waiting.append(f"the labeller has not reported a stage on {subject} "
                       f"(no '{STAGE_LABEL_PREFIX}...' label)")
        return
    for label in labels:
        if label in ATTENTION_LABELS:
            blockers.append(f"the labeller reports '{label}' on {subject}")
        elif label in IN_PROGRESS_LABELS or label == IMPLEMENTING_LABEL:
            waiting.append(f"the labeller reports '{label}' on {subject}")
        elif label in DRAFT_LABELS:
            waiting.append(f"the labeller still shows '{label}' from the draft "
                           f"on {subject}; it has not run since the PR was "
                           "marked ready")
        elif label != READY_LABEL and label.startswith(STAGE_LABEL_PREFIX):
            blockers.append(f"the labeller reports '{label}' on {subject}, a "
                            "stage this reader does not know, so it cannot "
                            "confirm the PR is ready")


def _mergeability_reason(pr: dict, subject: str, blockers: list,
                         waiting: list) -> None:
    """Append why GitHub's mergeability of ``subject`` keeps the PR from
    merging, if it does. ``dirty`` is a conflict and ``blocked`` an unmet
    branch-protection requirement (a required review or check); both block.
    So does ``draft`` when the draft flag does not already say so (a flag that
    is ``True`` is reported by ``_draft_reason``): the two disagree, and
    GitHub's own state is never overridden by the flag.
    Mergeability not yet computed, or not reported, is waiting. Otherwise an
    explicit ``mergeable: false`` blocks whatever the state says: it is
    GitHub's own verdict that the PR cannot be merged. ``unstable`` blocks as
    well: GitHub sees a failing or pending commit status on the head, which the
    CI reading (check runs first, commit status only as a fallback) may not
    have counted, so a green CI reading is not enough to call the PR ready.

    Known false block: the pipeline's own bookkeeping statuses
    (``remediation-submitted``, ``-rejected``, ``-cap``, ``-outcome``) are
    written with state ``failure`` and also make GitHub report ``unstable``,
    so a head the labeller shows as ``ci: ready for review`` can read as
    blocked here. That errs on the safe side; telling those contexts apart is
    a tracked follow-up ("don't let pipeline bookkeeping statuses make an
    'unstable' PR read as blocked")."""
    state = pr.get("mergeable_state")
    if state == "dirty":
        blockers.append(f"merge conflict between {subject} and its base branch")
    elif state == "blocked":
        blockers.append(f"GitHub reports {subject} blocked from merging by an "
                        "unmet branch-protection requirement")
    elif state == "draft" and pr.get("draft") is not True:
        blockers.append(f"GitHub reports {subject} as a draft (mergeable_state "
                        "'draft') although its draft flag does not")
    elif mergeability_unknown(pr):
        waiting.append(f"GitHub has not reported whether {subject} merges "
                       "cleanly")
    elif pr.get("mergeable") is False:
        blockers.append(f"GitHub reports {subject} cannot be merged "
                        f"(mergeable_state '{state}')")
    elif state == "unstable":
        blockers.append(f"GitHub reports a failing or pending commit status on "
                        f"{subject} (mergeable_state 'unstable')")


def _draft_reason(draft, subject: str, blockers: list) -> None:
    """Append why ``subject``'s draft flag keeps the PR from merging: it is a
    draft, or the payload does not say. Only an explicit boolean ``false`` is
    a PR ready for review; a missing or malformed flag fails closed."""
    if draft is True:
        blockers.append(f"{subject} is a draft")
    elif not isinstance(draft, bool):
        blockers.append(f"GitHub did not report whether {subject} is a draft, "
                        "so it cannot be confirmed ready for review")


def _ci_reason(ci_status: Optional[str], subject: str, blockers: list,
               waiting: list, details: Optional[list] = None) -> None:
    """Append why ``subject``'s CI status keeps the PR from merging, if it
    does: still running is waiting, anything but success is a blocker.
    ``details`` (from :func:`head_ci_reasons`) are appended to an incomplete
    or unconfirmed blocker so it names its cause."""
    if ci_status == "success":
        return
    suffix = f": {'; '.join(details)}" if details else ""
    if ci_status == "pending":
        waiting.append(f"CI is still running on {subject}")
    elif ci_status == INCOMPLETE:
        blockers.append(f"CI on {subject} could only be partly read (a GitHub "
                        f"request failed), so a pass cannot be confirmed{suffix}")
    elif ci_status == github_check_status.UNCONFIRMED:
        blockers.append(f"CI on {subject} did not fail, but a pass cannot be "
                        f"confirmed{suffix}")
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
        The count, or ``None`` on any error. An incomplete page (a missing
        ``repository``, ``reviewThreads``, ``nodes`` or ``pageInfo``, a thread
        without an ``isResolved`` flag, or a next page whose cursor is not a
        non-empty string or was already followed) is an error, so a partial answer is never read as
        "no unresolved threads" and a cycling cursor cannot loop forever.
    """
    count = 0
    cursor = None
    seen: set = set()
    while True:
        result = server._github_graphql_request(
            _THREADS_QUERY,
            {"owner": owner, "repo": repo, "pr": number, "cursor": cursor})
        if not isinstance(result, dict) or result.get("errors") \
                or not isinstance(result.get("data"), dict):
            return None
        repository = result["data"].get("repository")
        if not isinstance(repository, dict):
            return None
        pull = repository.get("pullRequest")
        if not isinstance(pull, dict):
            return None
        threads = pull.get("reviewThreads")
        if not isinstance(threads, dict):
            return None
        nodes = threads.get("nodes")
        page = threads.get("pageInfo")
        if not isinstance(nodes, list) or not isinstance(page, dict) \
                or not isinstance(page.get("hasNextPage"), bool) \
                or any(not isinstance(thread, dict)
                       or not isinstance(thread.get("isResolved"), bool)
                       for thread in nodes):
            return None
        count += sum(1 for thread in nodes if not thread["isResolved"])
        if not page["hasNextPage"]:
            return count
        if not isinstance(page.get("endCursor"), str) or not page["endCursor"] \
                or page["endCursor"] in seen:
            return None
        cursor = page["endCursor"]
        seen.add(cursor)


def _companion_facts(owner: str, repo: str, number: int) -> dict:
    """Read the facts :func:`derive` needs about one companion PR."""
    pr = server._github_request("GET", f"/repos/{owner}/{repo}/pulls/{number}")
    if not isinstance(pr, dict) or pr.get("ok") is False:
        error = pr.get("error") if isinstance(pr, dict) else None
        return {"error": error or "the PR could not be fetched"}
    sha = (pr.get("head") or {}).get("sha", "")
    head = github_check_status.read_head(owner, repo, sha, base_ref(pr)) \
        if sha else None
    facts = {
        "draft": pr.get("draft"),
        "labels": label_names(pr),
        "ci_status": head_ci_status(head) if head is not None else None,
        "ci_details": head_ci_reasons(head) if head is not None else [],
        "unresolved": unresolved_thread_count(owner, repo, number),
    }
    for field in ("mergeable", "mergeable_state"):
        if field in pr:
            facts[field] = pr[field]
    return facts


def assess(owner: str, repo: str, pr: dict, workstream_id: str = "",
           org: str = "", head_ci: Optional[dict] = None) -> dict:
    """Read what :func:`derive` needs about ``pr`` and derive its readiness.

    Nothing more is read for a PR that is closed, a draft or being
    implemented: its readiness follows from the payload alone. Otherwise the
    head commit's CI is read when ``head_ci`` is not given, then the PR's
    unresolved review threads and, for a workstream with dependent
    repositories, every open companion PR on the same branch (its draft flag,
    labels, mergeability, head commit's CI and unresolved threads). A
    dependent repository the caller's workspace scope leaves unread is
    recorded as a companion with an ``error``, which blocks: readiness never
    takes "not inspected" for "no companion". So is a workstream whose
    configuration could not be read, under ``repo``
    :data:`UNREAD_DEPENDENTS`: its companions are unknown, not absent.

    Args:
        owner: The PR's repository owner.
        repo: The PR's repository name.
        pr: The GitHub PR detail payload (``GET /pulls/{number}``), which
            carries the mergeability fields a listing entry lacks.
        workstream_id: The workstream whose dependent repositories are the
            companions; empty uses the one bound to the request's token.
        org: The caller's explicit org. A caller that addressed one repository
            explicitly asked about that repository alone, so no companions are
            read.
        head_ci: The head commit's ``github_check_status.read_head`` result
            when the caller already read it.

    Returns:
        dict with ``merge_readiness``, ``merge_blockers``,
        ``unresolved_threads`` (``None`` when not read or unreadable) and
        ``companion_prs`` (one entry per companion PR read).
    """
    early = derive(pr, None, 0, [])
    if early["merge_readiness"] in (MERGED, CLOSED, PLAN_AWAITING_LAUNCH,
                                    IMPLEMENTATION_IN_PROGRESS):
        return dict(early, unresolved_threads=None, companion_prs=[])
    head = pr.get("head") or {}
    sha = head.get("sha", "")
    if head_ci is None and sha:
        head_ci = github_check_status.read_head(owner, repo, sha, base_ref(pr))
    ci_status = head_ci_status(head_ci) if head_ci is not None else None
    ci_details = head_ci_reasons(head_ci) if head_ci is not None else []
    unresolved = unresolved_thread_count(owner, repo, pr.get("number"))
    # The pair is explicit when org is: a caller passes org and repo together.
    repos, unconfirmed, unread = companion_prs.dependent_repos(
        workstream_id, org, "")
    companions = [{"repo": f"{c_owner}/{c_name}", "error": UNCONFIRMED_SCOPE}
                  for c_owner, c_name in unconfirmed]
    if unread:
        companions.append({"repo": UNREAD_DEPENDENTS, "error": unread})
    for entry in companion_prs.find_prs(repos, head.get("ref", "")) if repos else []:
        if entry.get("error"):
            companions.append(dict(entry))
        elif entry.get("found"):
            c_owner, c_name = entry["repo"].split("/", 1)
            facts = companion_prs.in_org(
                c_owner, lambda o=c_owner, n=c_name, num=entry["number"]:
                _companion_facts(o, n, num))
            companions.append(dict(facts, repo=entry["repo"], number=entry["number"]))
    result = derive(pr, ci_status, unresolved, companions, ci_details)
    return dict(result, unresolved_threads=unresolved, companion_prs=companions)


def base_ref(pr: dict) -> str:
    """The base branch a GitHub PR payload names, or ``""`` when it names none."""
    base = pr.get("base")
    ref = base.get("ref") if isinstance(base, dict) else None
    return ref if isinstance(ref, str) else ""


# Bound last: the helpers above need ``server`` only when called, and
# ``server`` may import this module while it loads (see ``companion_prs``).
import server  # noqa: E402
