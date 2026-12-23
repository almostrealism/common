"""
Task submission for the AR Manager MCP server.

Separated from the other workstream tools because submission is the one
that dispatches work rather than describing or arranging it, and because
it is large enough on its own to push a combined module past the
file-length cap.

Split from ``workstream_tools`` for length; the conventions are the same.
"""

from typing import Optional

import server
import submit_preflight
from server import mcp


# PR CI labels that mean a coding agent is already working the branch, so a
# new job would collide with it. The labels themselves are written by
# tools/ci/pr-status-labels.py (its AUTO_REVIEW / AUTO_FIX / IMPLEMENTING
# constants); they are duplicated here because that script is under the
# CI-file lock and in a different package, and ar-manager already hard-codes
# the label strings in the github_pr_labels docstrings. A constant-intent
# test pins this set to the three agent-working labels, so a future rename on
# either side is a conscious edit rather than a silent drift.
AGENT_DISPATCHED_PR_LABELS = ("ci: auto-review", "ci: auto-fix", "ci: implementing")


def _agent_dispatched_labels(raw_pr: dict) -> tuple:
    """Extract a PR's label names and the agent-dispatched subset.

    ``raw_pr["labels"]`` is a list of label *objects* (each with a ``name``),
    as the GitHub PR payload returns them. The agent-dispatched subset is the
    intersection with :data:`AGENT_DISPATCHED_PR_LABELS`, which each mean a
    coding agent has already been dispatched to the branch. Shared by the
    submit-time collision guard and the read tools that surface the labels.

    Args:
        raw_pr: The raw GitHub pull-request object.

    Returns:
        ``(label_names, agent_dispatched_label_names)``.
    """
    labels = [label.get("name") for label in (raw_pr.get("labels") or [])
              if isinstance(label, dict)]
    agent = [name for name in labels if name in AGENT_DISPATCHED_PR_LABELS]
    return labels, agent


@mcp.tool()
def workstream_submit_task(
    prompt: str = "",
    job_type: str = "",
    command: str = "",
    workstream_id: str = "",
    target_branch: str = "",
    repo_url: str = "",
    create_workstream_if_missing: bool = False,
    description: str = "",
    max_turns: int = 0,
    max_budget_usd: float = 0.0,
    protect_test_files: bool = False,
    enforce_changes: bool = False,
    max_enforce_changes_retries: int = -1,
    auto_create_pr: bool = False,
    create_pr_as_draft: bool = False,
    started_after: str = "",
    required_labels: str = "",
    deduplication_mode: str = "",
    max_deduplication_passes: int = 0,
    organizational_placement_enabled: bool = False,
    object_oriented_review_enabled: bool = True,
    hpc_design_review_enabled: bool = True,
    retrospective_enabled: bool = False,
    falsification_enabled: bool = False,
    use_tmux: Optional[bool] = None,
    max_wall_clock_hours: Optional[int] = None,
    sensitive_file_protection_enabled: bool = True,
    accepted_merge_resolutions: str = "",
    skip_agent_permission_prompts: bool = False,
    review_enabled: bool = True,
    max_review_passes: int = 0,
    post_completion_command: str = "",
    post_completion_timeout_seconds: int = 0,
    max_post_completion_passes: int = 0,
    delay_seconds: int = 0,
    default_phase_config: str = "",
    phase_configs: str = "",
    fallback_default_phase_config: str = "",
    fallback_phase_configs: str = "",
    allow_commit_language: bool = False,
    collaborative: bool = False,
    self_notify: bool = False,
    # Removed legacy config parameters (model / effort / default_runner /
    # runners). Declared without type hints so they stay out of the tool's
    # declared parameter schema while still being captured here for a clear
    # rejection error — see _reject_removed_config_params. They keep their
    # original positions so an existing positional call still binds to them,
    # which is why any genuinely new parameter is appended after them.
    model="",
    effort="",
    default_runner="",
    runners="",
    inactivity_timeout_seconds: Optional[int] = None,
    allow_pr_instruction: bool = False,
    # Removed: kept only so a caller still passing it is refused by name
    # (submit_preflight.removed_queue_flag_refusal), like model/effort above.
    queue_behind_inflight=False,
    concurrent_on_branch: bool = False,
    task_id: str = "",
    deliverable: str = "",
    queue_on_branch: bool = False,
    run_if_ahead_fails: bool = False,
) -> dict:
    """Submit a coding task to a FlowTree agent.

    The task prompt is sent to an available agent, which will execute it
    using Claude Code. The agent inherits the workstream's configuration
    (branch, repo, environment, allowed tools).

    Two job types are supported:
    - The default coding-agent job runs Claude Code against the repository
      using ``prompt``.
    - A shell-command job (``job_type="shell"`` or simply providing
      ``command``) clones the repository (and optionally checks out a
      branch), runs a single shell command in that working directory, and
      publishes the command's stdout/stderr and exit code as a workstream
      message. It never commits or pushes, so it is suited to read-only
      commands such as running tests, builds, or inspection commands.

    You can resolve the target workstream by either:
    - Providing workstream_id explicitly
    - Providing target_branch (matched against registered workstreams)

    RULE, NO BYPASS -- test execution limits: neither ``prompt`` nor
    ``command`` nor ``post_completion_command`` may instruct or run a
    full/whole/entire test suite, a module's whole suite, or a CI shard
    (``AR_TEST_GROUP``/``AR_TEST_GROUPS``). A Maven command must select a
    bounded set of tests via ``-Dtest`` (at most 5 classes and 40
    ``Class#method`` tests, no wildcard or other unbounded selector); a
    pytest command must select explicit ``.py`` test files or
    ``file.py::test_name`` node ids (at most 5 files and 40 node ids, never
    a directory or no path at all). This is checked
    mechanically on every submission --
    see ``tools/mcp/manager/execution_limits.py`` for the full rule
    and the incident that made it a hard requirement. There is no operator
    escape hatch, unlike ``allow_commit_language`` below.

    Args:
        prompt: The task description for the coding agent. Required for the
            default coding-agent job; ignored for a shell-command job. Be
            specific about what files to change, what behavior to implement,
            and any constraints. May not instruct the agent to run a broad
            test set (see RULE above) -- ask for a bounded selection (a class,
            a few classes, or named methods up to the caps) instead, or leave
            verification to CI.
        job_type: The job type to submit. Empty (default) or "coding" submits
            a coding-agent job; "shell" submits a shell-command job that runs
            ``command``. Providing ``command`` implies "shell".
        command: The shell command to run for a shell-command job. Required
            when job_type="shell" (or when used to imply a shell job); ignored
            for a coding-agent job. Subject to the same test-execution-limits
            RULE as ``post_completion_command`` above -- no full/whole test
            suite, module suite, or CI shard.
        workstream_id: Explicit workstream to submit to (from workstream_list).
        target_branch: Git branch to resolve workstream by (alternative to
            workstream_id). Must be paired with ``repo_url`` when more than
            one registered workstream uses the same default branch on
            different repositories — otherwise the controller rejects the
            submission as ambiguous. A workspace-scoped token may submit by
            branch when the workstream it resolves to is in its scope, or,
            for a new branch, when ``repo_url`` names a repository its
            workspace covers.
        repo_url: Repository URL used to disambiguate ``target_branch`` when
            several workstreams share the same branch name across different
            repositories. Optional when ``workstream_id`` is given or when
            ``target_branch`` is unique across all workstreams. Required with
            ``create_workstream_if_missing``. The form does not matter for
            lookup (SSH, HTTPS, and suffix-less URLs for one repository all
            match), but a workstream created from it is cloned from it, so
            pass the URL the agent can clone.
        create_workstream_if_missing: Resolve ``target_branch`` and
            ``repo_url`` to a workstream when one exists. Through this tool the
            controller never registers one as a side effect: a submission for a
            branch with no workstream is refused (``registration-required``),
            because every registration made through ar-manager passes the
            registration gate of ``workstream_register``, which records the
            justification and refuses work that already has a home. Carry the
            work on the existing workstream it belongs to (pass its
            ``workstream_id``, changing its branch with
            ``workstream_update_config`` if needed). CI's own automated
            submissions reach the controller directly and are unaffected.
        description: Short human-readable description of the task (shown
            in Slack notifications).
        max_turns: Maximum Claude Code turns (0 = use workstream default).
            A value above the workstream's own limit is clamped to it; the
            response's ``clampedLimits`` names what was clamped.
        max_budget_usd: Maximum cost in USD (0 = use workstream default).
            Clamped to the workstream's limit like ``max_turns``.
        protect_test_files: If true, the harness keeps every test method that
            exists on the base branch exactly as it is (new tests and
            helpers are still allowed). Use it for a job sent to make failing
            tests pass; every branch is otherwise held to
            test-integrity-check, which allows editing a test but not
            weakening it.
        enforce_changes: If true, the job must produce a change. A run that
            leaves none is re-run (up to ``max_enforce_changes_retries``), and
            a job that still commits nothing once that cap is spent ends
            DEGRADED rather than SUCCESS.
        max_enforce_changes_retries: Cap on how many times an
            ``enforce_changes`` job is re-run, over the whole job, when a run
            left no change. 0 means never re-run: an empty result is reported
            DEGRADED at once. Negative (the default) leaves the controller's
            default in place.
        auto_create_pr: If true, the controller opens a pull request for the
            job's branch against its base branch when the job succeeds, using
            the job's commit message as the title and description — what the
            CI-submitted planning and QA rounds do. Leave it off for work that
            continues on a branch which already has a pull request. This is the
            only way the controller opens a job's pull request; coding agents
            do not reliably open pull requests themselves, so a prompt telling
            the agent to open one while this flag is false is refused unless
            the caller deliberately overrides with ``allow_pr_instruction``
            (see that parameter). A job can still open its own pull request
            when ``allow_pr_instruction`` is set — that is the exceptional case
            the override exists for.
        create_pr_as_draft: If true, the pull request opened by
            ``auto_create_pr`` is a draft — the convention that it carries only
            a plan awaiting the owner's approval. Marking the PR ready for
            review is what approves the plan and starts implementation. Has no
            effect unless ``auto_create_pr`` is also set. Leave it off for a job
            whose PR is real work meant to be merged as it stands.
        started_after: Epoch milliseconds timestamp. If a newer job already
            exists on the workstream, the submission is skipped and the
            response includes ``skipped: true``. Used by CI pipelines to
            avoid stale auto-resolve jobs colliding with explicit submissions.
        required_labels: Node labels required to execute this job. Accepts
            either comma-separated key:value pairs (e.g.,
            "platform:macos,gpu:true") or a JSON object (e.g.,
            '{"platform": "macos", "gpu": "true"}'). Only Nodes with matching
            labels will execute the job.
        deduplication_mode: Post-work deduplication behaviour. Disabled by
            default (empty string leaves the server default of "none" in
            effect). Pass ``"local"`` to run an inline Claude Code session
            that removes duplicate methods before committing — safe for
            iterative testing, no extra jobs spawned. Use ``"spawn"`` to
            submit a separate follow-up job to the same workstream after
            committing (requires workstream URL). Recommended for final
            pre-merge cleanup: ``deduplication_mode="local"``.
        max_deduplication_passes: Maximum number of deduplication correction
            sessions per job. 0 (default) uses the server-side default of 2.
            Each pass runs a full agent session which adds time and cost; the
            cap lets you trade some thoroughness for predictable cost across
            multi-job workstreams where the audit re-runs from scratch on each
            job. Set to 1 for trivial follow-up jobs unlikely to introduce
            duplication. Set higher (e.g. 5) for first-time large feature work
            where thoroughness matters. Has no effect when deduplication is
            disabled.
        organizational_placement_enabled: When ``True``, activates the
            organizational placement rule after the primary phase. The agent
            is prompted to verify that any new files are placed at the correct
            level of the module hierarchy. Disabled by default to keep routine
            exploratory jobs cheaper. Enable for final pre-merge cleanup jobs
            where placement correctness matters.
        object_oriented_review_enabled: Activates the object-oriented design
            review after the content rules. A cheap, deterministic risk gate
            inspects each changed production class's diff and only the classes
            it flags (new classes, new statics, added instanceof/casts,
            assertive names like ``*Util``/``*Helper``/``*Model``/``*Block``/
            ``*Config``, lambdas wired into framework types, public methods
            taking a collaborator the receiver already holds) are reviewed,
            together in one session, mandated to fix design violations.
            Verdicts persist per branch keyed by content hash, so an unchanged
            class is not reviewed twice. Enabled by default (the gate keeps it
            cheap); only takes effect while ``review_enabled`` is also ``True``.
            Pass ``False`` to switch it off for a job.
        hpc_design_review_enabled: Activates the adversarial HPC design
            review after the object-oriented review. A deterministic risk gate
            (no model call) reads each changed class's diff for the call shapes
            behind the project's HPC design rules: a device, context or memory
            provider taken from ``Hardware`` or data moved with
            ``moveTo*Memory``/``reallocate``; ``evaluate()`` or
            ``get().run()`` below the top of the call stack; element-wise
            ``toDouble``/``setMem``/``toArray`` loops and Java arithmetic on
            collection values; ``Process.isolated``/``isolate()`` by hand;
            ``Features.getInstance()``; a new type, or a method beside one of
            the same or a similar name; and ``Assume``/``@Disabled`` or other
            skips added to tests. When nothing is flagged it costs no session.
            When something is, one session brainstorms branch-specific ways the
            diff could break those rules while looking compliant, and a fresh
            session, given only the resulting hypotheses, hunts for them:
            clearing one needs a ``file:line`` citation, and confirmed
            violations are fixed in the code, never exempted. Verdicts persist
            per branch keyed by content hash. Enabled by default; only takes
            effect while ``review_enabled`` is also ``True``. Pass ``False`` to
            switch it off for a job.
        retrospective_enabled: When ``True``, activates the retrospective phase
            after all other phases. A separate agent session analyzes the
            primary phase transcript for tool-use and context-efficiency
            improvement opportunities, emitting findings as memories. The
            phase produces no code changes. Disabled by default. The
            recommended default model for this phase is ``sonnet`` or
            stronger, since analyzing a transcript benefits from strong
            reasoning. Configure via
            ``phase_configs='{"retrospective":{"model":"sonnet"}}'``.
        falsification_enabled: When ``True``, activates the falsification phase
            after the primary session and before the enforcement rules. A
            separate agent session extracts the primary attempt's load-bearing
            behavioural claims and the captured evidence bearing on each; the
            controller then settles each claim mechanically and BOUNCES the job
            back to a fresh primary run when captured evidence refutes a claim
            (bounded by a bounce budget). v1 settles claims only from captured
            artifacts and source — it does not emit probes, so a claim that can
            only be settled by running something on an unavailable configuration
            is reported UNSETTLED rather than confirmed. Disabled by default.
            Configure the analysis model via
            ``phase_configs='{"falsification":{"model":"sonnet"}}'``.
        use_tmux: Per-job override for tmux-backed launch, using presence
            semantics. When ``True``, the agent subprocess is launched inside a
            tmux session (a real controlling tty) instead of as a direct child
            process; when ``False``, it is forced to a direct launch even if the
            workstream's ``default_use_tmux`` is on. Leave unset (``None``, the
            default) to inherit the workstream default and the
            ``AR_AGENT_USE_TMUX`` environment variable. Because the value is
            only forwarded when explicitly set, an explicit ``False`` reaches
            the controller and overrides the workstream default. Falls back to a
            direct launch with a warning if ``tmux`` is not on the node's PATH.
        max_wall_clock_hours: Per-job ceiling on total elapsed wall-clock time,
            in hours, after which the controller stops launching further agent
            sessions for this job. Overrides the workstream's
            ``max_wall_clock_hours``, which in turn overrides the controller
            default of six hours. ``0`` disables the ceiling for this job.
            Leave unset (``None``, the default) to inherit. Must be ``0`` or
            greater — a negative value is rejected rather than forwarded,
            because the controller would read it as a negative duration and
            disable the ceiling without saying so. (``workstream_update_config``
            does accept a negative value, where it means "clear this
            workstream's override"; there is no equivalent meaning per job.)
            This is the ceiling
            that bounds a job which has stopped making progress rather than one
            that is doing too much: turn and dollar ceilings do not advance
            while a worker sits wedged on a network call.
        sensitive_file_protection_enabled: When ``True`` (the default), the
            per-job sensitive-file protections are active: harness-side
            test-file / CI-file staging is blocked, the ``TestHidingAudit``
            runs as part of ``validateChanges``, and no bypass trailer is
            appended to the commit message. Set to ``False`` ONLY for an
            operator-authorized job that legitimately needs to modify
            protected files (e.g. a job that intentionally edits a base-branch
            test or updates a policy validator). When ``False``, the controller
            pre-signs a per-job HMAC bypass token using ``AR_AGENT_BYPASS_SECRET``;
            the harness appends a ``Sensitive-File-Bypass`` trailer to the
            commit message after stripping any agent-supplied instance, and CI
            verifies the signature with the same secret. The agent cannot
            forge or substitute the bypass because it does not have access to
            the signing secret. This flag is operator-controlled at job
            submission time and is NEVER settable by the agent itself.
            It acts only on the harness side (staging and the commit
            trailer); it never reaches the agent subprocess. On its own it
            does NOT let the agent write under ``.claude/hooks/`` or
            ``.claude/settings.json``: the agent runtime still refuses those
            writes ("... which is a sensitive file"). A job that must edit
            that tooling also needs ``skip_agent_permission_prompts=True``,
            or a workstream whose agent-permission-bypass branch prefixes
            match its target branch.
        accepted_merge_resolutions: Comma-separated repository-relative
            paths whose merge resolution the owner has reviewed and accepts.
            When a job merging the base branch fails because the staging
            guardrails rejected the agent's resolution of a path both sides
            changed, the failure names the paths and pushes the agent's whole
            resolution to a ``rescue/<jobId>`` branch. Re-submitting with
            those paths here makes the harness commit the agent's resolution
            of exactly those paths instead of failing. A path in a
            dependent repository is named ``<repository>:<path>``, where
            ``<repository>`` is the dependent checkout's directory name (the
            failure prints this form); a plain path names the primary
            repository only. The controller signs
            the grant with ``AR_AGENT_BYPASS_SECRET`` (a grant it cannot sign
            is dropped) and the commit records it in a
            ``Merge-Resolution-Accepted`` trailer. CI's own locks still apply.
            Operator-only, like ``sensitive_file_protection_enabled=False``:
            an in-flight coding agent cannot set it. Empty (default) accepts
            nothing.
        skip_agent_permission_prompts: When ``True``, this one job's agent
            session is launched with the agent runtime's interactive
            permission prompts bypassed (for Claude Code,
            ``--permission-mode bypassPermissions``). A headless session has
            no human to answer a prompt, so without this the runtime denies
            every write it would otherwise ask about — notably anything under
            ``.claude/`` (``settings.json``, ``hooks/``), which it treats as
            sensitive. Set it only for a job whose task is to change that
            tooling: the grant also lets the session rewrite the guardrails it
            runs under. It applies to this job alone and is never inherited by
            later jobs on the workstream. Like
            ``sensitive_file_protection_enabled=False`` it is operator-only:
            an in-flight coding agent cannot set it. Default ``False``.
        review_enabled: When ``True`` (the default), a second-pass review
            session runs after the primary phase. The reviewer is told to
            make surgical fixes only when unambiguous and to defer
            anything substantial via a ``review-followup`` memory plus an
            inline ``TODO(review):`` code comment. Route the review phase
            to a cheaper runner (e.g. opencode against a local model)
            with ``phase_configs='{"review":{"runner":"opencode"}}'``. Set
            to ``False`` to skip the review phase entirely for this job.
        max_review_passes: Maximum number of review correction sessions per
            job. 0 (default) uses the server-side default of 1. The review
            rule is single-pass by design; raising this only matters if
            you want the same reviewer to see its own changes on a second
            pass, which is rarely useful.
        post_completion_command: Shell command run after the agent declares its
            work done. If the command exits non-zero, the agent receives a
            correction session showing the output and is asked to fix the
            failure. The loop continues until the command exits zero or max
            retries is exhausted. Examples:

            - Run a single test method:
              ``"mvn -pl flowtree/runtime test -Dtest=NotifierRegistryTest#testFoo"``
            - Run a pytest node id:
              ``"cd tools/mcp/manager && pytest tests/test_secrets.py::test_render"``
            - Run a custom script: ``"bash scripts/verify-foo.sh"``

            The command runs on the agent's host with the agent's privileges.
            It is NOT sandboxed — treat it like any other trusted instruction.
            Empty string (default) disables the feature.

            RULE, NO BYPASS: this command may never run a full/whole test
            suite, a module's whole suite, or a CI shard. Concretely, it is
            rejected when it runs a Maven test-executing phase
            (test/integration-test/verify/install/package/deploy) without an
            explicit ``-Dtest=Class#method`` selector (a bare
            ``-Dtest=Class`` also counts as too broad), when it references
            ``AR_TEST_GROUP``/``AR_TEST_GROUPS`` in any form, or when it runs
            pytest with no path, against a directory, or above the caps
            instead of a bounded selection of explicit ``.py`` files or node
            ids (``file.py::test_name``; at most 5 files and 40 node ids).
            ``mvn install -DskipTests`` is
            a build, not a test run, and remains allowed. This mirrors the
            same-named rule on ``command`` for a shell-command job. See
            ``tools/mcp/manager/execution_limits.py``.
        post_completion_timeout_seconds: Maximum seconds to wait for the
            post-completion command before killing it and treating the run as a
            failure. 0 (default) uses the server-side default of 1800 seconds
            (30 minutes). Rejected if greater than 2400 (40 minutes) -- broad
            verification belongs to CI, not a post-completion gate.
        max_post_completion_passes: Maximum number of post-completion correction
            sessions per job. 0 (default) uses the server-side default of 3.
            Each pass runs a full agent session; without a cap a single flaky
            gate command can exhaust the entire context budget. Set to 1 for
            commands that should not be retried at all. Set higher (e.g. 5) when
            the gate is known to be flaky but eventually converges. Has no
            effect when ``post_completion_command`` is empty.
        delay_seconds: Number of seconds to wait before making the job visible
            to workers. The job is accepted immediately (and a job_id returned)
            but stays in a pending state until the delay elapses. Workers will
            not pick it up until then. Cancellation works normally during the
            pending period. 0 (default) means dispatch immediately.
        default_phase_config: Per-phase default configuration as a JSON object
            string with optional ``runner`` / ``model`` / ``effort`` /
            ``provider`` keys. Applies to every phase that does not have a
            dedicated entry in ``phase_configs``. Sets the job-level default
            ``PhaseConfig``. Empty (default) inherits the workstream-level
            default. Example::

                '{"runner": "opencode", "model": "qwen3-coder:exacto",
                  "effort": "medium", "provider": "openrouter"}'

        phase_configs: Per-phase configuration overrides as a JSON object
            whose keys are phase wire names (``"primary"``, ``"enforce-changes"``,
            ``"review"``, ``"deduplication"``, ``"organizational-placement"``,
            ``"maven-dependency-protection"``, ``"post-completion"``,
            ``"commit-message"``, ``"git-tampering-restart"``,
            ``"push-conflict-resolution"``, ``"retrospective"``,
            ``"falsification"``) and whose values are
            ``{runner, model, effort, provider}`` objects (all keys optional).
            Each named phase overrides ``default_phase_config``
            field-by-field. Example::

                '{"review": {"model": "claude-opus-5-5", "effort": "high"},
                  "commit-message": {"runner": "opencode"}}'

            Empty (default) inherits the workstream-level configuration.
            Unknown phase names are rejected client-side with a clear error.
        fallback_default_phase_config: A fallback default ``PhaseConfig`` as a
            JSON object string with optional ``runner`` / ``model`` /
            ``effort`` / ``provider`` keys. Unlike ``default_phase_config``
            (which wins over the workstream), the fallback applies ONLY to
            phases the target workstream leaves unset — a phase whose
            workstream-level config is set, or any phase when the workstream
            has its own default, keeps the workstream's choice and ignores the
            fallback. Use it to run CI-submitted jobs on a cheaper setup
            without overriding a workstream an owner configured on purpose.
            A fallback naming ``provider=openrouter`` needs the workspace's
            ``openrouter-api-key`` secret; the opencode runner resolves the key
            when the job starts, so a missing secret surfaces as a runtime job
            failure rather than a submission rejection (submission validates
            only the runner/model/provider combination). Empty (default) sends
            no fallback and resolution is unchanged. Example::

                '{"runner": "opencode", "model": "z-ai/glm-4.6",
                  "provider": "openrouter"}'

        fallback_phase_configs: Per-phase fallback overrides as a JSON object
            mapping phase wire names to ``{runner, model, effort, provider}``
            objects, mirroring ``phase_configs`` but at the fallback level. A
            fallback entry applies as a whole only to a phase the workstream
            leaves unset. Empty (default) sends no per-phase fallback.
        model: REMOVED. The legacy ``model`` parameter is no longer accepted;
            passing it fails with a 400-style error. Use
            ``default_phase_config`` or ``phase_configs`` to set models.
        effort: REMOVED. The legacy ``effort`` parameter is no longer
            accepted. Use ``default_phase_config`` or ``phase_configs``.
        default_runner: REMOVED. The legacy ``default_runner`` parameter is no
            longer accepted. Use ``default_phase_config='{"runner": "..."}'``.
        runners: REMOVED. The legacy ``runners`` map is no longer accepted.
            Use ``phase_configs`` (per-phase) or ``default_phase_config``.
        allow_commit_language: Escape hatch for the commit-language linter.
            By default (``False``), the prompt is scanned for phrases that
            imply the agent controls git commits (e.g. "Commit 1: do X",
            "commit this before starting") and the submission is rejected if
            any are found. Set to ``True`` only when the prompt legitimately
            contains such language (e.g. quoting an existing commit message or
            convention) and restructuring is not feasible. Most callers should
            restructure the prompt instead of opting out.
        collaborative: When ``True``, the submitted agent is told to work
            with you rather than alone: it announces readiness with
            ``send_message`` once it has carried out whatever preparatory
            steps ``prompt`` describes, then waits for your instructions
            with ``await_message``, acting on each in turn until you tell
            it to stop. Combine with ``required_labels="hostname:<name>"``
            to hold that conversation with an agent on a particular
            machine. You reach it by calling ``send_message`` on the same
            workstream, and hear from it with ``await_message``. Defaults
            to ``False``, which submits an ordinary one-shot job.
        self_notify: When True, this job's own workstream is woken with a
            follow-up coding-agent job when the command completes -- use
            this to launch a long-running command and resume automatically
            instead of polling. Only valid for a shell-command job; rejected
            for a coding-agent job, which can already submit its own
            follow-up as its last action. Unlike a standing completion
            listener (workstream_register's completion_listeners), this is a
            one-shot, per-job opt-in consumed by this single command's
            completion -- it does not register anything on the workstream,
            so it cannot create the standing self-listener loop that
            registering a workstream as its own listener would. Defaults to
            False.
        inactivity_timeout_seconds: Per-job silence budget, in seconds: how
            long an agent session may produce no output before the inactivity
            watchdog destroys it. It can only shorten the runner's own budget
            (about 35 minutes for Claude Code); a longer value is held to the
            runner's when the job launches. Leave unset (``None``) to use the
            runner's. Must be positive.
        allow_pr_instruction: Escape hatch for the pull-request-instruction
            linter, worded like ``allow_commit_language``. By default
            (``False``), when ``auto_create_pr`` is off the prompt is scanned
            for instructions telling the agent to open, create or raise a pull
            request (e.g. "open a PR against master") and the submission is
            rejected if any are found. Set to ``True`` only for the rare job
            that must open a pull request itself. Most callers should set
            ``auto_create_pr`` instead and remove the instruction from the
            prompt. Has no effect when ``auto_create_pr`` is set, since the
            phrase is harmless then and the check is skipped.
        queue_behind_inflight: REMOVED. It never queued or waited; it only
            skipped the collision guard. Passing it is refused. Use
            ``concurrent_on_branch`` to run alongside in-flight work on
            purpose, or ``queue_on_branch`` to run after it.
        concurrent_on_branch: Submit even when the target branch already has
            work in flight — an active job (``RUNNING``/``UNRESPONSIVE``), a
            pending job (``SUBMITTED`` or ``LOST``), or an open pull request
            carrying an agent-dispatched CI label (``ci: auto-review`` /
            ``ci: auto-fix`` / ``ci: implementing``). By default such a
            submission is refused, because two jobs on one branch race to push
            it. Setting this does not wait or order anything: the new job
            starts now, beside the other one. Set it only for jobs known to
            touch disjoint files; the choice is recorded in the action log and
            sent to the controller, which then never queues the job. To run
            after the in-flight work instead, use ``queue_on_branch``.
        task_id: The complete id of the tracker task this job serves, copied
            from a tool result. When given, the submission is refused if the
            task does not exist, is closed or declined, or if the workstream
            it is linked to already has a pull request that merged after the
            task was last updated. Pass it for every job that works a task, so
            the check runs and the link is recorded. Without it, every task the
            prompt names beside the word "task" gets the same check.
        deliverable: What the job must publish: ``commit`` (a pushed commit),
            ``commit:<path-glob>`` (a pushed commit touching a matching path,
            e.g. ``commit:docs/research/hpc/**`` for research output) or
            ``report`` (nothing to publish). A job that ends without its
            deliverable is FAILED with ``deliverableMissing=`` in its error.
            Empty declares nothing, and a clean exit is then success whatever
            was published.
        queue_on_branch: Run this job after the work in flight on its
            repository branch instead of being refused. The controller holds
            the queue: it accepts the job now, records it behind every running
            or pending job of every workstream that commits to the branch (and
            behind anything already queued there), and starts it, through the
            ordinary submit path, when the branch is free. Queued jobs on a
            branch start one at a time in submission order, and the queue
            survives controller and worker restarts. When nothing is in flight
            the job starts at once. A queued submission answers ``queued=True``
            with a ``queueId`` (not a job id), its ``position`` and what it
            waits on (``behindJobId`` / ``behindQueueId``); ``workstream_get_job``
            with the ``queueId`` and ``workstream_get_status`` (``queued_jobs``)
            show it, and once started the entry names the job as
            ``startedJobId``. Cannot be combined with ``concurrent_on_branch``.
            Not for shell-command jobs, which never commit. Refused, as without
            it, when the branch's open pull request carries an agent-dispatched
            label but no job is in flight for the queue to wait on.
        run_if_ahead_fails: With ``queue_on_branch``, start the job even when
            the job ahead of it ended without success (``FAILED``,
            ``BLOCKED``, ``CANCELLED``, ``DEGRADED``). By default (``False``)
            the queued job is held in that case and the workstream is told
            why; it then waits until the owner or an orchestrator releases or
            withdraws it. A job ahead that is ``LOST`` holds the queued job
            either way, because a lost job can still start.

    Returns:
        Dictionary with job_id and workstream_id on success, or, for a job
        accepted into the branch's queue, ``queued=True`` with ``queueId``,
        ``position`` and ``behindJobId`` / ``behindQueueId``.
    """
    server._require_scope("submit")
    # In-flight agent guard for the operator-only flags. When this tool is
    # called from inside a running agent session (the caller has a
    # workstream-bound armt_tmp_ HMAC token), the agent must never be able
    # to widen what a delegated job may change. Both flags below do exactly
    # that, so only a bearer without a workstream binding (an
    # admin/operator) may set them. Their defaults are the safe values, so
    # this is a no-op for callers that leave them alone. Each rejection
    # writes a local audit entry, because an attempt to widen a delegated
    # job's capabilities is exactly what the audit log exists to record. The
    # guard therefore runs FIRST, before any other request validation: a
    # check that returned earlier (an empty prompt, a missing workstream_id)
    # would let the attempt be rejected without being recorded. Running
    # first also keeps it ahead of workspace-scope resolution (which may
    # refresh the workspace map from the controller), so a rejected call
    # never contacts the controller at all.
    caller_workstream_id = server._get_token_workstream_id()
    if caller_workstream_id and not sensitive_file_protection_enabled:
        return _operator_only_rejection(
            caller_workstream_id, workstream_id,
            "sensitive_file_protection_enabled=False",
            "opting out of sensitive-file protection for a delegated job would "
            "let the agent self-authorise a controller-signed bypass HMAC for "
            "that other workstream",
            "Leave sensitive_file_protection_enabled at its default (True) and re-submit",
        )
    if caller_workstream_id and accepted_merge_resolutions.strip():
        return _operator_only_rejection(
            caller_workstream_id, workstream_id,
            "accepted_merge_resolutions",
            "accepting a merge resolution the guardrails rejected is the "
            "owner's decision, and letting an agent request it would let the "
            "agent self-authorise a controller-signed acceptance",
            "Leave accepted_merge_resolutions empty and re-submit",
        )
    # This parameter is named skip_ rather than bypass_ even though the wire
    # field and the Java side both call it bypassAgentPermissionPrompts. The
    # test-execution-limit guard (test_no_bypass_parameter_exists_for_test_
    # execution_limits) forbids any parameter whose name contains "bypass",
    # because a "bypass" flag is how an agent-settable test-limit escape hatch
    # would be smuggled in. This flag is not that: it is operator-only
    # (rejected below for an in-flight agent) and controls interactive
    # permission prompts, not test execution. The distinct name keeps the
    # bright-line guard intact rather than eroding it for one exception.
    if caller_workstream_id and skip_agent_permission_prompts:
        return _operator_only_rejection(
            caller_workstream_id, workstream_id,
            "skip_agent_permission_prompts=True",
            "bypassing the permission prompts of a delegated job would let the "
            "agent grant another session write access to the guardrails "
            "(.claude/settings.json, .claude/hooks/) that session runs under",
            "Leave skip_agent_permission_prompts at its default (False) and re-submit",
        )
    if job_type not in ("", "coding", "shell"):
        return {"ok": False,
                "error": f"Unknown job_type '{job_type}'; expected 'coding' or 'shell'"}
    shell_job = job_type == "shell" or bool(command)
    if shell_job:
        if not command:
            return {"ok": False,
                    "error": "command is required when job_type='shell'"}
        # A shell job ignores the prompt; blank it so the downstream
        # commit-language linter never fires on a value that is not used.
        prompt = ""
    elif not prompt:
        return {"ok": False, "error": "prompt is required"}
    if self_notify and not shell_job:
        return {"ok": False,
                "error": "self_notify is only supported for a shell-command job (job_type='shell')"}
    err = server._check_length(command, "command", server.MAX_PROMPT_LEN)
    if err:
        return err
    err = server._check_length(prompt, "prompt", server.MAX_PROMPT_LEN)
    if err:
        return err
    err = server._check_length(post_completion_command, "post_completion_command", server.MAX_PROMPT_LEN)
    if err:
        return err
    err = server._reject_removed_config_params(
        model=model, effort=effort, default_runner=default_runner, runners=runners)
    if err:
        return err
    err = (submit_preflight.removed_queue_flag_refusal(queue_behind_inflight)
           or submit_preflight.deliverable_refusal(deliverable)
           or submit_preflight.queue_option_refusal(
               queue_on_branch, run_if_ahead_fails, concurrent_on_branch, shell_job))
    if err:
        return err
    # Test-execution-limits validation -- no bypass flag exists for any of
    # these checks (tools/mcp/manager/execution_limits.py). A shell job's
    # `command` and a coding-agent job's `post_completion_command` are both
    # shell commands a job submitter can use to run tests directly, so both
    # are checked the same way: reject a command that would run a
    # full/whole test suite, a module's whole suite, a CI shard
    # (AR_TEST_GROUP/AR_TEST_GROUPS), or an over-broad pytest invocation.
    for field_name, field_value in (("command", command),
                                     ("post_completion_command", post_completion_command)):
        cmd_violations = server.validate_post_completion_command(field_value)
        # The post-completion command is an unattended gate, so it is held to a
        # stricter selector rule than a shell job's own command: its Maven
        # -Dtest must name explicit Class#method tests, not a whole class.
        # TODO(review): the controller (TestExecutionLimitsSubmissionValidator) has no Java mirror of this gate, so a direct /api/submit can bypass it.
        if field_name == "post_completion_command":
            cmd_violations = cmd_violations + server.post_completion_gate_violations(field_value)
        if cmd_violations:
            # The post-completion command is an unattended gate, so its Maven
            # -Dtest must name explicit Class#method tests -- a bare class is
            # not accepted there, even though it is on a shell job's command.
            if field_name == "post_completion_command":
                remediation = (
                    "Rewrite the command to name explicit Class#method tests "
                    "(Maven: at most 5 classes' worth, 40 Class#method tests "
                    "total, via -Dtest) or explicit .py files or node ids "
                    "(pytest: at most 5 files and 40 node ids). A bare class "
                    "is not accepted for a "
                    "post_completion_command."
                )
            else:
                remediation = (
                    "Rewrite the command to select a bounded set of tests "
                    "(Maven: at most 5 classes and 40 Class#method tests via "
                    "-Dtest) or explicit .py files or node ids (pytest: at "
                    "most 5 files and 40 node ids)."
                )
            return {
                "ok": False,
                "error": (
                    "{} would run a broad test set, which agents and job "
                    "submitters may never do -- broad verification belongs to "
                    "CI. There is no bypass for this check.\n\n"
                    "Violations found:\n  - {}\n\n{}"
                    .format(field_name, "\n  - ".join(cmd_violations), remediation)
                ),
            }
    if post_completion_timeout_seconds:
        timeout_err = server.validate_post_completion_timeout(post_completion_timeout_seconds)
        if timeout_err:
            return {"ok": False, "error": timeout_err}
    # Broad-test-instruction linter -- rejects prompts that instruct the
    # agent, in English, to run a full/whole/entire suite, a module's
    # tests, a shard, mvn test without a bounded -Dtest selection, or
    # AR_TEST_GROUP. No bypass flag; unlike allow_commit_language, this
    # rule has no legitimate exception -- see execution_limits.py and
    # prompt_test_lint.py.
    prompt_test_hits = server.lint_prompt_for_broad_test_instructions(prompt)
    if prompt_test_hits:
        lines = []
        for lineno, snippet, reason in prompt_test_hits:
            lines.append("  Line {}: {}\n    > {}".format(lineno, reason, snippet))
        return {
            "ok": False,
            "error": (
                "Prompt instructs the agent to run a broad test set. Agents may "
                "run only a bounded selection per invocation (at most 5 test "
                "classes and 40 named Class#method tests for Maven, or one "
                "pytest node id); broad verification (full suites, module "
                "suites, CI shards) belongs to CI only. There is no bypass for "
                "this check.\n\n"
                "Forbidden phrases found:\n" + "\n".join(lines) +
                "\n\nRewrite the prompt to name the specific failing test(s) to "
                "run as a bounded selection."
            ),
        }
    if max_wall_clock_hours is not None and max_wall_clock_hours < 0:
        return {
            "ok": False,
            "error": (
                "max_wall_clock_hours must be 0 or greater; got "
                f"{max_wall_clock_hours}. Use 0 to disable the ceiling for "
                "this job, or omit the parameter to inherit the workstream "
                "default. A negative value would reach the controller as a "
                "negative duration and disable the ceiling silently."
            ),
            "next_steps": [
                "Pass max_wall_clock_hours=0 to run this job without a ceiling",
                "Omit max_wall_clock_hours to inherit the workstream setting",
            ],
        }
    if inactivity_timeout_seconds is not None and inactivity_timeout_seconds <= 0:
        return {
            "ok": False,
            "error": (
                "inactivity_timeout_seconds must be positive; got "
                f"{inactivity_timeout_seconds}. Omit it to use the runner's "
                "own silence budget."
            ),
        }
    err = server._check_short_strings(
        workstream_id=workstream_id, target_branch=target_branch,
        repo_url=repo_url, description=description, started_after=started_after,
        deduplication_mode=deduplication_mode,
    )
    if err:
        return err
    parsed_default_phase_config, default_pc_err = server._parse_default_phase_config_json(default_phase_config)
    if default_pc_err:
        return default_pc_err
    parsed_phase_configs, phase_configs_err = server._parse_phase_configs_json(phase_configs)
    if phase_configs_err:
        return phase_configs_err
    parsed_fallback_default, fallback_default_err = server._parse_default_phase_config_json(
        fallback_default_phase_config, "fallback_default_phase_config")
    if fallback_default_err:
        return fallback_default_err
    parsed_fallback_phase_configs, fallback_phase_configs_err = server._parse_phase_configs_json(
        fallback_phase_configs, "fallback_phase_configs")
    if fallback_phase_configs_err:
        return fallback_phase_configs_err
    # Commit-language linter -- rejects prompts that imply the agent controls
    # git commits (e.g. "Commit 1: do X, Commit 2: do Y").  Bypassed when the
    # caller explicitly opts out via allow_commit_language=True.
    if not allow_commit_language:
        linter_hits = server._lint_prompt_for_commit_sequencing(prompt)
        if linter_hits:
            lines = []
            for lineno, snippet, reason in linter_hits:
                lines.append(
                    "  Line {}: {}\n    > {}".format(lineno, reason, snippet))
            return {
                "ok": False,
                "error": (
                    "Prompt contains language implying the agent controls git commits. "
                    "The agent edits the working tree; the harness commits whatever's "
                    "there in a single commit at session end. The agent cannot sequence "
                    "commits, name them, or split work across multiple commits.\n\n"
                    "Forbidden phrases found:\n"
                    + "\n".join(lines)
                    + "\n\nRewrite the prompt to describe the final state of the working "
                    "tree, not a sequence of commits. If you are quoting a commit message "
                    "convention or have a legitimate use of this language, pass "
                    "allow_commit_language=True to bypass this check."
                ),
            }
    # Pull-request-instruction linter -- rejects prompts that tell the agent to
    # open, create or raise a pull request while auto_create_pr is off. Coding
    # agents do not reliably open pull requests; the controller opens one on
    # success when auto_create_pr is set. With auto_create_pr the phrase is
    # harmless, so the check is skipped then; allow_pr_instruction overrides it
    # for the rare job that must open a pull request itself.
    if not auto_create_pr and not allow_pr_instruction:
        pr_hits = server._lint_prompt_for_pr_instructions(prompt)
        if pr_hits:
            return _pr_instruction_rejection(pr_hits)
    # Every task, job or workstream id the prompt names must be real, and the
    # task and plan the job serves must still need doing.
    err = submit_preflight.submission_refusal(prompt, task_id, workstream_id, target_branch)
    if err:
        return err
    # Self-submission protection. When this tool is called from inside a
    # running ClaudeCodeJob (the agent has been issued a temporary token
    # whose payload binds it to a specific workstream), the agent must
    # never submit a job to its own workstream — two agent sessions on
    # the same git branch produce immediate commit collisions.
    #
    # The only safe place to enforce this is upfront, before the
    # controller submits the job. For target_branch resolution we'd need
    # to wait for the controller's response, by which point the job is
    # already running. Therefore agent callers are required to pass
    # workstream_id explicitly so the collision check is local.
    #
    # This check runs before _require_workstream_in_scope so the agent
    # gets a self-explanatory error rather than a generic permission
    # failure when workstream_id is empty.
    if caller_workstream_id:
        if not workstream_id:
            return {
                "ok": False,
                "error": (
                    "workstream_id is required when workstream_submit_task "
                    "is called from inside a coding agent. target_branch "
                    "alone cannot be resolved here because the controller "
                    "would submit the job before a self-collision could "
                    "be detected. Call workstream_list to find another "
                    "workstream in your workspace and pass its workstream_id "
                    "explicitly."
                ),
                "next_steps": [
                    "Call workstream_list to enumerate workstreams in your workspace",
                    "Pick the workstream you intend to delegate work to",
                    "Re-call workstream_submit_task with that workstream_id",
                ],
            }
        if workstream_id == caller_workstream_id:
            return {
                "ok": False,
                "error": (
                    "Cannot submit a task to the calling workstream itself "
                    f"('{workstream_id}'). The current Claude Code session "
                    "is already running on this workstream's branch, so "
                    "submitting another job to it would cause two agents "
                    "to commit to the same branch concurrently and produce "
                    "immediate git collisions.\n\n"
                    "Jobs CAN be submitted to any OTHER workstream in the "
                    "same workspace — call workstream_list to see them. "
                    "Jobs CANNOT be submitted to the current workstream.\n\n"
                    "If a user has asked you to submit work for the current "
                    "workstream, this is almost certainly a misunderstanding: "
                    "they likely intended for the work to be done directly "
                    "in this Claude Code session, not delegated to a "
                    "separate job. Tell the user that work targeting the "
                    "current workstream should be performed in the running "
                    "session, then proceed with the work yourself."
                ),
                "next_steps": [
                    "Do the requested work directly in this session (no submission needed)",
                    "Or, if the user genuinely meant a different workstream, call workstream_list and submit using that workstream_id",
                ],
            }

    # Archived workstreams are read-only: their history stays queryable but
    # they accept no new work. Resolving an archived workstream's ownership
    # now succeeds, so this explicit refusal — checked before the controller
    # is contacted — is what holds that line. The controller's own submit path
    # has no archived check, so every way of addressing a workstream is
    # resolved to an id here: a direct workstream_id, or a target_branch that
    # names an existing (possibly archived) round by its default branch.
    #
    # A workstream_id is only trusted once it resolves. The controller's
    # resolveOrRegister ignores an unknown body workstreamId and then falls
    # back to resolving targetBranch, so a submission carrying BOTH an unknown
    # workstream_id and a target_branch that names an archived round would be
    # routed there by the controller while a guard keyed on the unknown id saw
    # nothing. So an unresolved id falls through to the branch resolution
    # rather than short-circuiting it. The branch match mirrors the
    # controller's resolveBranch — a repo_url makes it unambiguous, and a
    # branch alone resolves only when exactly one round carries it (the
    # branch-only form the controller itself accepts with no repo_url). A
    # target_branch that resolves to nothing is a new workstream and is left to
    # the controller. The resolved dict is handed to the guard as ``ws`` so it
    # reads the archived flag directly instead of re-fetching, whose transient
    # failure would otherwise be read as "not archived".
    archived_target = ""
    archived_ws = None
    if workstream_id:
        archived_ws = server._find_workstream(workstream_id)
        if archived_ws:
            archived_target = workstream_id
    if not archived_target and target_branch:
        archived_ws = server._find_workstream_by_branch(repo_url, target_branch)
        if archived_ws:
            archived_target = archived_ws.get("workstreamId", "") or ""
    archived_err = server._archived_workstream_error(
        "submit a task", archived_target, ws=archived_ws)
    if archived_err:
        return archived_err
    # The controller selects the workstream by a resolved id but checks the job
    # out on targetBranch in the request's repoUrl, so a live id must not carry
    # a submission onto another round's archived branch, in any repository.
    if (archived_ws and archived_target == workstream_id
            and not _is_own_branch(archived_ws, repo_url, target_branch)):
        archived_err = server._archived_branch_error(
            "submit a task", repo_url or archived_ws.get("repoUrl", "") or "",
            target_branch or archived_ws.get("defaultBranch", "") or "")
        if archived_err:
            return archived_err
    # Authorize the address the controller will resolve: the workstream id,
    # or, without one, the workstream or new branch target_branch names.
    if workstream_id or not target_branch:
        server._require_workstream_in_scope(workstream_id)
    else:
        server._require_branch_in_scope(repo_url, target_branch)
    # Submit-time collision guard. Before the job is irreversibly submitted,
    # refuse (by default) when the target workstream already has work in
    # flight that this job would collide with: an active or pending job, or an
    # open pull request labelled to say CI already dispatched an agent to the
    # branch. ``concurrent_on_branch`` is the caller's explicit decision to
    # run beside that work; when set, the guard makes none of its controller or
    # GitHub reads. CI's own automated dispatch POSTs to /api/submit directly
    # and never reaches this tool, so it is unaffected.
    # ``queue_on_branch`` hands the decision to the controller, which holds
    # the queue and decides atomically with recording the job; it is refused
    # when the controller has no queue, so it can never start a job beside
    # in-flight work the way the removed queue_behind_inflight flag did. The
    # queue sees jobs, not PR labels, so a label-only collision is still refused.
    if queue_on_branch:
        err = (submit_preflight.queue_support_refusal()
               or submit_preflight.queued_label_refusal(_detect_submit_collision(
                   archived_target, archived_ws, repo_url, target_branch)))
        if err:
            return err
    elif not concurrent_on_branch:
        collision = _detect_submit_collision(
            archived_target, archived_ws, repo_url, target_branch)
        if collision:
            return _collision_rejection(collision)
    server._audit("workstream_submit_task", workstream_id=workstream_id,
           target_branch=target_branch, repo_url=repo_url,
           create_workstream_if_missing=create_workstream_if_missing,
           prompt_len=len(prompt), concurrent_on_branch=concurrent_on_branch,
           queue_on_branch=queue_on_branch, run_if_ahead_fails=run_if_ahead_fails,
           task_id=task_id)

    if shell_job:
        payload = {"jobType": "shell", "command": command}
        if self_notify:
            payload["selfNotify"] = True
    else:
        payload = {"prompt": prompt}
    if workstream_id:
        payload["workstreamId"] = workstream_id
    if target_branch:
        payload["targetBranch"] = target_branch
    if repo_url:
        payload["repoUrl"] = repo_url
    # The controller records this on the job (JobStatsStore submitted_by), so
    # an orchestrator's jobs can be told apart from CI's.
    payload["submittedBy"] = submit_preflight.submitter_identity()
    if queue_on_branch:
        payload["queueOnBranch"] = True
        payload["onAheadFailure"] = "run" if run_if_ahead_fails else "hold"
    if concurrent_on_branch:
        payload["concurrentOnBranch"] = True
    if create_workstream_if_missing:
        payload["createWorkstreamIfMissing"] = True
        # Marks the request as coming through the token boundary, so the
        # controller refuses to register a workstream as a side effect of it.
        payload["registrationCaller"] = payload["submittedBy"]
    if description:
        payload["description"] = description
    if max_turns > 0:
        payload["maxTurns"] = max_turns
    if max_budget_usd > 0:
        payload["maxBudgetUsd"] = max_budget_usd
    if protect_test_files:
        payload["protectTestFiles"] = True
    if enforce_changes:
        payload["enforceChanges"] = True
    if max_enforce_changes_retries >= 0:
        payload["maxEnforceChangesRetries"] = max_enforce_changes_retries
    if deliverable.strip():
        payload["deliverable"] = deliverable.strip()
    if auto_create_pr:
        payload["autoCreatePr"] = True
    if create_pr_as_draft:
        payload["createPrAsDraft"] = True
    if started_after:
        payload["startedAfter"] = started_after
    if required_labels:
        labels_dict = server._parse_required_labels(required_labels)
        if labels_dict:
            payload["requiredLabels"] = labels_dict
    if deduplication_mode:
        payload["deduplicationMode"] = deduplication_mode
    if max_deduplication_passes > 0:
        payload["maxDeduplicationPasses"] = max_deduplication_passes
    if organizational_placement_enabled:
        payload["enforceOrganizationalPlacement"] = True
    # Defaults to True on the controller; always send the value so an explicit
    # False switches the review off per job instead of decoding to the default.
    payload["objectOrientedReviewEnabled"] = object_oriented_review_enabled
    payload["hpcDesignReviewEnabled"] = hpc_design_review_enabled
    if retrospective_enabled:
        payload["retrospectiveEnabled"] = True
    if falsification_enabled:
        payload["falsificationEnabled"] = True
    if collaborative:
        payload["collaborative"] = True
    # Presence semantics: forward useTmux only when explicitly set so an
    # explicit False reaches the controller and overrides the workstream
    # default (the controller distinguishes absent from false via hasField).
    if use_tmux is not None:
        payload["useTmux"] = bool(use_tmux)
    # Same presence semantics, and for the same reason: zero is a real value
    # here (it disables the ceiling), so only an explicitly supplied value is
    # forwarded. Omitting it lets the workstream default, then the controller
    # default, apply in turn.
    if max_wall_clock_hours is not None:
        payload["maxWallClockHours"] = int(max_wall_clock_hours)
    if inactivity_timeout_seconds is not None:
        payload["inactivityTimeoutSeconds"] = int(inactivity_timeout_seconds)
    # sensitiveFileProtectionEnabled defaults to TRUE; forward only when the
    # operator has explicitly disabled it. Mirrors the inverted semantics of
    # the other activation booleans (which default to false and forward on true).
    # NOTE: the in-flight-agent rejection above ensures this branch is only
    # reached for non-agent callers (admin/operator with no workstream binding),
    # so the controller never mints a bypass HMAC at the request of an agent.
    if not sensitive_file_protection_enabled:
        payload["sensitiveFileProtectionEnabled"] = False
    # Operator-only, guarded above; the controller signs the grant.
    accepted_paths = [p.strip() for p in accepted_merge_resolutions.split(",") if p.strip()]
    if accepted_paths:
        payload["acceptedMergeResolutions"] = accepted_paths
    if skip_agent_permission_prompts:
        payload["bypassAgentPermissionPrompts"] = True
    if not review_enabled:
        payload["reviewEnabled"] = False
    if max_review_passes > 0:
        payload["maxReviewPasses"] = max_review_passes
    if post_completion_command:
        payload["postCompletionCommand"] = post_completion_command
    if post_completion_timeout_seconds > 0:
        payload["postCompletionTimeoutSeconds"] = post_completion_timeout_seconds
    if max_post_completion_passes > 0:
        payload["maxPostCompletionPasses"] = max_post_completion_passes
    if delay_seconds > 0:
        payload["delaySeconds"] = delay_seconds
    # Per-phase configuration. Forwarded under camelCase keys.
    if parsed_default_phase_config:
        payload["defaultPhaseConfig"] = parsed_default_phase_config
    if parsed_phase_configs:
        payload["phaseConfigs"] = parsed_phase_configs
    # Fallback configuration, applied only to phases the workstream leaves unset.
    if parsed_fallback_default:
        payload["fallbackPhaseConfig"] = parsed_fallback_default
    if parsed_fallback_phase_configs:
        payload["fallbackPhaseConfigs"] = parsed_fallback_phase_configs

    result = server._controller_post("/api/submit", payload)

    if result.get("ok") and result.get("queued"):
        queue_id = result.get("queueId", "")
        result["next_steps"] = [
            f"workstream_get_job with job_id='{queue_id}' shows its state, position "
            "and what it waits on; once started it names the job as startedJobId",
            "workstream_get_status lists the workstream's queued_jobs",
            "Only the owner or an orchestrator can withdraw it "
            "(workstream_withdraw_queued_job) or release it if held "
            "(workstream_release_held_job)",
        ]
    elif result.get("ok"):
        job_id = result.get("jobId", "")
        ws_id = result.get("workstreamId", workstream_id)
        if result.get("workstreamCreated"):
            result["created_workstream"] = ws_id
        result["next_steps"] = [
            f"Use workstream_get_status with workstream_id='{ws_id}' to check progress",
            "The agent will push commits to the configured branch",
            "Use workstream_list to see all workstreams and branch info",
        ]
    else:
        result.setdefault("next_steps", [
            "Use workstream_list to find available workstreams and their IDs",
            "Ensure at least one agent is connected (check controller_health)",
        ])

    return result


def _operator_only_rejection(caller_workstream_id: str, workstream_id: str,
                             setting: str, consequence: str, remedy: str) -> dict:
    """Audits and builds the rejection returned when an in-flight agent sets an operator-only flag.

    The audit entry is written to the local audit log only, so recording the
    attempt never contacts the controller.

    Args:
        caller_workstream_id: The workstream the calling agent's token is bound to.
        workstream_id: The workstream the rejected job was to be submitted to.
        setting: The offending parameter and value, as the caller wrote it.
        consequence: What honouring the setting would let the agent do.
        remedy: The first next step: how to re-submit without the setting.

    Returns:
        dict with ok=False, an error naming the setting, and next_steps.
    """
    server._audit("workstream_submit_task.rejected",
                  caller_workstream_id=caller_workstream_id,
                  workstream_id=workstream_id, setting=setting)
    return {
        "ok": False,
        "error": (
            f"{setting} is not settable by an in-flight coding agent. The "
            "current Claude Code session is bound to workstream "
            f"'{caller_workstream_id}' via a workstream-scoped HMAC token; "
            f"{consequence}. The flag is operator-only. Leave it at its default "
            "and re-submit, or have an operator with admin scope submit the job."
        ),
        "next_steps": [
            remedy,
            "Or ask an operator to submit the job with the setting out-of-band",
        ],
    }


def _pr_instruction_rejection(pr_hits: list) -> dict:
    """Build the rejection returned when a prompt tells the agent to open a PR.

    Reached only when ``auto_create_pr`` is false and ``allow_pr_instruction``
    is false, so the message explains the mechanism the caller should use
    instead of instructing the agent.

    Args:
        pr_hits: ``(line_number, snippet, reason)`` tuples from
            ``_lint_prompt_for_pr_instructions``.

    Returns:
        dict with ok=False, an error naming the matched lines and the correct
        mechanism, and next_steps.
    """
    lines = []
    for lineno, snippet, reason in pr_hits:
        lines.append("  Line {}: {}\n    > {}".format(lineno, reason, snippet))
    return {
        "ok": False,
        "error": (
            "Prompt instructs the agent to open a pull request. Coding agents "
            "cannot reliably open pull requests: the controller opens one for "
            "the job's branch when the job succeeds, and only when "
            "auto_create_pr=true is set.\n\n"
            "Pull-request instructions found:\n"
            + "\n".join(lines)
            + "\n\nThe official mechanism is auto_create_pr=true (add "
            "create_pr_as_draft=true when the pull request carries a plan "
            "awaiting approval). A pull-request instruction left in the prompt "
            "while auto_create_pr is false produces a pushed branch with no "
            "pull request, so the work is invisible until someone notices.\n\n"
            "Resubmit with auto_create_pr=true and remove the instruction from "
            "the prompt. If the job really must open a pull request itself, "
            "pass allow_pr_instruction=true."
        ),
        "next_steps": [
            "Resubmit with auto_create_pr=true and remove the pull-request "
            "instruction from the prompt",
            "Or, if the job must open a pull request itself, resubmit with "
            "allow_pr_instruction=true",
        ],
    }


def _format_job_age(age_seconds) -> str:
    """Render a job's age as a short human string (e.g. ``"6m ago"``).

    Both the active and pending job endpoints return ``ageSeconds`` — for an
    active job the time since it started, for a pending job the time since it
    was submitted. When the field is absent or not a number the age is simply
    omitted rather than invented.

    Args:
        age_seconds: The entry's ``ageSeconds`` value, possibly ``None``.

    Returns:
        A string like ``"42s ago"`` / ``"6m ago"`` / ``"3h ago"``, or ``""``
        when no usable age was supplied.
    """
    if age_seconds is None:
        return ""
    try:
        secs = int(age_seconds)
    except (TypeError, ValueError):
        return ""
    if secs < 0:
        return ""
    if secs < 60:
        return f"{secs}s ago"
    minutes = secs // 60
    if minutes < 60:
        return f"{minutes}m ago"
    return f"{minutes // 60}h ago"


def _collision_job_entry(job: dict) -> dict:
    """Reduce a controller job entry to the fields the refusal names."""
    return {
        "jobId": job.get("jobId"),
        "description": job.get("description"),
        "state": job.get("state"),
        "ageText": _format_job_age(job.get("ageSeconds")),
    }


def _collision_jobs(workstream_id: str) -> list:
    """Read the workstream's blocking active and pending jobs.

    Blocks every active job (its derived ``state`` is ``RUNNING`` or
    ``UNRESPONSIVE`` — either way a worker holds the branch) and every pending
    job, whether its ``state`` is ``SUBMITTED`` or ``LOST``. ``LOST`` is a
    label the controller derives, not a terminal status: a lost job may still
    be queued for a worker whose labels match, may already be running on a
    peer that accepted it, and is re-dispatched when the controller restarts
    (see ``StatsQueryHandler`` and ``LostJobRecovery``), so it can still take
    the branch and collide with a new job. Both reads
    degrade the way ``workstream_get_status`` does: a non-list response (a
    transient controller error) contributes nothing rather than raising.

    Args:
        workstream_id: The resolved workstream id to read jobs for.

    Returns:
        A list of blocking job descriptors (possibly empty).
    """
    jobs = []
    active = server._controller_get(
        f"/api/workstreams/{workstream_id}/jobs/active")
    if isinstance(active, list):
        for job in active:
            if isinstance(job, dict):
                jobs.append(_collision_job_entry(job))
    pending = server._controller_get(
        f"/api/workstreams/{workstream_id}/jobs/pending")
    if isinstance(pending, list):
        for job in pending:
            if isinstance(job, dict):
                jobs.append(_collision_job_entry(job))
    return jobs


def _collision_pr_labels(resolved_ws, repo_url: str, branch: str) -> tuple:
    """Read the branch's open PR and return its agent-dispatched labels.

    The PR-label read needs only an owner/repo/branch, so it runs for an
    unregistered branch (no resolved workstream) just as it does for a
    registered one — an agent CI dispatched to a branch is a collision whether
    or not a workstream exists for it yet. The repository is the submission's
    ``repo_url`` when it supplies one — the controller applies a request
    ``repoUrl`` to the job factory, so that is the repository the job checks
    out — otherwise the resolved workstream's ``repoUrl``; the branch is the
    submission's ``target_branch``, falling back to the resolved workstream's
    ``defaultBranch``.

    A failed or missing PR lookup contributes no labels and is not an error —
    the job list alone can still block, and the override still exists. When the
    repository is the resolved workstream's own, the proxy is routed through
    that workstream's org context; a branch other than the workstream's
    ``defaultBranch`` must still pass ``_require_repo_in_scope``, because a
    workstream in another workspace may own that branch of the same
    repository, and the in-scope workstream authorizes only its own.
    Otherwise the repository comes from the caller's ``repo_url`` alone (no
    workstream, a repo-less one, or a ``repo_url`` naming a different
    repository), and the parsed org must pass ``_require_org_in_scope``, as
    for the direct GitHub tools, and the repository and branch must pass
    ``_require_repo_in_scope``. The second gate matters because a branch owned
    by an out-of-scope workstream is filtered out of the branch resolution, so
    it arrives here with no workstream, and the org gate alone would pass
    whenever the caller owns any other workstream in the same organization. An
    address failing either gate is not looked up and contributes no labels.

    Args:
        resolved_ws: The resolved workstream dict (for its ``repoUrl`` and
            ``defaultBranch`` and for GitHub org routing), or ``None``.
        repo_url: The submission's ``repo_url`` (preferred over the
            workstream's repository when present).
        branch: The submission's ``target_branch``.

    Returns:
        ``(blocking_labels, pr)`` — the intersection of the PR's labels with
        ``AGENT_DISPATCHED_PR_LABELS`` and a ``{"number", "url"}`` descriptor,
        or ``([], None)`` when nothing blocks or no PR was found.
    """
    ws_repo_url = (resolved_ws.get("repoUrl") if resolved_ws else "") or ""
    effective_repo_url = repo_url or ws_repo_url
    effective_branch = (
        branch or (resolved_ws.get("defaultBranch") if resolved_ws else ""))
    if not effective_branch:
        return [], None
    owner_repo = server._extract_owner_repo(effective_repo_url)
    if not owner_repo:
        return [], None
    owner, repo = owner_repo
    # Route the proxy at the right org by where the repository came from, not
    # merely by whether a workstream resolved (see the docstring).
    if _is_workstream_repo(owner_repo, ws_repo_url):
        if effective_branch != resolved_ws.get("defaultBranch"):
            # Another workstream may own this branch of the same repository.
            try:
                server._require_repo_in_scope(effective_repo_url,
                                              effective_branch)
            except PermissionError:
                return [], None
        server._set_github_org(resolved_ws)
    else:
        # A caller-supplied repo_url must pass the org gate and the
        # repository+branch gate; a branch another workspace owns is not read.
        try:
            server._require_org_in_scope(owner)
            server._require_repo_in_scope(effective_repo_url, effective_branch)
        except PermissionError:
            return [], None
        server._current_github_org.set(owner)
    try:
        lookup = server._find_open_pr_by_branch(owner, repo, effective_branch)
    except Exception:
        return [], None
    if (not isinstance(lookup, dict) or not lookup.get("ok")
            or not lookup.get("found")):
        return [], None
    raw_pr = lookup.get("pr") or {}
    _, blocking = _agent_dispatched_labels(raw_pr)
    if not blocking:
        return [], None
    return blocking, {"number": raw_pr.get("number"),
                      "url": raw_pr.get("html_url")}


def _is_workstream_repo(owner_repo: tuple, ws_repo_url: str) -> bool:
    """Report whether ``owner_repo`` names the workstream's own repository.

    Repository identity is compared on the parsed owner and name,
    case-insensitively, so the SSH and HTTPS spellings of one GitHub
    repository match.

    Args:
        owner_repo: The ``(owner, repo)`` pair of the repository to check.
        ws_repo_url: The resolved workstream's ``repoUrl``, or ``""``.

    Returns:
        ``True`` when ``ws_repo_url`` parses to the same owner and name.
    """
    ws_owner_repo = server._extract_owner_repo(ws_repo_url) if ws_repo_url else None
    if not ws_owner_repo:
        return False
    return (tuple(part.lower() for part in ws_owner_repo)
            == tuple(part.lower() for part in owner_repo))


def _is_own_branch(ws: dict, repo_url: str, branch: str) -> bool:
    """Report whether a submission addressed through ``ws`` lands on that
    workstream's own branch in its own repository.

    The controller applies a request ``repoUrl`` to the job factory and checks
    the job out on ``targetBranch``, or on the workstream's ``defaultBranch``
    when none is given (``Workstream.newJobFactory``). The job stays on the
    workstream's own branch only when both match: the branch name alone is
    not enough when ``repo_url`` names another repository.

    Args:
        ws: The workstream the submission resolved to.
        repo_url: The submission's ``repo_url``, or ``""`` for the
            workstream's own repository.
        branch: The submission's ``target_branch``, or ``""`` for the
            workstream's ``defaultBranch``.

    Returns:
        ``True`` when the job is checked out on ``ws``'s default branch in
        ``ws``'s repository (SSH and HTTPS spellings of one repository match).
    """
    if (branch or ws.get("defaultBranch")) != ws.get("defaultBranch"):
        return False
    ws_repo_url = ws.get("repoUrl", "") or ""
    if not repo_url or repo_url == ws_repo_url:
        return True
    owner_repo = server._extract_owner_repo(repo_url)
    return owner_repo is not None and _is_workstream_repo(owner_repo, ws_repo_url)


def _target_branch_owner_id(resolved_ws_id: str, resolved_ws, repo_url: str,
                            branch: str) -> str:
    """Find another workstream that owns the branch the job will check out.

    The controller selects the workstream by a resolved body ``workstreamId``
    but still checks the job out on ``targetBranch``
    (``Workstream.newJobFactory``), and applies a request ``repoUrl`` to the
    job factory. When a submission names a live workstream and a
    ``target_branch`` other than that workstream's ``defaultBranch`` — or its
    ``defaultBranch`` name in a ``repo_url`` naming a different repository —
    the job lands on a branch that may belong to a different workstream, whose
    in-flight jobs it would collide with. An empty ``target_branch`` is read as
    the workstream's ``defaultBranch``, as ``Workstream.newJobFactory`` does,
    so a bare ``repo_url`` naming another repository is still checked. This
    resolves that owner the way the controller resolves a branch
    (``_find_workstream_by_branch``, preferring the submission's ``repo_url``
    and falling back to the resolved workstream's ``repoUrl``).

    The owner is returned only when it lies inside the caller's scope: the
    branch lookup already skips out-of-scope workstreams, and
    ``_require_workstream_in_scope`` is applied again so an owner outside the
    caller's workspace is neither read nor listed in a refusal.

    Args:
        resolved_ws_id: The resolved workstream id, or ``""``.
        resolved_ws: The resolved workstream dict, or ``None``.
        repo_url: The submission's ``repo_url``.
        branch: The submission's ``target_branch``, or ``""`` for the
            resolved workstream's ``defaultBranch``.

    Returns:
        The owning workstream's id, or ``""`` when the target branch is the
        resolved workstream's own branch in its own repository, has no other
        owner, or its owner is out of scope.
    """
    if not resolved_ws_id or not resolved_ws:
        return ""
    branch = branch or resolved_ws.get("defaultBranch", "") or ""
    if not branch or _is_own_branch(resolved_ws, repo_url, branch):
        return ""
    effective_repo_url = repo_url or resolved_ws.get("repoUrl", "") or ""
    owner = server._find_workstream_by_branch(effective_repo_url, branch)
    owner_id = (owner.get("workstreamId", "") if owner else "") or ""
    if not owner_id or owner_id == resolved_ws_id:
        return ""
    try:
        server._require_workstream_in_scope(owner_id)
    except PermissionError:
        return ""
    return owner_id


def _detect_submit_collision(resolved_ws_id: str, resolved_ws, repo_url: str,
                             branch: str):
    """Detect whether a submission would collide with in-flight work.

    Returns a descriptor when the target workstream already has a blocking
    active or pending job, or when the branch's open pull request carries an
    agent-dispatched CI label; returns ``None`` when nothing blocks. The job
    reads need a resolved workstream id and are skipped when none is available
    (a brand-new branch); the PR-label read runs regardless, from the
    submission's ``repo_url`` and ``target_branch`` — so a caller cannot
    bypass the label guard merely by submitting to an unregistered branch.
    When the submission names a workstream but a ``target_branch`` another
    workstream owns, that owner's jobs are read too (see
    :func:`_target_branch_owner_id`), because the job is checked out there.

    A workstream resolved from ``target_branch`` alone has not passed the
    caller's scope check, so one outside the caller's workspace scope is
    neither read nor described; the controller decides that submission.

    Both reads are best-effort: a controller or GitHub error contributes
    nothing rather than raising, so a transient outage cannot make submission
    impossible (the caller can still proceed, as with ``started_after``).

    Args:
        resolved_ws_id: The resolved workstream id, or ``""`` when the branch
            resolves to no existing workstream.
        resolved_ws: The resolved workstream dict, or ``None``.
        repo_url: The submission's ``repo_url``.
        branch: The submission's ``target_branch``.

    Returns:
        ``{"jobs": [...], "labels": [...], "pr": {...} | None}`` when the
        submission would collide, else ``None``.
    """
    blocking_jobs = []
    if resolved_ws_id:
        try:
            server._require_workstream_in_scope(resolved_ws_id)
        except PermissionError:
            return None
        blocking_jobs = _collision_jobs(resolved_ws_id)
    owner_id = _target_branch_owner_id(resolved_ws_id, resolved_ws, repo_url,
                                       branch)
    if owner_id:
        blocking_jobs = blocking_jobs + _collision_jobs(owner_id)
    labels, pr = _collision_pr_labels(resolved_ws, repo_url, branch)
    if not blocking_jobs and not labels:
        return None
    return {"jobs": blocking_jobs, "labels": labels, "pr": pr}


def _collision_rejection(descriptor: dict) -> dict:
    """Build the refusal returned when a submission would collide.

    Named in the style of ``_operator_only_rejection`` /
    ``_pr_instruction_rejection``: it explains the collision and lists the
    in-flight jobs and any agent-dispatched PR labels. It offers
    ``queue_on_branch`` first, the controller-held queue that runs the job
    after the in-flight work; ``concurrent_on_branch`` is named only as the
    way to run beside it.

    Args:
        descriptor: The descriptor from :func:`_detect_submit_collision`.

    Returns:
        dict with ok=False, an error naming the collision, and next_steps.
    """
    jobs = descriptor.get("jobs") or []
    labels = descriptor.get("labels") or []
    pr = descriptor.get("pr")
    lines = [
        "Submission refused: the target branch already has work in flight "
        "that the new job would collide with. Two jobs on the same branch produce "
        "overlapping commits and wasted runs.",
    ]
    if jobs:
        lines.append("")
        lines.append("In-flight jobs:")
        for job in jobs:
            age = job.get("ageText")
            age_part = f", {age}" if age else ""
            lines.append(
                f"  - {job.get('jobId')} ({job.get('state')}{age_part}): "
                f"{job.get('description')}")
    if labels and pr:
        lines.append("")
        lines.append(
            f"Pull request #{pr.get('number')} ({pr.get('url')}) carries "
            f"agent-dispatched label(s): {', '.join(labels)}. This means CI "
            "already sent an agent to work this branch.")
    lines.append("")
    lines.append(
        "To run the new work after the in-flight work, resubmit with "
        "queue_on_branch=true: the controller queues it behind that work and "
        "starts it when the branch is free (add run_if_ahead_fails=true to start "
        "it even if the job ahead fails). Otherwise wait until that job has "
        "finished (workstream_get_job reports a terminal status) and submit "
        "then. A LOST job blocks too: the controller "
        "can still dispatch it to a worker or re-dispatch it on restart. Only if "
        "the two jobs touch disjoint files and may run at the same time, "
        "resubmit with concurrent_on_branch=true.")
    return {
        "ok": False,
        "refusal": "collision",
        "error": "\n".join(lines),
        "next_steps": [
            "Resubmit with queue_on_branch=true to run after the in-flight work.",
            "Only if the jobs may run at the same time on this branch, resubmit "
            "with concurrent_on_branch=true.",
        ],
    }
