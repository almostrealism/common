"""Branch-queue tools for the AR Manager MCP server: withdrawing a queued job
and releasing a held one.

The controller holds each repository branch's queue of jobs submitted with
``queue_on_branch`` (``io.flowtree.api.BranchQueue``). A queued entry is not
a job until its turn comes; these tools act on the entry by its ``queueId``
through ``POST /api/queue/{id}/withdraw`` and ``.../release``. Reading the
queue needs no tool of its own: ``workstream_get_status`` lists a
workstream's ``queued_jobs`` and ``workstream_get_job`` answers for a
``queueId``.

Withdrawing and releasing are the owner's or an orchestrator's decisions,
never a coding agent's: both tools are excluded from every agent harness
allowlist and refused to a job token whose workstream is not
dispatch-capable, and each call is recorded in the action log.

Kept in their own ``*_tools.py`` module, beside ``server.py``, so the
``*_tools`` suffix enrolls them in the tool surface that
``McpToolDiscovery.locateManagerSources`` scans. Shared helpers are reached
through ``server`` so the test suite's patches still apply.
"""

from urllib.parse import quote

import server
from server import mcp


def _queue_action(tool: str, action: str, queue_id: str, reason: str) -> dict:
    """Check the caller and apply a withdrawal or release to a queue entry.

    Args:
        tool: The tool being called, named in a refusal and the action log.
        action: ``withdraw`` or ``release``.
        queue_id: The queue entry.
        reason: Why; recorded on the entry.

    Returns:
        The controller's answer, or ``ok=False`` with ``error``.
    """
    server._require_scope("write")
    server._require_dispatch_capable(tool)
    err = server._check_short_strings(queue_id=queue_id, reason=reason)
    if err:
        return err
    if not queue_id.strip() or not reason.strip():
        return {"ok": False, "error": "queue_id and reason are required"}
    entry = server._controller_get(f"/api/queue/{quote(queue_id, safe='')}")
    workstream_id = entry.get("workstreamId") if isinstance(entry, dict) else None
    if not workstream_id:
        return {"ok": False, "error": f"No queue entry {queue_id}"}
    try:
        server._require_workstream_in_scope(workstream_id)
    except PermissionError:
        return {"ok": False, "error": f"No queue entry {queue_id}"}
    requested_by = server._get_token_label() or "unnamed token"
    caller_ws = server._get_token_workstream_id()
    if caller_ws:
        requested_by += f" (orchestrator workstream {caller_ws})"
    server._audit(tool, queue_id=queue_id, workstream_id=workstream_id, reason=reason)
    return server._controller_post(
        f"/api/queue/{quote(queue_id, safe='')}/{action}",
        {"reason": reason, "requestedBy": requested_by},
    )


@mcp.tool()
def workstream_withdraw_queued_job(queue_id: str, reason: str) -> dict:
    """Withdraw a job waiting in its branch's queue, so it never runs.

    For the owner or an orchestrator only: a coding agent's session is
    refused. Applies to an entry that is ``QUEUED`` or ``HELD``; one that has
    already started is a job, and the controller refuses. The entry is kept
    as ``WITHDRAWN`` with the requester and ``reason``, the workstream is told,
    and the next entry on the branch moves up.

    Args:
        queue_id: The entry to withdraw: the ``queueId`` a queued submission
            returned, or one listed in ``workstream_get_status``'s
            ``queued_jobs``.
        reason: Why it is withdrawn; recorded on the entry.

    Returns:
        Dictionary with ``ok`` and the ``entry`` after the change. When
        refused, ``ok`` is ``False`` with ``error`` and, when the entry
        exists, the ``entry`` as it stands.
    """
    return _queue_action("workstream_withdraw_queued_job", "withdraw", queue_id, reason)


@mcp.tool()
def workstream_release_held_job(queue_id: str, reason: str) -> dict:
    """Release a held job back into its place in its branch's queue.

    For the owner or an orchestrator only: a coding agent's session is
    refused. A queued job is held when the job ahead of it failed, was
    blocked or was lost, when it could not be submitted when its turn came, or
    when the controller stopped while starting it; everything behind it waits
    with it. Releasing accepts whatever held it: the entry starts when the
    branch is next free, whatever the job ahead did. A lost job ahead is
    still pending, so the branch is not free: the entry is held again while
    that job stays pending. To run the work beside a lost job, withdraw the
    entry with ``workstream_withdraw_queued_job`` and submit the work again
    with ``concurrent_on_branch=true``. To drop it instead, withdraw it.

    Args:
        queue_id: The held entry's ``queueId``.
        reason: Why it is released; recorded on the entry.

    Returns:
        Dictionary with ``ok`` and the ``entry`` after the change. When
        refused, ``ok`` is ``False`` with ``error`` and, when the entry
        exists, the ``entry`` as it stands.
    """
    return _queue_action("workstream_release_held_job", "release", queue_id, reason)
