"""Dispatch tools for the AR Manager MCP server: where accepted jobs wait, and
withdrawing one that has not started.

The controller hands each accepted job to a worker that has a free slot and
the labels the job requires. A worker claims each start from the controller,
so a job that waits with a busy worker can be offered to another, and only
one of them starts it. These tools wrap the controller's view of that
(``GET /api/dispatch``) and its withdrawal route
(``POST /api/jobs/{id}/withdraw``), both served by ``JobDispatchHandler``.

Kept in their own ``*_tools.py`` module, beside ``server.py``, so the
``*_tools`` suffix enrolls them in the tool surface that
``McpToolDiscovery.locateManagerSources`` scans. Shared helpers are reached
through ``server`` so the test suite's patches still apply.
"""

from urllib.parse import quote

import server
from server import mcp


def _visible(workstream_id: str) -> bool:
    """Return whether the caller's workspace scope covers a workstream.

    Args:
        workstream_id: The workstream a pending job belongs to.

    Returns:
        ``True`` for an unscoped caller, or when the workstream's workspace is
        one the caller's token is scoped to.
    """
    if not server._get_workspace_scopes():
        return True
    return bool(workstream_id) and server._is_workspace_allowed(
        server._workspace_for_workstream(workstream_id))


@mcp.tool()
def dispatch_view() -> dict:
    """Show where every accepted job that has not started is waiting, and why.

    Read-only. Use it when a job has sat in ``SUBMITTED`` longer than expected,
    to see whether it is queued on the controller, held by a worker (and
    whether that worker is busy), or held nowhere — and whether a worker that
    could run it has a free slot.

    Returns:
        Dictionary with:
        - ``workers``: each connected worker with its ``address``, ``labels``,
          ``busy``, ``freeSlots``, ``slots``, the ``heldJobs`` it reports,
          ``claimsStarts`` (whether it claims each start, which is what makes
          offering a job to a second worker safe), ``reportedAt``,
          ``handOffsAwaitingReport`` (jobs handed to it since its last report)
          and ``freeSlotsAfterHandOffs``. A worker whose ``reportedAt`` is
          ``null`` runs a build that does not report its status.
        - ``controllerQueue``: job ids still queued on the controller.
        - ``pending``: each job not yet started, with ``jobId``,
          ``workstreamId``, ``submittedAt``, ``ageSeconds``,
          ``requiredLabels``, ``place`` (``CONTROLLER_QUEUE``, ``PEER``,
          ``NOWHERE``, ``UNKNOWN`` or ``DEFERRED``), ``capacity``
          (``WORKER_FREE``, ``ALL_BUSY``, ``NO_ELIGIBLE_WORKER`` or
          ``UNKNOWN``), ``reason`` (a sentence naming where it sits),
          ``offeredAt`` (when it was last handed to a worker) and
          ``reofferable`` (whether the controller will offer it to another
          worker).

        A workspace-scoped token sees only the pending jobs of its own
        workspace.
    """
    server._require_scope("read")
    server._audit("dispatch_view")
    view = server._controller_get("/api/dispatch")
    if not isinstance(view, dict) or not server._get_workspace_scopes():
        return view
    pending = [job for job in view.get("pending", []) if _visible(job.get("workstreamId"))]
    ids = {job.get("jobId") for job in pending}
    view["pending"] = pending
    view["controllerQueue"] = [job_id for job_id in view.get("controllerQueue", []) if job_id in ids]
    return view


@mcp.tool()
def workstream_withdraw_job(job_id: str, reason: str) -> dict:
    """Withdraw a job that has been accepted but has not started, so it never
    runs and no longer blocks its workstream.

    For the owner or an orchestrator only: a coding agent's session is
    refused. The job ends as ``CANCELLED`` with the requester and ``reason``
    on its record, anything waiting on it is released as for any other
    ending, and a worker that still holds a copy is refused when it tries to
    start it. A job that has already started cannot be withdrawn — the
    controller refuses, and the job keeps running.

    Args:
        job_id: The job to withdraw (from ``workstream_submit_task`` or
            ``dispatch_view``).
        reason: Why it is withdrawn; recorded on the job.

    Returns:
        Dictionary with ``ok``, ``jobId``, ``status`` and ``workstreamId``.
        When refused, ``ok`` is ``False`` with ``error`` and, when the job
        exists, its current ``status``.
    """
    server._require_scope("write")
    server._require_dispatch_capable("workstream_withdraw_job")
    err = server._check_short_strings(job_id=job_id, reason=reason)
    if err:
        return err
    job = server._controller_get(f"/api/jobs/{quote(job_id, safe='')}")
    workstream_id = job.get("workstreamId") if isinstance(job, dict) else None
    if server._get_workspace_scopes() and not _visible(workstream_id):
        return {"ok": False, "error": "Job not found"}
    requested_by = server._get_token_label() or "unnamed token"
    caller_ws = server._get_token_workstream_id()
    if caller_ws:
        requested_by += f" (orchestrator workstream {caller_ws})"
    server._audit("workstream_withdraw_job", job_id=job_id, reason=reason)
    return server._controller_post(
        f"/api/jobs/{quote(job_id, safe='')}/withdraw",
        {"reason": reason, "requestedBy": requested_by},
    )
