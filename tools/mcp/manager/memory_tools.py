"""
Memory and documentation tools for the AR Manager MCP server.

``consult`` lives here rather than in a module of its own because it
answers from the same two sources ``memory_recall`` does — the
documentation corpus and the stored notes — and shares their degradation
contract.

Split out of ``server.py`` for length. The tools are unchanged; only their
address is. See ``tracker_tools`` for the conventions this module follows —
the ``_tools`` suffix that makes it visible to tool discovery, and reaching
anything defined in ``server`` through the module rather than by import, so
the suite's patches still apply. Helpers and constants stay in ``server.py``.
"""

import logging
from typing import Optional

import channel_tools
import consult_engine
import repo_config
import server
from consult_conversations import (
    ConversationError, ConversationStore, caller_identity,
)
from inference_diagnosis import (
    UNREACHABLE, not_configured_cause, not_configured_diagnosis,
)
from memory_text import prefers_reformulated, present, projected
from server import mcp

# Live consult conversations. In-process: a restart ends them, which the
# conversation contract states (an unknown id is reported as expired).
_conversations = ConversationStore()


@mcp.tool()
def memory_recall(
    query: str,
    namespace: str = "default",
    limit: int = 5,
    repo_url: str = "",
    branch: str = "",
    workstream_id: str = "",
    include_messages: bool = False,
    scope: str = "repo",
    reformulated: bool = False,
    channel: str = "",
    include_subscriptions: bool = True,
) -> dict:
    """Search agent memories with optional LLM synthesis.

    Retrieves semantically similar memories from the ar-memory server.
    If an LLM backend is available, provides a synthesized summary.
    Can resolve repo_url/branch from workstream_id if provided.

    Memory text is returned as its author wrote it. Memories stored through
    the Consultant's ``remember`` tool also carry a rewritten version
    ("reformulation"), a beta feature whose quality is still under
    development; ask for it with ``reformulated`` when evaluating the
    rewrite itself.

    By default, results are scoped to the current repository to avoid
    returning unrelated memories from other projects.

    Args:
        query: Natural language search query.
        namespace: Memory namespace to search.
        limit: Maximum number of memories to retrieve.
        repo_url: Optional repository URL filter.
        branch: Optional branch name filter.
        workstream_id: Optional workstream to resolve repo/branch from.
        include_messages: If true, also search the "messages" namespace
            and merge results. Defaults to false.
        scope: Search scope — ``repo`` (default) searches the current
            repository across all branches; ``branch`` narrows to the
            current branch within the repo; ``all`` searches all repos.
        reformulated: When true, return the Consultant's rewrite of each
            memory instead of the original text, with the original included
            alongside it for comparison. Beta — off by default.
        channel: Search only this FlowTree memory channel (not a Slack
            channel) of the caller's workspace, instead of a repository.
        include_subscriptions: When the resolved workstream subscribes to
            channels, merge their memories into a ``repo`` or ``branch``
            scope search, ranked by distance with the workstream's own
            memories. Channel memories the workstream itself wrote are
            left out. Defaults to true.

    Returns:
        Dictionary with memories and optional summary. Each memory carries
        ``text_source`` recording which version of the text is shown, and
        ``channel`` (``null`` for a branch memory; a channel memory adds its
        ``origin_repo_url`` and ``origin_branch``). ``recall_truncated`` is
        set when a subscription search ran out of candidates before
        ``limit``. When a documentation corpus is available the summary is
        grounded in it too, and ``doc_references`` lists the documents
        consulted.
    """
    server._require_scope("memory-read")
    err = server._check_short_strings(
        query=query, namespace=namespace, repo_url=repo_url,
        branch=branch, workstream_id=workstream_id, channel=channel,
    )
    if err:
        return err
    server._audit("memory_recall", query=query, namespace=namespace, scope=scope)

    client = server._get_memory_client()
    if client is None:
        return {
            "ok": False,
            "error": "ar-memory server unavailable",
            "next_steps": [
                "Start ar-memory: python tools/mcp/memory/server.py --http-only",
                "Or set AR_MEMORY_URL to point to a running instance",
            ],
        }

    recall_truncated = False
    if channel:
        try:
            name = channel_tools.normalize_channel_name(channel)
        except ValueError as exc:
            return {"ok": False, "error": str(exc)}
        workspace, err = channel_tools.resolve_workspace(workstream_id=workstream_id)
        if err:
            return err
        effective_repo, effective_branch = "", ""
        try:
            memories = client.search(
                query=query, namespace=namespace, limit=limit,
                channels=[(workspace, name)], channels_only=True,
            )
        except ConnectionError as e:
            return {"ok": False, "error": f"Memory search failed: {e}"}
    else:
        effective_repo, effective_branch, err = server._resolve_scope_context(
            scope=scope, repo_url=repo_url, branch=branch,
            workstream_id=workstream_id,
        )
        if err:
            return err
        subscriber, channels = ("", [])
        target = channel_tools.subscription_target(workstream_id, repo_url, branch)
        if include_subscriptions and scope in ("repo", "branch") and target:
            subscriber, channels = channel_tools.subscriptions_for(target)
        try:
            if channels:
                found = client.search_detailed(
                    query=query, namespace=namespace, limit=limit,
                    repo_url=effective_repo or None,
                    branch=effective_branch or None,
                    channels=channels, exclude_origin_workstream_id=subscriber,
                )
                memories = found["results"]
                recall_truncated = found["recall_truncated"]
            else:
                memories = client.search(
                    query=query,
                    namespace=namespace,
                    limit=limit,
                    repo_url=effective_repo or None,
                    branch=effective_branch or None,
                )
        except ConnectionError as e:
            return {"ok": False, "error": f"Memory search failed: {e}"}

    # Messages are a non-semantic namespace: retrieved by branch/recency, not
    # embedded in the FAISS index (see MemoryStore NON_SEMANTIC_NAMESPACES).
    # When both repo and branch are known, merge the most recent messages in
    # by recency. They are appended after the semantic results and capped, so
    # they never displace a primary (semantically ranked) hit. Messages are
    # most completely retrieved via workstream_context.
    if (include_messages and namespace != "messages" and not channel
            and effective_repo and effective_branch):
        try:
            msg_memories = client.search_by_branch(
                repo_url=effective_repo,
                branch=effective_branch,
                namespace="messages",
                limit=limit,
            )
            if msg_memories:
                memories = (memories + msg_memories)[:limit]
        except ConnectionError:
            pass  # Non-critical: proceed without messages

    if not memories:
        return {
            "ok": True,
            "summary": f"No memories found for '{query}' in namespace '{namespace}'.",
            "memories": [],
        }

    channel_tools.mark_channel_origin(memories)
    memories, notice = present(
        memories,
        reformulated=reformulated or repo_config.repo_setting(
            effective_repo, "preferReformulatedOnRead", prefers_reformulated(),
        ),
    )
    channel_tools.log_returned("memory_recall", memories)

    # Ground the summary in documentation as well as memories, so a memory
    # that has gone stale against the current docs can be spotted. Both the
    # corpus and the model are optional: either being absent costs part of
    # the summary, never the memories.
    from consult_evidence import EvidenceList, TIER_UNTIERED

    evidence = EvidenceList(consult_engine.corpus_identity(
        consult_engine.snapshot_index()))
    evidence.show_empty_documentation = False
    doc_refs = []
    docs = server._get_docs()
    if docs is not None:
        try:
            doc_retrieval = docs.get_context_for_query(query)
            for r in doc_retrieval.get("markdown_results", []):
                evidence.add_doc(r)
            doc_refs = sorted({
                r["file"] for r in doc_retrieval.get("markdown_results", [])
            })
            doc_refs.extend(doc_retrieval.get("html_refs", []))
        except OSError as e:
            logging.getLogger("ar-manager").warning(
                "Documentation retrieval failed for %r: %s", query, e)
    for m in memories:
        evidence.add_note(m, TIER_UNTIERED)

    # Attempt LLM synthesis. The memories are the substance of the response
    # and are returned either way; synthesis is a convenience over them.
    summary = None
    degraded_reason = None
    degraded_cause = None
    degraded_instruction = None
    llm = server._get_llm()
    if llm is None:
        degraded_reason = "no inference backend could be constructed"
        # No backend object exists to build a cause, so supply the structured
        # not-configured cause directly — the degraded recall then carries the
        # same classification/endpoint/hint fields every other degraded path
        # does, as the README promises.
        degraded_cause = not_configured_cause(degraded_reason)
    else:
        try:
            from inference import SYSTEM_PROMPT, build_consult_prompt

            # The same evidence layout consult uses, with a summary task in
            # place of the answering instructions. Note scores are L2
            # distances (lower is closer), and the layout labels them so.
            prompt = build_consult_prompt(
                f"Summarize what is known about: \"{query}\"", evidence,
                instructions=(
                    "## Task\n\nSummarize the retrieved notes. Highlight key "
                    "findings and any decisions or progress notes, citing "
                    "items by ID. Where the documentation above contradicts "
                    "a note, say so — a note can be stale. Be concise (2-4 "
                    "sentences)."))
            # synthesize() reports an unreachable model as a value rather
            # than raising, and re-probes health so a recovered backend is
            # picked up without restarting this server.
            synthesis = llm.synthesize(prompt, system=SYSTEM_PROMPT)
            if synthesis.degraded:
                degraded_reason = synthesis.reason
                degraded_cause = synthesis.cause
                degraded_instruction = synthesis.agent_instruction
            else:
                body, _, _, _, _ = consult_engine.parse_trailer(synthesis.text)
                summary = evidence.expand(body) or None
        except Exception as e:
            # Backend failures arrive as a degraded Synthesis, so this is an
            # unexpected error; log its traceback and still classify the result.
            logging.getLogger("ar-manager").exception(
                "Memory recall synthesis raised for %r", query)
            degraded_reason = f"LLM synthesis failed: {e}"
            degraded_cause = llm.failure_cause(UNREACHABLE, None, degraded_reason)

    result = {
        "ok": True,
        "memories": [
            projected(m, (
                "id", "content", "score", "tags", "created_at",
                "repo_url", "branch", "channel", "origin_workstream_id",
                "origin_repo_url", "origin_branch",
            ))
            for m in memories
        ],
        "count": len(memories),
        "next_steps": [
            "Use workstream_context for a full branch history",
            "Use memory_store to add new memories",
        ],
    }

    if doc_refs:
        result["doc_references"] = doc_refs
    if recall_truncated:
        result["recall_truncated"] = True

    if summary:
        result["summary"] = summary
    elif degraded_reason:
        result["degraded"] = True
        result["note"] = (
            f"No summary was synthesized ({degraded_reason}). The memories "
            "field is complete and unaffected — memory retrieval does not "
            "depend on the inference backend."
        )
        # Carry the structured cause and the explicit agent instruction so the
        # backend failure is diagnosable and is reported to the person, not
        # silently passed over. inference_health gives the same diagnosis on
        # demand.
        if degraded_cause:
            result["cause"] = degraded_cause
        result["agent_action_required"] = degraded_instruction or (
            "Tell the person you are working for that memory synthesis is "
            f"unavailable right now: {degraded_reason}.")
    if notice:
        result["notice"] = notice

    return result

@mcp.tool()
def memory_store(
    content: str,
    workstream_id: str = "",
    repo_url: str = "",
    branch: str = "",
    namespace: str = "default",
    tags: Optional[list[str]] = None,
    source: Optional[str] = None,
    reformulate: Optional[bool] = None,
    channel: str = "",
) -> dict:
    """Store a memory from an external client.

    Either ``workstream_id`` or (``repo_url`` + ``branch``) is required to
    identify the branch context for the memory.  When neither is supplied,
    the workstream bound to the in-flight request's HMAC temp token is
    used — so a job-scoped agent call with only ``content`` succeeds and
    stores the memory against the job's workstream branch automatically.

    When reformulation is enabled the note is rewritten to match project
    terminology before storage, and **both** versions are kept: the rewrite
    is what gets embedded and ranked, the text you wrote is preserved
    alongside it and is what retrieval returns by default.

    Reformulation never costs you the memory. If no inference backend is
    reachable, your text is stored unreformulated and the response says so.

    Args:
        content: The text content to store.
        workstream_id: Resolves to repo_url/branch via workstream config.
        repo_url: Repository URL.
        branch: Branch name.
        namespace: Logical grouping.
        tags: Optional tags for categorization.
        source: Optional source identifier.
        reformulate: Whether to rewrite the note before storing. Defaults to
            the repository's ``reformulateOnStore`` setting.
        channel: A FlowTree memory channel (not a Slack channel) of the
            caller's workspace. When set, the memory goes to that channel
            instead of a branch; ``workstream_id`` then only identifies the
            writer, and an explicit ``repo_url``/``branch`` is rejected as
            ambiguous. An unknown, well-formed name creates the channel.
            Store twice to put a note in both a branch and a channel.

    Returns:
        Dictionary with the created entry. ``reformulated_stored`` reports
        whether a rewrite was actually stored. A channel store adds
        ``channel``, ``workspace_id`` and ``channel_created`` (true when
        this write created the channel — check it to catch a typo).
    """
    server._require_scope("memory-write")
    err = server._check_length(content, "content", server.MAX_PROMPT_LEN)
    if err:
        return err
    err = server._check_short_strings(
        workstream_id=workstream_id, repo_url=repo_url,
        branch=branch, namespace=namespace,
    )
    if err:
        return err
    server._audit("memory_store", namespace=namespace, content_len=len(content),
                  channel=channel)

    if channel:
        destination, origin_repo, err = _channel_destination(
            channel, workstream_id, repo_url, branch)
        if err:
            return err
        return _store_memory(content, namespace, tags, source, reformulate,
                             destination, origin_repo)

    effective_repo, effective_branch, err = server._resolve_branch_context(
        workstream_id=workstream_id, repo_url=repo_url, branch=branch,
    )
    if err:
        return err

    # Archived workstreams are read-only: their memories stay readable but the
    # record is frozen. A memory keyed to an archived round's branch becomes
    # part of what workstream_context and memory_recall return for it, so
    # appending one mutates the frozen record — the same category of write the
    # send_message guard refuses on the conversation history. Resolving an
    # archived workstream's ownership now succeeds, so this explicit refusal is
    # what keeps new memories off an archived round.
    #
    # The memory lands on (effective_repo, effective_branch) as resolved by
    # _resolve_branch_context above — never on the raw arguments. Its precedence
    # is explicit repo_url + branch first, then workstream_id (whose repoUrl
    # supplies the repo while an explicit branch argument is kept as an
    # override), then the in-flight request's HMAC temp token. So this guard
    # resolves the archived target from those effective values, which is the
    # round that is actually written in every addressing form: resolving from
    # the raw workstream_id instead would miss a caller passing a live
    # workstream_id alongside an archived branch override (no repo_url) — the
    # branch override wins in _resolve_branch_context and gets the memory while
    # the live id would pass a guard keyed on the id. memory_store requires a
    # branch (require_branch defaults to True), so both effective values are
    # non-empty once the error check above has passed.
    #
    # A temp token can briefly outlive the job that minted it, so the
    # token-fallback round (reached through effective_* here) is guarded too
    # rather than trusted to never name an archived round. Unarchive it first
    # to record against it.
    archived_err = server._archived_branch_error(
        "store a memory", effective_repo, effective_branch)
    if archived_err:
        return archived_err

    origin = channel_tools.origin_fields(workstream_id)
    writer = server._find_workstream(origin["origin_workstream_id"]) \
        if origin["origin_workstream_id"] else None
    destination = {"repo_url": effective_repo, "branch": effective_branch,
                   "workspace_id": channel_tools._workspace_of(writer), **origin}
    return _store_memory(content, namespace, tags, source, reformulate,
                         destination, effective_repo)


def _channel_destination(channel: str, workstream_id: str, repo_url: str,
                         branch: str) -> tuple:
    """Resolve a channel write: its workspace, its registry entry, its origin.

    Returns:
        ``(destination, origin_repo, error_dict_or_None)``. ``destination``
        holds the store keywords plus ``channel_created`` (popped before the
        store); ``origin_repo`` is the writer's repository, whose
        ``reformulateOnStore`` setting applies.
    """
    if repo_url or branch:
        return None, "", {
            "ok": False,
            "error": "A memory has one destination: pass channel, or "
                     "repo_url/branch, not both. Store twice to keep a note "
                     "in both places.",
        }
    try:
        name = channel_tools.normalize_channel_name(channel)
    except ValueError as exc:
        return None, "", {"ok": False, "error": str(exc)}
    workspace, err = channel_tools.resolve_workspace(workstream_id=workstream_id)
    if err:
        return None, "", err
    registry = channel_tools.use_channel(workspace, name, workstream_id)
    if not isinstance(registry, dict) or registry.get("ok") is False:
        detail = registry.get("error") if isinstance(registry, dict) else registry
        return None, "", {"ok": False, "error": f"Channel registry refused the write: {detail}"}
    if registry.get("archived"):
        return None, "", {
            "ok": False,
            "error": f"Channel '{name}' is archived: it stays readable but "
                     "refuses new memories.",
        }
    origin = channel_tools.origin_fields(workstream_id)
    writer = server._find_workstream(origin["origin_workstream_id"]) \
        if origin["origin_workstream_id"] else None
    destination = {"workspace_id": workspace, "channel": name,
                   "channel_created": bool(registry.get("created")), **origin}
    return destination, (writer or {}).get("repoUrl", ""), None


def _store_memory(content: str, namespace: str, tags, source, reformulate,
                  destination: dict, origin_repo: str) -> dict:
    """Reformulate (when asked) and store one memory at ``destination``.

    Args:
        content: The note as its author wrote it.
        namespace: Logical grouping.
        tags: Optional tags.
        source: Optional source identifier.
        reformulate: Explicit reformulation choice, or ``None`` for the
            origin repository's ``reformulateOnStore`` setting.
        destination: Keywords for the memory client's ``store``: a branch
            or a channel, plus the origin fields. ``channel_created`` is
            reported, not stored.
        origin_repo: The writer's repository.

    Returns:
        The tool response for ``memory_store``.
    """
    destination = dict(destination)
    channel_created = destination.pop("channel_created", None)
    effective_repo = origin_repo

    client = server._get_memory_client()
    if client is None:
        return {
            "ok": False,
            "error": "ar-memory server unavailable",
            "next_steps": [
                "Start ar-memory: python tools/mcp/memory/server.py --http-only",
            ],
        }

    want_reformulation = (
        reformulate if reformulate is not None
        else repo_config.repo_setting(effective_repo, "reformulateOnStore")
    )

    rewrite = None
    degraded_reason = None
    degraded_cause = None
    degraded_instruction = None
    if want_reformulation:
        llm = server._get_llm()
        if llm is None:
            degraded_reason = "no inference backend could be constructed"
            degraded_cause = not_configured_cause(degraded_reason)
        else:
            synthesis = llm.reformulate(content)
            if synthesis.degraded:
                degraded_reason = synthesis.reason
                degraded_cause = synthesis.cause
                degraded_instruction = synthesis.agent_instruction
            else:
                rewrite = synthesis.text

    try:
        if rewrite:
            entry = client.store_dual(
                original=content,
                reformulated=rewrite,
                namespace=namespace,
                tags=tags,
                source=source,
                **destination,
            )
        else:
            # Storing the author's own words is always safe. The refusal the
            # Consultant used to apply here was guarding against writing a
            # backend-down passthrough dump into the corpus — model output,
            # not author text — and MemoryStore.is_passthrough_dump rejects
            # that shape at the store regardless.
            entry = client.store(
                content=content,
                namespace=namespace,
                tags=tags,
                source=source,
                **destination,
            )
    except ConnectionError as e:
        return {"ok": False, "error": f"Memory store failed: {e}"}

    if not isinstance(entry, dict) or entry.get("ok") is False or "error" in entry:
        detail = entry.get("error") if isinstance(entry, dict) else entry
        return {"ok": False, "error": f"Memory store failed: {detail}"}

    entry["ok"] = True
    entry["reformulated_stored"] = rewrite is not None
    if destination.get("channel"):
        entry["channel"] = destination["channel"]
        entry["workspace_id"] = destination["workspace_id"]
        entry["channel_created"] = bool(channel_created)
    if want_reformulation and degraded_reason:
        entry["degraded"] = True
        entry["note"] = (
            f"Stored your original text unreformulated ({degraded_reason}). "
            "The memory is saved and searchable; only the rewrite is missing."
        )
        # Same structured cause and agent instruction as the read tools, so a
        # persistent backend outage is diagnosable from any tool that touches
        # inference and is reported to the person rather than passed over.
        if degraded_cause:
            entry["cause"] = degraded_cause
        entry["agent_action_required"] = degraded_instruction or (
            "Tell the person you are working for that memory reformulation "
            f"is unavailable right now: {degraded_reason}.")
    entry["next_steps"] = [
        "Use memory_recall to search for this and other memories",
        "Use workstream_context to see all memories for this branch",
    ]
    return entry

@mcp.tool()
def memory_namespaces(
    repo_url: str = "",
    branch: str = "",
    workstream_id: str = "",
    scope: str = "repo",
    channel: str = "",
) -> dict:
    """List every memory namespace with its entry count and latest-write time.

    Use this to discover where memories live and when each namespace was last
    written — for example to find which namespace a recent hand-off note landed
    in, without guessing namespace names and issuing a separate ``memory_recall``
    for each. Namespaces are ordered most-recently-written first, so the
    freshest activity is at the top.

    Args:
        repo_url: Optional repository URL filter.
        branch: Optional branch name filter.
        workstream_id: Optional workstream to resolve repo/branch from.
        scope: Which memories to count — ``repo`` (default) covers the
            current repository across all branches; ``branch`` narrows to
            one branch of it; ``all`` counts every repository in the store.
        channel: Count the namespaces of this FlowTree memory channel (not
            a Slack channel) of the caller's workspace instead.

    Returns:
        Dictionary with ``namespaces`` (a list of
        ``{namespace, count, latest_created_at, latest_id}`` dicts, newest
        first) and ``count`` (the number of namespaces).
    """
    server._require_scope("memory-read")
    err = server._check_short_strings(
        repo_url=repo_url, branch=branch, workstream_id=workstream_id,
    )
    if err:
        return err
    server._audit("memory_namespaces", scope=scope, branch=branch)

    client = server._get_memory_client()
    if client is None:
        return {
            "ok": False,
            "error": "ar-memory server unavailable",
            "next_steps": [
                "Start ar-memory: python tools/mcp/memory/server.py --http-only",
                "Or set AR_MEMORY_URL to point to a running instance",
            ],
        }

    if channel:
        try:
            name = channel_tools.normalize_channel_name(channel)
        except ValueError as exc:
            return {"ok": False, "error": str(exc)}
        workspace, err = channel_tools.resolve_workspace(workstream_id=workstream_id)
        if err:
            return err
        stat_filter = {"workspace_id": workspace, "channel": name}
    else:
        effective_repo, effective_branch, err = server._resolve_scope_context(
            scope=scope, repo_url=repo_url, branch=branch,
            workstream_id=workstream_id,
        )
        if err:
            return err
        stat_filter = {"repo_url": effective_repo or None,
                       "branch": effective_branch or None}

    try:
        stats = client.namespace_stats(**stat_filter)
    except ConnectionError as e:
        return {"ok": False, "error": f"Namespace lookup failed: {e}"}

    return {
        "ok": True,
        "namespaces": stats,
        "count": len(stats),
        "next_steps": [
            "Use memory_recall with a namespace from this list to read it",
            "Use workstream_context for the full narrative of a branch",
        ],
    }

@mcp.tool()
def inference_health() -> dict:
    """Report the health of the inference backend behind consult/memory_recall.

    ``consult`` and ``memory_recall`` return their retrieval results even when
    the model that would synthesize an answer is unreachable, flagging the
    result as ``degraded`` with a structured ``cause``. This tool diagnoses that
    condition on demand, without issuing a synthesis request: it names the
    configured backend and why it was selected, probes it now and classifies the
    outcome with the same taxonomy a degraded result carries, and reports when
    synthesis last succeeded in this server process.

    It is the read-only sibling of ``controller_health`` for the inference
    dependency. It contacts no GitHub or controller resource and never returns a
    credential or a secret-bearing URL.

    Returns:
        Dictionary with ``ok=True`` and: ``backend`` (the selected backend's
        name), ``backend_selection`` (why it is the one in use — an explicit
        ``AR_CONSULTANT_BACKEND`` value, or which candidate auto-detection
        settled on and which it skipped), ``endpoint`` (the ``scheme://host`` it
        contacts, never a path or token), ``available`` (the probe result),
        ``classification`` (a failure class when unavailable, else ``null``),
        ``http_status`` and ``detail`` (the provider's status and message when
        there was one), ``operator_hint`` (what an operator should check),
        ``last_synthesis_success`` (ISO-8601 UTC time of the last success in
        this process, or ``null``), and — for auto-detection — a ``candidates``
        list giving each backend's own probe. ``ok=False`` when no backend could
        be constructed, in which case the same structured fields are still
        present with a ``not_configured`` classification.
    """
    server._require_scope("read")
    server._audit("inference_health")

    llm = server._get_llm()
    if llm is None:
        # No backend object exists to probe, but that is the exact condition the
        # health tool is meant to diagnose. Report the same structured fields a
        # live probe returns, classified not_configured, so a caller is not left
        # with only a bare error. ok=False still signals that construction
        # failed.
        diagnosis = not_configured_diagnosis()
        return {
            "ok": False,
            "error": "No inference backend could be constructed.",
            "backend": diagnosis["backend"],
            "backend_selection": diagnosis["selection"],
            "endpoint": diagnosis["endpoint"],
            "available": diagnosis["available"],
            "classification": diagnosis["classification"],
            "http_status": diagnosis["http_status"],
            "detail": diagnosis["detail"],
            "operator_hint": diagnosis["operator_hint"],
            "last_synthesis_success": None,
            "next_steps": [
                "Confirm the inference dependencies are importable in this image",
                "Set AR_CONSULTANT_BACKEND or start a local model "
                "(see tools/mcp/manager/README.md#inference-backends)",
            ],
        }

    probe = llm.probe_diagnosis()
    result = {
        "ok": True,
        "backend": probe.get("backend"),
        "backend_selection": probe.get("selection"),
        "endpoint": probe.get("endpoint"),
        "available": probe.get("available"),
        "classification": probe.get("classification"),
        "http_status": probe.get("http_status"),
        "detail": probe.get("detail"),
        "operator_hint": probe.get("operator_hint"),
        "last_synthesis_success": llm.last_success_at,
    }
    if "candidates" in probe:
        result["candidates"] = probe["candidates"]
    return result

@mcp.tool()
def consult(
    question: str,
    context: str = "",
    keywords: Optional[list[str]] = None,
    repo_url: str = "",
    branch: str = "",
    workstream_id: str = "",
    conversation_id: str = "",
    include_subscriptions: bool = True,
) -> dict:
    """Ask a question about the codebase, answered from cited evidence.

    Searches the documentation corpus, the snapshot index of the source tree
    and notes from prior sessions, and returns an answer that cites each
    claim by evidence ID. The corpus ships inside this server, so this works
    from any repository rather than only from a checkout.

    Every evidence item carries a tier: ``M`` (a curated concept-map entry —
    the type that already represents a concept you are touching, and how it is
    meant to be extended; presented first, ahead of document fragments), ``A``
    (documentation or index fact, present fact for the snapshot), ``B`` (current
    note — may answer what the
    documentation lacks, and the answer then says so), ``B'`` (true only on
    its own unmerged branch), ``C``/``C✗`` (historical or stale note — history
    only). Citations such as ``[D1: path:start-end]`` name the range the model
    actually saw. A sentence the citation verifier cannot match to the
    evidence it cites — or an uncited specific found in no evidence at all —
    is marked ``[unsupported]`` and listed in ``citation_warnings``; treat it
    as unverified.

    A missing inference backend costs the synthesized answer and nothing else:
    ``sources``, ``evidence``, ``html_refs`` and ``related_memories`` are the
    search results themselves and are returned either way. Read them directly
    when ``degraded`` is set.

    Args:
        question: The question to ask.
        context: Optional extra context — a code snippet, an error message.
        keywords: Optional search terms, used instead of extracting them from
            the question. Multi-word phrases work far better than individual
            common words: ["Features mixin", "CollectionFeatures"] rather than
            ["Features", "mixin", "default", "interface"], which match too
            many documents to narrow anything.
        repo_url: Repository whose notes to draw on. Defaults to the caller's
            workstream context.
        branch: Optional branch filter for those notes.
        workstream_id: Optional workstream to resolve repo/branch from.
        conversation_id: Continue an earlier consult as a follow-up. Empty
            starts a new conversation. Follow-ups keep the evidence IDs of
            earlier turns. Every caller can hold conversations: one is bound
            to the token that started it (a job token's workstream and job,
            a static token's label), and its long random id is the
            capability to continue it — keep it to yourself. An id presented
            by another token, unknown, or idle past its expiry is answered
            ``conversation expired``.
        include_subscriptions: When true (default), notes in the FlowTree
            memory channels the workstream subscribes to are searched too.
            A channel note is tier B inside the recency window and C outside
            it; one written about another repository is not checked against
            this snapshot. The subscribing workstream is ``workstream_id``,
            or the token's when no repository or branch is named.

    Returns:
        Dictionary with ``answer`` (or ``note`` when nothing could be
        synthesized), ``answer_basis`` (documentation, documentation+notes,
        notes or none), ``evidence``, ``citation_warnings``,
        ``uncited_claims``, ``conflicts``, ``corpus`` (snapshot commit and
        build time), ``sources``, ``html_refs`` and ``related_memories``;
        ``history`` when a historical note supplied rationale; ``abstained``,
        ``abstained_with_evidence``, ``nonexistent`` and ``searched`` on an
        abstention; ``conversation_id`` and ``turn`` on every call.
    """
    server._require_scope("memory-read")
    err = server._check_length(question, "question", server.MAX_PROMPT_LEN)
    if err:
        return err
    # context is concatenated into the prompt alongside the question, so it
    # carries the same bound; an unbounded snippet would push the retrieved
    # documentation out of the model's window rather than fail outright.
    err = server._check_length(context, "context", server.MAX_PROMPT_LEN)
    if err:
        return err
    err = server._check_short_strings(
        repo_url=repo_url, branch=branch, workstream_id=workstream_id,
        conversation_id=conversation_id,
    )
    if err:
        return err
    server._audit("consult", question=question)

    docs = server._get_docs()
    if docs is None:
        return {
            "ok": False,
            "error": "No documentation corpus is available to this server.",
            "next_steps": [
                "Confirm AR_DOCS_DIR points at the corpus baked into the image",
                "Use memory_recall if you only need prior notes",
            ],
        }

    # Prior notes are scoped to the caller's repository. A scope that cannot
    # be resolved stops note retrieval altogether (reported as degraded)
    # rather than searching with whatever filters remain, which would reach
    # notes outside the requested repository.
    effective_repo, effective_branch, scope_err = server._resolve_scope_context(
        scope="repo", repo_url=repo_url, branch=branch,
        workstream_id=workstream_id,
    )
    caller = consult_engine.resolve_caller(repo_url, branch, workstream_id)
    subscriptions = ("", [])
    subscriber = channel_tools.subscription_target(workstream_id, repo_url, branch)
    if include_subscriptions and subscriber:
        subscriptions = channel_tools.subscriptions_for(subscriber)

    # Every caller now takes a slot in the shared conversation LRU, so a busy
    # static-token client's one-shot calls can evict a job's conversation
    # within its idle window. A per-owner cap is deferred (tracker bc4600a3).
    owner = caller_identity(server._get_token_workstream_id() or "",
                            server._get_token_job_id() or "",
                            server._get_token_label())
    try:
        with _conversations.turn(conversation_id, owner,
                                 effective_repo, effective_branch) as conv:
            return consult_engine.ConsultTurn(
                question, context, keywords, effective_repo, effective_branch,
                scope_err is not None, caller, conversation=conv,
                subscriptions=subscriptions,
            ).run(docs, server._get_memory_client(), server._get_llm())
    except ConversationError as e:
        return e.response
