"""
Workstream tools for the AR Manager MCP server.

The largest of the tool groups split out of ``server.py``. The tools are
unchanged; only their address is. See ``tracker_tools`` for the conventions —
the ``_tools`` suffix that makes the module visible to tool discovery, and
reaching anything defined in ``server`` through the module rather than by
import, so the suite's several hundred patches still apply.

Helpers and constants stay in ``server.py``. ``_archive_many`` in particular
calls back into ``workstream_archive`` and ``workstream_unarchive``, which are
re-exported into that module, so the cycle resolves at call time rather than
at import.
"""

import logging
from typing import Optional
from urllib.parse import quote, urlencode

import channel_tools
import github_api
import loop_summary
import repo_config
import server
from memory_text import prefers_reformulated, present
from server import mcp
from workstream_submit_tools import _agent_dispatched_labels


# Fallback silence threshold, used only when talking to an older controller
# that does not label active jobs with a derived ``state``. The controller is
# the source of truth for the derivation (UNRESPONSIVE / LOST); this constant
# is a compatibility shim, not a second threshold, and is consulted only when
# the ``state`` field is absent from the controller's response.
_STALLED_WARNING_SECONDS = 6 * 3600

# How long a listing enriched with pull-request state or lifecycle may take.
# The controller waits for GitHub for at most _ENRICHMENT_DEADLINE_MS and then
# answers with what it knows, so the deadline sits well inside this timeout.
_ENRICHED_LISTING_TIMEOUT_S = 45
_ENRICHMENT_DEADLINE_MS = 30_000

# Why archiving, restoring and deleting a workstream are left to people. The
# harnesses grant none of them to an agent, not even a dispatch-capable one.
_WORKSTREAM_LIFECYCLE_REASON = (
    "archiving, restoring and deleting workstreams are the operator's; an agent"
    " job may submit work to a workstream but not end or revive one.")


def _is_unresponsive(job: dict) -> bool:
    """Return whether an active-job entry should be flagged to the operator.

    Prefers the controller's derived ``state`` (``UNRESPONSIVE`` vs
    ``RUNNING``) so the threshold lives in one place on the controller. Falls
    back to the client-side ``_STALLED_WARNING_SECONDS`` only when an older
    controller omits the ``state`` field.
    """
    if not isinstance(job, dict):
        return False
    state = job.get("state")
    if state is not None:
        return state == "UNRESPONSIVE"
    return job.get("sinceHeartbeatSeconds", 0) >= _STALLED_WARNING_SECONDS


def _open_pull_request(ws) -> Optional[dict]:
    """Return the open pull request for a workstream's own branch, or ``None``.

    The repository and branch come only from the workstream record's
    ``repoUrl`` and ``defaultBranch``; a workstream without them has no open
    PR here. There is deliberately no fallback to local-git detection, which
    would attach the PR of whatever checkout the server happens to run in to
    an unrelated workstream. The GitHub org context is set from the workstream
    before the lookup, so each lookup routes through that workstream's
    per-org token, and a failed lookup returns ``None`` rather than raising.

    Args:
        ws: A workstream dict (a listing entry or a full record), or ``None``.

    Returns:
        The raw GitHub PR object, or ``None`` when the workstream names no
        repository or branch, or no open PR is found or the lookup fails.
    """
    if not isinstance(ws, dict):
        return None
    repo_url = ws.get("repoUrl", "")
    branch = ws.get("defaultBranch", "")
    if not repo_url or not branch:
        return None
    owner_repo = server._extract_owner_repo(repo_url)
    if not owner_repo:
        return None
    owner, repo = owner_repo
    server._set_github_org(ws)
    try:
        lookup = server._find_open_pr_by_branch(owner, repo, branch)
    except Exception:
        return None
    if (not isinstance(lookup, dict) or not lookup.get("ok")
            or not lookup.get("found")):
        return None
    return lookup.get("pr") or {}


def _attach_pull_request_labels(entry: dict) -> None:
    """Attach open-PR label fields to a ``workstream_list`` entry, in place.

    One GitHub call per entry that has an open PR (see
    :func:`_open_pull_request`), attaching ``pullRequestLabels``,
    ``pullRequestDraft`` and ``agentDispatchedLabels``. A failed lookup is
    isolated to its entry and leaves the others unlabelled rather than
    aborting the whole list.

    Args:
        entry: A workstream summary dict from the controller listing.
    """
    raw_pr = _open_pull_request(entry)
    if raw_pr is None:
        return
    labels, agent = _agent_dispatched_labels(raw_pr)
    entry["pullRequestLabels"] = labels
    entry["pullRequestDraft"] = bool(raw_pr.get("draft"))
    entry["agentDispatchedLabels"] = agent


@mcp.tool()
def workstream_list(
    include_archived: bool = False,
    workspace_id: str = "",
    repo_url: str = "",
    dispatch_capable: Optional[bool] = None,
    archived: Optional[bool] = None,
    include_status: bool = False,
    include_pull_request: bool = False,
    include_pull_request_state: bool = False,
    include_lifecycle: bool = False,
    idle_days: int = 14,
    lifecycle: str = "",
    include_pull_request_labels: bool = False,
) -> dict:
    """List all registered workstreams with their configuration and capabilities.

    Each workstream entry includes:
    - workstreamId: unique identifier for API calls
    - channelName: associated Slack channel (if any)
    - defaultBranch: the git branch agents commit to
    - baseBranch: the base branch for new branch creation
    - repoUrl: the git repository URL
    - hasPlanningDocument: whether a plan doc is configured
    - planInstructions: the natural-language record of the intent that
      originally seeded the workstream, if one was supplied at
      registration or update time (omitted when not set). A record of
      how the work began, not a specification to verify against.
    - pipelineCapable: whether Tier 2 pipeline tools will work
    - dependentRepos: list of additional repo URLs cloned alongside the
      primary repo (omitted if none configured)
    - archived: ``true`` when the workstream has been archived (only
      present when ``include_archived=True``; otherwise such entries
      are filtered out entirely)
    - kind: ``"feature"`` (default), ``"orchestrator"``, or
      ``"standing"``. Omitted when the workstream is a feature
      workstream so the common case adds no noise.

    Use this to discover workstreams and determine which tools are
    available for each one.

    The filters are applied by the controller, so a question like "which
    workstreams on this repository have dispatch enabled?" is one call rather
    than a listing plus a client-side scan.

    Args:
        include_archived: When ``False`` (default) archived workstreams
            are omitted from the response. Set ``True`` to include them;
            each archived entry carries ``archived=true``.
        workspace_id: Only workstreams in this workspace. Distinct from the
            scope filter the caller's token already imposes — this is an
            explicit narrowing a multi-workspace caller can ask for.
        repo_url: Only workstreams on this repository. Matched on the
            repository identity, so the ``git@``/``https``/``.git`` spellings
            of one repository are equivalent.
        dispatch_capable: Only workstreams whose dispatch flag matches.
        archived: Explicit archived selector — ``True`` for archived only,
            ``False`` for live only. Supersedes ``include_archived`` when
            given; that parameter is the older, coarser form.
        include_status: When ``True``, each entry also carries ``lastJobId``,
            ``lastJobStatus`` (``SUCCESS`` / ``FAILED`` / ``CANCELLED`` /
            ``DEGRADED`` / ``SUBMITTED`` / ``STARTED`` / ``LOST`` /
            ``UNRESPONSIVE``), ``lastJobAt`` (ISO-8601) plus the
            additional ``lastJobStartedAt`` and ``lastJobFinishedAt``
            fields. ``lastJobAt`` and the two new fields all come from
            the persisted ``job_timing`` row rather than the
            controller's read-time instant, so two listings issued
            seconds apart return byte-identical values. ``LOST`` and
            ``UNRESPONSIVE`` are derived by the controller at read time
            (the same labels ``workstream_get_status`` gives pending and
            active jobs): an in-flight job waiting past the lost threshold,
            or silent past the silence threshold, reports that label
            instead of its stale persisted ``SUBMITTED`` / ``STARTED``. The
            response then also carries ``stalled_job_counts``, the number
            of listed workstreams whose last job is ``LOST`` and
            ``UNRESPONSIVE``. Off by default
            because it costs one job-history read per workstream returned;
            narrow with the filters above before turning it on.
        include_pull_request: When ``True``, each entry also carries
            ``pullRequest`` as ``{"url": ..., "number": ...}``, read from
            the most recent job that recorded one. Absent when no recent
            job did. Same per-workstream cost as ``include_status``, and
            served from the same read when both are requested.
        include_pull_request_state: When ``True``, each entry whose
            branch's pull requests are known carries ``prCount`` (the
            number of PRs the branch has had, in every state; ``0`` means
            it has none) and, when that is not zero,
            ``pullRequestState`` (the GitHub-derived state of its most
            recent PR — ``open`` / ``closed`` / ``merged`` plus
            ``mergedAt`` / ``closedAt`` / ``number`` / ``url``). The
            controller reads one page of the repository's 100 most
            recently updated PRs per repository (cached 60 s); when the
            repository has more PRs than that page holds, it also asks
            GitHub by head branch for each listed branch, since the page
            may omit a branch's older PRs, up to 100 such lookups per
            listing (each cached for up to an hour). The controller waits
            for GitHub for at most 30 s and then answers with what it
            knows, continuing the lookups in the background. An entry
            whose pull requests are not known — GitHub unreachable, the
            branch past that per-listing budget, or not yet looked up at
            the deadline — has no ``prCount``; that means unknown, never
            "no pull requests" (only ``prCount: 0`` means none). Repeat the
            listing to fill it in. Off by default because the GitHub calls
            are the first thing a slow listing can pay for.
        include_lifecycle: When ``True``, each entry carries ``lifecycle``
            and ``lifecycleReason``. ``lifecycle`` is one of
            ``"standing"`` / ``"orchestrator"`` / ``"planner"`` /
            ``"active"`` / ``"merged"`` / ``"abandoned"`` / ``"idle"`` /
            ``"unknown"``. Standing and orchestrator workstreams are
            classified from their ``kind``, and a feature workstream holding
            the ``planner`` tracker role as ``"planner"``; none of them ever
            reports ``merged``, since none is archived when a pull request
            merges. ``"unknown"``
            is reported when the branch's pull requests are not known
            (see ``include_pull_request_state``), never ``"idle"``. Requires the same
            GitHub lookup as ``include_pull_request_state``; the cost
            is opt-in.
        idle_days: Window (in days) used by the ``lifecycle`` classifier
            for the idle-window comparisons. Defaults to 14. Only
            consulted when ``include_lifecycle=True``.
        lifecycle: Exact-match filter on the classification. ``"merged"``
            returns only workstreams whose branch has a merged PR and
            no job in the last ``idle_days``; ``"active"`` returns
            workstreams with an open PR; ``"idle"`` returns workstreams
            known to have no PR and no recent job (a row whose PRs are not
            known is ``"unknown"`` and never matches it; treat such a row
            as undecided, not as idle); ``"standing"`` and
            ``"orchestrator"`` return workstreams with that explicit
            ``kind``, ``"planner"`` feature workstreams with the planner
            role. Applied server-side after enrichment. Setting this
            implies ``include_lifecycle=True`` — the classification the
            filter matches against does not exist otherwise.
        include_pull_request_labels: When ``True``, each entry whose branch
            has an open pull request also carries ``pullRequestLabels`` (the
            PR's label names), ``pullRequestDraft`` (its draft flag) and
            ``agentDispatchedLabels`` — the subset of those labels that mean a
            coding agent is already working the branch (``ci: auto-review`` /
            ``ci: auto-fix`` / ``ci: implementing``). This is the signal to
            read before submitting new work to a branch: an agent-dispatched
            label means a collision. Off by default because, unlike
            ``include_pull_request_state`` (coalesced and cached by the
            controller), this is a client-side lookup costing one GitHub call
            per entry with an open PR — narrow the listing with the filters
            above before turning it on.

    Returns:
        Dictionary with list of workstream summaries.
    """
    server._require_scope("read")
    err = server._check_short_strings(
        workspace_id=workspace_id, repo_url=repo_url, lifecycle=lifecycle,
    )
    if err:
        return err
    server._audit("workstream_list", include_archived=include_archived,
                  workspace_id=workspace_id, repo_url=repo_url,
                  lifecycle=lifecycle)

    params = {}
    if include_archived:
        params["includeArchived"] = "true"
    if workspace_id:
        params["workspaceId"] = workspace_id
    if repo_url:
        params["repoUrl"] = repo_url
    if dispatch_capable is not None:
        params["dispatchCapable"] = "true" if dispatch_capable else "false"
    if archived is not None:
        params["archived"] = "true" if archived else "false"
    if include_status:
        params["includeStatus"] = "true"
    if include_pull_request:
        params["includePullRequest"] = "true"
    if include_pull_request_state:
        params["includePullRequestState"] = "true"
    if include_lifecycle or lifecycle:
        params["includeLifecycle"] = "true"
    if idle_days != 14:
        params["idleDays"] = str(int(idle_days))
    if lifecycle:
        params["lifecycle"] = lifecycle

    enriched = "includePullRequestState" in params or "includeLifecycle" in params
    if enriched:
        params["enrichmentDeadlineMs"] = str(_ENRICHMENT_DEADLINE_MS)
    path = "/api/workstreams"
    if params:
        path += "?" + urlencode(params)
    if enriched:
        result = server._controller_get(path, timeout=_ENRICHED_LISTING_TIMEOUT_S)
    else:
        result = server._controller_get(path)

    if isinstance(result, list):
        entries = server._filter_workstreams_by_scope(result)
        # Client-side PR-label enrichment. The controller-coalesced PR-state
        # enrichment (include_pull_request_state) is frozen, so labels are
        # looked up here per entry, each routed through its own org context.
        if include_pull_request_labels:
            for entry in entries:
                if isinstance(entry, dict):
                    _attach_pull_request_labels(entry)
        response = {
            "ok": True,
            "workstreams": entries,
            "count": len(entries),
        }
        if include_status:
            response["stalled_job_counts"] = _stalled_job_counts(entries)
        response["next_steps"] = [
            "Use workstream_get_status with a workstreamId to see job statistics",
            "Use workstream_submit_task to submit a coding task to an agent",
            "Workstreams with pipelineCapable=true support project_* tools",
        ]
        return response

    # Error from controller
    result.setdefault("next_steps", [
        "Check controller_health to verify the controller is running",
    ])
    return result


def _stalled_job_counts(entries: list) -> dict:
    """Count listed workstreams whose last job carries a derived stall label.

    The controller derives ``LOST`` and ``UNRESPONSIVE`` from its own
    thresholds and stamps them on ``lastJobStatus``; this only folds those
    labels into a summary so a caller can see at a glance whether any
    listed workstream has a stalled job.

    Args:
        entries: The workstream entries returned by the controller.

    Returns:
        dict mapping ``LOST`` and ``UNRESPONSIVE`` to their counts.
    """
    counts = {"LOST": 0, "UNRESPONSIVE": 0}
    for entry in entries:
        status = entry.get("lastJobStatus") if isinstance(entry, dict) else None
        if status in counts:
            counts[status] += 1
    return counts


def _pending_rescues_warning(rescues: list) -> str:
    """Describe a workstream's rescued jobs, separating those still undecided.

    A rescue whose ``laterSuccess`` is false is work no job on the branch has
    committed since, so it waits on a person to accept or discard it. One
    whose ``laterSuccess`` is true was followed by a successful job, which may
    already have redone or dropped that work, so the warning says only that it
    should be checked before it is discarded, not that it is uncommitted.

    Args:
        rescues: The rescue entries returned by the controller.

    Returns:
        The warning text naming every rescue and its ``rescueRef``.
    """
    def describe(entries):
        return ", ".join(f"{r.get('jobId')} at {r.get('rescueRef')}" for r in entries)

    undecided = [r for r in rescues if not r.get("laterSuccess")]
    superseded = [r for r in rescues if r.get("laterSuccess")]
    parts = []
    if undecided:
        parts.append(f"{len(undecided)} failed job(s) left rescued work that no "
                     f"later job has committed: {describe(undecided)}.")
    if superseded:
        parts.append(f"{len(superseded)} failed job(s) left rescued work that a "
                     "later successful job may already have redone or dropped: "
                     f"{describe(superseded)}.")
    parts.append("Accept or discard each; a refused one names the rule in "
                 "validationRefusal.")
    return " ".join(parts)


@mcp.tool()
def workstream_get_status(workstream_id: str, period: str = "weekly",
                          include_active_jobs: bool = True) -> dict:
    """Get aggregate job statistics for a workstream.

    Shows job counts, total time, cost, and turns for this week and last week.
    For per-job details use workstream_context.

    Args:
        workstream_id: The workstream identifier (from workstream_list).
        period: Reporting period. The controller currently supports only
            ``"weekly"`` — any other value is rejected up front. Defaults
            to ``"weekly"``.
        include_active_jobs: When ``True`` (the default), the response also
            carries ``active_jobs`` — the workstream's currently-running jobs,
            each labelled by the controller with its derived ``state``
            (``RUNNING`` or ``UNRESPONSIVE``) alongside its age and time since
            last liveness signal — and, when any is ``UNRESPONSIVE``, an
            ``active_jobs_warning`` naming it. It also carries ``pending_jobs``
            — jobs the controller accepted but no worker has started, each
            labelled ``SUBMITTED`` or ``LOST`` — and a ``pending_jobs_warning``
            when any is ``LOST``. This is how a stalled or dropped job becomes
            visible before the stuck-job scanner reaches it; the controller is
            the source of truth for every derived state. When the branch has
            an open pull request the response also carries ``pull_request``
            with its ``number`` / ``url`` / ``draft`` / ``labels`` and
            ``agent_dispatched_labels`` — the subset of those labels
            (``ci: auto-review`` / ``ci: auto-fix`` / ``ci: implementing``)
            meaning a coding agent is already working the branch, so a new job
            would collide. The key is omitted when there is no open PR. When
            failed jobs left rescued work, ``pending_rescues`` lists each one
            (``jobId``, ``rescueRef``, ``failedAt``, ``laterSuccess``, and the
            ``validationRefusal`` that refused it, if any) with a
            ``pending_rescues_warning``. Jobs waiting in the branch's queue
            (submitted with ``queue_on_branch``, or ordered behind that queue by
            the controller) are listed in ``queued_jobs``, each with its
            ``queueId``, ``state`` (``QUEUED``, ``HELD`` or ``STARTING``),
            ``position``, ``behindJobId`` / ``behindQueueId`` and, when held,
            the ``reason``; a ``queued_jobs_warning`` names any that are held.
            A queued job is not pending and is never reported as ``LOST``. Set
            ``False`` to skip the extra controller and GitHub reads.

    Returns:
        Dictionary with thisWeek and lastWeek aggregate stats (jobCount,
        successCount, failedCount, totalCostUsd, totalTurns, etc.). Each
        week's per-workstream stats also include a ``costByRunner`` object
        mapping runner name to summed USD cost for the window, so the split
        between (for example) claude and opencode spend is visible alongside
        the ``totalCostUsd`` aggregate.
    """
    server._require_scope("read")
    err = server._check_short_strings(workstream_id=workstream_id, period=period)
    if err:
        return err
    if period != "weekly":
        return {
            "ok": False,
            "error": (f"Unsupported period '{period}'. The controller "
                      "currently supports only 'weekly'."),
            "next_steps": [
                "Call workstream_get_status without the period argument",
                "Or pass period='weekly' explicitly",
            ],
        }
    server._audit("workstream_get_status", workstream_id=workstream_id)
    server._require_workstream_in_scope(workstream_id)
    params = urlencode({"workstream": workstream_id, "period": period})
    result = server._controller_get(f"/api/stats?{params}")
    result["workstream_id"] = workstream_id

    if include_active_jobs:
        active = server._controller_get(
            f"/api/workstreams/{workstream_id}/jobs/active")
        if isinstance(active, list):
            result["active_jobs"] = active
            unresponsive = [j for j in active if _is_unresponsive(j)]
            if unresponsive:
                names = ", ".join(str(j.get("jobId")) for j in unresponsive)
                result["active_jobs_warning"] = (
                    f"{len(unresponsive)} job(s) are UNRESPONSIVE — no heartbeat "
                    f"within the controller's silence threshold: {names}. A job "
                    "that stays silent long enough is failed by the controller's "
                    "stuck-job scanner so anything waiting on it is released."
                )

        pending = server._controller_get(
            f"/api/workstreams/{workstream_id}/jobs/pending")
        if isinstance(pending, list):
            result["pending_jobs"] = pending
            lost = [j for j in pending
                    if isinstance(j, dict) and j.get("state") == "LOST"]
            if lost:
                names = ", ".join(str(j.get("jobId")) for j in lost)
                result["pending_jobs_warning"] = (
                    f"{len(lost)} job(s) are LOST — accepted by the controller "
                    f"but never started on any worker: {names}."
                )

        queued = server._controller_get(
            f"/api/workstreams/{workstream_id}/jobs/queued")
        if isinstance(queued, list):
            waiting = [j for j in queued if isinstance(j, dict) and j.get("queued")]
            result["queued_jobs"] = waiting
            held = [j for j in waiting if j.get("state") == "HELD"]
            if held:
                names = ", ".join(str(j.get("queueId")) for j in held)
                result["queued_jobs_warning"] = (
                    f"{len(held)} queued job(s) are HELD and will not start until "
                    f"the owner or an orchestrator releases or withdraws them: {names}.")

        # Failed jobs whose work waits on a rescue branch or patch for a decision.
        rescues = server._controller_get(f"/api/workstreams/{workstream_id}/rescues")
        if isinstance(rescues, list) and rescues:
            result["pending_rescues"] = rescues
            result["pending_rescues_warning"] = _pending_rescues_warning(rescues)

        # Open-PR labels, from the workstream's own repoUrl/defaultBranch only
        # (no local-git fallback). Best-effort: a missing repository or a
        # failed lookup simply omits the pull_request key.
        raw_pr = _open_pull_request(server._find_workstream(workstream_id))
        if raw_pr is not None:
            labels, agent = _agent_dispatched_labels(raw_pr)
            result["pull_request"] = {
                "number": raw_pr.get("number"),
                "url": raw_pr.get("html_url"),
                "draft": bool(raw_pr.get("draft")),
                "labels": labels,
                "agent_dispatched_labels": agent,
            }

    result.setdefault("next_steps", [
        "Use workstream_submit_task to submit a new coding task",
        "Use workstream_context to see branch memories and job history",
    ])
    return result

@mcp.tool()
def workstream_get_job(job_id: str) -> dict:
    """**Operational analytics.** Look up a specific job event by its
    job ID — the most recent status event, with cost, duration, PR URL,
    error message, etc.

    Use this when you submitted a job yourself and want to confirm it
    succeeded or inspect its failure detail. It is not a narrative tool
    — for the context around a job (why it was submitted, what the
    agent reported, what other jobs ran on the same branch) call
    ``workstream_context``.

    A job is found from the moment the controller accepts it, before any
    worker starts it. ``state`` is its derived lifecycle state:
    ``SUBMITTED`` (accepted, not started), ``LOST`` (waited past the lost
    threshold without starting), ``RUNNING``, ``UNRESPONSIVE`` (running but
    silent past the threshold), or the terminal status. ``LOST`` and
    ``UNRESPONSIVE`` are labels, not final outcomes: such a job may still
    start or report.

    Args:
        job_id: The job identifier returned by workstream_submit_task.

    Returns:
        Dictionary with jobId, status, state, description, timestamp, and
        optional fields such as submittedAt, workstreamId, targetBranch,
        commitHash, pullRequestUrl, errorMessage, phase and costUsd. A
        failed job whose work was preserved carries ``rescueRef`` (a
        ``rescue/<jobId>`` branch, or the controller path serving its patch),
        and one refused by change validation carries ``validationRefusal``
        (``rule``, ``paths``, ``message``). While
        the controller still holds the job's completion event in memory
        (it does not survive a restart), the answer also carries the
        job's ``prompt``, its ``stagedFiles`` and its ``numTurns``.
    """
    server._require_scope("read")
    err = server._check_short_strings(job_id=job_id)
    if err:
        return err
    server._audit("workstream_get_job", job_id=job_id)
    result = server._controller_get(f"/api/jobs/{job_id}")
    # Scope check: a scoped token may only see jobs belonging to a workstream
    # in its workspace scope. The job event does not itself carry a workspace
    # ID, so we resolve via the workstream → workspace mapping. Unknown jobs
    # are returned unchanged for unscoped callers and suppressed as 404 for
    # scoped callers to avoid leaking existence.
    if server._get_workspace_scopes():
        ws_id = result.get("workstreamId") if isinstance(result, dict) else None
        if not ws_id or not server._is_workspace_allowed(server._workspace_for_workstream(ws_id)):
            return {"ok": False, "error": "Job not found"}
    return result




@mcp.tool()
def workstream_archive(
    workstream_id: str,
    archive_slack_channel: bool = True,
) -> dict:
    """Archive a workstream so it is hidden from default ``workstream_list``
    responses. Archiving is reversible and non-destructive — historical job
    records and memories remain queryable via ``workstream_context`` and
    ``memory_recall`` when ``workstream_id`` is supplied explicitly.

    The Slack channel bound to the workstream (if any) is archived via
    ``conversations.archive`` by default; pass ``archive_slack_channel=False``
    to leave it open. Slack archive failures are reported in the response but
    do not block the workstream archive — the controller treats the
    Slack-side effect as best-effort.

    The call is rejected when one or more jobs on the workstream are still
    active (``STARTED`` status); cancel them explicitly or wait for them to
    complete before archiving. The response carries the active job IDs.

    Args:
        workstream_id: The workstream to archive (from ``workstream_list``).
        archive_slack_channel: When ``True`` (default), also archive the
            bound Slack channel. Slack channels cannot be programmatically
            deleted, only archived; an archived channel after workstream
            archive is the expected end state.

    Returns:
        Dictionary with ``ok``, ``workstreamId``, ``archivedAt``,
        ``slackChannelArchived``, and optionally ``slackChannelArchiveError``.
    """
    server._require_scope("write")
    server._require_person("workstream_archive", _WORKSTREAM_LIFECYCLE_REASON)
    err = server._check_short_strings(workstream_id=workstream_id)
    if err:
        return err
    server._require_workstream_in_scope(workstream_id)
    server._audit("workstream_archive", workstream_id=workstream_id,
           archive_slack_channel=archive_slack_channel)
    return server._controller_post(
        f"/api/workstreams/{quote(workstream_id, safe='')}/archive",
        {"archiveSlackChannel": archive_slack_channel},
    )

@mcp.tool()
def workstream_unarchive(workstream_id: str) -> dict:
    """Clear the archived flag on a previously archived workstream so it
    reappears in default ``workstream_list`` responses.

    The Slack channel, if it was archived alongside the workstream, must be
    unarchived manually from the Slack UI. Slack's ``conversations.unarchive``
    is not invoked automatically because unarchive fires notification spam
    to channel members.

    Args:
        workstream_id: The archived workstream to restore.

    Returns:
        Dictionary with ``ok`` and ``workstreamId``.
    """
    server._require_scope("write")
    server._require_person("workstream_unarchive", _WORKSTREAM_LIFECYCLE_REASON)
    err = server._check_short_strings(workstream_id=workstream_id)
    if err:
        return err
    server._require_workstream_in_scope(workstream_id)
    server._audit("workstream_unarchive", workstream_id=workstream_id)
    return server._controller_post(
        f"/api/workstreams/{quote(workstream_id, safe='')}/unarchive",
        {},
    )

@mcp.tool()
def workstream_archive_many(
    workstream_ids: "list[str] | str" = "",
    archive_slack_channel: bool = True,
) -> dict:
    """Archive several workstreams in one call.

    Each is archived independently and the response reports what happened to
    each, so one workstream that cannot be archived — most often because a
    job is still running on it — does not block the rest. A batch with some
    failures is still ``ok``; read ``results`` to see which.

    Archiving is reversible, which is why it is offered in bulk. Deletion is
    not, and is deliberately available one workstream at a time only.

    Args:
        workstream_ids: The workstreams to archive. Accepts a list, a
            comma-separated string, or a JSON array string. Repeated ids are
            processed once.
        archive_slack_channel: When ``True`` (default), also archive each
            bound Slack channel.

    Returns:
        Dictionary with ``results`` (per-workstream outcomes in the order
        given), ``succeeded`` and ``failed`` counts.
    """
    return server._archive_many(workstream_ids, archive_slack_channel, archive=True)

@mcp.tool()
def workstream_unarchive_many(
    workstream_ids: "list[str] | str" = "",
) -> dict:
    """Restore several archived workstreams in one call.

    The inverse of :func:`workstream_archive_many`, with the same per-id
    reporting: one failure does not decide the batch.

    Args:
        workstream_ids: The workstreams to restore. Accepts a list, a
            comma-separated string, or a JSON array string. Repeated ids are
            processed once.

    Returns:
        Dictionary with ``results`` (per-workstream outcomes in the order
        given), ``succeeded`` and ``failed`` counts.
    """
    return server._archive_many(workstream_ids, False, archive=False)

@mcp.tool()
def workstream_delete(workstream_id: str, force: bool = False) -> dict:
    """Delete a workstream config row permanently.

    Two-step pattern: archive first (``workstream_archive``), then delete.
    Deletion requires the workstream to be archived unless ``force=True``;
    in either case the call is rejected when any job on the workstream is
    still active (``STARTED`` status). Cancellation is always explicit —
    ``force`` only bypasses the archive-first check.

    Side effects:

    - Tracker tasks linked to this workstream have their ``workstream_id``
      cleared (ON DELETE SET NULL semantics applied client-side via the
      ar-tracker API). The tasks themselves are NOT deleted. The count of
      affected tasks is returned as ``deletedTrackerTasks``.
    - The workstream config entry is removed from ``workstreams.yaml``.
    - **Memories are not touched.** Memory rows remain queryable via
      ``memory_recall`` when ``repo_url`` and ``branch`` are supplied
      directly, since the workstream's repo+branch are still recorded on
      each memory row. The workstream-to-repo/branch mapping is gone, so
      ``workstream_context`` with the deleted ID will no longer resolve.
    - The Slack channel is left as-is. If it was archived during the
      ``workstream_archive`` step, it stays archived. Slack channels
      cannot be programmatically deleted.
    - The git branch on origin is NOT touched.

    Args:
        workstream_id: The workstream to delete (from ``workstream_list``).
        force: When ``True``, bypass the archive-first requirement.
            Active-job checks are NOT bypassed.

    Returns:
        Dictionary with ``ok``, ``workstreamId``, and
        ``deletedTrackerTasks`` (the number of tracker tasks whose
        ``workstream_id`` was cleared). If tracker cleanup was interrupted
        by a query or update failure, ``trackerCleanupWarning`` is also
        present with a human-readable description; ``ok`` remains ``True``
        because the workstream itself was deleted successfully.
    """
    server._require_scope("write")
    server._require_person("workstream_delete", _WORKSTREAM_LIFECYCLE_REASON)
    err = server._check_short_strings(workstream_id=workstream_id)
    if err:
        return err
    server._require_workstream_in_scope(workstream_id)
    server._audit("workstream_delete", workstream_id=workstream_id, force=force)

    # The controller delete runs first so that a rejection (active jobs,
    # archive-first requirement, unknown workstream) leaves the tracker
    # linkage intact. Only on a successful delete do we clear tracker
    # rows — that matches the ON DELETE SET NULL semantics described in
    # the docstring and is reversible only by re-linking.
    result = server._controller_post(
        f"/api/workstreams/{quote(workstream_id, safe='')}/delete",
        {"force": force},
    )
    if not result.get("ok"):
        return result

    # /v1/tasks caps `limit` at 200, so a workstream with more than 200
    # linked tasks needs paging. After we PUT workstream_id=None on a task
    # it no longer matches the filter, so we just keep re-querying until the
    # filter returns no tasks. The server.MAX_TRACKER_CLEAR_BATCHES cap prevents an
    # unexpected server response (e.g. failed updates) from spinning forever.
    cleared = 0
    seen_ids = set()
    server.MAX_TRACKER_CLEAR_BATCHES = 200
    tracker_warning = None
    for _ in range(server.MAX_TRACKER_CLEAR_BATCHES):
        tasks_result = server._tracker_get(
            f"/v1/tasks?{urlencode({'workstream_id': workstream_id, 'limit': 200, 'fields': 'headlines'})}"
        )
        if not tasks_result.get("ok"):
            tracker_warning = (
                "tracker query failed during cleanup; "
                + str(cleared) + " task(s) unlinked before failure"
            )
            break
        batch = tasks_result.get("tasks") or []
        if not batch:
            break
        progress = False
        new_in_batch = 0
        for task in batch:
            task_id = task.get("id")
            if not task_id or task_id in seen_ids:
                continue
            new_in_batch += 1
            seen_ids.add(task_id)
            update = server._tracker_put(f"/v1/tasks/{task_id}",
                                  {"workstream_id": None})
            if update.get("ok"):
                cleared += 1
                progress = True
        if not progress:
            if new_in_batch > 0:
                # New tasks appeared but none could be updated — stall.
                tracker_warning = (
                    "tracker update stalled; "
                    + str(cleared) + " task(s) unlinked before stall"
                )
            break
    else:
        # Loop exhausted without emptying the task list.
        tracker_warning = (
            "tracker cleanup hit batch limit; "
            + str(cleared) + " task(s) unlinked"
        )
    result["deletedTrackerTasks"] = cleared
    if tracker_warning is not None:
        result["trackerCleanupWarning"] = tracker_warning
    return result

@mcp.tool()
def workstream_context(
    workstream_id: str = "",
    repo_url: str = "",
    branch: str = "",
    namespace: str = "",
    limit: int = 20,
    include_messages: bool = True,
    include_commits: bool = True,
    commit_limit: int = 30,
    job_limit: int = 20,
    include_activities: "list[str] | str" = "primary",
    include_memories: bool = True,
    reformulated: bool = False,
    collapse_loops: bool = True,
    max_memories: Optional[int] = None,
    max_activities: Optional[str] = None,
    include_subscriptions: bool = True,
) -> dict:
    """Reconstruct the narrative of a workstream — what agents have been
    thinking about and doing on a branch. This is the primary tool for
    orienting yourself when picking up a workstream, coordinating with
    other agents working on the same branch, or deciding what to do next.

    Returns up to four streams:
      - **memories**: agent-authored notes across every namespace
        (``feedback``, ``project``, ``bugs``, ``messages``, …), sorted
        newest-first. This is the substantive content — what was
        reported, decided, discovered. Always present.
      - **commits**: the commit history of the branch relative to its
        base branch, via the GitHub Compare API. Present when
        ``include_commits`` is true and the repo can be resolved.
      - **jobs**: a compact timeline of job runs on this workstream
        (timestamp, status, description, commit, PR, error). Not the
        full operational record — just enough to situate memories in
        time. Present (possibly as an empty list) whenever the branch
        resolves to a workstream — by ``workstream_id``, or by
        ``repo_url`` + ``branch`` (archived rounds included) — and
        ``job_limit > 0``; omitted otherwise.
      - **loops**: enforcement loops detected on the branch — a run of
        consecutive jobs where the same enforcement phase produced the same
        verdict, or a run of near-identical memories written within one job.
        Each loop carries a ``count`` and a time ``span`` so the reader does
        not have to reconstruct it from the raw streams. Present (possibly
        empty) whenever memories or jobs are returned. By default the runs are
        also collapsed in the ``memories`` and ``jobs`` streams to one
        representative entry each (annotated with a ``loop`` field); pass
        ``collapse_loops=False`` to keep every individual entry listed.
      - **metadata**: resolved repo_url, branch, namespace. Always present.
      - **pull_request**: metadata about the most recent pull request
        associated with the branch (across all states: open, closed,
        merged). Present when a PR exists; omitted entirely when no PR
        is found or the repo cannot be resolved. Includes ``number``,
        ``title``, ``url``, ``state``, ``created_at``, ``updated_at``,
        ``merged_at``, ``closed_at``, ``author``, ``base_branch``,
        ``head_branch``, ``draft``, ``labels`` (the PR's label names) and
        ``agent_dispatched_labels`` — the subset of those labels
        (``ci: auto-review`` / ``ci: auto-fix`` / ``ci: implementing``)
        meaning a coding agent is already working the branch. That subset is
        empty unless the PR is open: a closed or merged PR keeps its labels
        in ``labels``, but they no longer mean an agent is working the branch.

    Prefer this tool over ``workstream_get_status`` for
    doing-real-work tasks. ``workstream_get_status`` is an operational-
    analytics tool (platform health, cost, turn counts); this one is
    the actual narrative.

    By default (``namespace=""``), memories are returned across every
    namespace on the branch, sorted newest-first. Supply an explicit
    ``namespace`` to filter to one namespace instead.

    Args:
        workstream_id: Workstream to resolve repo/branch/jobs from.
        repo_url: Repository URL to match (when no workstream supplied).
        branch: Branch name to match (when no workstream supplied).
        namespace: Memory namespace to filter to. Defaults to empty,
            which returns entries from every namespace.
        limit: Maximum number of memory entries.
        include_messages: Kept for backwards compatibility. Only takes
            effect when ``namespace`` is explicitly set to a value other
            than ``"messages"``. Ignored in the default all-namespace
            mode because messages are already included.
        include_commits: If true (default), include the commit list.
        commit_limit: Maximum number of commits to include (default 30).
        job_limit: Maximum number of jobs to include in the timeline
            (default 20). Pass 0 to omit jobs entirely.
        include_memories: When false, skip the memory search entirely. The
            memories are the bulk of this response, so a caller that only
            wants the branch's pull request or commit list should turn them
            off rather than receive and discard them.
        max_memories: Not a parameter — any value, including ``0``, is
            rejected with a pointer to ``limit``. Declared only so the
            mistake reports itself instead of being dropped silently by the
            schema layer.
        max_activities: Not a parameter — any value, including ``""``, is
            rejected with a pointer to ``include_activities``, for the same
            reason.
        include_activities: Activity filter — accepts a Python list of strings,
            a JSON-array string (``["deduplication","primary"]``), or a plain
            comma-separated string.  Defaults to ``"primary"``, which returns
            only messages with no activity tag (primary work) or with the
            explicit ``activity:primary`` tag — both are treated as primary.
            Audit-phase messages (e.g. ``activity:deduplication``) are hidden
            by default.  Pass ``"all"`` to see every message, or a specific
            activity name (e.g. ``"deduplication"``) to see that phase plus
            primary/untagged messages.
        reformulated: When true, present the Consultant's rewrite of each
            memory instead of the text its author wrote. Beta — off by
            default, because a narrative reconstructed from rewrites loses
            the specifics it depends on.
        collapse_loops: When true (default), collapse each detected
            enforcement loop — a run of consecutive same-phase/same-verdict
            jobs, or near-identical memories within one job — into a single
            representative entry in the ``memories`` and ``jobs`` streams, so
            the loop does not crowd out the substantive notes. Pass false to
            keep every individual entry; the ``loops`` summary is computed
            either way.
        include_subscriptions: When true (default), memories of the
            FlowTree memory channels the workstream subscribes to are
            interleaved by recency, taking at most half of ``limit``. Each
            carries ``channel`` and its ``origin_repo_url``/``origin_branch``;
            branch memories carry ``channel: null``. Loop detection covers
            only the branch's own memories. The subscribing workstream is
            ``workstream_id``, or the token's when no repository or branch
            is named.

    Returns:
        Dictionary with branch memories, optionally commits, and optionally
        a compact jobs timeline. When commits are included, the response also
        contains ``total_commits`` (the full number of commits on the branch)
        and ``initial_commit_sha`` (the first commit on the branch relative
        to the base). Each memory carries ``text_source`` recording which
        version of the text is shown.
    """
    server._require_scope("memory-read")
    # These two names have never been parameters of this tool, but callers
    # reach for them and the schema layer drops unknown keys silently — so the
    # call appeared to succeed while quietly using the defaults. Declaring
    # them makes that a corrective error instead. They are deliberately not
    # aliases: a second permanent name for one concept is worse than being
    # told the right one once.
    #
    # The sentinel is None, and the test is "is not None", so that a falsey
    # value supplied by a caller — max_activities="" or max_memories=0 — is
    # still caught. A truthiness test would wave through exactly the mistaken
    # calls these parameters exist to intercept.
    if max_memories is not None:
        return {
            "ok": False,
            "error": "max_memories is not a parameter of workstream_context; "
                     "use limit instead.",
        }
    if max_activities is not None:
        return {
            "ok": False,
            "error": "max_activities is not a parameter of "
                     "workstream_context; use include_activities instead.",
        }
    err = server._check_short_strings(
        workstream_id=workstream_id, repo_url=repo_url,
        branch=branch, namespace=namespace,
    )
    if err:
        return err
    server._audit("workstream_context", workstream_id=workstream_id, branch=branch)

    effective_repo, effective_branch, err = server._resolve_branch_context(
        workstream_id=workstream_id, repo_url=repo_url, branch=branch,
    )
    if err:
        return err

    client = server._get_memory_client()
    if client is None:
        return {
            "ok": False,
            "error": "ar-memory server unavailable",
            "next_steps": [
                "Start ar-memory: python tools/mcp/memory/server.py --http-only",
            ],
        }

    # ``namespace=""`` (the default) means "all namespaces, newest first".
    # The underlying client+server contract treats an empty/None namespace
    # as a wildcard, so messages are already interleaved with every other
    # namespace by recency — the include_messages flag becomes a no-op
    # in that mode.
    lookup_namespace = namespace if namespace else None

    # The memory payload dominates this response — tens of KB of agent prose
    # for a branch with any history. A caller asking only "what PR is on this
    # branch?" should not have to receive and pay for all of it, so skip the
    # search entirely rather than fetching and discarding.
    memories = []
    if include_memories:
        try:
            memories = client.search_by_branch(
                repo_url=effective_repo,
                branch=effective_branch,
                namespace=lookup_namespace,
                limit=limit,
            )
        except ConnectionError as e:
            return {"ok": False, "error": f"Memory branch lookup failed: {e}"}

    # When the caller narrowed to a specific namespace and also asked for
    # messages, merge in a second stream. Messages are capped at ``limit``
    # and re-sorted by recency; primary memories are not displaced.
    if include_memories and namespace and include_messages and namespace != "messages":
        try:
            msg_memories = client.search_by_branch(
                repo_url=effective_repo,
                branch=effective_branch,
                namespace="messages",
                limit=limit,
            )
            if msg_memories:
                primary = memories[:limit]
                combined = primary + msg_memories
                combined.sort(
                    key=lambda m: m.get("created_at", ""),
                    reverse=True,
                )
                memories = combined
        except ConnectionError:
            pass  # Non-critical: proceed without messages

    # Filter memories by activity.  Each message may carry a tag of the
    # form ``activity:<name>`` (e.g. ``activity:deduplication``).  Memories
    # without any such tag are considered primary work.  The
    # ``include_activities`` parameter controls which activities are shown.
    #
    # Special values:
    #   "all"     — no filtering; return every memory regardless of activity
    #   "primary" — (default) return only primary/untagged and activity:primary
    #   any other — return memories whose activity tag matches that value,
    #               plus primary/untagged memories
    #
    # Multiple values can be comma-separated, e.g. "primary,deduplication".
    # Also accepts a Python list or a JSON-array string via _parse_activities_param.
    effective_include = server._parse_activities_param(include_activities)
    if effective_include != "all":
        allowed = {v.strip() for v in effective_include.split(",") if v.strip()}

        def _activity_allowed(mem: dict) -> bool:
            tags = mem.get("tags") or []
            activity_tags = [t[len("activity:"):] for t in tags if t.startswith("activity:")]
            if not activity_tags or "primary" in activity_tags:
                # No activity tag or explicit activity:primary — primary work, always included
                return True
            return any(a in allowed for a in activity_tags)

        memories = [m for m in memories if _activity_allowed(m)]

    channel_rows = []
    if include_memories and include_subscriptions:
        channel_rows = channel_tools.subscribed_channel_memories(
            client, channel_tools.subscription_target(workstream_id, repo_url, branch),
            lookup_namespace, limit // 2)
        if effective_include != "all":
            channel_rows = [m for m in channel_rows if _activity_allowed(m)]

    # Resolve which version of each memory's text the narrative shows. This
    # also unwraps the dual-text JSON out of ``source``, so the entries that
    # went through Consultant reformulation look like every other entry.
    show_reformulated = reformulated or repo_config.repo_setting(
        effective_repo, "preferReformulatedOnRead", prefers_reformulated(),
    )
    memories, notice = present(memories, reformulated=show_reformulated)
    for memory in memories:
        memory.setdefault("channel", None)
    if channel_rows:
        channel_rows, _ = present(channel_rows, reformulated=show_reformulated)

    # Fetch commit history from GitHub Compare API if requested
    commits = None
    commit_error = None
    total_commits = 0
    all_commits = []
    if include_commits and effective_repo:
        owner_repo = server._extract_owner_repo(effective_repo)
        if owner_repo:
            owner, repo = owner_repo
            # Determine the base branch from the workstream if available.
            # Without one, ask GitHub what the repository's default branch is
            # rather than assuming "master" — assuming it makes every compare
            # against a "main"-default repo 404 and report no commits.
            ws = server._find_workstream(workstream_id) if workstream_id else None
            base = ((ws or {}).get("baseBranch", "")
                    or github_api.default_branch(owner, repo))

            # Set GitHub org context so the proxy uses the correct per-org token
            if ws:
                server._set_github_org(ws)
            elif owner:
                server._current_github_org.set(owner)

            try:
                compare = server._github_request(
                    "GET",
                    f"/repos/{owner}/{repo}/compare/{base}...{effective_branch}",
                )
                if compare.get("ok") is False:
                    commit_error = compare.get("error", "GitHub API returned an error")
                    logging.getLogger("ar-manager").warning(
                        "Failed to fetch commits for %s...%s: %s",
                        base, effective_branch, commit_error)
                elif "commits" in compare:
                    all_commits = compare.get("commits", [])
                    total_commits = len(all_commits)
                    # Take the most recent commits (Compare API returns
                    # oldest-first, so slice from the end).
                    recent = all_commits[-commit_limit:] if len(all_commits) > commit_limit else all_commits
                    commits = []
                    for c in recent:
                        commit_obj = c.get("commit", {})
                        author_obj = commit_obj.get("author", {})
                        commits.append({
                            "sha": c.get("sha", "")[:10],
                            "author": author_obj.get("name", ""),
                            "date": author_obj.get("date", ""),
                            "message": commit_obj.get("message", "").split("\n")[0],
                        })
                else:
                    commit_error = "GitHub Compare API returned no commits field"
            except Exception as exc:
                commit_error = str(exc)
                logging.getLogger("ar-manager").warning(
                    "Failed to fetch commits for %s...%s: %s",
                    base, effective_branch, exc)
        else:
            commit_error = f"Could not extract owner/repo from URL: {effective_repo}"

    # Fetch the most recent PR for the branch (across all states: open, closed, merged)
    pull_request = None
    pr_error = None
    if effective_repo:
        pr_owner_repo = server._extract_owner_repo(effective_repo)
        if pr_owner_repo:
            pr_owner, pr_repo = pr_owner_repo
            # Set GitHub org context so the proxy uses the correct per-org token
            ws = server._find_workstream(workstream_id) if workstream_id else None
            if ws:
                server._set_github_org(ws)
            elif pr_owner:
                server._current_github_org.set(pr_owner)

            try:
                pr_lookup = server._find_recent_pr_by_branch(pr_owner, pr_repo, effective_branch)
                if pr_lookup.get("ok") and pr_lookup.get("found"):
                    raw_pr = pr_lookup.get("pr", {})
                    author = raw_pr.get("user") or raw_pr.get("author") or {}
                    labels, agent = _agent_dispatched_labels(raw_pr)
                    # A closed or merged PR's agent labels are historical.
                    if raw_pr.get("state") != "open":
                        agent = []
                    pull_request = {
                        "number": raw_pr.get("number"),
                        "title": raw_pr.get("title"),
                        "url": raw_pr.get("html_url"),
                        "state": raw_pr.get("state"),
                        "created_at": raw_pr.get("created_at"),
                        "updated_at": raw_pr.get("updated_at"),
                        "merged_at": raw_pr.get("merged_at"),
                        "closed_at": raw_pr.get("closed_at"),
                        "author": author.get("login") if author else None,
                        "base_branch": raw_pr.get("base", {}).get("ref") if isinstance(raw_pr.get("base"), dict) else None,
                        "head_branch": raw_pr.get("head", {}).get("ref") if isinstance(raw_pr.get("head"), dict) else None,
                        "draft": bool(raw_pr.get("draft")),
                        "labels": labels,
                        "agent_dispatched_labels": agent,
                    }
                elif pr_lookup.get("ok") is False:
                    pr_error = pr_lookup.get("error", "GitHub API error")
            except Exception as exc:
                pr_error = str(exc)
                logging.getLogger("ar-manager").warning(
                    "Failed to fetch PR for %s: %s", effective_branch, exc)

    # Compact jobs timeline: enough fields to situate memories in time and
    # link them to the commits/PR flow, nothing more.
    #
    # Coerce job_limit defensively. MCP tool inputs are not runtime-type-
    # enforced, so a caller could pass a string, a float, or a negative
    # integer. Interpolating that directly into a URL would produce a
    # malformed query; use a validated int and urlencode the query string.
    try:
        safe_job_limit = max(0, int(job_limit))
    except (TypeError, ValueError):
        safe_job_limit = 0
    # Resolve the workstream whose job timeline to fetch, mirroring the
    # precedence _resolve_branch_context used for the memories, commits and PR
    # above: an explicit repo_url or branch overrides the matching field of a
    # supplied workstream_id, so the timeline describes the same round as the
    # rest of the response rather than an unrelated id. A workstream_id is used
    # directly only when it was the sole source of the branch context (neither
    # repo_url nor branch was given); otherwise the round is
    # resolved from the effective branch (archived rounds included), and an
    # explicit branch that names no registered round leaves the timeline unset
    # rather than falling back to the id and attaching the wrong round's jobs.
    # The branch resolution is skipped when no timeline was asked for
    # (job_limit=0) or the branch context did not resolve.
    jobs_workstream_id = ""
    if workstream_id and not repo_url and not branch:
        jobs_workstream_id = workstream_id
    elif safe_job_limit > 0 and effective_repo and effective_branch:
        ws_by_branch = server._find_workstream_by_branch(
            effective_repo, effective_branch)
        if ws_by_branch:
            jobs_workstream_id = ws_by_branch.get("workstreamId", "") or ""
    jobs_timeline = []
    jobs_included = bool(jobs_workstream_id) and safe_job_limit > 0
    if jobs_included:
        try:
            params = urlencode({"limit": safe_job_limit})
            jobs_result = server._controller_get(
                f"/api/workstreams/{quote(jobs_workstream_id, safe='')}/jobs?{params}")
            if isinstance(jobs_result, list):
                for job in jobs_result:
                    if not isinstance(job, dict):
                        continue
                    compact = {
                        "jobId": job.get("jobId"),
                        "timestamp": job.get("timestamp"),
                        "status": job.get("status"),
                        "description": job.get("description"),
                    }
                    if job.get("commitHash"):
                        compact["commitHash"] = job["commitHash"][:10]
                    if job.get("pullRequestUrl"):
                        compact["pullRequestUrl"] = job["pullRequestUrl"]
                    if job.get("errorMessage"):
                        compact["errorMessage"] = job["errorMessage"]
                    jobs_timeline.append(compact)
        except Exception:
            pass  # Non-critical: proceed without job history

    # Collapse enforcement loops so a long run of repeated jobs or near-
    # identical memories reads as one summarized "loop" entry instead of
    # drowning the substantive notes. Memory runs are bounded to a single job
    # using this timeline; when it is empty (job_limit=0, or no round resolved)
    # memory ownership is unknown, so memory-loop collapsing is skipped rather
    # than collapsing across unknown job boundaries. Job-loop collapsing is
    # unaffected. The timeline is only exposed below when jobs_included.
    loop_result = loop_summary.summarize_loops(
        memories, jobs_timeline, collapse=collapse_loops)
    memories = loop_result["memories"]
    jobs_timeline = loop_result["jobs"]
    detected_loops = loop_result["loops"]
    if channel_rows:
        memories = channel_tools.interleave_by_recency(memories, channel_rows, limit)
    if memories:
        channel_tools.log_returned("workstream_context", memories)

    result = {
        "ok": True,
        "repo_url": effective_repo,
        "branch": effective_branch,
        "namespace": namespace,
        "memories": memories,
        "count": len(memories),
        "next_steps": [
            "Use memory_recall for semantic search within these memories",
            "Use memory_store to add a new memory for this branch",
            "Use project_read_plan to read the planning document",
        ],
    }
    if notice:
        result["notice"] = notice
    # Expose detected loops whenever any content was returned. An empty list is
    # a meaningful "no loops on this branch" signal, distinct from the loop
    # summaries that collapse a repeated run.
    result["loops"] = detected_loops
    # Expose the jobs key unconditionally when the caller requested it —
    # an empty list is a meaningful signal (no jobs on this branch yet),
    # distinct from "the caller opted out with job_limit=0 or passed no
    # workstream_id".
    if jobs_included:
        result["jobs"] = jobs_timeline
    if commits is not None:
        result["commits"] = commits
        result["commit_count"] = len(commits)
        result["total_commits"] = total_commits
        if all_commits:
            result["initial_commit_sha"] = all_commits[0].get("sha", "")[:10]
    if commit_error is not None:
        result["commit_error"] = commit_error
    if pull_request is not None:
        result["pull_request"] = pull_request
    if pr_error is not None:
        result["pr_error"] = pr_error

    return result
