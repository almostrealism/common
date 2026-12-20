"""
Read access to the ar-manager action log (see :mod:`action_log`).

The module name ends in ``_tools`` so ``McpToolDiscovery.locateManagerSources``
finds the tool here, as it does for the other per-domain tool modules.
"""

import action_log
import server
from server import mcp

# The most records one query may return.
_MAX_LIMIT = 1000


@mcp.tool()
def action_log_query(
    caller: str = "",
    tool: str = "",
    since: str = "",
    until: str = "",
    outcome: str = "",
    job_id: str = "",
    limit: int = 100,
) -> dict:
    """Read the server-side record of ar-manager tool calls.

    Every tool call is recorded by the server with its caller, arguments,
    outcome (``ok``, ``refused`` with a refusal code, or ``error``) and the ids
    it created or read. Use this to answer "what did that session actually
    do?" from records rather than from anyone's recollection: which jobs a
    caller submitted, which submissions were refused and with what text, what
    arguments a tracker write carried. Read-only. Left to people: an agent
    job's token is refused, and so is a token scoped to particular
    workspaces, because the log covers every workspace.

    Args:
        caller: Substring of the caller's token label, or an exact MCP session
            id. Empty matches every caller.
        tool: Exact tool name, e.g. ``workstream_submit_task``. Empty matches
            every tool.
        since: ISO-8601 time; only calls that started at or after it.
        until: ISO-8601 time; only calls that started at or before it.
        outcome: ``ok``, ``refused`` or ``error``. Empty matches all three.
        job_id: Only calls that named or created this job.
        limit: The most records to return, newest last (1 to 1000, default
            100).

    Returns:
        dict with ok=True, ``records`` and ``count``, or ok=False with an
        error. When records were lost because the log could not be written,
        ``write_gaps`` lists the ``write-gap`` markers in the queried window
        and ``unwritten`` reports a loss still in progress, so an incomplete
        answer is never mistaken for no activity.
    """
    server._require_scope("read")
    server._require_person(
        "action_log_query",
        "the action log records every caller's arguments and is read by people "
        "and the audit, not by agent jobs.")
    if server._get_workspace_scopes() is not None:
        raise PermissionError(
            "action_log_query requires an unscoped token: the log is global and "
            "records every workspace's callers, prompts and ids, so a token "
            "limited to some workspaces may not read it.")
    if outcome and outcome not in ("ok", "refused", "error"):
        return {"ok": False, "error": "outcome must be 'ok', 'refused' or 'error'"}
    if limit < 1 or limit > _MAX_LIMIT:
        return {"ok": False, "error": f"limit must be between 1 and {_MAX_LIMIT}"}
    records = action_log.query(limit=limit, caller=caller, tool=tool, since=since,
                               until=until, outcome=outcome, job_id=job_id)
    result = {"ok": True, "records": records, "count": len(records)}
    gaps = action_log.write_gaps(since=since, until=until)
    if gaps:
        result["write_gaps"] = gaps
    pending = action_log.unwritten()
    if pending:
        result["unwritten"] = pending
    return result
