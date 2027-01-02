"""
Workstream registration and configuration for the AR Manager MCP server.

These two share a payload contract — the controller reads the same fields
from both — which is why they sit together and apart from the lifecycle
tools.

Split from ``workstream_tools`` for length; the conventions are the same.
"""

from typing import Optional
from urllib.parse import quote

import channel_tools
import server
import submit_preflight
from server import mcp


# The shortest justification accepted by ``workstream_register``. A workstream
# is a long-lived collection of work, so registering one is a deliberate act
# that the caller must explain: what project it is, why no existing workstream
# on the repo is its home, and the expected span of the work. A value below
# this length cannot carry those three things, so it is refused before any
# controller round-trip. The threshold is deliberately modest — one real
# sentence clears it — because the check exists to stop a blank or one-word
# "fix", not to police prose.
MIN_JUSTIFICATION_LENGTH = 40


def registration_gate_fields(justification: str, confirmation_token: str,
                             checked_workstreams: str) -> dict:
    """Return the request fields that put a registration through the
    controller's registration gate.

    ``registrationCaller`` is the verified identity of the token that made the
    call (see ``submit_preflight.submitter_identity``). It is written here, by
    ar-manager, on every registration ar-manager forwards, so a caller cannot
    leave it out; its presence is what makes the controller gate the request
    and record the justification. The justification and the second call's
    statement travel verbatim: the controller records them permanently and
    quotes them to the owner.

    Args:
        justification: The caller's justification.
        confirmation_token: The token from the first call's refusal, or empty.
        checked_workstreams: The second call's statement of the workstreams
            checked and why each is not the home of the work, or empty.

    Returns:
        The fields to merge into the registration body.
    """
    fields = {
        "registrationCaller": submit_preflight.submitter_identity(),
        "justification": (justification or "").strip(),
    }
    if confirmation_token.strip():
        fields["confirmationToken"] = confirmation_token.strip()
    if checked_workstreams.strip():
        fields["checkedStatement"] = checked_workstreams.strip()
    return fields


def explain_gate_refusal(result: dict) -> dict:
    """Add the caller's next steps to a registration the controller's gate
    did not let through, keeping every field the controller returned.

    Args:
        result: The controller's answer.

    Returns:
        The same dict, with ``next_steps`` naming what the refusal requires.
    """
    refusal = result.get("refusal", "")
    steps = []
    if result.get("ownerAnnouncement"):
        steps.append(result["ownerAnnouncement"])
    if refusal == "confirmation-required":
        steps.append(
            "Check every claim in your justification against workstream_list, "
            "workstream_context and tracker_search_tasks. If an existing workstream "
            "is the home of this work, submit it there (change its branch with "
            "workstream_update_config(default_branch=...) if needed) and stop.")
        steps.append(
            "Only if none is: call again with the same arguments plus "
            "confirmation_token=<confirmationToken> and checked_workstreams=<a "
            "statement naming every id in mustAccountFor and why each is not the home>.")
    elif refusal == "duplicate-work":
        steps.append(
            "Carry the work on the existing workstream named above; change its "
            "branch with workstream_update_config(default_branch=...) if needed.")
    elif refusal == "workstream-cap":
        steps.append(
            "Archive finished workstreams (workstream_archive) and carry new work "
            "on an existing workstream.")
    if steps:
        result["next_steps"] = steps
    return result


def _parse_tracker_capabilities(value: str) -> tuple:
    """Split a comma-separated tracker-capability list and check each entry.

    The retired ``steward`` role is accepted as ``planner``, which replaced it,
    and repeated entries are collapsed.

    Returns:
        A ``(capabilities, error)`` tuple: the list (possibly empty) and
        None, or None and an error dict naming the unknown entry.
    """
    caps = []
    for cap in (c.strip() for c in value.split(",") if c.strip()):
        cap = server._canonical_tracker_capability(cap)
        if cap != server.TRACKER_PLANNER:
            return None, {"ok": False, "error": (
                f"Unknown tracker capability '{cap}'; expected '{server.TRACKER_PLANNER}'")}
        if cap not in caps:
            caps.append(cap)
    return caps, None


@mcp.tool()
def workstream_register(
    default_branch: str,
    justification: str,
    base_branch: str = "master",
    repo_url: str = "",
    planning_document: str = "",
    channel_name: str = "",
    required_labels: str = "",
    dependent_repos: str = "",
    completion_listeners: str = "",
    subscribed_channels: str = "",
    syndication_channels: str = "",
    workspace_id: str = "",
    plan_content: str = "",
    plan_instructions: str = "",
    plan_path: str = "",
    plan_commit_message: str = "",
    default_phase_config: str = "",
    phase_configs: str = "",
    dispatch_capable: bool = False,
    tracker_capabilities: str = "",
    default_use_tmux: bool = False,
    max_wall_clock_hours: int = -1,
    kind: str = "",
    slack_workspace_id: str = "",
    settled_ci_trigger: str = "",
    confirmation_token: str = "",
    checked_workstreams: str = "",
    # Removed legacy config parameters — see _reject_removed_config_params.
    # Untyped so they stay out of the declared tool schema while still being
    # captured here for a clear rejection error.
    model="",
    effort="",
    default_runner="",
    runners="",
) -> dict:
    """Register a new workstream for a branch/repo combination.

    Registration is gated by the controller, and the gate is built to refuse.
    Every call is recorded permanently on the controller — your justification
    verbatim, your identity, the time, the branch and repository, and the
    outcome — and announced to the owner in the owner's notification channel
    by the controller itself. Then, in order:

    - A workspace with 20 or more open (non-archived) workstreams refuses every
      registration, listing the oldest and idlest; archive finished work first.
      Nothing you pass lifts this cap.
    - A registration that duplicates existing work is refused, naming the
      existing workstream: when the justification, plan instructions or
      planning document names an open workstream, its branch, or a tracker task
      linked to it; when the planning document is already an open workstream's;
      or when an open workstream on the repository shares the project words of
      the branch name and ran a job in the last 14 days. Carry the work there,
      changing its branch with ``workstream_update_config(default_branch=...)``
      if needed. Only the owner can approve an exception, outside any agent
      session.
    - Otherwise the first call is refused (``refusal="confirmation-required"``)
      with your justification quoted back, the existing workstreams most likely
      to be the home of this work, the record of past registrations, and a
      ``confirmationToken``. Only a second call with the same arguments plus
      ``confirmation_token`` and ``checked_workstreams`` — a statement naming
      every workstream in ``mustAccountFor`` and why each is not the home —
      proceeds. That statement is recorded too.

    Every answer carries ``ownerAnnouncement``: you must also tell the owner
    about the attempt in your own reply; the owner already has the controller's
    copy, so leaving it out is visible.

    A workstream is a collection of work that fits together and lives for
    many days while a project completes. It is **not** a commit, and **not**
    a PR per change: one workstream carries a whole feature, redesign, or
    investigation across all the commits and pull requests that finishing it
    takes. It has its own long-lived git branch, configuration, and Slack
    channel, and agents are assigned to it to receive tasks over its lifetime.

    Registering a workstream for a single-sentence or single-file change, a
    documentation tweak, or to record the owner's decisions about work that
    already has a workstream is **not permitted**. When the owner weighs in on
    active work, that input is a task on the existing workstream for that work,
    not a reason to register a new one. Registration is refused, naming the
    workstream that already owns the plan, when a non-archived workstream on
    the same repository already lists the planning document the new branch
    would target — the obvious case being a ``docs/...`` branch whose only
    purpose is to edit an existing plan document.

    If a workstream already exists for the same branch and repo, the
    existing workstream is returned instead of creating a duplicate.

    Args:
        default_branch: The git branch agents will commit to (required).
        justification: Required — it has no default, so the generated MCP
            schema marks it required and a client cannot omit it. An
            explanation of why this is a long-lived collection of work
            deserving its own workstream: what project it belongs to, why no
            existing workstream on the repository is its home, and the
            expected span of the work. It is evidence, not a key: it is
            recorded permanently and shown to the owner, it never lifts a
            refusal, and naming an existing workstream or its task in it is
            itself grounds for refusal. Check every claim in it against the
            system before you send it.
        base_branch: The base branch for new branch creation (default: "master").
        repo_url: Git repository URL for automatic checkout.
        planning_document: Path to a planning document for broader context.
        channel_name: Slack channel name to create (optional).
        required_labels: Node labels that all jobs in this workstream must
            match by default. Accepts either comma-separated key:value pairs
            (e.g., "platform:macos,gpu:true") or a JSON object (e.g.,
            '{"platform": "macos", "gpu": "true"}'). Job-level labels always
            override these workstream-level defaults.
        dependent_repos: Comma-separated list of git clone URLs for additional
            repositories that agents will clone alongside the primary repo
            (e.g., "https://github.com/org/lib.git,https://github.com/org/tools.git").
            Also accepts a JSON array string. Dependent repos follow the same
            branch lifecycle as the primary repo (create/checkout/pull/commit/push).
        subscribed_channels: FlowTree memory channels (not Slack channels)
            of the workstream's own workspace that it subscribes to, as a
            comma-separated list or a JSON array. Their memories join the
            workstream's own in ``memory_recall``, ``workstream_context``
            and ``consult``, and their messages reach its mailbox. An entry
            may end in ``+slack`` (e.g. ``ci-health+slack``) to also post
            channel messages to the workstream's Slack channel. At most 20.
            Empty leaves the list unchanged; ``"[]"`` clears it. A channel
            that does not exist yet is created.
        syndication_channels: FlowTree memory channels (not Slack channels)
            of the workstream's own workspace that receive a summary of
            each finished job, when the workspace has syndication enabled.
            Same format and update rules as ``subscribed_channels``, without
            the ``+slack`` suffix.
        completion_listeners: Comma-separated list of workstream IDs that
            should be woken up automatically when a job on this workstream
            reaches a terminal status. Also accepts a JSON array string.
            The listener graph is checked for cycles at config time; a
            registration that would create a cycle (including a
            self-listing) is rejected with a 400. The feature ships
            inert: a workstream with no listeners configured spawns no
            wake-up jobs. Wake-up generation is gated by the
            controller's automated-jobs gate, which is the kill switch.
        workspace_id: Workspace ID (operator-chosen identifier) to
            register this workstream under. When omitted, unscoped
            (superadmin) tokens allow the controller to derive the
            target workspace from the GitHub org in ``repo_url``.
            Callers using tokens scoped to specific workspaces must
            pass this parameter explicitly.
        slack_workspace_id: Not a parameter — rejected with a pointer to
            ``workspace_id``. Workspace identity is the operator's, not
            Slack's; Slack is an optional integration configured on a
            workspace, and its own identifier is ``slack_team_id``. The
            name is still declared so passing it is answered with that
            correction: an undeclared parameter is dropped silently, which
            would look like a workspace that took effect.
        plan_content: Literal markdown content of a planning document to
            commit directly to the new workstream's branch immediately after
            registration. Mutually exclusive with ``plan_instructions``.
            Attempts a direct commit via the GitHub Contents API; if the
            commit fails (permissions, protected branch, etc.) the workstream
            registration itself still succeeds and the response's ``plan``
            field contains ``mode="failed"`` with ``fallback_instructions``.
        plan_instructions: Natural-language specification of what the plan
            document should describe. When provided, it is persisted on the
            workstream as ``planInstructions`` (returned by ``workstream_list``
            and settable later via ``workstream_update_config``), and a coding
            job is submitted to the newly-registered workstream with a prompt
            that asks the agent to write and commit the plan document. Mutually
            exclusive with ``plan_content``.

            ``planInstructions`` is a record of the intent that originally
            seeded the workstream, not a specification the branch must
            conform to — work legitimately drifts from it as it proceeds.
            Nothing compares current work against this value, gates on it,
            warns about divergence from it, or treats it as verification
            acceptance criteria (see ``project_verify_branch``, which
            verifies against the planning *document* instead). It exists
            purely as context for a human or an agent reading back how the
            work began.
        plan_path: File path for the plan document in the repo. Optional —
            if omitted, the controller auto-generates a path under
            ``docs/plans/``. Used by both the direct-commit and job-submit
            paths. Also becomes the workstream's ``planningDocument`` when
            ``planning_document`` is not given, so ``project_read_plan``
            works without a follow-up config call; an explicit
            ``planning_document`` always wins.
        plan_commit_message: Git commit message for the direct-commit path.
            Ignored when ``plan_instructions`` is used. Auto-generated if
            omitted.
        default_phase_config: Workstream-level default configuration as a
            JSON object with optional ``runner`` / ``model`` / ``effort`` /
            ``provider`` keys, applied to every job and phase that does not
            override it. Use ``agent_options`` to discover available runner
            names. Example::

                '{"runner": "opencode", "model": "qwen3-coder:exacto",
                  "effort": "medium", "provider": "openrouter"}'

        phase_configs: Workstream-level per-phase overrides as a JSON object
            whose keys are phase wire names and whose values are
            ``{runner, model, effort, provider}`` objects (all keys optional).
            Each named phase overrides ``default_phase_config`` field-by-field.
            Example::

                '{"review": {"runner": "claude"},
                  "deduplication": {"runner": "opencode"}}'

        dispatch_capable: When ``True``, agents running on this workstream
            are granted access to the dispatch / orchestration MCP tools
            (currently ``workstream_register`` and
            ``workstream_update_config``). The flag is required to set up
            orchestrator workstreams that register or update child
            workstreams. Defaults to ``False`` — most workstreams do not
            need this power. Granting dispatch is bounded by the
            ``acceptAutomatedJobs`` kill switch and the completion-listener
            ceilings, so the flag is the gate but not the only safety
            mechanism. Operators should enable it only on workstreams
            that genuinely orchestrate.
        tracker_capabilities: Comma-separated tracker roles granted to agents
            on this workstream. The one role is ``planner``: its agents may
            create tasks with every field set, edit any task in the
            workspace, and create releases. Without it an agent may still
            read the workspace's tasks, file new tasks into the backlog, and
            edit the tasks linked to its own workstream. Empty grants none,
            which is the default.
        default_use_tmux: When ``True``, coding-agent jobs on this workstream
            launch the agent subprocess inside a tmux session (a real
            controlling tty) by default. The per-job ``use_tmux`` flag
            still wins on a per-job basis, so a particular job submission
            can override the workstream default. Defaults to ``False`` —
            opt in explicitly. The runner additionally honours the
            ``AR_AGENT_USE_TMUX`` environment variable as an independent
            enable, which is unaffected by this flag.
        max_wall_clock_hours: Ceiling on how long a single job on this
            workstream may run, in hours, before the controller stops
            launching further agent sessions for it. This is the ceiling
            that catches a worker which has stopped making progress: the
            session, turn and dollar ceilings all bound how much a job
            *does*, and none of them bounds a job wedged on a network call.
            ``0`` disables the ceiling for this workstream. Omitted (the
            default) inherits the controller default of six hours. A job
            submitted with its own ``max_wall_clock_hours`` overrides this.
        kind: Classification of this workstream for archival triage. One
            of ``"feature"`` (default), ``"orchestrator"`` (a workstream
            tracking the trunk itself), or ``"standing"`` (a long-lived
            inbox driver such as ``#eva-orchestrator``). When omitted, the
            controller infers from the branch name: ``orchestrator`` when
            ``default_branch == base_branch``; ``standing`` when
            ``default_branch`` starts with ``orchestration/``; ``feature``
            otherwise. The lifecycle classifier short-circuits
            ``orchestrator`` and ``standing`` rows out of the ``merged`` /
            ``abandoned`` / ``idle`` verdicts so an archival scan never
            proposes archiving them.
        settled_ci_trigger: The GitHub CI the controller starts when a job
            on this workstream finishes with nothing to commit; see
            ``workstream_update_config``. ``"deployment:test"`` starts this
            repository's test run. Empty (the default) for none.
        confirmation_token: The ``confirmationToken`` from the first call's
            refusal. Valid for one hour, for the same caller, branch,
            repository and justification, and only once. Empty on a first call.
        checked_workstreams: Required with ``confirmation_token``: a statement
            of at least 40 characters that names every workstream id listed in
            the first refusal's ``mustAccountFor`` and says, for each, why it
            is not the home of this work. Recorded permanently and shown to the
            owner.

        model: REMOVED. The legacy ``model`` parameter is no longer accepted;
            passing it fails with a 400-style error. Use
            ``default_phase_config`` or ``phase_configs`` to set models.
        effort: REMOVED. The legacy ``effort`` parameter is no longer
            accepted. Use ``default_phase_config`` or ``phase_configs``.
        default_runner: REMOVED. The legacy ``default_runner`` parameter is no
            longer accepted. Use ``default_phase_config='{"runner": "..."}'``.
        runners: REMOVED. The legacy ``runners`` map is no longer accepted.
            Use ``phase_configs`` (per-phase) or ``default_phase_config``.

    Returns:
        Dictionary with workstreamId and channel info on success. When
        ``plan_content`` or ``plan_instructions`` is supplied, also includes
        a ``plan`` field with:
        - ``mode``: ``"committed"``, ``"submitted"``, or ``"failed"``.
        - ``path``: the plan document path (when available).
        - ``commit_sha``: only when ``mode=="committed"``.
        - ``job_id``: only when ``mode=="submitted"``.
        - ``error`` and ``fallback_instructions``: only when ``mode=="failed"``.
    """
    server._require_scope("write")
    # Controller-side enforcement: a job-scoped agent on a workstream
    # that is not dispatch-capable cannot register workstreams. The
    # harness-CSV half of the contract is in
    # ``McpConfigBuilder.buildAllowedTools`` (applied per tool by both
    # Claude Code and, via ``OpencodeConfigBuilder.translateAllowlist``,
    # opencode); this is the backstop for either harness. Admin / operator
    # callers (no caller workstream bound) are always permitted.
    server._require_dispatch_capable()
    # Rejected rather than forwarded. Nothing about workspace identity is
    # Slack's: a workspace is the operator's organisational unit, and Slack is
    # one optional integration it may or may not have. Forwarding the name
    # would keep teaching callers otherwise, and would leave two permanent
    # names for one concept. The genuinely Slack-side identifier is
    # slackTeamId on the workspace entry, which is correctly named.
    if slack_workspace_id:
        return {
            "ok": False,
            "error": "slack_workspace_id is not a parameter; use workspace_id "
                     "instead. Workspace identity is not Slack's — Slack is an "
                     "optional integration, not the source of truth.",
        }
    err = server._reject_removed_config_params(
        model=model, effort=effort, default_runner=default_runner, runners=runners)
    if err:
        return err
    # A workstream is a long-lived collection of work, so registering one is a
    # deliberate act the caller must justify. Enforced here, before any
    # controller round-trip, so a one-off change (a doc tweak, a one-file fix,
    # recording owner decisions about work that already has a workstream) is
    # turned away rather than minting a workstream. The checked text must name
    # the project, why no existing workstream is its home, and the work's span.
    stripped_justification = justification.strip() if justification else ""
    if len(stripped_justification) < MIN_JUSTIFICATION_LENGTH:
        return {
            "ok": False,
            "error": (
                "workstream_register requires a justification. A workstream is a "
                "collection of work that fits together and lives for many days "
                "while a project completes — not a commit, and not a PR per "
                "change. Registering one for a single-sentence or single-file "
                "change, a doc tweak, or to record owner decisions about work "
                "that already has a workstream is not permitted; owner input on "
                "active work goes to that work's existing workstream. Pass a "
                "justification naming the project, why no existing workstream on "
                "the repo is its home, and the expected span of the work "
                f"(at least {MIN_JUSTIFICATION_LENGTH} characters)."
            ),
        }
    err = server._check_short_strings(
        default_branch=default_branch, base_branch=base_branch,
        repo_url=repo_url, planning_document=planning_document,
        channel_name=channel_name, workspace_id=workspace_id,
        plan_path=plan_path, plan_commit_message=plan_commit_message,
    )
    if err:
        return err
    parsed_default_phase_config, default_pc_err = server._parse_default_phase_config_json(default_phase_config)
    if default_pc_err:
        return default_pc_err
    parsed_phase_configs, phase_configs_err = server._parse_phase_configs_json(phase_configs)
    if phase_configs_err:
        return phase_configs_err
    # plan_content and plan_instructions describe two different follow-up
    # actions; the caller must pick one. Reject ambiguous requests up front.
    if plan_content and plan_instructions:
        return {
            "ok": False,
            "error": "plan_content and plan_instructions are mutually exclusive",
        }
    err = server._check_length(plan_content, "plan_content", server.MAX_CONTENT_LEN)
    if err:
        return err
    err = server._check_length(plan_instructions, "plan_instructions", server.MAX_CONTENT_LEN)
    if err:
        return err
    for value, name in ((justification, "justification"),
                        (checked_workstreams, "checked_workstreams")):
        err = server._check_length(value or "", name, server.MAX_CONTENT_LEN)
        if err:
            return err
    # Scope enforcement: scoped callers must name a workspace they own.
    # An explicit workspace_id wins. Otherwise we refuse rather than
    # rely on the controller's repoUrl-derivation path, because allowing
    # the caller to rely on controller-side derivation would open a
    # scope-bypass if repoUrl is omitted or spoofed.
    if server._get_workspace_scopes():
        if workspace_id:
            server._require_workspace(workspace_id)
        else:
            raise PermissionError(
                "Scoped tokens must pass workspace_id when registering "
                "a workstream — repoUrl-based derivation is only available "
                "to unscoped (superadmin) tokens."
            )
    server._audit("workstream_register", default_branch=default_branch,
           workspace_id=workspace_id)

    payload = {"defaultBranch": default_branch}
    payload.update(registration_gate_fields(
        justification, confirmation_token, checked_workstreams))
    if base_branch:
        payload["baseBranch"] = base_branch
    if repo_url:
        payload["repoUrl"] = repo_url
    if planning_document:
        payload["planningDocument"] = planning_document
    elif plan_path:
        # A caller who names the file the plan job will write has told us
        # where the planning document lives. Not recording it left the
        # workstream with no planningDocument, so project_read_plan failed
        # against a document that demonstrably existed until a second
        # workstream_update_config call was made to say so.
        payload["planningDocument"] = plan_path
    if plan_instructions:
        payload["planInstructions"] = plan_instructions
    if channel_name:
        payload["channelName"] = channel_name
    if workspace_id:
        payload["workspaceId"] = workspace_id
    if required_labels:
        labels_map = server._parse_required_labels(required_labels)
        if labels_map:
            payload["requiredLabels"] = labels_map
    if dependent_repos:
        repos_list = server._parse_dependent_repos(dependent_repos)
        if repos_list:
            payload["dependentRepos"] = repos_list
    if completion_listeners:
        listeners_list = server._parse_completion_listeners(completion_listeners)
        if listeners_list:
            payload["completionListeners"] = listeners_list
    channel_fields, channel_err = channel_tools.channel_config_payload(
        subscribed_channels, syndication_channels)
    if channel_err:
        return channel_err
    if "subscribedChannels" in channel_fields:
        payload["subscribedChannels"] = channel_fields["subscribedChannels"]
    if "syndicationChannels" in channel_fields:
        payload["syndicationChannels"] = channel_fields["syndicationChannels"]
    if parsed_default_phase_config:
        payload["defaultPhaseConfig"] = parsed_default_phase_config
    if parsed_phase_configs:
        payload["phaseConfigs"] = parsed_phase_configs
    # dispatchCapable is forwarded unconditionally because it is a
    # boolean; omitting the field on the controller side would default
    # to false, but only if the field is missing. Forwarding the
    # boolean directly is simpler and the controller's extractBoolean
    # helper handles a missing field identically.
    payload["dispatchCapable"] = bool(dispatch_capable)
    if settled_ci_trigger:
        payload["settledCiTrigger"] = settled_ci_trigger
    if tracker_capabilities:
        caps, err = _parse_tracker_capabilities(tracker_capabilities)
        if err:
            return err
        payload["trackerCapabilities"] = caps
    # defaultUseTmux follows the same unconditional-forward pattern as
    # dispatchCapable: a boolean forwarded verbatim so the controller
    # sees the operator's intent regardless of whether the field
    # appears in the body. The workstream-level default takes effect on
    # every job on this workstream that does not set the per-job
    # use_tmux flag explicitly.
    payload["defaultUseTmux"] = bool(default_use_tmux)
    # Unlike the booleans above, this one is only forwarded when the caller
    # supplied it. Zero disables the ceiling and is a real choice, so the
    # sentinel for "not supplied" has to sit outside the valid range rather
    # than reuse zero — otherwise every registration would silently pin the
    # workstream to "no ceiling".
    if max_wall_clock_hours >= 0:
        payload["maxWallClockHours"] = int(max_wall_clock_hours)
    if kind:
        payload["kind"] = kind

    result = server._controller_post("/api/workstreams", payload)

    if result.get("ok"):
        ws_id = result.get("workstreamId", "")
        steps = [
            f"Workstream '{ws_id}' is ready",
        ]
        if not repo_url:
            steps.append(
                "Consider using workstream_update_config to set repo_url "
                "for pipeline capabilities"
            )

        # Follow-up: plan_content → direct commit, plan_instructions → submit a job.
        # Registration success is already locked in above; any failure below is
        # surfaced in result["plan"] without rolling back the registration, so
        # the caller can decide whether to retry or fall back.
        if plan_content:
            result["plan"] = server._attempt_plan_commit(
                ws_id, plan_content, plan_path, plan_commit_message)
            if result["plan"].get("mode") == "committed":
                steps.append(
                    f"Plan committed at {result['plan'].get('path')}")
            else:
                steps.append(
                    "Plan commit failed — see result.plan.fallback_instructions")
        elif plan_instructions:
            result["plan"] = server._attempt_plan_writing_job(
                ws_id, plan_instructions, plan_path)
            if result["plan"].get("mode") == "submitted":
                steps.append(
                    f"Plan-writing job submitted: {result['plan'].get('job_id')}")
            else:
                steps.append(
                    "Plan job submission failed — see result.plan.fallback_instructions")
        else:
            steps.append(
                "Use workstream_submit_task to send a coding task to this workstream")

        result["next_steps"] = steps
    elif result.get("refusal"):
        explain_gate_refusal(result)
    else:
        result.setdefault("next_steps", [
            "Check controller_health to verify the controller is running",
        ])

    return result

@mcp.tool()
def workstream_update_config(
    workstream_id: str,
    default_branch: str = "",
    base_branch: str = "",
    repo_url: str = "",
    planning_document: str = "",
    plan_instructions: str = "",
    channel_name: str = "",
    required_labels: str = "",
    dependent_repos: str = "",
    completion_listeners: str = "",
    subscribed_channels: str = "",
    syndication_channels: str = "",
    default_phase_config: str = "",
    phase_configs: str = "",
    dispatch_capable: Optional[bool] = None,
    tracker_capabilities: Optional[str] = None,
    default_use_tmux: Optional[bool] = None,
    max_wall_clock_hours: Optional[int] = None,
    kind: str = "",
    settled_ci_trigger: Optional[str] = None,
    # Removed legacy config parameters — see _reject_removed_config_params.
    # Untyped so they stay out of the declared tool schema while still being
    # captured here for a clear rejection error.
    model="",
    effort="",
    default_runner="",
    runners="",
) -> dict:
    """Update configuration for an existing workstream.

    Only the fields you provide will be updated; others remain unchanged.
    Use this to enable pipeline capabilities by setting repo_url, or to
    update the planning document path.

    Args:
        workstream_id: The workstream to update (from workstream_list).
        default_branch: New git branch for agent commits.
        base_branch: New base branch for branch creation.
        repo_url: Git repository URL (enables pipeline tools).
        planning_document: Path to planning document.
        plan_instructions: Natural-language record of the intent that
            originally seeded this workstream, persisted as
            ``planInstructions`` (returned by ``workstream_list``). This is
            a record of how the work began, not a specification the branch
            must conform to — nothing compares current work against it,
            gates on it, or treats it as verification acceptance criteria.
            Empty string leaves the existing value unchanged.
        channel_name: New Slack channel name.
        required_labels: Node labels that all jobs in this workstream must
            match by default. Accepts either comma-separated key:value pairs
            (e.g., "platform:macos,gpu:true") or a JSON object (e.g.,
            '{"platform": "macos", "gpu": "true"}'). Job-level labels always
            override these workstream-level defaults.
        dependent_repos: Comma-separated list of git clone URLs for additional
            repositories that agents should clone alongside the primary repo
            (e.g., "https://github.com/org/lib.git,https://github.com/org/tools.git").
            Also accepts a JSON array string. Dependent repos follow the same
            branch lifecycle as the primary repo (create/checkout/pull/commit/push).
        subscribed_channels: Replace the FlowTree memory channels (not Slack
            channels) this workstream subscribes to: a comma-separated list
            or JSON array of channel names in its own workspace, each
            optionally ending in ``+slack``. At most 20. Empty leaves the
            list unchanged; ``"[]"`` clears it.
        syndication_channels: Replace the FlowTree memory channels (not
            Slack channels) that receive a summary of each finished job.
            Same format and rules, without ``+slack``.
        default_phase_config: New workstream-level default configuration as a
            JSON object with optional ``runner`` / ``model`` / ``effort`` /
            ``provider`` keys. Pass ``'{}'`` to clear the stored default
            (all phases will then fall through to the workspace or controller
            default). Empty string leaves it unchanged. Use ``agent_options``
            to discover available runner names. Example::

                '{"runner": "opencode", "model": "qwen3-coder:exacto",
                  "effort": "medium", "provider": "openrouter"}'

        phase_configs: New workstream-level per-phase overrides as a JSON
            object whose keys are phase wire names and whose values are
            ``{runner, model, effort, provider}`` objects (all keys optional).
            Pass ``'{}'`` to clear all per-phase overrides. Set a phase value
            to ``null`` (e.g. ``'{"review": null}'``) to clear just that
            phase's override. Empty string leaves the per-phase map unchanged.
            Each named phase overrides ``default_phase_config`` field-by-field.
        dispatch_capable: When ``True``, agents running on this workstream
            are granted access to the dispatch / orchestration MCP tools
            (``workstream_register`` and ``workstream_update_config``).
            The flag is forwarded to the controller only when explicitly
            passed — passing ``False`` is an explicit revoke; omitting
            the parameter entirely leaves the existing controller value
            unchanged (presence-signal semantics, same pattern as
            ``completion_listeners``). Defaults to ``None`` (no change).
        tracker_capabilities: Comma-separated tracker roles (``planner``)
            granted to agents on this workstream, replacing the current set. ``""`` revokes them all; omitting the parameter
            (``None``) leaves them unchanged.
        default_use_tmux: When ``True``, coding-agent jobs on this workstream
            launch the agent subprocess inside a tmux session (a real
            controlling tty) by default. The per-job ``use_tmux`` flag
            still wins on a per-job basis. Same presence-signal
            semantics as ``dispatch_capable``: omitted leaves the
            workstream's existing default unchanged; an explicit
            ``False`` clears the opt-in. Defaults to ``None``
            (no change).
        max_wall_clock_hours: Ceiling on how long a single job on this
            workstream may run, in hours, before the controller stops
            launching further agent sessions for it. ``0`` disables the
            ceiling; a negative value clears the workstream's override so
            it returns to inheriting the controller default of six hours.
            Omitted (the default) leaves the existing setting unchanged.
        kind: Classification of this workstream for archival triage. One
            of ``"feature"``, ``"orchestrator"``, ``"standing"``. Empty
            string leaves the existing classification untouched; an
            unknown value is rejected by the controller.
        settled_ci_trigger: The GitHub CI the controller starts when a job
            on this workstream finishes with nothing to commit — the end of
            the review loop. ``"deployment:<environment>"`` creates a
            deployment of the branch (for this repository,
            ``"deployment:test"`` starts the test run of "Build and Test",
            which gates the merge); ``"workflow:<file>"`` dispatches that
            workflow. Started at most once per head commit. ``""`` clears
            it; omitted (``None``) leaves it unchanged. An unparseable value
            is rejected by the controller.
        model: REMOVED. The legacy ``model`` parameter is no longer accepted;
            passing it fails with a 400-style error. Use
            ``default_phase_config`` or ``phase_configs`` to set models.
        effort: REMOVED. The legacy ``effort`` parameter is no longer
            accepted. Use ``default_phase_config`` or ``phase_configs``.
        default_runner: REMOVED. The legacy ``default_runner`` parameter is no
            longer accepted. Use ``default_phase_config='{"runner": "..."}'``.
        runners: REMOVED. The legacy ``runners`` map is no longer accepted.
            Use ``phase_configs`` (per-phase) or ``default_phase_config``.

    Returns:
        Dictionary confirming the update.
    """
    server._require_scope("write")
    # Controller-side enforcement: a job-scoped agent on a workstream
    # that is not dispatch-capable cannot update workstreams. The
    # harness-CSV half of the contract is in
    # ``McpConfigBuilder.buildAllowedTools``; this is the backstop
    # for either harness. Admin / operator
    # callers (no caller workstream bound) are always permitted.
    server._require_dispatch_capable()
    err = server._reject_removed_config_params(
        model=model, effort=effort, default_runner=default_runner, runners=runners)
    if err:
        return err
    err = server._check_short_strings(
        workstream_id=workstream_id, default_branch=default_branch,
        base_branch=base_branch, repo_url=repo_url,
        planning_document=planning_document, channel_name=channel_name,
    )
    if err:
        return err
    err = server._check_length(plan_instructions, "plan_instructions", server.MAX_CONTENT_LEN)
    if err:
        return err
    parsed_default_phase_config, default_pc_err = server._parse_default_phase_config_json(default_phase_config)
    if default_pc_err:
        return default_pc_err
    parsed_phase_configs, phase_configs_err = server._parse_phase_configs_json(phase_configs)
    if phase_configs_err:
        return phase_configs_err
    # Archived workstreams are read-only: history stays queryable but the
    # configuration is frozen. Resolving an archived workstream's ownership
    # now succeeds, so this explicit refusal is what keeps config edits off
    # an archived workstream. Unarchive it first to change it.
    archived_err = server._archived_workstream_error("update configuration", workstream_id)
    if archived_err:
        return archived_err
    server._require_workstream_in_scope(workstream_id)
    server._audit("workstream_update_config", workstream_id=workstream_id)

    payload = {}
    if default_branch:
        payload["defaultBranch"] = default_branch
    if base_branch:
        payload["baseBranch"] = base_branch
    if repo_url:
        payload["repoUrl"] = repo_url
    if planning_document:
        payload["planningDocument"] = planning_document
    if plan_instructions:
        payload["planInstructions"] = plan_instructions
    if channel_name:
        payload["channelName"] = channel_name
    if required_labels:
        labels_map = server._parse_required_labels(required_labels)
        if labels_map:
            payload["requiredLabels"] = labels_map
    if dependent_repos:
        repos_list = server._parse_dependent_repos(dependent_repos)
        if repos_list:
            payload["dependentRepos"] = repos_list
    # completion_listeners is treated as a presence signal: an empty
    # value means "do not change," while a populated value (even one
    # that parses to an empty list) means "clear the listener list."
    # We forward an empty list explicitly when the field is present
    # so the controller can distinguish "no change" (omitted) from
    # "set to empty" (passed).
    if completion_listeners:
        listeners_list = server._parse_completion_listeners(completion_listeners)
        payload["completionListeners"] = listeners_list
    channel_fields, channel_err = channel_tools.channel_config_payload(
        subscribed_channels, syndication_channels)
    if channel_err:
        return channel_err
    if "subscribedChannels" in channel_fields:
        payload["subscribedChannels"] = channel_fields["subscribedChannels"]
    if "syndicationChannels" in channel_fields:
        payload["syndicationChannels"] = channel_fields["syndicationChannels"]
    # Use `is not None` so that an empty-dict clear signal ({}) is forwarded.
    if parsed_default_phase_config is not None:
        payload["defaultPhaseConfig"] = parsed_default_phase_config
    if parsed_phase_configs is not None:
        payload["phaseConfigs"] = parsed_phase_configs
    # dispatch_capable uses an Optional default so a caller that does
    # not pass the field ("no change") is distinguishable from a caller
    # that explicitly passes ``False`` ("revoke"). The controller's
    # ``JsonFieldExtractor.hasField`` check on the body side mirrors
    # this presence signal: when the field is omitted the workstream's
    # existing value is preserved; when the field is present the body
    # value (true or false) wins.
    if max_wall_clock_hours is not None:
        payload["maxWallClockHours"] = int(max_wall_clock_hours)
    if dispatch_capable is not None:
        payload["dispatchCapable"] = bool(dispatch_capable)
    if tracker_capabilities is not None:
        caps, err = _parse_tracker_capabilities(tracker_capabilities)
        if err:
            return err
        payload["trackerCapabilities"] = caps
    # default_use_tmux follows the same Optional-presence pattern as
    # dispatch_capable: omitted = no change, ``False`` = clear the
    # workstream-level tmux opt-in, ``True`` = opt the workstream in.
    if default_use_tmux is not None:
        payload["defaultUseTmux"] = bool(default_use_tmux)
    # kind uses presence semantics: empty string means "no change"; any
    # populated value (including a recognised name) is forwarded verbatim.
    # The controller rejects unknown values with a 400, so a typo surfaces
    # at the call site rather than as a silently broken lifecycle verdict.
    if kind:
        payload["kind"] = kind
    # settled_ci_trigger: presence signal; "" clears, None leaves it unchanged.
    if settled_ci_trigger is not None:
        payload["settledCiTrigger"] = settled_ci_trigger

    if not payload:
        return {
            "ok": False,
            "error": "No fields to update. Provide at least one field.",
            "next_steps": [
                "Specify fields to update: default_branch, base_branch, "
                "repo_url, planning_document, plan_instructions, channel_name, "
                "required_labels, dependent_repos, default_phase_config, "
                "or phase_configs",
            ],
        }

    result = server._controller_post(
        f"/api/workstreams/{quote(workstream_id, safe='')}/update",
        payload,
    )

    if result.get("ok"):
        result["next_steps"] = [
            "Use workstream_list to verify the updated configuration",
        ]
        if repo_url:
            result["next_steps"].append(
                "With repo_url set, pipeline tools (project_*) are now available"
            )
    else:
        result.setdefault("next_steps", [
            "Use workstream_list to verify the workstream_id is correct",
        ])

    return result


@mcp.tool()
def phase_config_explain(
    workstream_id: str,
    default_phase_config: str = "",
    phase_configs: str = "",
    fallback_default_phase_config: str = "",
    fallback_phase_configs: str = "",
) -> dict:
    """Explain how each phase's runner/model/effort/provider resolves for a workstream.

    A read-only diagnostic: for every phase it reports the resolved
    ``runner`` / ``model`` / ``effort`` / ``provider`` and, for each field,
    which precedence level supplied the value (``"job per-phase"``,
    ``"job default"``, ``"workstream per-phase"``, ``"workstream default"``,
    ``"fallback per-phase"``, ``"fallback default"``, ``"workspace per-phase"``,
    ``"workspace default"``, ``"controller default"``, or ``"none"``). Use it to
    understand why a phase runs with a given model, or to confirm a per-phase
    override took effect, without reading the raw workstream and workspace
    configuration by hand.

    The optional ``default_phase_config`` / ``phase_configs`` /
    ``fallback_*`` arguments let you preview a *hypothetical* submission: they
    are resolved exactly as ``workstream_submit_task`` would resolve them, on
    top of the workstream and workspace configuration, without submitting a
    job. Because resolution runs the same validation the submit path does, an
    unsupported model-for-runner or an incompatible provider is returned here
    as an ``error`` — so this tool doubles as a dry-run validator before you
    submit.

    This is a dedicated tool rather than a field on ``workstream_get_status``
    because that tool reports operational analytics (job counts, cost, turns),
    whereas this one resolves configuration and accepts hypothetical per-job
    overrides to preview a submission.

    Args:
        workstream_id: The workstream identifier (from ``workstream_list``).
        default_phase_config: Optional JSON object with ``runner`` / ``model`` /
            ``effort`` / ``provider`` keys, resolved as a hypothetical per-job
            default across all phases. Empty means "no per-job default".
        phase_configs: Optional JSON object mapping phase wire names to
            ``{runner, model, effort, provider}`` objects, resolved as
            hypothetical per-job per-phase overrides. Empty means "none".
        fallback_default_phase_config: Optional JSON object resolved as the
            per-job fallback default (applied only to phases the workstream
            leaves unset). Empty means "no fallback default".
        fallback_phase_configs: Optional JSON object mapping phase wire names to
            config objects, resolved as the per-job fallback per-phase overrides.
            Empty means "none".

    Returns:
        dict with ``ok=True``, ``workstreamId``, the resolved
        ``defaultPhaseConfig`` / ``phaseConfigs``, a ``phaseConfigResolution``
        map (per phase, each field's ``value`` and ``source``), an optional
        ``fallbackResolution`` (when a fallback was supplied), and an optional
        ``warnings`` list (e.g. an effort set for a runner that cannot honour
        it). On an unknown workstream or an invalid hypothetical configuration,
        ``ok=False`` with an ``error`` naming the problem.
    """
    server._require_scope("read")
    err = server._check_short_strings(workstream_id=workstream_id)
    if err:
        return err

    parsed_default, default_err = server._parse_default_phase_config_json(
        default_phase_config)
    if default_err:
        return default_err
    parsed_phases, phases_err = server._parse_phase_configs_json(phase_configs)
    if phases_err:
        return phases_err
    parsed_fallback_default, fb_default_err = server._parse_default_phase_config_json(
        fallback_default_phase_config, param_name="fallback_default_phase_config")
    if fb_default_err:
        return fb_default_err
    parsed_fallback_phases, fb_phases_err = server._parse_phase_configs_json(
        fallback_phase_configs, param_name="fallback_phase_configs")
    if fb_phases_err:
        return fb_phases_err

    server._require_workstream_in_scope(workstream_id)
    server._audit("phase_config_explain", workstream_id=workstream_id)

    payload: dict = {}
    if parsed_default:
        payload["defaultPhaseConfig"] = parsed_default
    if parsed_phases:
        payload["phaseConfigs"] = parsed_phases
    if parsed_fallback_default:
        payload["fallbackPhaseConfig"] = parsed_fallback_default
    if parsed_fallback_phases:
        payload["fallbackPhaseConfigs"] = parsed_fallback_phases

    result = server._controller_post(
        f"/api/workstreams/{quote(workstream_id, safe='')}/phase-config",
        payload,
    )
    if result.get("ok"):
        result.setdefault("next_steps", [
            "Use workstream_submit_task to submit a job with this configuration",
            "Use agent_options to list runners, phases, and model names",
        ])
    else:
        result.setdefault("next_steps", [
            "Use workstream_list to verify the workstream_id is correct",
            "Use agent_options to list valid runners and models",
        ])

    return result
