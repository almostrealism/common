"""
Job syndication for the AR Manager MCP server.

After a job on a syndicating workstream ends, the controller calls
``job_syndicate``. The consult model answers one fixed question about the
job ("what just happened?") from a bounded list of the job's own facts, the
answer is checked by the citation verifier, and what survives is stored as a
memory in each of the workstream's syndication channels.

Only the controller may call the tool. It requires the ``syndicate`` scope,
which a job's temporary token never carries, so a running agent holding its
own token and ``AR_MANAGER_URL`` cannot write ``origin_kind='syndication'``
memories or skip the controller's daily limit and idempotency table. The
arguments are checked rather than trusted: the job must exist on the named
workstream and be terminal, and the destination workspace is the
workstream's own.

A summary can never cause another summary: this tool submits no job, sends
no message and posts nothing to Slack, and its evidence leaves out every
``origin_kind='syndication'`` memory.

Module conventions follow ``tracker_tools`` (the ``_tools`` suffix, helpers
reached through ``server``).
"""

import logging
from urllib.parse import quote

import channel_tools
import server
from consult_evidence import KIND_INDEX, EvidenceItem, EvidenceList
from server import mcp

# Job statuses that are summarised. CANCELLED reaches completion listeners but
# is never summarised; SUBMITTED and STARTED are not terminal.
SYNDICATED_STATUSES = frozenset({"SUCCESS", "FAILED", "DEGRADED", "BLOCKED"})

# The memory namespace every summary is stored in.
SYNDICATION_NAMESPACE = "syndication"

# The origin kind of a summary, the one kind excluded from its own evidence.
SYNDICATION_KIND = "syndication"

# Evidence bounds (characters / counts).
PROMPT_CHARS = 3000
MAX_FILES = 40
MAX_MEMORIES = 10
MEMORY_CHARS = 600
MAX_MESSAGES = 10
MESSAGE_CHARS = 400
EVIDENCE_BUDGET = 12000

# Output cap of the one synthesis per summary.
SUMMARY_MAX_TOKENS = 600

log = logging.getLogger("ar-manager")


def _fact(evidence: EvidenceList, job_id: str, label: str, text: str) -> None:
    """Add one job fact to the evidence list as a citable item."""
    if text:
        evidence.add(EvidenceItem(id="", kind=KIND_INDEX, text=text,
                                  file=f"job:{job_id}", label=label))


def _unavailable(label: str) -> str:
    """The evidence text for a job fact the record does not carry.

    Naming the fact as unavailable keeps the model from reading its absence
    as "no prompt" or "no files changed".
    """
    return f"{label}: not available in the job record"


def build_evidence(job: dict, memories: list, messages: list) -> EvidenceList:
    """Assemble the bounded evidence a summary may cite.

    Args:
        job: The controller's job record (``GET /api/jobs/{jobId}``).
        memories: The job's own memories, newest first, summaries excluded.
        messages: The job's mailbox messages, newest first.

    Returns:
        The evidence list, its text at most about :data:`EVIDENCE_BUDGET`
        characters.
    """
    evidence = EvidenceList()
    evidence.show_empty_documentation = False
    job_id = job.get("jobId", "")
    _fact(evidence, job_id, "description", f"Description: {job.get('description', '')}")
    prompt = job.get("prompt")
    _fact(evidence, job_id, "prompt",
          f"Prompt: {prompt[:PROMPT_CHARS]}" if prompt else _unavailable("Prompt"))
    outcome = [f"Status: {job.get('status')}"]
    for key, name in (("errorMessage", "Error"), ("blockedCategory", "Blocked category"),
                      ("blockedDetail", "Blocked detail"), ("numTurns", "Turns"),
                      ("totalCostUsd", "Cost USD")):
        if job.get(key) not in (None, ""):
            outcome.append(f"{name}: {job.get(key)}")
    _fact(evidence, job_id, "outcome", "; ".join(outcome))
    change = [f"Commit: {job.get('commitHash') or 'none'}"]
    if job.get("diffStat"):
        change.append(f"Diff: {job['diffStat']}")
    if job.get("commitMessage"):
        change.append(f"Commit message: {job['commitMessage'][:MESSAGE_CHARS]}")
    staged = job.get("stagedFiles")
    if isinstance(staged, list):
        shown = staged[:MAX_FILES]
        more = f" (and {len(staged) - len(shown)} more)" if len(staged) > len(shown) else ""
        change.append(f"Staged files ({len(staged)}): {', '.join(shown) or 'none'}{more}")
    else:
        change.append(_unavailable("Staged files"))
    _fact(evidence, job_id, "change", "; ".join(change))
    if job.get("pullRequestUrl"):
        details = "".join(f"; {name}: {job[key]}" for key, name in
                          (("pullRequestTitle", "title"), ("pullRequestState", "state"))
                          if job.get(key))
        _fact(evidence, job_id, "pull-request", f"Pull request: {job['pullRequestUrl']}{details}")
    used = sum(len(item.text) for item in evidence.items())
    for m in memories[:MAX_MEMORIES]:
        text = (m.get("content") or "")[:MEMORY_CHARS]
        if used + len(text) > EVIDENCE_BUDGET:
            break
        used += len(text)
        evidence.add_note(m, tier="B")
    for i, msg in enumerate(messages[:MAX_MESSAGES]):
        text = f"Message from {msg.get('sender', 'agent')}: {(msg.get('text') or '')[:MESSAGE_CHARS]}"
        if used + len(text) > EVIDENCE_BUDGET:
            break
        used += len(text)
        _fact(evidence, job_id, f"message-{i}", text)
    return evidence


def supported_summary(answer: str, evidence: EvidenceList) -> str:
    """Drop every sentence the citation verifier marks unsupported.

    Returns:
        The surviving sentences joined, or an empty string when none
        survives.
    """
    from citation_verifier import verify

    report = verify(answer, evidence)
    kept = [s.text.strip() for s in report.sentences if not s.marked and s.text.strip()]
    return " ".join(kept)


def footer(ws: dict, job: dict) -> str:
    """The fixed provenance footer every stored summary ends with."""
    return (f"\n\n— syndicated from branch {ws.get('defaultBranch', '?')}, "
            f"job status {job.get('status')}, pull request "
            f"{job.get('pullRequestUrl') or 'none'}")


def _job_messages(workstream_id: str, job_id: str) -> list:
    """The job's messages from the workstream mailbox, newest first."""
    path = (f"/api/workstreams/{quote(workstream_id, safe='')}/mailbox"
            f"?tail=true&limit=200")
    result = server._controller_get(path)
    messages = result.get("messages", []) if isinstance(result, dict) else []
    own = [m for m in messages if m.get("jobId") == job_id and not m.get("channel")]
    return list(reversed(own))


def add_github_facts(ws: dict, job: dict) -> dict:
    """Add the commit's diff stat and message and the pull request's title
    and state to ``job``, read through the controller's GitHub proxy.

    Only the stat is read, never patch text. Anything GitHub cannot answer
    is left out; the evidence then says less, never something wrong.

    Returns:
        ``job``, with ``diffStat``, ``commitMessage``, ``pullRequestTitle``
        and ``pullRequestState`` added where known.
    """
    import github_api

    owner_repo = github_api._extract_owner_repo(ws.get("repoUrl") or "")
    if not owner_repo:
        return job
    github_api._set_github_org(ws)
    base = f"/repos/{owner_repo[0]}/{owner_repo[1]}"
    sha = job.get("commitHash")
    if sha:
        commit = github_api._github_request("GET", f"{base}/commits/{quote(sha, safe='')}")
        stats = commit.get("stats") if isinstance(commit, dict) else None
        if isinstance(stats, dict):
            job["diffStat"] = (f"{len(commit.get('files') or [])} files, "
                               f"+{stats.get('additions', 0)} -{stats.get('deletions', 0)}")
            job["commitMessage"] = ((commit.get("commit") or {}).get("message") or "").strip()
    number = (job.get("pullRequestUrl") or "").rstrip("/").rsplit("/", 1)[-1]
    if number.isdigit():
        pr = github_api._github_request("GET", f"{base}/pulls/{number}")
        if isinstance(pr, dict) and pr.get("title"):
            job["pullRequestTitle"] = pr["title"]
            job["pullRequestState"] = "merged" if pr.get("merged_at") else pr.get("state")
    return job


def _already_summarised(client, job_id: str, version: str) -> set:
    """Channels that already hold this job's summary for ``version``."""
    rows = client.search_by_origin_job(job_id, origin_kind=SYNDICATION_KIND, limit=100)
    tag = f"prompt:{version}"
    return {r.get("channel") for r in rows if tag in (r.get("tags") or [])}


@mcp.tool()
def job_syndicate(workstream_id: str, job_id: str) -> dict:
    """Summarise a finished job into its workstream's syndication channels.

    Called by the controller only, after a job on a syndicating workstream
    ends; it requires the ``syndicate`` scope, which job tokens never
    carry. The job must exist on the named workstream and be terminal
    (SUCCESS, FAILED, DEGRADED or BLOCKED). One synthesis answers a fixed,
    versioned question from the job's own facts; unsupported sentences are
    removed; the summary is stored in each FlowTree memory channel (not a
    Slack channel) the workstream syndicates to, skipping any channel that
    already holds this job's summary.

    Args:
        workstream_id: The workstream the job ran on.
        job_id: The finished job.

    Returns:
        dict with ``ok``, ``outcome`` (``stored``, ``nothing``,
        ``already-stored`` or ``failed``; ``failed`` when any pending
        channel's store failed, so the controller's retry stores the summary
        in the channels still missing it), ``channels`` (each channel's
        result), ``backend``, ``prompt_version`` and ``cost_usd``;
        ``degraded=true`` when the inference backend was unavailable.
        ``cost_usd`` is the synthesis cost the backend reported, ``null`` when
        a synthesis ran but the backend states no cost (unknown, not free), and
        ``0.0`` when the call ended before any synthesis was requested.
    """
    server._require_scope("syndicate")
    server._require_person("job_syndicate", "syndication is run by the controller when a job ends")
    err = server._check_short_strings(workstream_id=workstream_id, job_id=job_id)
    if err:
        return err
    server._audit("job_syndicate", workstream_id=workstream_id, job_id=job_id)
    result = _summarise(workstream_id, job_id)
    # Only a synthesis spends anything; every path that made one sets cost_usd itself.
    result.setdefault("cost_usd", 0.0)
    return result


def _summarise(workstream_id: str, job_id: str) -> dict:
    """Run one job's syndication once the caller has been authorised.

    Returns:
        The ``job_syndicate`` result. Every result produced after a synthesis
        carries that synthesis's ``cost_usd`` (possibly ``None``); a result
        produced before one carries no ``cost_usd`` at all.
    """
    from inference_prompts import (
        NOTHING_TO_REPORT, SYNDICATION_PROMPT_VERSION, SYNDICATION_QUESTION,
        SYSTEM_PROMPT, build_consult_prompt,
    )

    ws = server._find_workstream(workstream_id)
    if not ws:
        return {"ok": False, "outcome": "failed", "error": f"Workstream '{workstream_id}' not found"}
    job = server._controller_get(f"/api/jobs/{quote(job_id, safe='')}")
    if not isinstance(job, dict) or job.get("ok") is False or not job.get("jobId"):
        return {"ok": False, "outcome": "failed", "error": f"Job '{job_id}' not found"}
    if job.get("workstreamId") and job["workstreamId"] != workstream_id:
        return {"ok": False, "outcome": "failed",
                "error": f"Job '{job_id}' does not belong to workstream '{workstream_id}'"}
    if job.get("status") not in SYNDICATED_STATUSES:
        return {"ok": False, "outcome": "failed",
                "error": f"Job '{job_id}' is not in a syndicated terminal status ({job.get('status')})"}
    workspace = server._workspace_for_workstream(workstream_id) or channel_tools._workspace_of(ws)
    channels = channel_tools.channel_names(ws.get("syndicationChannels") or [])
    if not workspace or not channels:
        return {"ok": False, "outcome": "failed",
                "error": "Workstream has no workspace or no syndication channels"}

    client = server._get_memory_client()
    if client is None:
        return {"ok": False, "outcome": "failed", "error": "ar-memory server unavailable"}
    version = SYNDICATION_PROMPT_VERSION
    try:
        done = _already_summarised(client, job_id, version)
    except ConnectionError as e:
        return {"ok": False, "outcome": "failed", "error": f"Memory lookup failed: {e}"}
    pending = [c for c in channels if c not in done]
    if not pending:
        return {"ok": True, "outcome": "already-stored", "channels": {},
                "prompt_version": version}

    llm = server._get_llm()
    if llm is None:
        return {"ok": False, "degraded": True, "outcome": "failed",
                "error": "no inference backend could be constructed"}
    try:
        memories = client.search_by_origin_job(
            job_id, exclude_origin_kind=SYNDICATION_KIND, limit=MAX_MEMORIES)
    except ConnectionError as e:
        return {"ok": False, "outcome": "failed", "error": f"Memory lookup failed: {e}"}
    evidence = build_evidence(add_github_facts(ws, job), memories,
                              _job_messages(workstream_id, job_id))
    prompt = build_consult_prompt(
        SYNDICATION_QUESTION, evidence,
        instructions="## Task\n\nAnswer the question above from the evidence only, "
                     "citing items by ID.")
    synthesis = llm.synthesize(prompt, system=SYSTEM_PROMPT, max_tokens=SUMMARY_MAX_TOKENS)
    cost = synthesis.cost_usd
    if synthesis.degraded:
        return {"ok": False, "degraded": True, "outcome": "failed",
                "error": synthesis.reason, "backend": synthesis.backend, "cost_usd": cost}

    body = (synthesis.text or "").strip()
    if NOTHING_TO_REPORT in body:
        return {"ok": True, "outcome": "nothing", "channels": {},
                "backend": synthesis.backend, "prompt_version": version, "cost_usd": cost}
    import consult_engine
    body, _, _, _, _ = consult_engine.parse_trailer(body)
    summary = supported_summary(body, evidence)
    if not summary:
        return {"ok": True, "outcome": "nothing", "channels": {},
                "note": "no sentence of the answer was supported by the evidence",
                "backend": synthesis.backend, "prompt_version": version, "cost_usd": cost}
    content = evidence.expand(summary) + footer(ws, job)

    results = {}
    for channel in pending:
        try:
            entry = client.store(
                content=content, namespace=SYNDICATION_NAMESPACE,
                tags=["syndicated", f"status:{job.get('status')}", f"prompt:{version}"],
                source=synthesis.backend, workspace_id=workspace, channel=channel,
                origin_workstream_id=workstream_id, origin_job_id=job_id,
                origin_kind=SYNDICATION_KIND,
            )
            results[channel] = {"ok": True, "id": entry.get("id")}
        except ConnectionError as e:
            log.warning("syndication store failed channel=%s job=%s: %s", channel, job_id, e)
            results[channel] = {"ok": False, "error": str(e)}
    stored = all(r["ok"] for r in results.values())
    return {"ok": stored, "outcome": "stored" if stored else "failed",
            "channels": results, "backend": synthesis.backend,
            "prompt_version": version, "cost_usd": cost}
