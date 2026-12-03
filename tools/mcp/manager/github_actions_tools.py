"""GitHub Actions tools for the AR Manager MCP server.

These read a repository's CI: its workflow runs, one run's jobs and failed
steps (for any attempt of the run), a job's log, a run's artifacts, and the
self-hosted runners. They are kept apart from ``github_tools``, which manages a
pull request's content and reviews, because reading CI is a distinct concern
and to keep that module within its length budget. ``github_lifecycle_tools``
holds the tools that start CI work (a test run, a rerun of failed jobs).

Like the other GitHub tools, these route every request through the
controller's proxy, reach shared helpers through ``server`` so the test
suite's patches still apply, and carry the ``_tools`` suffix that makes the
module visible to tool discovery.
"""

from urllib.parse import quote

import github_api
import server
from server import mcp


@mcp.tool()
def github_list_workflow_runs(
    workflow: str = "",
    branch: str = "",
    event: str = "",
    status: str = "",
    actor: str = "",
    limit: int = 20,
    workstream_id: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Search GitHub Actions workflow runs for a repository.

    Unlike ``github_pr_check_status`` (which is scoped to one PR's HEAD
    commit), this lists arbitrary workflow runs so a failure that only
    reproduces in CI can be found and inspected — e.g. every ``failure``
    run of ``analysis.yaml`` on ``master``, or the most recent
    ``workflow_dispatch`` runs of a given workflow. Pair it with
    ``github_workflow_run_status`` to drill into a specific run's jobs.

    This is a discovery tool, not a status tool: the run-level ``status``
    and ``updated_at`` in the listing can lag the run's actual per-job
    state — a run listed as ``queued`` may already have jobs executing or
    failed. Never judge a run's outcome or freshness from this listing;
    follow up with ``github_workflow_run_status`` on the run id. When the
    user names a specific run or job, query that run id directly instead
    of selecting a run from this listing.

    Args:
        workflow: Workflow file name (e.g. ``analysis.yaml``) or numeric
            workflow id to restrict to a single workflow. Empty (default)
            lists runs across all workflows.
        branch: Filter by head branch. Empty (default) means any branch.
        event: Filter by triggering event (``push``, ``pull_request``,
            ``workflow_dispatch``, ``schedule``, ...). Empty means any.
        status: Filter by run status or conclusion (``queued``,
            ``in_progress``, ``completed``, ``success``, ``failure``,
            ``cancelled``, ``timed_out``, ...). Empty means any.
        actor: Filter by the GitHub login that triggered the run. Empty
            means any.
        limit: Maximum number of runs to return (1-100). Defaults to 20.
        workstream_id: Workstream to resolve the repo from. Defaults to
            the token context.
        org: GitHub org (owner) to address directly. Must be passed
            together with ``repo``; bypasses workstream resolution and is
            checked against the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        dict with ok=True, total_count, returned, and a workflow_runs
        list; or ok=False with error details.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    owner, repo, _, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=branch, owner=org, repo=repo,
    )
    if err:
        return err

    server._audit("github_list_workflow_runs", workflow=workflow, branch=branch,
           event=event, status=status, workstream_id=workstream_id)

    return github_api.list_workflow_runs(
        owner, repo, workflow=workflow, branch=branch, event=event,
        status=status, actor=actor, limit=limit,
    )


@mcp.tool()
def github_workflow_run_status(
    run_id: int,
    workstream_id: str = "",
    org: str = "",
    repo: str = "",
    attempt: int = 0,
) -> dict:
    """Get the status, jobs, and failed steps of a single workflow run.

    Given a run id (from ``github_list_workflow_runs`` or a run URL),
    fetches the run's outcome and the per-job breakdown, including which
    steps failed and their log URLs — the detail needed to diagnose a CI
    failure without a PR context. This per-job view is authoritative;
    prefer it over the run-level status shown by listing tools, which
    can lag.

    The failed-step names identify the job and step, not the individual
    failing tests: step logs and per-test output are not returned here.
    Pass a failing job's id to ``github_job_logs`` for those — it is the
    only way to see a stack trace from a failure that does not reproduce
    outside CI. Reproducing the job locally remains the alternative, and
    for a test-matrix job means mirroring the AR_TEST_GROUP, AR_TEST_GROUPS
    and hardware flags from the workflow definition.

    A run whose failed jobs were re-run has more than one attempt, and by
    default only the latest is shown: a retry replaces the jobs it re-ran.
    The response's ``attempts`` says how many there are; pass ``attempt`` to
    read an earlier one, for example when the latest attempt died on an
    infrastructure crash and the real failure is in the attempt before it.
    The job ids it returns work with ``github_job_logs`` as usual.

    Args:
        run_id: The numeric workflow run id.
        workstream_id: Workstream to resolve the repo from. Defaults to
            the token context.
        org: GitHub org (owner) to address directly. Must be passed
            together with ``repo``; bypasses workstream resolution and is
            checked against the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.
        attempt: The 1-based run attempt to read. 0 (the default) reads the
            latest attempt.

    Returns:
        dict with ok=True, a shaped run, a jobs list (each with its
        failed_steps and html_url), a summary (total/failed job counts and
        the attempt's status/conclusion), ``attempt`` (the attempt read) and
        ``attempts`` (how many the run has); or ok=False with error details,
        including when the requested attempt does not exist.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    if not run_id:
        return {"ok": False, "error": "run_id is required"}
    owner, repo, _, err = server._resolve_github_repo(
        workstream_id=workstream_id, owner=org, repo=repo,
    )
    if err:
        return err

    server._audit("github_workflow_run_status", run_id=run_id,
           workstream_id=workstream_id, attempt=attempt)

    return github_api.get_workflow_run_status(owner, repo, run_id,
                                              attempt=attempt)


@mcp.tool()
def github_job_logs(
    job_id: int = 0,
    tail_lines: int = 200,
    grep: str = "",
    workstream_id: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """Read the log of a single workflow job.

    ``github_workflow_run_status`` reports which job and which step failed, and
    a test job's own summary names the tests that failed — but neither carries
    the stack trace, the assertion, or the output leading up to it. This does,
    which is what makes a CI-only failure diagnosable without reproducing it.

    Logs run to megabytes, so this returns the END of one by default: a failure
    is reported at the end, and the beginning is setup. Use ``grep`` to narrow
    to the lines that matter first — the filter is applied before the tail, so
    ``grep`` with a large ``tail_lines`` finds every match rather than only the
    matches near the end.

    Args:
        job_id: Numeric job id, from ``github_workflow_run_status``.
        tail_lines: Lines to return from the end (default 200); 0 returns all,
            which for a large log may exceed what the caller can accept.
        grep: Regular expression; only matching lines are considered.
        workstream_id: Workstream to resolve repo from. Defaults to token context.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``; bypasses workstream resolution and is checked
            against the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        dict with ok=True, ``lines``, ``returned``, ``matched_lines``,
        ``total_lines`` and ``truncated``; or ok=False with error details.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    if not job_id:
        return {"ok": False, "error": "job_id is required"}
    owner, repo, _, err = server._resolve_github_repo(
        workstream_id=workstream_id, owner=org, repo=repo,
    )
    if err:
        return err

    server._audit("github_job_logs", job_id=job_id,
           workstream_id=workstream_id)

    return github_api.get_job_logs(owner, repo, job_id,
                                   tail_lines=tail_lines, grep=grep)


@mcp.tool()
def github_run_artifacts(
    run_id: int = 0,
    artifact: str = "",
    file: str = "",
    max_bytes: int = 262_144,
    workstream_id: str = "",
    org: str = "",
    repo: str = "",
) -> dict:
    """List a workflow run's artifacts, or read files inside one (read-only).

    A job log shows what a step printed; an artifact holds what it saved. A
    forked test JVM that crashes natively leaves its cause in the
    ``crash-reports-*`` artifact (surefire ``.dumpstream`` files and
    ``hs_err_pid*.log`` fatal error logs), so this is how that cause is read
    without reproducing the crash. With no ``artifact`` this lists the run's
    artifacts; with one it downloads that artifact's zip archive through the
    controller's GitHub proxy and returns the text of its members.

    Limits match ``github_read_file``: an archive over 1 MB is not downloaded,
    and at most ``max_bytes`` (never more than 1 MB) of member content is
    decompressed and returned, so a large member comes back as its head with
    ``truncated`` set.

    Args:
        run_id: The numeric workflow run id, from ``github_list_workflow_runs``
            or ``github_workflow_run_status``.
        artifact: Artifact name, or a glob matching exactly one artifact (e.g.
            ``crash-reports-*``). Empty lists the run's artifacts.
        file: Path, base name or glob of the member(s) to read (e.g.
            ``*.dumpstream``). Empty reads every member, within ``max_bytes``.
        max_bytes: Total bytes of member content to return (default 256 KB,
            capped at 1 MB).
        workstream_id: Workstream to resolve the repo from. Defaults to the
            token context.
        org: GitHub org (owner) to address directly. Must be passed together
            with ``repo``; bypasses workstream resolution and is checked
            against the workspace scope gate.
        repo: GitHub repository name. Must be passed together with ``org``.

    Returns:
        dict with ok=True and ``artifacts`` when listing; or ``artifact``,
        ``members``, ``files`` (each with ``path``, ``size``, ``content`` or
        ``binary``, and ``truncated``) and ``truncated`` when fetching; or
        ok=False with error details.
    """
    server._require_scope("github")
    if org and repo:
        server._require_org_in_scope(org)
    if not run_id:
        return {"ok": False, "error": "run_id is required"}
    err = server._check_short_strings(artifact=artifact, file=file)
    if err:
        return err
    owner, repo, _, err = server._resolve_github_repo(
        workstream_id=workstream_id, owner=org, repo=repo,
    )
    if err:
        return err

    server._audit("github_run_artifacts", run_id=run_id, artifact=artifact,
                  file=file, workstream_id=workstream_id)

    return github_api.get_run_artifacts(
        owner, repo, run_id, artifact=artifact, file=file, max_bytes=max_bytes,
        archive_limit=server._GITHUB_READ_FILE_SIZE_LIMIT,
        extract_limit=server._GITHUB_READ_FILE_SIZE_LIMIT,
    )


@mcp.tool()
def github_list_runners(org: str = "") -> dict:
    """List the organization's self-hosted GitHub Actions runners (read-only).

    Asks the FlowTree controller's ``GET /api/runners``, which reads the
    organization's runners through the controller's own GitHub credentials and
    reports each runner's name, status (online/offline), whether it is busy, and
    its labels. This is a diagnostic view of what the controller sees when it
    decides which runner the CI ``build`` job should use (``/api/runners/select``,
    the ``ar-build`` label) — use it to confirm a fleet is online, idle, and
    carrying ``ar-build`` after bringing it up.

    Args:
        org: GitHub organization to list runners for. An unscoped caller may
            leave this empty to use the controller's configured organization;
            a workspace-scoped caller must name an org within its scope, as an
            empty org is rejected rather than falling through to the
            controller's default (matching the neighboring GitHub tools).

    Returns:
        dict from the controller: ok=True with ``listed`` and a ``runners`` list
        (each with name/status/busy/idle/labels); or ok=False with ``error``
        (for example, the controller's token lacks the "Self-hosted runners"
        read permission).
    """
    server._require_scope("github")
    server._require_org_in_scope(org)
    server._audit("github_list_runners", org=org)
    path = "/api/runners" + (f"?org={quote(org)}" if org else "")
    return server._controller_get(path)
