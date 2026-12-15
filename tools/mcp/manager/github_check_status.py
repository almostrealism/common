"""Overall-status derivation for ``github_pr_check_status``.

Kept out of ``github_tools.py`` so that module does not grow past its length
cap, and so the status vocabulary has a single home. :func:`read_head` reads a
head commit's signals through ``server`` (so the test suite's patches on
``server._github_request`` apply); the rest are pure functions over
already-fetched GitHub payloads.

The degradation path exists because a fine-grained personal access token can
be granted ``Actions: read`` but not ``Checks: read`` on a given repository,
so the commit check-runs endpoint answers ``403`` while workflow runs succeed.
When that happens the tool records the error as partial and derives the
overall status from the workflow runs and the combined commit status instead
of failing the whole call — see :func:`overall_status`.
"""

from urllib.parse import quote

# Conclusions that count as a clean pass.
_PASSING = ("success", "skipped", "neutral")

# The check-runs listing is read 100 runs (GitHub's maximum) to a page, over at
# most this many pages, so a surprising total cannot loop without end.
_CHECK_RUN_PAGE_SIZE = 100
_CHECK_RUN_MAX_PAGES = 20


def commit_status_signal(state: str):
    """Map a combined commit-status ``state`` onto a ``(status, conclusion)``
    pair in the check-run vocabulary, so it folds into the same derivation as
    check runs and workflow runs.

    GitHub's combined status ``state`` is one of ``success``, ``failure``,
    ``error`` or ``pending``; ``error`` is treated as a failure.

    Args:
        state: the combined commit-status ``state`` value.

    Returns:
        a ``(status, conclusion)`` tuple.
    """
    if state == "success":
        return ("completed", "success")
    if state in ("failure", "error"):
        return ("completed", "failure")
    return ("in_progress", None)


def latest_check_runs(check_runs: list) -> list:
    """The check runs that are still in force: the newest attempt of each check.

    Re-running a workflow adds new check runs to the same check suite and keeps
    the earlier attempts listed, so a failed first attempt would otherwise count
    against a head whose retry passed. Runs are grouped by check suite and name,
    and the highest id (ids increase with creation) wins, as in the labeller's
    ``check_conclusion``. The suite is part of the key so that two workflows
    with a job of the same name are never merged, which would let one hide the
    other's failure. A run without an integer id cannot be ordered, and a run
    without a suite cannot be told apart from a same-named run of another
    workflow; each such run is kept as is rather than grouped.

    Args:
        check_runs: shaped check runs, each with ``id``, ``check_suite_id`` and
            ``name``.

    Returns:
        the newest run of each check, in the order the checks were first seen.
    """
    newest: dict = {}
    for position, run in enumerate(check_runs):
        if not _orderable(run.get("id")) or run.get("check_suite_id") is None:
            key = ("ungrouped", position, None)
        else:
            key = (run.get("check_suite_id"), run.get("name"))
        current = newest.get(key)
        if current is None or run["id"] > current["id"]:
            newest[key] = run
    return list(newest.values())


def _orderable(run_id) -> bool:
    """Whether a check-run id can be compared with others: an integer, not a bool."""
    return isinstance(run_id, int) and not isinstance(run_id, bool)


def _signals(workflow_runs: list, check_runs: list, commit_status_state: str):
    """The ``(status, conclusion)`` pairs the overall status is derived from.

    Check runs are the richest signal and are used alone when present, which
    keeps behaviour identical for repositories whose checks the token can
    read. When they are absent — unreadable on this repository, for example —
    the workflow runs and the combined commit status stand in for them.
    Superseded attempts of a check are dropped first (see
    :func:`latest_check_runs`).
    """
    if check_runs:
        return [(r.get("status"), r.get("conclusion"))
                for r in latest_check_runs(check_runs)]
    signals = [(r.get("status"), r.get("conclusion")) for r in workflow_runs]
    if commit_status_state:
        signals.append(commit_status_signal(commit_status_state))
    return signals


def overall_status(workflow_runs: list, check_runs: list,
                   commit_status_state: str, pipeline_current: bool,
                   had_errors: bool) -> str:
    """Derive the single overall-status word for a PR head commit.

    Returns one of ``no_runs``, ``unknown``, ``stale``, ``pending``,
    ``failure``, ``success`` or ``mixed``. ``unknown`` is distinct from
    ``no_runs``: it means nothing could be read because a sub-request failed,
    not that the commit genuinely has no runs.

    Args:
        workflow_runs: the shaped workflow runs for the head commit.
        check_runs: the shaped check runs for the head commit (empty when
            the check-runs endpoint could not be read).
        commit_status_state: the combined commit-status ``state``, or ``""``
            when it was not consulted or carried no statuses.
        pipeline_current: whether a run targets the PR's head commit SHA.
        had_errors: whether any sub-request failed (so the result is partial).

    Returns:
        the overall-status word.
    """
    if not workflow_runs and not check_runs and not commit_status_state:
        return "unknown" if had_errors else "no_runs"
    if workflow_runs and not pipeline_current and not commit_status_state:
        return "stale"
    signals = _signals(workflow_runs, check_runs, commit_status_state)
    if any(status != "completed" for status, _ in signals):
        return "pending"
    conclusions = [c for _, c in signals if c]
    if not conclusions:
        return "pending"
    if any(c == "failure" for c in conclusions):
        return "failure"
    if all(c in _PASSING for c in conclusions):
        return "success"
    return "mixed"


def read_check_runs(owner: str, repo: str, head_sha: str) -> dict:
    """Read every check run of one commit, following the listing's pages.

    GitHub returns at most one page of check runs per request (30 unless asked
    for more, 100 at most), and matrix shards retried over several attempts can
    put a commit well past that, so a failing check may sit on a later page.
    Pages are requested until the reported ``total_count`` is collected, bounded
    by :data:`_CHECK_RUN_MAX_PAGES`. A short page ends the listing only when no
    ``total_count`` was reported; a short page that leaves the reported total
    uncollected is an incomplete listing and is returned as an error, as is a
    page whose ``check_runs`` is missing, not a list or holds anything but
    objects, or whose ``total_count`` is not an integer: an unreadable page is
    never taken for an empty one.

    Args:
        owner: Repository owner.
        repo: Repository name.
        head_sha: The commit whose check runs are read.

    Returns:
        ``{"check_runs": [...], "total_count": n}`` holding every page's runs,
        or the error dict of the first request that failed. A listing still
        incomplete after the page bound is reported as an error too, so a
        caller never mistakes part of the runs for all of them.
    """
    collected: list = []
    total = None
    for page in range(1, _CHECK_RUN_MAX_PAGES + 1):
        result = server._github_request(
            "GET",
            f"/repos/{owner}/{repo}/commits/{head_sha}/check-runs"
            f"?per_page={_CHECK_RUN_PAGE_SIZE}&page={page}",
        )
        if isinstance(result, dict) and result.get("ok") is False:
            return result
        if not isinstance(result, dict):
            return {"ok": False, "error": "Unexpected response listing check runs"}
        listed = result.get("check_runs")
        if not isinstance(listed, list) or not all(isinstance(r, dict) for r in listed):
            return {"ok": False,
                    "error": "the check-run listing carried no check_runs list"}
        reported = result.get("total_count", total)
        if reported is not None and (isinstance(reported, bool)
                                     or not isinstance(reported, int)):
            return {"ok": False,
                    "error": "the check-run listing carried no numeric total_count"}
        collected.extend(listed)
        total = reported
        if total is not None and len(collected) >= total:
            return {"check_runs": collected, "total_count": len(collected)}
        if len(listed) < _CHECK_RUN_PAGE_SIZE:
            if total is not None:
                return {"ok": False,
                        "error": f"the check-run listing ended after "
                                 f"{len(collected)} of {total} runs"}
            return {"check_runs": collected, "total_count": len(collected)}
    return {"ok": False,
            "error": f"more than {_CHECK_RUN_MAX_PAGES * _CHECK_RUN_PAGE_SIZE} "
                     "check runs; the listing was not read in full"}


def workflow_run_listing(result):
    """The workflow runs carried by one ``actions/runs`` answer, or its error.

    A failed request, an answer that is not an object, an object whose
    ``workflow_runs`` is missing or not a list, and a list holding anything but
    objects are all errors: an unreadable listing is never taken for an empty
    one, as in :func:`read_check_runs`.

    Args:
        result: what ``server._github_request`` returned for the listing.

    Returns:
        the list of workflow-run objects, or an ``{"ok": False, "error": ...}``
        dict describing why the listing could not be read.
    """
    if isinstance(result, dict) and result.get("ok") is False:
        return result
    if not isinstance(result, dict):
        return {"ok": False, "error": "Unexpected response listing workflow runs"}
    listed = result.get("workflow_runs")
    if not isinstance(listed, list) or not all(isinstance(r, dict) for r in listed):
        return {"ok": False,
                "error": "the workflow-run listing carried no list of runs"}
    return listed


def read_head(owner: str, repo: str, head_sha: str) -> dict:
    """Read every CI signal GitHub holds for one head commit.

    The workflow runs, the check runs and, when those could not be read, the
    combined commit status, folded into one overall-status word by
    :func:`overall_status`. Shared by ``github_pr_check_status``, which shows
    them, and the merge-readiness derivation (``merge_readiness``), which reads
    a PR's own head and each companion PR's head through it.

    Args:
        owner: Repository owner.
        repo: Repository name.
        head_sha: The commit whose CI is read.

    Returns:
        dict with ``workflow_runs`` and ``check_runs`` (shaped lists),
        ``pipeline_current`` (whether a signal targets ``head_sha``),
        ``overall_status`` and ``errors`` (the failed sub-requests, empty when
        every request succeeded).
    """
    # Sub-request failures are collected here rather than failing the whole
    # call: a token may be able to read one endpoint but not another on the
    # same repository, and a partial answer is more useful than none.
    partial_errors: dict = {}

    # Fetch workflow runs for the head SHA
    runs_result = server._github_request(
        "GET",
        f"/repos/{owner}/{repo}/actions/runs?head_sha={quote(head_sha, safe='')}",
    )

    listed_runs = workflow_run_listing(runs_result)
    if isinstance(listed_runs, dict):
        partial_errors["workflow_runs_error"] = listed_runs
        listed_runs = []

    workflow_runs = []
    pipeline_current = False

    for run in listed_runs:
        if run.get("head_sha") == head_sha:
            pipeline_current = True
        workflow_runs.append({
            "run_id": run.get("id"),
            "name": run.get("name", ""),
            "status": run.get("status", ""),
            "conclusion": run.get("conclusion"),
            "head_sha": run.get("head_sha", ""),
            "created_at": run.get("created_at", ""),
            "updated_at": run.get("updated_at", ""),
            "html_url": run.get("html_url", ""),
        })

    check_result = read_check_runs(owner, repo, head_sha)

    if isinstance(check_result, dict) and check_result.get("ok") is False:
        # A fine-grained PAT may have Actions:read but not Checks:read on a
        # given repository, so check-runs 403s while workflow runs succeed.
        # Record the error and fall back to workflow runs / commit status
        # below rather than discarding the data already fetched.
        partial_errors["check_runs_error"] = check_result
        check_result = {}

    check_runs = []
    if isinstance(check_result, dict):
        for check in check_result.get("check_runs", []):
            # check_runs are scoped to head_sha by the URL, so any returned
            # entry is also evidence that the pipeline targets the current
            # commit. workflow_runs and check_runs come from independent
            # GitHub endpoints — relying on workflow_runs alone misses cases
            # where check_runs is populated but workflow_runs is empty.
            pipeline_current = True
            check_info = {
                "id": check.get("id"),
                "check_suite_id": (check.get("check_suite")
                                   if isinstance(check.get("check_suite"), dict)
                                   else {}).get("id"),
                "name": check.get("name", ""),
                "status": check.get("status", ""),
                "conclusion": check.get("conclusion"),
                "html_url": check.get("html_url", ""),
                "started_at": check.get("started_at"),
                "completed_at": check.get("completed_at"),
            }
            if check.get("conclusion") == "failure":
                check_info["details_url"] = check.get("details_url", "")
            check_runs.append(check_info)

    # When the primary signals could not be read, the combined commit status
    # is a second, independently-permissioned signal (Commit statuses: read),
    # so try it as a fallback rather than returning a status derived from
    # nothing. This covers a forbidden check-runs request and equally a
    # forbidden workflow-runs request that left no check runs to fall back on.
    commit_status_state = ""
    if partial_errors and not check_runs:
        status_result = server._github_request(
            "GET",
            f"/repos/{owner}/{repo}/commits/{head_sha}/status",
        )
        if isinstance(status_result, dict) and status_result.get("ok") is False:
            partial_errors["commit_status_error"] = status_result
        elif isinstance(status_result, dict) and status_result.get("total_count", 0):
            commit_status_state = status_result.get("state", "")
            pipeline_current = True

    overall = overall_status(
        workflow_runs, check_runs, commit_status_state, pipeline_current,
        bool(partial_errors),
    )

    return {
        "workflow_runs": workflow_runs,
        "check_runs": check_runs,
        "pipeline_current": pipeline_current,
        "overall_status": overall,
        "errors": partial_errors,
    }


# Bound last: ``read_head`` needs ``server`` only when called, and ``server``
# may import this module while it loads (see ``companion_prs``).
import server  # noqa: E402
