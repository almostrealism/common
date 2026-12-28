"""
Mechanical checks a submission must pass before a job is dispatched.

``workstream_submit_task`` refuses a job whose purpose is already void: the
tracker task it serves is closed or its branch's work has already merged, or
the plan it implements has not been approved. Each check is a lookup, not a
judgement, so it is made here rather than left to the submitter.

Also home to the submitter identity forwarded with every submission, the
validation of a declared deliverable, the refusal of the removed
``queue_behind_inflight`` flag, the checks on ``queue_on_branch``, and the
refusal built from the collision guard's descriptor.

Helpers are reached as ``server.<name>`` so the tests' patches on the server
module apply here too.
"""

import re
from typing import Optional

import id_guard
import plan_front_matter
import server

# A plan document named in a prompt, as a repository path.
_PLAN_PATH = re.compile(r"\bdocs/plans/[\w./-]+\.md\b")

# A prompt that asks for a plan to be carried out rather than written or
# reviewed: the imperative or progressive verb, never the noun "implementation"
# or the descriptive "implements"/"implemented" a review prompt uses.
_IMPLEMENT = re.compile(r"\bimplement(?:ing)?\b", re.IGNORECASE)

# The plan header statuses under which implementation may be dispatched.
_DISPATCHABLE_PLAN_STATUSES = ("approved", "in-progress")

# What a caller does when an agent-dispatched PR label, with no job in flight,
# is all that blocks a submission: the controller queue cannot wait on a label.
_WAIT_FOR_LABEL = (
    "Wait until the label clears (workstream_context reports the pull request's "
    "agent_dispatched_labels) and submit then. Only if the two jobs touch disjoint "
    "files and may run at the same time, resubmit with concurrent_on_branch=true "
    "instead of queue_on_branch.")

# The deliverable forms the controller accepts (io.flowtree.jobs.JobDeliverable).
_DELIVERABLE = re.compile(r"(?:commit|report|commit:\S+)")


def deliverable_refusal(deliverable: str) -> Optional[dict]:
    """Refuse a deliverable outside the closed set the controller accepts.

    The controller refuses the same values; checking here fails the call
    before any controller round-trip, and names the accepted forms.

    Args:
        deliverable: The value the caller passed; empty declares none.

    Returns:
        A failure dict, or None when the value is empty or valid.
    """
    if not deliverable or _DELIVERABLE.fullmatch(deliverable.strip()):
        return None
    return {
        "ok": False,
        "refusal": "invalid-deliverable",
        "error": (
            f"deliverable must be 'commit', 'commit:<path-glob>' or 'report', "
            f"got {deliverable!r}."),
    }


def submitter_identity() -> str:
    """Return who is submitting, as recorded on the job's ``submittedBy``.

    The token label identifies the caller (``tmp:<workstream>/<job>`` for an
    agent job, the static token's label for a person or an orchestrating
    session). When the client sent an MCP session id it is appended, so two
    sessions sharing one static token can still be told apart.

    The value is attribution, not authentication. The label comes from the
    verified token, but the session id is whatever the client sent: the server
    runs stateless HTTP, so the header is neither issued nor validated, and a
    client may omit it or reuse another's. No isolation or enforcement may key
    on the session part, and the controller stores the field without
    authenticating it.

    Returns:
        ``ar-manager:<label>`` optionally followed by ``#<session id>``.
    """
    identity = f"ar-manager:{server._get_token_label()}"
    try:
        request = server.mcp.get_context().request_context.request
        session = request.headers.get("mcp-session-id") if request is not None else None
    except Exception:
        session = None
    return f"{identity}#{session}" if session else identity


def removed_queue_flag_refusal(value) -> Optional[dict]:
    """Refuse a submission that still passes ``queue_behind_inflight``.

    The flag never queued anything: it only skipped the collision guard, so a
    caller who believed its name started two jobs on one branch at once. It is
    refused by name, like the other removed parameters, rather than silently
    accepted.

    Args:
        value: The value the caller passed; any truthy value is refused.

    Returns:
        A failure dict, or None when the flag was not passed.
    """
    if not value:
        return None
    return {
        "ok": False,
        "refusal": "removed-parameter",
        "removed_parameters": ["queue_behind_inflight"],
        "error": (
            "The `queue_behind_inflight` parameter is no longer supported. It never "
            "queued or waited: it only skipped the collision guard, so the new job "
            "started at once beside the in-flight one. To run after the in-flight "
            "work, pass queue_on_branch=true: the controller queues the job and "
            "starts it when the branch is free. To run alongside it on purpose, "
            "pass concurrent_on_branch=true."
        ),
    }


def queue_option_refusal(queue_on_branch: bool, run_if_ahead_fails: bool,
                         concurrent_on_branch: bool, shell_job: bool) -> Optional[dict]:
    """Refuse a contradictory or meaningless combination of the queue options.

    Args:
        queue_on_branch: Whether the caller asked to run after in-flight work.
        run_if_ahead_fails: Whether the caller asked to start even when the
            job ahead does not succeed.
        concurrent_on_branch: Whether the caller asked to run beside in-flight
            work.
        shell_job: Whether the job is a shell command, which never commits.

    Returns:
        A failure dict, or None when the combination is valid.
    """
    error = None
    if queue_on_branch and concurrent_on_branch:
        error = ("queue_on_branch runs the job after the branch's in-flight work and "
                 "concurrent_on_branch runs it beside that work; pass one of them.")
    elif run_if_ahead_fails and not queue_on_branch:
        error = "run_if_ahead_fails applies only to a job submitted with queue_on_branch=true."
    elif queue_on_branch and shell_job:
        error = ("A shell-command job never commits, so it cannot collide on the branch "
                 "and is not queued; submit it without queue_on_branch.")
    if error is None:
        return None
    return {"ok": False, "refusal": "queue-options", "error": error}


def queue_support_refusal() -> Optional[dict]:
    """Refuse ``queue_on_branch`` when the controller holds no branch queue.

    A controller that predates the queue would ignore the request field and
    start the job at once, beside the in-flight work: exactly what the removed
    ``queue_behind_inflight`` flag did. The queue route answers only on a
    controller that holds the queue, so the submission is refused unless it
    does.

    Returns:
        A failure dict, or None when the controller serves ``GET /api/queue``.
    """
    view = server._controller_get("/api/queue")
    if isinstance(view, dict) and view.get("ok") is True and isinstance(view.get("entries"), list):
        return None
    return {
        "ok": False,
        "refusal": "queue-unavailable",
        "error": (
            "queue_on_branch needs a controller that holds the branch queue, and this "
            "controller does not answer GET /api/queue, so the job was not submitted "
            "(it would otherwise start beside the in-flight work). Deploy the "
            "controller with the queue, or submit later."
        ),
    }


def queued_label_refusal(collision: Optional[dict]) -> Optional[dict]:
    """Refuse ``queue_on_branch`` when only a pull-request label shows the branch is worked.

    The controller's queue orders a job behind the running and pending jobs
    that commit to its branch; it cannot see the agent-dispatched label on the
    branch's open pull request. When the collision guard finds such a label
    and no in-flight job, the queue would start the job at once, beside the
    agent the label reports, where a submission without the option is refused.
    The queued submission is refused in that case too, so asking to queue
    never lets a job through that the collision guard would stop.

    Args:
        collision: The descriptor from the collision guard
            (``_detect_submit_collision``), or ``None`` when nothing collides.

    Returns:
        A failure dict, or None when the queue can order the job: nothing
        collides, or in-flight jobs exist for it to wait on.
    """
    if not collision or collision.get("jobs") or not collision.get("labels"):
        return None
    pr = collision.get("pr") or {}
    return {
        "ok": False,
        "refusal": "collision",
        "error": (
            f"Submission refused: pull request #{pr.get('number')} ({pr.get('url')}) "
            f"carries agent-dispatched label(s) {', '.join(collision['labels'])}, so "
            "CI has sent an agent to this branch, but the controller has no job in "
            "flight on it for queue_on_branch to wait on: the job would start at "
            "once, beside that agent. " + _WAIT_FOR_LABEL
        ),
    }


def collision_refusal(descriptor: dict) -> dict:
    """Build the refusal returned when a submission would collide.

    It explains the collision and lists the in-flight jobs and any
    agent-dispatched PR labels. When jobs are in flight it offers
    ``queue_on_branch`` first, the controller-held queue that runs the job after
    them. When only a label collides there is nothing for that queue to wait on
    (:func:`queued_label_refusal` refuses it), so the caller is told to wait for
    the label to clear instead. ``concurrent_on_branch`` is named only as the
    way to run beside the other work.

    Args:
        descriptor: The descriptor from the collision guard
            (``_detect_submit_collision``).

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
    if labels and not jobs:
        lines.append(
            "The controller has no job in flight on this branch, so queue_on_branch "
            "has nothing to wait on and would be refused. " + _WAIT_FOR_LABEL)
        first_step = ("Wait until the pull request's agent-dispatched label clears, "
                      "then submit again.")
    else:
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
        first_step = "Resubmit with queue_on_branch=true to run after the in-flight work."
    return {
        "ok": False,
        "refusal": "collision",
        "error": "\n".join(lines),
        "next_steps": [
            first_step,
            "Only if the jobs may run at the same time on this branch, resubmit "
            "with concurrent_on_branch=true.",
        ],
    }


def controller_collision_refusal(result: dict) -> dict:
    """Report the controller's own refusal of a second job on the branch.

    The controller checks and reserves the branch atomically, so it catches a
    submission that landed between the collision guard's check and its own.
    Its reason names each blocking job and where to look it up.

    Args:
        result: The controller's ``/api/submit`` response, carrying
            ``refusal: "collision"``, ``reason`` and ``blockingJobs``.

    Returns:
        dict with ok=False, the controller's reason, the blocking jobs and
        next_steps.
    """
    return {
        "ok": False,
        "refusal": "collision",
        "error": result.get("reason") or "The controller refused the submission: "
                 "the branch already has a job in flight.",
        "blocking_jobs": result.get("blockingJobs") or [],
        "next_steps": [
            "Resubmit with queue_on_branch=true to run after the in-flight work, "
            "or wait for the blocking job to finish (workstream_get_job) and resubmit.",
            "Only if the jobs may run at the same time on this branch, resubmit "
            "with concurrent_on_branch=true.",
        ],
    }


def controller_unknown_state_refusal(result: dict) -> dict:
    """Report the controller's refusal when it could not read the jobs in flight.

    Whether the branch has a job in flight is then unknown, so the controller
    refused rather than read the failure as "no jobs". Nothing is known to
    block the branch, so neither queueing nor running beside a job is advised:
    the submission is retried once the controller's job record can be read.

    Args:
        result: The controller's ``/api/submit`` response, carrying
            ``refusal: "jobStateUnknown"`` and ``reason``.

    Returns:
        dict with ok=False, the controller's reason and next_steps.
    """
    return {
        "ok": False,
        "refusal": "jobStateUnknown",
        "error": result.get("reason") or "The controller refused the submission: "
                 "it could not read which jobs are in flight on the branch.",
        "next_steps": [
            "Check controller_health; resubmit once the controller's job store answers.",
        ],
    }


def _merged_lookup_refusal(task: dict, detail: str) -> dict:
    """Build the refusal for a task whose merged-PR check could not be made."""
    return {"ok": False, "refusal": "preflight:unverifiable", "task_id": task.get("id"),
            "error": f"Could not check whether workstream {task.get('workstream_id')} "
                     f"of task {task.get('id')} already merged its work ({detail}). "
                     "Retry once GitHub and the controller answer."}


def _merged_since(task: dict) -> tuple:
    """Look for a merge that may already have done the task's work.

    Returns:
        ``(pr, refusal)``: the merged pull request of the task's linked
        workstream when it merged after the task was last updated, and a
        ``preflight:unverifiable`` refusal when the repository or its pull
        requests could not be read. Both are None when the lookup confirmed
        there is no such merge, or when the task has no linked workstream.
    """
    workstream_id = task.get("workstream_id")
    if not workstream_id:
        return None, None
    owner, repo, branch, err = server._resolve_github_repo(workstream_id=workstream_id)
    if err or not owner or not branch:
        detail = (err or {}).get("error") or "its repository could not be resolved"
        return None, _merged_lookup_refusal(task, detail)
    lookup = server._find_pr_by_branch(owner, repo, branch, state="merged")
    if not isinstance(lookup, dict) or lookup.get("ok") is False:
        detail = (lookup or {}).get("error") if isinstance(lookup, dict) else None
        return None, _merged_lookup_refusal(task, detail or "pull request lookup failed")
    if not lookup.get("found"):
        return None, None
    pr = lookup.get("pr")
    merged_at = pr.get("merged_at") if isinstance(pr, dict) else None
    if not merged_at:
        return None, _merged_lookup_refusal(
            task, "the lookup reported a merged pull request without its merge time")
    updated_at = task.get("updated_at") or task.get("created_at") or ""
    if merged_at and updated_at and merged_at > updated_at:
        return pr, None
    return None, None


def task_preflight(task_id: str) -> Optional[dict]:
    """Refuse a submission for a task whose work is already void.

    Refused when the id does not name a real task (see
    :func:`id_guard.require_existing`), when the task is closed or declined,
    or when the task's linked workstream already has a pull request that
    merged after the task was last updated. When that pull request lookup
    cannot be made the submission is refused as ``preflight:unverifiable``:
    an unanswered lookup is not evidence that nothing merged.

    Args:
        task_id: The complete id of the tracker task the job serves.

    Returns:
        A failure dict with a ``preflight:*`` refusal code naming the record
        that caused it, or None when the task still needs doing.
    """
    task_id = task_id.strip()
    error = id_guard.require_existing("task", task_id)
    if error:
        return error
    answer = server._tracker_get(f"/v1/tasks/{task_id}")
    task = answer.get("task") if isinstance(answer, dict) else None
    if not isinstance(task, dict) or task.get("id") != task_id:
        return {"ok": False, "refusal": "preflight:unverifiable", "task_id": task_id,
                "error": f"Could not read task {task_id} from the tracker to check whether "
                         "it is still open. Retry once the tracker answers."}
    server._require_tracker_record_in_scope(task, "task")
    if task.get("status") == "closed":
        return {"ok": False, "refusal": "preflight:task-closed", "task_id": task_id,
                "error": f"Task {task_id} ({task.get('title')}) is closed, so there is "
                         "nothing for this job to do. Reopen the task first if the "
                         "work really is still needed."}
    if task.get("stage") == "declined":
        return {"ok": False, "refusal": "preflight:task-declined", "task_id": task_id,
                "error": f"Task {task_id} ({task.get('title')}) was declined."}
    merged, unverifiable = _merged_since(task)
    if unverifiable:
        return unverifiable
    if merged:
        return {"ok": False, "refusal": "preflight:task-merged", "task_id": task_id,
                "merged_pr": merged.get("number"),
                "error": f"Task {task_id} is linked to workstream "
                         f"{task.get('workstream_id')}, whose pull request "
                         f"#{merged.get('number')} merged at {merged.get('merged_at')}, "
                         "after the task was last updated. Check whether that merge "
                         "already did this work before launching another job."}
    return None


def served_task_ids(prompt: str, task_id: str) -> list:
    """Return the ids of the tracker tasks a submission serves.

    An explicit ``task_id`` declares the served task, and any other task the
    prompt names is context. Without one, every task the prompt names beside
    the word "task" is presumed to be served, so naming a task in prose cannot
    bypass :func:`task_preflight`.

    Args:
        prompt: The job prompt.
        task_id: The ``task_id`` argument, or ``""``.

    Returns:
        The served task ids, in order of appearance.
    """
    if task_id.strip():
        return [task_id.strip()]
    return [value for kind, value in id_guard.prompt_references(prompt) if kind == "task"]


def submission_refusal(prompt: str, task_id: str, workstream_id: str,
                       target_branch: str) -> Optional[dict]:
    """Run every pre-dispatch check on a submission, in order.

    The prompt's ids must be real (:func:`id_guard.prompt_id_refusal`), every
    served task (:func:`served_task_ids`) must pass :func:`task_preflight`,
    and a plan the prompt asks to implement must be approved
    (:func:`plan_status_refusal`).

    Args:
        prompt: The job prompt.
        task_id: The ``task_id`` argument, or ``""``.
        workstream_id: The submission's workstream id, or ``""``.
        target_branch: The submission's target branch, or ``""``.

    Returns:
        The first refusal found, or None when the submission may be dispatched.
    """
    err = id_guard.prompt_id_refusal(prompt)
    if err:
        return err
    for served in served_task_ids(prompt, task_id):
        err = task_preflight(served)
        if err:
            if not task_id.strip():
                err["error"] += (" The prompt names this task, so the job is taken to "
                                 "serve it; pass task_id to name the task it serves.")
            return err
    return plan_status_refusal(prompt, workstream_id, target_branch)


def _plan_status(owner: str, repo: str, branch: str, path: str) -> Optional[str]:
    """Return the ``status:`` of a plan document on a branch.

    Returns None only when the document itself cannot be read. A document that
    was read but whose front matter is missing or names a status outside
    :data:`plan_front_matter.STATUSES` is described as such, so the caller
    refuses it rather than treating a malformed header as no evidence.
    """
    import base64
    from urllib.parse import quote
    suffix = f"?ref={quote(branch, safe='')}" if branch else ""
    result = server._github_request(
        "GET", f"/repos/{owner}/{repo}/contents/{quote(path, safe='/')}{suffix}")
    if not isinstance(result, dict) or not result.get("content"):
        return None
    try:
        text = base64.b64decode(result["content"]).decode("utf-8", errors="replace")
    except (ValueError, TypeError):
        return None
    header, _ = plan_front_matter.PlanFrontMatter.parse(text)
    if header is None:
        return "missing front matter"
    if header.status not in plan_front_matter.STATUSES:
        return f"invalid status {header.status!r}"
    return header.status


def plan_status_refusal(prompt: str, workstream_id: str,
                        target_branch: str) -> Optional[dict]:
    """Refuse an implementation job for a plan that has not been approved.

    Applies when the prompt asks to implement and names a ``docs/plans/``
    document whose front matter, read from the target branch, has a status
    other than ``approved`` or ``in-progress`` -- including a header that is
    missing or names no valid status. A document that cannot be read at all is
    not refused: the check refuses on evidence, never on its absence.

    Args:
        prompt: The job prompt.
        workstream_id: The submission's workstream id, or ``""``.
        target_branch: The submission's target branch, or ``""``.

    Returns:
        A failure dict with the ``preflight:plan-not-approved`` refusal code, or
        None.
    """
    if not prompt or not _IMPLEMENT.search(prompt):
        return None
    paths = sorted(set(_PLAN_PATH.findall(prompt)))
    if not paths:
        return None
    owner, repo, branch, err = server._resolve_github_repo(
        workstream_id=workstream_id, branch=target_branch)
    if err or not owner:
        return None
    for path in paths:
        status = _plan_status(owner, repo, branch, path)
        if status and status not in _DISPATCHABLE_PLAN_STATUSES:
            return {"ok": False, "refusal": "preflight:plan-not-approved", "plan": path,
                    "status": status,
                    "error": f"{path} on {branch} has status '{status}'. An "
                             "implementation job is dispatched only for a plan whose "
                             "header says approved or in-progress; set the status once "
                             "the owner has approved it and its open questions are "
                             "answered."}
    return None
