"""
Memory-channel tools and helpers for the AR Manager MCP server.

A channel is a name inside a workspace. It has no repository and no branch.
Any agent in the workspace can store memories in it and read them back; a
workstream can *subscribe* to channels, whose memories then join its own in
``memory_recall``, ``workstream_context`` and ``consult``. A channel is a
FlowTree memory channel, not a Slack channel.

The channel's workspace is never taken from the caller. It is the request's
own workspace: the workspace of a scoped token, or — for an unscoped caller —
the workspace of the workstream it names (or of its token's workstream), or
an explicit ``workspace_id`` on the tools that declare one.

The controller owns the channel registry (creation, archiving, the
per-workspace cap); ar-memory owns the rows and enforces workspace scope
itself. These tools sit between them.

Module conventions follow ``tracker_tools``: the ``_tools`` suffix makes the
module visible to tool discovery, and helpers in ``server`` are reached
through the module so the test suite's patches apply.
"""

import json
import re
from typing import Optional
from urllib.parse import quote, urlencode

import server
from server import mcp

# The channel naming rule. The controller's ChannelName value type owns it;
# ar-memory and this module repeat it so a malformed name is refused early.
CHANNEL_NAME_RE = re.compile(r"^[a-z0-9][a-z0-9-]{1,62}$")

# Prefixes reserved for workstream and job handles.
RESERVED_CHANNEL_PREFIXES = ("ws-", "job-")

# Suffix on a ``subscribed_channels`` entry that opts the subscription in to
# Slack delivery of channel messages.
SLACK_SUFFIX = "+slack"

# Workstream configuration limits, enforced again by the controller.
MAX_SUBSCRIPTIONS = 20


def normalize_channel_name(name: str) -> str:
    """Case-fold and trim a channel name, then check it against the rule.

    Args:
        name: The channel name as the caller supplied it.

    Returns:
        The normalized name.

    Raises:
        ValueError: If the name breaks the rule or uses a reserved prefix.
    """
    normalized = (name or "").strip().lower()
    if not CHANNEL_NAME_RE.match(normalized):
        raise ValueError(
            f"invalid channel name {name!r}: a FlowTree memory channel name "
            f"must match {CHANNEL_NAME_RE.pattern}")
    for prefix in RESERVED_CHANNEL_PREFIXES:
        if normalized.startswith(prefix):
            raise ValueError(
                f"invalid channel name {name!r}: the prefix {prefix!r} is reserved")
    return normalized


def parse_channel_list(raw: str, allow_slack_suffix: bool = False) -> Optional[list]:
    """Parse a ``subscribed_channels`` / ``syndication_channels`` value.

    The format follows ``completion_listeners``: a comma-separated list or a
    JSON array. An empty string means "unchanged" and returns ``None``; any
    non-empty value that parses to an empty list (``"[]"``) clears the list.

    Args:
        raw: The parameter value.
        allow_slack_suffix: Whether entries may end in :data:`SLACK_SUFFIX`
            (subscriptions only).

    Returns:
        ``None`` for unchanged, else the normalized entries (a subscription
        keeps its ``+slack`` suffix), de-duplicated in order.

    Raises:
        ValueError: On malformed JSON, a malformed name, a suffix where none
            is allowed, or more than :data:`MAX_SUBSCRIPTIONS` entries.
    """
    if raw is None or not str(raw).strip():
        return None
    text = str(raw).strip()
    if text.startswith("["):
        try:
            items = json.loads(text)
        except json.JSONDecodeError as exc:
            raise ValueError(f"channel list is not valid JSON: {exc}") from exc
        if not isinstance(items, list) or not all(isinstance(i, str) for i in items):
            raise ValueError("channel list JSON must be an array of strings")
    else:
        items = [part for part in text.split(",")]
    result = []
    for item in items:
        item = item.strip()
        if not item:
            continue
        suffix = ""
        if item.lower().endswith(SLACK_SUFFIX):
            if not allow_slack_suffix:
                raise ValueError(
                    f"{item!r}: the {SLACK_SUFFIX} suffix is only valid on subscribed_channels")
            item, suffix = item[:-len(SLACK_SUFFIX)], SLACK_SUFFIX
        entry = normalize_channel_name(item) + suffix
        if entry not in result:
            result.append(entry)
    if len(result) > MAX_SUBSCRIPTIONS:
        raise ValueError(
            f"at most {MAX_SUBSCRIPTIONS} channels may be listed (got {len(result)})")
    return result


def channel_config_payload(subscribed_channels: str, syndication_channels: str) -> tuple:
    """Controller payload fields for the two channel lists of a workstream.

    An empty parameter leaves its list unchanged (the field is omitted); a
    non-empty one replaces it, ``"[]"`` clearing it.

    Returns:
        ``(payload_fields, error_dict_or_None)``.
    """
    fields: dict = {}
    try:
        subscribed = parse_channel_list(subscribed_channels, allow_slack_suffix=True)
        syndication = parse_channel_list(syndication_channels)
    except ValueError as exc:
        return {}, {"ok": False, "error": str(exc)}
    if subscribed is not None:
        fields["subscribedChannels"] = subscribed
    if syndication is not None:
        fields["syndicationChannels"] = syndication
    return fields, None


def channel_names(entries) -> list:
    """Strip the delivery suffix from subscription entries."""
    return [e[:-len(SLACK_SUFFIX)] if e.endswith(SLACK_SUFFIX) else e for e in entries or []]


def _workspace_of(ws: Optional[dict]) -> Optional[str]:
    """The workspace id recorded on a workstream dict."""
    if not ws:
        return None
    return ws.get("workspaceId") or ws.get("slackWorkspaceId") or None


def origin_workstream_id(workstream_id: str = "") -> str:
    """The writer's workstream: the explicit argument, else the token's."""
    return workstream_id or server._get_token_workstream_id() or ""


def origin_fields(workstream_id: str = "", kind: str = "agent") -> dict:
    """Origin columns for a memory written by the current request.

    Args:
        workstream_id: An explicit workstream argument, if any.
        kind: The origin kind to record.

    Returns:
        ``origin_workstream_id``, ``origin_job_id`` and ``origin_kind``
        (empty values omitted by the client).
    """
    return {
        "origin_workstream_id": origin_workstream_id(workstream_id) or None,
        "origin_job_id": server._get_token_job_id() or None,
        "origin_kind": kind,
    }


def resolve_workspace(workstream_id: str = "", workspace_id: str = "") -> tuple:
    """The workspace a channel operation acts in.

    A scoped caller's channels are those of its own workspace; it cannot
    name another. An unscoped caller's workspace is the explicit
    ``workspace_id``, else that of ``workstream_id``, else that of its
    token's workstream.

    Returns:
        ``(workspace_id, error_dict_or_None)``.
    """
    scopes = server._get_workspace_scopes()
    if scopes:
        if workspace_id:
            if workspace_id not in scopes:
                return "", {"ok": False, "error": "workspace_id is outside the caller's workspace scope"}
            return workspace_id, None
        if len(scopes) == 1:
            return scopes[0], None
        ws = server._find_workstream(origin_workstream_id(workstream_id)) \
            if origin_workstream_id(workstream_id) else None
        if _workspace_of(ws) in scopes:
            return _workspace_of(ws), None
        return "", {"ok": False, "error": "the caller holds several workspaces; "
                                         "name a workstream in the one to use"}
    if workspace_id:
        return workspace_id, None
    target = origin_workstream_id(workstream_id)
    ws = server._find_workstream(target) if target else None
    if _workspace_of(ws):
        return _workspace_of(ws), None
    return "", {
        "ok": False,
        "error": "cannot tell which workspace the channel belongs to: name a "
                 "workstream (or workspace_id where the tool takes one)",
    }


def use_channel(workspace_id: str, channel: str, workstream_id: str = "") -> dict:
    """Ask the controller to record a write to a channel, creating it if new.

    Returns:
        The controller's answer: ``ok``, ``created`` and ``archived``, or
        ``ok=False`` with ``error`` (e.g. the per-workspace cap).
    """
    return server._controller_post(channel_path(workspace_id, channel, "use"), {
        "createdByWorkstream": origin_workstream_id(workstream_id),
        "createdByJob": server._get_token_job_id() or "",
    })


def require_writable_channel(write_noun: str, content_noun: str, workspace_id: str,
                             channel: str, workstream_id: str = "") -> tuple:
    """Record a write to a channel and refuse it when the channel cannot take it.

    The one gate every channel write passes through (``memory_store`` and
    ``send_message``): the controller's registry creates an unknown,
    well-formed channel on first use, and the write is refused when the
    registry refuses it (e.g. the per-workspace cap) or the channel is archived.

    Args:
        write_noun: What is being written, for the refusal text ("write",
            "message").
        content_noun: What an archived channel refuses, plural ("memories",
            "messages").
        workspace_id: The channel's workspace.
        channel: The normalized channel name.
        workstream_id: The writing workstream, else the token's.

    Returns:
        ``(registry_answer, None)`` when the write may proceed, where the
        answer carries ``created``; ``(None, error_dict)`` when it is refused.
    """
    registry = use_channel(workspace_id, channel, workstream_id)
    if not isinstance(registry, dict) or registry.get("ok") is False:
        detail = registry.get("error") if isinstance(registry, dict) else registry
        return None, {"ok": False,
                      "error": f"Channel registry refused the {write_noun}: {detail}"}
    if registry.get("archived"):
        return None, {"ok": False,
                      "error": f"Channel '{channel}' is archived: it stays readable "
                               f"but refuses new {content_noun}."}
    return registry, None


def channel_path(workspace_id: str, channel: str, suffix: str = "") -> str:
    """The controller path of a channel, optionally followed by ``/suffix``."""
    path = f"/api/channels/{quote(workspace_id, safe='')}/{quote(channel, safe='')}"
    return f"{path}/{suffix}" if suffix else path


def resolve_channel(channel: str, workstream_id: str = "") -> tuple:
    """Normalize a channel name and resolve the workspace it lives in.

    Returns:
        ``(workspace_id, channel, error_dict_or_None)``.
    """
    try:
        name = normalize_channel_name(channel)
    except ValueError as exc:
        return "", "", {"ok": False, "error": str(exc)}
    workspace, err = resolve_workspace(workstream_id=workstream_id)
    if err:
        return "", "", err
    return workspace, name, None


def post_channel_message(workspace_id: str, channel: str, body: dict) -> dict:
    """Post a message to a channel's mailbox through the controller.

    The controller appends it to the channel's conversation and fans it out
    to every subscribing workstream (and, for ``+slack`` subscriptions, to
    their Slack channel). A rate-limited send is answered ``ok=False`` with
    ``retry_after_seconds``.

    Args:
        workspace_id: The channel's workspace.
        channel: The normalized channel name.
        body: ``text``, ``sender``, ``messageId`` and optional ``activity``,
            ``workstreamId`` and ``jobId``.

    Returns:
        The controller's answer: ``ok``, ``seq``, ``duplicate`` and ``fanout``.
    """
    result = server._controller_post(channel_path(workspace_id, channel, "messages"), body)
    if isinstance(result, dict) and result.get("retryAfterSeconds") is not None:
        result.setdefault("ok", False)
        result["retry_after_seconds"] = result.pop("retryAfterSeconds")
    if isinstance(result, dict):
        result.setdefault("channel", channel)
        result.setdefault("workspace_id", workspace_id)
    return result


def subscriptions_for(workstream_id: str = "") -> tuple:
    """The subscribed channels of the resolved workstream.

    Args:
        workstream_id: An explicit workstream, else the token's.

    Returns:
        ``(workstream_id, [(workspace_id, channel), ...])``; an empty list
        when no workstream resolves or it subscribes to nothing.
    """
    target = origin_workstream_id(workstream_id)
    if not target:
        return "", []
    ws = server._find_workstream(target)
    workspace = _workspace_of(ws)
    if not ws or not workspace:
        return target, []
    raw = ws.get("subscribedChannels") or []
    if isinstance(raw, str):
        raw = parse_channel_list(raw, allow_slack_suffix=True) or []
    return target, [(workspace, name) for name in channel_names(raw)]


def mark_channel_origin(memories: list) -> list:
    """Add ``origin_repo_url``/``origin_branch`` to channel memories.

    A channel memory has no repository or branch of its own; its origin
    workstream supplies them. Branch memories get ``channel: None``.
    """
    cache: dict = {}
    for m in memories:
        if not m.get("channel"):
            m.setdefault("channel", None)
            continue
        origin = m.get("origin_workstream_id")
        if origin and origin not in cache:
            cache[origin] = server._find_workstream(origin) or {}
        ws = cache.get(origin) or {}
        m["origin_repo_url"] = ws.get("repoUrl")
        m["origin_branch"] = ws.get("defaultBranch")
    return memories


def subscription_target(workstream_id: str, repo_url: str = "", branch: str = "") -> str:
    """The workstream whose subscriptions a branch-scoped read should join.

    An explicit workstream wins. The token's workstream is used only when
    the caller did not name a repository or branch of its own, so a read of
    some other branch never picks up the reader's subscriptions.
    """
    if workstream_id:
        return workstream_id
    if repo_url or branch:
        return ""
    return server._get_token_workstream_id() or ""


def subscribed_channel_memories(client, workstream_id: str, namespace: Optional[str],
                                limit: int) -> list:
    """The newest memories of the channels a workstream subscribes to.

    Rows the workstream itself wrote are excluded: they are its own
    memories, already visible through its branch. Each row is marked with
    its channel and its origin repository and branch.

    Args:
        client: The ar-memory client.
        workstream_id: The subscribing workstream; empty yields nothing.
        namespace: The namespace to read, or ``None`` for every one.
        limit: Maximum rows.

    Returns:
        The rows, newest first; empty when there are no subscriptions or
        ar-memory cannot be reached.
    """
    if not workstream_id or limit <= 0:
        return []
    target, channels = subscriptions_for(workstream_id)
    if not channels:
        return []
    try:
        rows = client.search_by_channels(
            channels, namespace=namespace, limit=limit,
            exclude_origin_workstream_id=target)
    except ConnectionError:
        return []
    return mark_channel_origin(rows)


def interleave_by_recency(own: list, channel_rows: list, limit: int) -> list:
    """Merge channel memories into a branch's memories by creation time.

    Channel memories take at most half of ``limit``, so a busy channel never
    crowds out the branch's own narrative; own memories keep every slot
    they had.
    """
    budget = max(limit // 2, 0)
    combined = list(own) + list(channel_rows[:budget])
    combined.sort(key=lambda m: m.get("created_at") or "", reverse=True)
    return combined


def log_returned(tool: str, memories: list) -> None:
    """Log the ids a read returned and which of them came from a channel.

    The memory QA round measures channel recall from these lines: each
    returned id is listed once, with the channel it came from or ``-``.
    """
    pairs = ",".join(f"{m.get('id')}:{m.get('channel') or '-'}" for m in memories)
    server.audit_log.info("memory_returned tool=%s workstream=%s count=%d ids=%s", tool,
                          server._get_token_workstream_id() or "", len(memories), pairs)


def _channel_memory_stats(client, workspace_id: str, channel: str) -> tuple:
    """Total memory count and latest write of a channel, from ar-memory."""
    stats = client.namespace_stats(workspace_id=workspace_id, channel=channel)
    count = sum(s.get("count", 0) for s in stats)
    latest = max((s.get("latest_created_at") or "" for s in stats), default="") or None
    return count, latest


@mcp.tool()
def channel_list(workspace_id: str = "") -> dict:
    """List the FlowTree memory channels of the caller's workspace.

    A FlowTree memory channel, not a Slack channel: a named place inside a
    workspace where any agent can store memories and send messages, and that
    workstreams can subscribe to. Each channel is reported with its
    description, creation time, archived flag, memory count, latest write
    and subscriber count.

    Args:
        workspace_id: Only for an unscoped (operator) token: the workspace
            to list. A workspace-scoped caller lists its own workspace and
            passes nothing.

    Returns:
        dict with ``ok``, ``workspace_id`` and ``channels`` (a list of
        ``{name, description, created_at, created_by_workstream, archived,
        memory_count, latest_write, subscriber_count}``), or ``ok=False``
        with ``error``.
    """
    server._require_scope("memory-read")
    err = server._check_short_strings(workspace_id=workspace_id)
    if err:
        return err
    server._audit("channel_list", workspace_id=workspace_id)
    workspace, err = resolve_workspace(workspace_id=workspace_id)
    if err:
        return err
    result = server._controller_get(f"/api/channels?{urlencode({'workspaceId': workspace})}")
    if not isinstance(result, dict) or result.get("ok") is False or "channels" not in result:
        detail = result.get("error") if isinstance(result, dict) else result
        return {"ok": False, "error": f"Channel registry lookup failed: {detail}"}
    client = server._get_memory_client()
    channels = []
    for record in result["channels"]:
        name = record.get("name")
        count, latest = (None, None)
        if client is not None:
            try:
                count, latest = _channel_memory_stats(client, workspace, name)
            except ConnectionError:
                pass
        channels.append({
            "name": name,
            "description": record.get("description"),
            "created_at": record.get("createdAt"),
            "created_by_workstream": record.get("createdByWorkstream"),
            "archived": bool(record.get("archived")),
            "memory_count": count,
            "latest_write": latest,
            "subscriber_count": record.get("subscriberCount", 0),
        })
    return {"ok": True, "workspace_id": workspace, "channels": channels,
            "count": len(channels)}


@mcp.tool()
def channel_update(
    name: str,
    description: str = "",
    archived: str = "",
    workspace_id: str = "",
) -> dict:
    """Update a FlowTree memory channel's description or archived flag.

    An operator tool. A FlowTree memory channel, not a Slack channel. An
    archived channel stays readable and refuses new memories and messages.
    Renaming is not offered: archive the channel and use a new name.

    Args:
        name: The channel name.
        description: New description; empty leaves it unchanged.
        archived: ``"true"`` or ``"false"``; empty leaves it unchanged.
        workspace_id: The channel's workspace. Required for an unscoped
            token; a scoped caller acts in its own workspace.

    Returns:
        dict with ``ok`` and the updated ``channel`` record, or ``ok=False``
        with ``error``.
    """
    server._require_scope("write")
    server._require_person("channel_update", "archiving or describing a channel is "
                           "an operator decision; ask in send_message instead")
    err = server._check_short_strings(name=name, archived=archived, workspace_id=workspace_id)
    if err:
        return err
    server._audit("channel_update", name=name, archived=archived)
    try:
        channel = normalize_channel_name(name)
    except ValueError as exc:
        return {"ok": False, "error": str(exc)}
    if archived not in ("", "true", "false"):
        return {"ok": False, "error": "archived must be 'true', 'false' or empty"}
    workspace, err = resolve_workspace(workspace_id=workspace_id)
    if err:
        return err
    body: dict = {}
    if description:
        body["description"] = description
    if archived:
        body["archived"] = archived == "true"
    if not body:
        return {"ok": False, "error": "nothing to update: give description or archived"}
    result = server._controller_post(channel_path(workspace, channel), body)
    if not isinstance(result, dict) or result.get("ok") is False:
        detail = result.get("error") if isinstance(result, dict) else result
        return {"ok": False, "error": f"Channel update failed: {detail}"}
    return {"ok": True, "channel": result.get("channel", result)}
