"""Overall-status derivation for ``github_pr_check_status``.

Kept out of ``github_tools.py`` so that module does not grow past its length
cap, and so the status vocabulary has a single home. :func:`read_head` reads a
head commit's signals through ``server`` (so the test suite's patches on
``server._github_request`` apply); the rest are pure functions over
already-fetched GitHub payloads.

Check runs cannot be read on a private repository with the fine-grained
personal access token the tools authenticate with: GitHub serves that
endpoint only to GitHub App tokens, or to anyone for public resources, and
that token type has no "Checks" permission (``github_permissions``). This is
settled and expected, not a token setting. There, :func:`read_head` judges the
head commit's CI from its workflow runs and their jobs (and the combined
commit status, when the token can read it), reports nothing about the check
runs as an error, and says under ``ci_source`` and ``ci_source_note`` which
signal was used and why.
"""

from typing import Optional
from urllib.parse import quote

import github_permissions

# Conclusions that count as a clean pass.
_PASSING = ("success", "skipped", "neutral")

# Check-run and workflow-run listings are read 100 entries (GitHub's maximum)
# to a page, over at most this many pages, so a surprising total cannot loop.
_PAGE_SIZE = 100
_MAX_PAGES = 20

# What ``read_head`` derived the overall status from (its ``ci_source``):
# the check runs, the workflow runs and their jobs (when the check runs could
# not be read), the workflow runs alone, the combined commit status alone, or
# nothing at all.
SOURCE_CHECK_RUNS = "check_runs"
SOURCE_WORKFLOW_JOBS = "workflow_jobs"
SOURCE_WORKFLOW_RUNS = "workflow_runs"
SOURCE_COMMIT_STATUS = "commit_status"
SOURCE_NONE = "none"

# The ``ci_source_note`` of a head whose check runs the credential type cannot read.
CHECK_RUNS_UNAVAILABLE_NOTE = (
    "check runs are not readable with a fine-grained personal access token on a "
    "private repository (GitHub serves them only to GitHub App tokens); this is "
    "expected and not a token setting, so CI is judged from the head commit's "
    "workflow runs and their jobs")

# The overall status of a head whose jobs all completed without failing, but
# whose pass is still not confirmed: a required check was skipped or missing,
# or a job was skipped while the required checks could not be read.
UNCONFIRMED = "unconfirmed"

# The values GitHub's combined commit status reports as its ``state``.
COMMIT_STATUS_STATES = frozenset({"success", "pending", "failure", "error"})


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


def combined_commit_state(payload) -> tuple:
    """The signal a combined commit-status answer carries, if it is readable.

    The fallback is trusted only when GitHub's answer is well formed: a
    ``total_count`` that is a non-negative integer and, when it counts any
    status, a ``state`` from :data:`COMMIT_STATUS_STATES`. A count of zero is a
    head with no statuses, which carries no signal and is not an error.
    Anything else (a string or boolean count, an unknown or empty state, a
    payload that is not an object) is an error, never a signal.

    Args:
        payload: the ``GET /commits/{sha}/status`` response.

    Returns:
        ``(state, error)``: the state to fold into the overall status (empty
        when there is none) and an error message (``None`` when readable).
    """
    if not isinstance(payload, dict):
        return "", "the combined commit status could not be read"
    count = payload.get("total_count")
    if not _orderable(count) or count < 0:
        return "", "the combined commit status carried no valid total_count"
    if count == 0:
        return "", None
    state = payload.get("state")
    if not isinstance(state, str) or state not in COMMIT_STATUS_STATES:
        return "", f"the combined commit status carried an unknown state {state!r}"
    return state, None


def latest_check_runs(check_runs: list) -> list:
    """The check runs that are still in force: the newest attempt of each check.

    Re-running a workflow adds new check runs to the same check suite and keeps
    the earlier attempts listed, so a failed first attempt would otherwise count
    against a head whose retry passed. Runs are grouped by check suite and name,
    and the highest id (ids increase with creation) wins, as in the labeller's
    ``check_conclusion``. The suite is part of the key so that two workflows
    with a job of the same name are never merged, which would let one hide the
    other's failure. A run without an integer id cannot be ordered, a run
    without an integer suite id cannot be told apart from a same-named run of
    another workflow, and a run without a non-empty string name cannot be told
    apart from another check of its own suite; each such run is kept as is
    rather than grouped, so malformed check data can neither hide an older
    failure behind a newer pass nor raise on an unhashable key.

    Args:
        check_runs: shaped check runs, each with ``id``, ``check_suite_id`` and
            ``name``.

    Returns:
        the newest run of each check, in the order the checks were first seen.
    """
    newest: dict = {}
    for position, run in enumerate(check_runs):
        name = run.get("name")
        if not _orderable(run.get("id")) or not _orderable(run.get("check_suite_id")) \
                or not isinstance(name, str) or not name:
            key = ("ungrouped", position, None)
        else:
            key = (run["check_suite_id"], name)
        current = newest.get(key)
        if current is None or run["id"] > current["id"]:
            newest[key] = run
    return list(newest.values())


def _orderable(run_id) -> bool:
    """Whether an id or count from GitHub is usable as one: an integer, not a bool."""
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
    return _derive_from_signals(
        _signals(workflow_runs, check_runs, commit_status_state))


def _read_listing(path: str, key: str, label: str) -> dict:
    """Read every page of one GitHub listing whose entries sit under ``key``.

    GitHub returns at most one page per request (30 unless asked for more, 100
    at most), and matrix shards retried over several attempts can put a commit
    well past that, so a failing run may sit on a later page. Pages are
    requested until the reported ``total_count`` is collected, bounded by
    :data:`_MAX_PAGES`. A short page ends the listing only when no
    ``total_count`` was reported; a short page that leaves the reported total
    uncollected is an incomplete listing and is returned as an error, as is a
    page that is not an object, whose ``key`` is missing, not a list or holds
    anything but objects, or whose ``total_count`` is present but not a
    non-negative integer (an explicit ``null`` included): an unreadable page
    is never taken for an empty one. Only a page that omits ``total_count``
    altogether keeps the total an earlier page reported. A ``total_count``
    below an earlier page's, or below the entries already read, contradicts
    what was collected and is an error too, so a later page cannot shrink the
    total to declare the listing complete without the entries still missing,
    and a page whose ``total_count`` is smaller than the entries read so far,
    its own included, contradicts itself and is rejected rather than having
    its total rewritten to the count read. Entries are counted, not runs, so
    every entry must carry an integer ``id`` no other entry of the listing
    carries: an entry with no usable ``id``, two entries of one page sharing
    one, or a later page that lists an ``id`` an earlier page already listed
    (a repeated page, or one GitHub shifted while it was read) is an error.
    Otherwise repeated entries could fill the reported total while the page
    actually holding the remaining runs, perhaps a failure, is never read.

    Args:
        path: the listing's path, already carrying its query string, if any.
        key: the field of each page that holds the listed objects.
        label: what the listing holds, for error messages (``"check-run"``).

    Returns:
        ``{key: [...], "total_count": n}`` holding every page's entries, or the
        error dict of the first request that failed. A listing still
        incomplete after the page bound is reported as an error too, so a
        caller never mistakes part of a listing for all of it.
    """
    noun = label.replace("-", " ") + "s"
    separator = "&" if "?" in path else "?"
    collected: list = []
    seen_ids: set = set()
    total = None
    for page in range(1, _MAX_PAGES + 1):
        result = server._github_request(
            "GET", f"{path}{separator}per_page={_PAGE_SIZE}&page={page}")
        if isinstance(result, dict) and result.get("ok") is False:
            return result
        if not isinstance(result, dict):
            return {"ok": False, "error": f"Unexpected response listing {noun}"}
        listed = result.get(key)
        if not isinstance(listed, list) or not all(isinstance(r, dict) for r in listed):
            return {"ok": False,
                    "error": f"the {label} listing carried no {key} list"}
        reported = result["total_count"] if "total_count" in result else total
        if "total_count" in result and (isinstance(reported, bool)
                                        or not isinstance(reported, int)):
            return {"ok": False,
                    "error": f"the {label} listing carried no numeric total_count"}
        if reported is not None and reported < 0:
            return {"ok": False,
                    "error": f"the {label} listing carried a negative total_count"}
        page_ids = [entry.get("id") for entry in listed]
        if not all(_orderable(i) for i in page_ids):
            return {"ok": False,
                    "error": f"page {page} of the {label} listing carried "
                             f"{noun} with no integer id"}
        if len(set(page_ids)) < len(page_ids):
            return {"ok": False,
                    "error": f"page {page} of the {label} listing repeated "
                             f"{noun} within the page"}
        if seen_ids.intersection(page_ids):
            return {"ok": False,
                    "error": f"page {page} of the {label} listing repeated "
                             f"{noun} already read on an earlier page"}
        seen_ids.update(page_ids)
        read = len(collected) + len(listed)
        if reported is not None and (reported < read
                                     or (total is not None and reported < total)):
            return {"ok": False,
                    "error": f"the {label} listing's total_count fell to "
                             f"{reported} after {read} {noun} were read"}
        collected.extend(listed)
        total = reported
        if total is not None and len(collected) >= total:
            return {key: collected, "total_count": len(collected)}
        if len(listed) < _PAGE_SIZE:
            if total is not None:
                return {"ok": False,
                        "error": f"the {label} listing ended after "
                                 f"{len(collected)} of {total} {noun}"}
            return {key: collected, "total_count": len(collected)}
    return {"ok": False,
            "error": f"more than {_MAX_PAGES * _PAGE_SIZE} {noun}; "
                     "the listing was not read in full"}


def readable_run(run: dict) -> bool:
    """Whether a listed check run or workflow run states its outcome.

    A run is readable when its ``status`` is a non-empty string and, once that
    status is ``completed``, its ``conclusion`` is a non-empty string too. A
    run that fails this would otherwise be shaped with an empty status or a
    missing conclusion, which :func:`overall_status` drops, so it could
    vanish from a ``success`` beside a passing run.

    Args:
        run: one entry of a check-run or workflow-run listing.

    Returns:
        ``True`` when the run's status, and conclusion if completed, are given.
    """
    status = run.get("status")
    if not isinstance(status, str) or not status:
        return False
    if status != "completed":
        return True
    conclusion = run.get("conclusion")
    return isinstance(conclusion, str) and bool(conclusion)


def _require_readable_runs(result: dict, key: str, label: str) -> dict:
    """Return ``result`` unchanged, or an error dict when any of its ``key``
    entries fails :func:`readable_run`, so a listing with a run whose outcome
    cannot be read is treated as unread rather than as a pass."""
    if result.get("ok") is False:
        return result
    unreadable = [run for run in result.get(key, []) if not readable_run(run)]
    if unreadable:
        return {"ok": False,
                "error": f"{len(unreadable)} {label}(s) in the listing carried "
                         "no readable status or conclusion"}
    return result


def read_check_runs(owner: str, repo: str, head_sha: str) -> dict:
    """Read every check run of one commit, following the listing's pages.

    Args:
        owner: Repository owner.
        repo: Repository name.
        head_sha: The commit whose check runs are read.

    Returns:
        ``{"check_runs": [...], "total_count": n}``, or an error dict when the
        listing could not be read in full (see :func:`_read_listing`).
    """
    return _read_listing(f"/repos/{owner}/{repo}/commits/{head_sha}/check-runs",
                         "check_runs", "check-run")


def read_workflow_runs(owner: str, repo: str, head_sha: str) -> dict:
    """Read every workflow run of one commit, following the listing's pages.

    A head re-run many times, or one that triggers many workflows, can carry
    more runs than one page holds, and a failed or still-running run on a
    later page must not be missed when the workflow runs are the signal the
    overall status rests on.

    Args:
        owner: Repository owner.
        repo: Repository name.
        head_sha: The commit whose workflow runs are read.

    Returns:
        ``{"workflow_runs": [...], "total_count": n}``, or an error dict when
        the listing could not be read in full (see :func:`_read_listing`).
    """
    return _read_listing(
        f"/repos/{owner}/{repo}/actions/runs?head_sha={quote(head_sha, safe='')}",
        "workflow_runs", "workflow-run")


def read_head(owner: str, repo: str, head_sha: str, base: str = "") -> dict:
    """Read every CI signal GitHub holds for one head commit.

    The workflow runs, the check runs and, when those could not be read, the
    combined commit status, folded into one overall-status word by
    :func:`overall_status`. Shared by ``github_pr_check_status``, which shows
    them, and the merge-readiness derivation (``merge_readiness``), which reads
    a PR's own head and each companion PR's head through it.

    On a private repository the check runs are unavailable to the credential
    type (``github_permissions.UNAVAILABLE_ENDPOINTS``; no permission of the
    token serves them). That refusal is expected and is not recorded as an
    error; when the workflow runs can be read, the jobs of each workflow run
    on the head are read instead and the status is derived from them (see
    :func:`_workflow_job_fallback`). A refused combined commit status is not
    an error either: it is named only when a required check could otherwise
    not be seen.

    Args:
        owner: Repository owner.
        repo: Repository name.
        head_sha: The commit whose CI is read.
        base: The pull request's base branch, whose required checks the job
            fallback reads. Empty leaves them unknown.

    Returns:
        dict with ``workflow_runs`` and ``check_runs`` (shaped lists),
        ``pipeline_current`` (whether a signal targets ``head_sha``),
        ``overall_status``, ``ci_source`` (one of the ``SOURCE_*`` values:
        what the status was derived from), ``ci_source_note`` (why, when the
        check runs were unavailable; empty otherwise), ``unconfirmed`` (why a pass could
        not be confirmed; empty unless ``overall_status`` is
        :data:`UNCONFIRMED`), ``workflow_jobs`` when the job fallback read
        them, and ``errors`` (the failed sub-requests, empty when every
        request succeeded).
    """
    # Sub-request failures are collected here rather than failing the whole
    # call: a token may be able to read one endpoint but not another on the
    # same repository, and a partial answer is more useful than none.
    partial_errors: dict = {}

    runs_result = _require_readable_runs(read_workflow_runs(owner, repo, head_sha),
                                         "workflow_runs", "workflow run")
    if runs_result.get("ok") is False:
        partial_errors["workflow_runs_error"] = runs_result
        runs_result = {}
    listed_runs = runs_result.get("workflow_runs", [])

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

    check_result = _require_readable_runs(read_check_runs(owner, repo, head_sha),
                                          "check_runs", "check run")

    checks_unavailable = False
    if isinstance(check_result, dict) and check_result.get("ok") is False:
        # Expected on a private repository: no token setting changes it, so
        # it is not an error (see github_permissions.UNAVAILABLE_ENDPOINTS).
        checks_unavailable = check_result.get("unavailable_to_credential") is True
        if not checks_unavailable:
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

    # Without check runs, the combined commit status is a second signal. A
    # refusal is not an error: it matters only for a required check nothing
    # else shows, and _unconfirmed_reasons says so then.
    commit_status_state = ""
    passed_statuses: list = []
    statuses_refused = False
    if (partial_errors or checks_unavailable) and not check_runs:
        status_path = f"/repos/{owner}/{repo}/commits/{head_sha}/status"
        status_result = server._github_request(
            "GET", f"{status_path}?per_page={_PAGE_SIZE}&page=1")
        if isinstance(status_result, dict) and status_result.get("ok") is False:
            statuses_refused = status_result.get("permission_error") is True
            if not statuses_refused:
                partial_errors["commit_status_error"] = status_result
        else:
            commit_status_state, status_error = combined_commit_state(status_result)
            if status_error:
                partial_errors["commit_status_error"] = {"ok": False,
                                                         "error": status_error}
            else:
                passed_statuses = _passed_status_contexts(
                    read_commit_statuses(status_path, status_result))
            pipeline_current = pipeline_current or bool(commit_status_state)

    overall = overall_status(
        workflow_runs, check_runs, commit_status_state, pipeline_current,
        bool(partial_errors),
    )
    source = _primary_source(check_runs, partial_errors, commit_status_state)
    result = {
        "workflow_runs": workflow_runs,
        "check_runs": check_runs,
        "pipeline_current": pipeline_current,
        "overall_status": overall,
        "ci_source": source,
        "ci_source_note": CHECK_RUNS_UNAVAILABLE_NOTE if checks_unavailable else "",
        "unconfirmed": [],
        "errors": partial_errors,
    }
    if source == SOURCE_WORKFLOW_RUNS and checks_unavailable:
        statuses = None if statuses_refused else passed_statuses
        result.update(_workflow_job_fallback(
            owner, repo, head_sha, base, workflow_runs, commit_status_state,
            statuses, overall, partial_errors))
    return result


def _primary_source(check_runs: list, errors: dict, commit_status_state: str) -> str:
    """The signal ``overall_status`` was derived from, before the job fallback.

    Args:
        check_runs: the shaped check runs (empty when unreadable or absent).
        errors: the failed sub-requests so far.
        commit_status_state: the combined commit-status state, if read.

    Returns:
        one of the ``SOURCE_*`` values.
    """
    if check_runs:
        return SOURCE_CHECK_RUNS
    if "workflow_runs_error" not in errors:
        return SOURCE_WORKFLOW_RUNS
    if commit_status_state:
        return SOURCE_COMMIT_STATUS
    return SOURCE_NONE


def read_commit_statuses(path: str, first_page: dict) -> list:
    """Every status of a combined commit-status answer, following its pages.

    The combined-status endpoint pages its ``statuses`` array like any other
    listing (:data:`_PAGE_SIZE` per page here, as the first page was asked
    for), while its ``total_count`` counts them all, so a head carrying more
    statuses than one page holds keeps the rest on later pages. Pages are read
    until ``total_count`` statuses are collected, a page comes back short, or
    :data:`_MAX_PAGES` is reached. A page that fails or is malformed ends the
    reading with what was collected: the result is only ever used to confirm
    a required check, so a status left unread fails closed (the check reads
    as not observed) and never reads as a pass.

    Args:
        path: the ``/repos/{owner}/{repo}/commits/{sha}/status`` path, without
            a query string.
        first_page: the already-read first page, whose ``total_count`` has
            been validated by :func:`combined_commit_state`.

    Returns:
        the status objects read, in page order.
    """
    listed = first_page.get("statuses")
    statuses = list(listed) if isinstance(listed, list) else []
    total = first_page.get("total_count")
    page = 1
    while (isinstance(listed, list) and len(listed) >= _PAGE_SIZE
           and len(statuses) < total and page < _MAX_PAGES):
        page += 1
        result = server._github_request(
            "GET", f"{path}?per_page={_PAGE_SIZE}&page={page}")
        listed = result.get("statuses") if isinstance(result, dict) else None
        if isinstance(listed, list):
            statuses.extend(listed)
    return statuses


def _passed_status_contexts(statuses: list) -> list:
    """The contexts of the commit statuses that report ``success``, so a
    required check posted as a status is seen."""
    return [s.get("context") for s in statuses
            if isinstance(s, dict) and s.get("state") == "success"
            and isinstance(s.get("context"), str)]


def read_workflow_jobs(owner: str, repo: str, run_id: int) -> dict:
    """Read every job of the latest attempt of one workflow run.

    Args:
        owner: Repository owner.
        repo: Repository name.
        run_id: The workflow run whose jobs are read.

    Returns:
        ``{"jobs": [...], "total_count": n}``, or an error dict when the
        listing could not be read in full or a job's outcome is unreadable.
    """
    return _require_readable_runs(
        _read_listing(f"/repos/{owner}/{repo}/actions/runs/{run_id}/jobs?filter=latest",
                      "jobs", "workflow-job"),
        "jobs", "workflow job")


def required_checks(owner: str, repo: str, base: str) -> tuple:
    """The status-check names the base branch requires before a merge.

    Both places GitHub keeps them are read: classic branch protection, which
    ``GET /branches/{branch}`` reports under ``protection``, and repository
    rulesets, which ``GET /rules/branches/{branch}`` reports as
    ``required_status_checks`` rules. The first needs ``Contents: Read-only``
    and the second ``Metadata: Read-only`` (``github_permissions``).

    Args:
        owner: Repository owner.
        repo: Repository name.
        base: The pull request's base branch.

    Returns:
        ``(names, error)``: the required check names (a set, possibly empty)
        and ``None``, or ``None`` and an error dict when either could not be
        read, in which case the required checks are unknown.
    """
    if not base:
        return None, {"ok": False, "error": "the pull request's base branch is unknown"}
    branch = quote(base, safe="")
    names: set = set()
    detail = server._github_request("GET", f"/repos/{owner}/{repo}/branches/{branch}")
    if not isinstance(detail, dict) or detail.get("ok") is False:
        return None, detail if isinstance(detail, dict) else {
            "ok": False, "error": f"the branch {base} could not be read"}
    if detail.get("protected") is True:
        protection = detail.get("protection")
        if not isinstance(protection, dict):
            return None, {"ok": False,
                          "error": f"{base} is protected but its protection "
                                   "was not reported"}
        checks = protection.get("required_status_checks")
        if isinstance(checks, dict):
            names.update(c for c in checks.get("contexts") or []
                         if isinstance(c, str))
            names.update(c.get("context") for c in checks.get("checks") or []
                         if isinstance(c, dict) and isinstance(c.get("context"), str))
    rules = server._github_request("GET", f"/repos/{owner}/{repo}/rules/branches/{branch}")
    if not isinstance(rules, list):
        return None, rules if isinstance(rules, dict) and rules.get("ok") is False \
            else {"ok": False, "error": f"the rules of {base} could not be read"}
    for rule in rules:
        if isinstance(rule, dict) and rule.get("type") == "required_status_checks":
            listed = (rule.get("parameters") or {}).get("required_status_checks") or []
            names.update(c.get("context") for c in listed
                         if isinstance(c, dict) and isinstance(c.get("context"), str))
    return names, None


def _workflow_job_fallback(owner: str, repo: str, head_sha: str, base: str,
                           workflow_runs: list, commit_status_state: str,
                           passed_statuses: list, overall: str,
                           errors: dict) -> dict:
    """Derive the head's CI from its workflow runs and their jobs.

    Used when the check runs are unavailable to the credential type
    (``unavailable_to_credential`` on the refusal, see
    ``github_permissions.permission_error``) but the workflow runs could be
    read. A check-run listing that was read but is incomplete or malformed,
    or refused for any other reason, may be hiding a failure, so it never
    falls back.
    Only runs whose ``head_sha`` is the head commit count. When what was read
    already shows a result that is not a pass (one still running, failed or
    cancelled), that result stands, and no job is read; a pass with no run on
    the head commit at all is :data:`UNCONFIRMED`, since nothing observed it
    there. Otherwise every job of every such run is read, and the status is
    ``success`` only when every job completed without failing and no required
    check (see :func:`required_checks`) was skipped or missing. When the
    required checks cannot be read there is no pass either, even with every
    job passing: a required check that never ran (another workflow not yet
    created, an external status) cannot be ruled out. A pass that cannot be
    confirmed is reported as :data:`UNCONFIRMED`, with the reasons.

    Args:
        owner: Repository owner.
        repo: Repository name.
        head_sha: The head commit.
        base: The pull request's base branch; empty when unknown.
        workflow_runs: the shaped workflow runs of the head.
        commit_status_state: the combined commit-status state, if read.
        passed_statuses: the contexts of commit statuses that passed, or
            ``None`` when GitHub refused the commit statuses to the token.
        overall: the status already derived from the workflow runs.
        errors: the failed sub-requests; a failed job or required-check read
            is added to it.

    Returns:
        the fields of ``read_head``'s result to replace: ``ci_source`` and,
        when jobs were read, ``workflow_jobs``, ``overall_status`` and
        ``unconfirmed`` (the reasons a pass could not be confirmed).
    """
    head_runs = [run for run in workflow_runs if run.get("head_sha") == head_sha]
    if overall != "success":
        return {}
    if not head_runs:
        return {"overall_status": UNCONFIRMED,
                "unconfirmed": ["no workflow run was found for the head commit"]}
    jobs: list = []
    for run in head_runs:
        listed = read_workflow_jobs(owner, repo, run["run_id"])
        if listed.get("ok") is False:
            errors["workflow_jobs_error"] = listed
            return {}
        jobs.extend(dict(_shape_job_signal(job), run_id=run["run_id"])
                    for job in listed.get("jobs", []))
    required, required_error = required_checks(owner, repo, base)
    if required_error:
        errors["required_checks_error"] = required_error
    reasons = _unconfirmed_reasons(jobs, required, passed_statuses, base)
    signals = [(job["status"], job["conclusion"]) for job in jobs]
    signals += [(run.get("status"), run.get("conclusion")) for run in head_runs]
    if commit_status_state:
        signals.append(commit_status_signal(commit_status_state))
    derived = _derive_from_signals(signals)
    if derived == "success" and reasons:
        derived = UNCONFIRMED
    return {"ci_source": SOURCE_WORKFLOW_JOBS, "workflow_jobs": jobs,
            "overall_status": derived, "unconfirmed": reasons}


def _shape_job_signal(job: dict) -> dict:
    """The fields of one workflow job the derivation and the caller read."""
    return {"job_id": job.get("id"), "name": job.get("name", ""),
            "status": job.get("status", ""), "conclusion": job.get("conclusion"),
            "html_url": job.get("html_url", "")}


def _unconfirmed_reasons(jobs: list, required, passed_statuses: Optional[list],
                         base: str) -> list:
    """Why the jobs of the head, all completed, still do not confirm a pass.

    A required check that is not a job of the head's workflow runs may be one
    posted as a commit status. When the commit statuses were refused, such a
    check cannot be seen at all, and only then does the reason name the
    permission that would show it, exactly as GitHub names it.

    Args:
        jobs: the shaped jobs of every workflow run on the head.
        required: the required check names, or ``None`` when unknown.
        passed_statuses: the contexts of commit statuses that passed, or
            ``None`` when GitHub refused the commit statuses to the token.
        base: the base branch, for the messages.

    Returns:
        the reasons, empty when the jobs confirm a pass.
    """
    if required is None:
        return [f"the required checks of {base or 'the base branch'} could not "
                "be read, so a required check that was skipped or never ran "
                "cannot be ruled out"]
    reasons = [f"required job '{job['name']}' was skipped" for job in jobs
               if job["conclusion"] == "skipped" and job["name"] in required]
    for name in sorted(required):
        ran = any(job["name"] == name for job in jobs) \
            or name in (passed_statuses or [])
        if ran:
            continue
        reason = f"required check '{name}' was not observed on the head commit"
        if passed_statuses is None:
            reason += (": it is not a job of the head's workflow runs, and a "
                       "commit status of that name cannot be read without the "
                       f"'{github_permissions.permission('Commit statuses', 'Read-only')}' "
                       "repository permission")
        reasons.append(reason)
    return reasons


def _derive_from_signals(signals: list) -> str:
    """Fold ``(status, conclusion)`` pairs into one overall-status word, as
    :func:`overall_status` does for its signals."""
    if not signals or any(status != "completed" for status, _ in signals):
        return "pending"
    conclusions = [c for _, c in signals if c]
    if not conclusions:
        return "pending"
    if any(c == "failure" for c in conclusions):
        return "failure"
    if all(c in _PASSING for c in conclusions):
        return "success"
    return "mixed"


# Bound last: ``read_head`` needs ``server`` only when called, and ``server``
# may import this module while it loads (see ``companion_prs``).
import server  # noqa: E402
