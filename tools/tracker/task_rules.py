"""The rules every ar-tracker write shares about a task's state.

Defines which tasks are claimable and which await close-out, the refusals a
store write raises when a task's current state forbids it (a taken ready slot,
a failed precondition), and the one timestamp form the tracker stores. The
store applies them; the API maps the refusals to responses.
"""

from datetime import datetime, timezone


def _now() -> str:
    """Return the current UTC time as an ISO 8601 string."""
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def is_timestamp(value) -> bool:
    """Return whether *value* is a string holding an ISO 8601 date and time,
    such as one :func:`_now` produces."""
    if not isinstance(value, str) or "T" not in value:
        return False
    try:
        datetime.fromisoformat(value[:-1] + "+00:00" if value.endswith("Z") else value)
    except ValueError:
        return False
    return True


def _canonical_timestamp(value: str) -> str:
    """Return the ISO 8601 timestamp *value* in the form :func:`_now` writes,
    so it compares correctly as a string with the stored timestamps. A value
    without a zone is taken as UTC.

    Raises:
        ValueError: *value* is not an ISO 8601 date and time.
    """
    if not is_timestamp(value):
        raise ValueError(f"not an ISO 8601 timestamp: {value!r}")
    parsed = datetime.fromisoformat(value[:-1] + "+00:00" if value.endswith("Z") else value)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


# The one definition of a task an agent may claim: open, marked ready, not yet
# linked to a workstream, and not waiting on any task that is still open. Both
# counting and claiming use it, so the question "is there work?" and the act of
# taking it can never disagree.
_CLAIMABLE = (
    "tasks.status = 'open' AND tasks.stage = 'ready' "
    "AND tasks.workstream_id IS NULL "
    "AND NOT EXISTS (SELECT 1 FROM task_blockers b "
    "JOIN tasks blocker ON blocker.id = b.blocker_id "
    "WHERE b.task_id = tasks.id AND blocker.status != 'closed')"
)

# The one definition of a task whose branch's outcome decides what becomes of
# it: a claimed task still in the ready queue. A task a person left in backlog
# is never closed or declined on their behalf, even when it is linked to a
# workstream, so listing the work to reconcile and applying an outcome use the
# same condition.
_AWAITING_CLOSE_OUT = (
    "tasks.status = 'open' AND tasks.stage = 'ready' "
    "AND tasks.workstream_id IS NOT NULL"
)

# Branch outcomes a close-out applies: a merged pull request finishes the
# task; one closed without merging declines it.
CLOSE_OUT_OUTCOMES = ("merged", "closed")


class ReadySlotTaken(ValueError):
    """Refusal of a write that would give a workstream a second open, ready
    linked task.

    A workstream holds at most one task matching ``_AWAITING_CLOSE_OUT`` (its
    "ready slot"), because close-out closes every such task when the
    workstream's pull request merges: a second one would be closed as done
    without being built. The store checks this before every write that can
    fill the slot, and the partial unique index of ``migrate._SCHEMA_V7``
    backs the check for any write that does not go through it.

    Attributes:
        workstream_id: The workstream whose slot is taken.
        holder_id: The task already holding it.
        holder_title: That task's title.
    """

    def __init__(self, workstream_id: str, holder_id: str, holder_title: str) -> None:
        self.workstream_id = workstream_id
        self.holder_id = holder_id
        self.holder_title = holder_title
        super().__init__(
            f"Workstream '{workstream_id}' already has an open, ready task linked to it: "
            f"'{holder_id}' ({holder_title}). A workstream may hold at most one open, "
            "ready linked task, because merging its pull request closes every such task. "
            "Instead: keep this task linked in stage 'backlog' (close-out ignores backlog); "
            f"or leave it unlinked in stage 'ready' with blocked_by '{holder_id}'; or move "
            f"'{holder_id}' out of 'ready' (or close it) first. When one pull request "
            f"delivers several tasks, merge them into '{holder_id}', or keep them in "
            "backlog with a note that they close with it.")

    def to_response(self) -> dict:
        """Return the refusal as an API error body naming the workstream and
        the task holding its ready slot."""
        return {"ok": False, "error": str(self), "workstream_id": self.workstream_id,
                "ready_task_id": self.holder_id}


class PreconditionFailed(ValueError):
    """Refusal of a conditional task update whose precondition no longer holds.

    An automated writer reads a task, decides, and then writes. Anything a
    person did to the task in between (a reopen, an edit) must win, so such a
    writer passes the ``status`` and/or ``revision`` it read, and the store
    applies the update only when the stored task still has them. The check is
    part of the UPDATE statement itself, so it and the write are one atomic
    step: no write can land between them. ``revision`` rather than
    ``updated_at`` identifies what was read, because a close and a reopen
    within one second leave ``updated_at`` unchanged.

    Attributes:
        task: The task as it is stored now, which the caller should re-read
            and decide on again.
        expected: The precondition that failed, ``{field: value}``.
    """

    def __init__(self, task: dict, expected: dict) -> None:
        self.task = task
        self.expected = expected
        found = {field: task.get(field) for field in expected}
        super().__init__(
            f"Task '{task.get('id')}' changed since it was read: expected {expected}, "
            f"found {found}. Nothing was written. Read the task again and decide on "
            "its current state; a change a person made in the meantime wins.")

    def to_response(self) -> dict:
        """Return the refusal as an API error body carrying the current task."""
        return {"ok": False, "error": str(self), "precondition_failed": True,
                "expected": self.expected, "task": self.task}


def _holds_ready_slot(status: object, stage: object, workstream_id: object) -> bool:
    """Return True when a task with these fields fills its workstream's ready
    slot, i.e. matches ``_AWAITING_CLOSE_OUT``."""
    return status == "open" and stage == "ready" and workstream_id is not None
