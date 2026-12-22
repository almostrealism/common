"""Tests for the submission guardrails in ``workstream_submit_task``.

Covers the checks made before a job is dispatched (``id_guard`` and
``submit_preflight``): ids named in the prompt must be real, the task a job
serves must still need doing, an implementation job needs an approved plan,
and every submission carries the submitter's identity.
"""

import base64
import os
import sys
import secrets
import unittest
import uuid
from unittest.mock import MagicMock, patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes, neutralize_submit_collision_guard,
    _set_workspaces, _clear_workspaces,
)
import id_guard  # noqa: E402
import submit_preflight  # noqa: E402

# Ids are generated per run. The invented task shares the real one's first
# eight characters, as a completion of a remembered prefix would.
_REAL_TASK = str(uuid.uuid4())
_INVENTED_TASK = (_REAL_TASK[:8] + ("-c95f" if _REAL_TASK[8:13] != "-c95f" else "-d06a")
                  + str(uuid.uuid4())[13:])
_WORKSTREAM = str(uuid.uuid4())
_INVENTED_WORKSTREAM = _WORKSTREAM[:-1] + ("f" if _WORKSTREAM[-1] != "f" else "e")
_JOB = str(uuid.uuid4())


def _tracker(tasks):
    """A ``_tracker_get`` answering task lookups from *tasks* (id -> record),
    resolving a unique prefix the way the tracker service does."""
    def _get(path, *args, **kwargs):
        key = path.rsplit("/", 1)[-1]
        if key in tasks:
            return {"ok": True, "task": tasks[key]}
        matches = [t for t in tasks if t.startswith(key)]
        if len(matches) == 1:
            return {"ok": True, "task": tasks[matches[0]], "resolved_from_prefix": key}
        if matches:
            return {"ok": False, "refusal": "ambiguous-prefix", "matches": matches,
                    "error": "ambiguous prefix"}
        return {"ok": False, "error": "Task not found"}
    return _get


class _SubmitTestBase(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context("", "")
        neutralize_submit_collision_guard(self)
        patches = {
            "post": patch.object(server, "_controller_post",
                                 return_value={"ok": True, "jobId": "job-new"}),
            "find": patch.object(server, "_find_workstream", return_value=None),
            "tracker": patch.object(server, "_tracker_get",
                                    side_effect=_tracker({_REAL_TASK: {
                                        "id": _REAL_TASK, "title": "Fix it",
                                        "status": "open", "stage": "ready"}})),
        }
        self.mocks = {name: p.start() for name, p in patches.items()}
        self.addCleanup(patch.stopall)

    def submit(self, prompt, **kwargs):
        return server.workstream_submit_task(prompt=prompt, workstream_id="ws-1", **kwargs)


class TestPromptIds(_SubmitTestBase):
    """Ids written in a prompt next to task/job/workstream must be real."""

    def test_invented_completion_of_a_real_prefix_is_refused_with_the_real_id(self):
        result = self.submit(f"Fix tracker task {_INVENTED_TASK} today.")
        self.assertFalse(result["ok"])
        self.assertEqual("unknown-id", result["refusal"])
        self.assertIn(_INVENTED_TASK, result["error"])
        self.assertIn(_REAL_TASK, result["error"])
        self.mocks["post"].assert_not_called()

    def test_truncated_id_is_refused_with_the_full_id(self):
        result = self.submit(f"Fix tracker task {_INVENTED_TASK[:18]}… now.")
        self.assertFalse(result["ok"])
        self.mocks["post"].assert_not_called()
        result = self.submit(f"Fix task {_REAL_TASK[:8]}.")
        self.assertFalse(result["ok"])
        self.assertIn(_REAL_TASK, result["error"])
        self.assertIn("is a prefix", result["error"])

    def test_real_task_id_is_accepted_and_sha_is_ignored(self):
        result = self.submit(f"Fix task {_REAL_TASK}; see commit {secrets.token_hex(5)} "
                             f"and the SHA {secrets.token_hex(4)}.")
        self.assertTrue(result["ok"])
        self.mocks["post"].assert_called_once()

    def test_workstream_and_job_ids_are_checked(self):
        with patch.object(server, "_controller_get", side_effect=lambda path, *a, **k: (
                [{"workstreamId": _WORKSTREAM}] if path.startswith("/api/workstreams")
                else {"ok": False, "error": "Job not found"})):
            result = self.submit(f"Continue workstream {_INVENTED_WORKSTREAM} after "
                                 f"job {_JOB}.")
        self.assertFalse(result["ok"])
        kinds = sorted(p["kind"] for p in result["problems"])
        self.assertEqual(["job", "workstream"], kinds)
        self.assertIn(_WORKSTREAM, result["error"])

    def test_references_are_found_only_beside_kind_words(self):
        refs = id_guard.prompt_references(
            f"task id: {_REAL_TASK}, Job `{_JOB}`, commit abcdef0123, tasks deadbeef")
        self.assertEqual([("task", _REAL_TASK), ("job", _JOB), ("task", "deadbeef")], refs)

    def test_references_beyond_the_limit_are_still_returned(self):
        count = id_guard._MAX_PROMPT_REFERENCES + 5
        jobs = [str(uuid.uuid4()) for _ in range(count)]
        refs = id_guard.prompt_references(" ".join(f"job {j}" for j in jobs))
        self.assertEqual([("job", j) for j in jobs], refs)

    def test_prompt_over_the_limit_is_refused_before_any_lookup(self):
        jobs = [str(uuid.uuid4()) for _ in range(id_guard._MAX_PROMPT_REFERENCES)]
        prompt = " ".join(f"job {j}" for j in jobs) + f" then fix task {_INVENTED_TASK}."
        with patch.object(server, "_controller_get") as controller:
            result = self.submit(prompt)
        self.assertFalse(result["ok"])
        self.assertEqual("too-many-ids", result["refusal"])
        self.assertEqual(id_guard._MAX_PROMPT_REFERENCES + 1, result["count"])
        self.assertEqual(id_guard._MAX_PROMPT_REFERENCES, result["limit"])
        controller.assert_not_called()
        self.mocks["tracker"].assert_not_called()
        self.mocks["post"].assert_not_called()

    def test_prompt_at_the_limit_checks_its_last_reference(self):
        jobs = [str(uuid.uuid4()) for _ in range(id_guard._MAX_PROMPT_REFERENCES - 1)]
        prompt = " ".join(f"job {j}" for j in jobs) + f" then fix task {_INVENTED_TASK}."
        with patch.object(server, "_controller_get",
                          side_effect=lambda path, *a, **k: {"jobId": path.rsplit("/", 1)[-1]}):
            result = self.submit(prompt)
        self.assertFalse(result["ok"])
        self.assertEqual("unknown-id", result["refusal"])
        self.assertEqual([("task", _INVENTED_TASK)],
                         [(p["kind"], p["id"]) for p in result["problems"]])
        self.mocks["post"].assert_not_called()

    def test_existing_job_id_is_accepted(self):
        with patch.object(server, "_controller_get",
                          return_value={"jobId": _JOB, "status": "SUCCESS"}):
            self.assertIsNone(id_guard.require_existing("job", _JOB))

    def test_job_answer_without_the_record_is_unverifiable(self):
        other = str(uuid.uuid4())
        for answer in ({}, None, [], {"jobId": other}, {"error": "HTTP 500"}):
            with patch.object(server, "_controller_get", return_value=answer):
                refusal = id_guard.require_existing("job", _JOB)
            self.assertIsNotNone(refusal, answer)
            self.assertEqual("unverifiable-id", refusal["refusal"], answer)
        with patch.object(server, "_controller_get", return_value={}):
            result = self.submit(f"Follow up on job {_JOB}.")
        self.assertFalse(result["ok"])
        self.mocks["post"].assert_not_called()

    def test_unreachable_tracker_refuses_as_unverifiable(self):
        self.mocks["tracker"].side_effect = None
        self.mocks["tracker"].return_value = {"ok": False,
                                              "error": "Tracker unreachable: refused"}
        result = self.submit(f"Fix task {_REAL_TASK}.")
        self.assertFalse(result["ok"])
        self.assertEqual("unverifiable-id", result["refusal"])


class TestTaskIdScope(_SubmitTestBase):
    """A workspace-limited caller never learns another workspace's task id."""

    def setUp(self):
        super().setUp()
        self.mine = str(uuid.uuid4())
        self.theirs = str(uuid.uuid4())
        self.mocks["tracker"].side_effect = _tracker({
            self.mine: {"id": self.mine, "workspace_id": "W-MINE", "status": "open"},
            self.theirs: {"id": self.theirs, "workspace_id": "W-OTHER", "status": "open"},
        })
        _set_workspaces("W-MINE")
        self.addCleanup(_clear_workspaces)

    def test_prefix_of_an_out_of_scope_task_is_refused_without_its_id(self):
        refusal = id_guard.require_existing("task", self.theirs[:8])
        self.assertEqual("unknown-id", refusal["refusal"])
        self.assertNotIn("matches", refusal)
        self.assertNotIn(self.theirs, refusal["error"])

    def test_full_id_of_an_out_of_scope_task_is_unknown(self):
        refusal = id_guard.require_existing("task", self.theirs)
        self.assertEqual("unknown-id", refusal["refusal"])
        result = self.submit(f"Fix task {self.theirs}.")
        self.assertFalse(result["ok"])
        self.mocks["post"].assert_not_called()

    def test_in_scope_task_is_still_resolved(self):
        self.assertIsNone(id_guard.require_existing("task", self.mine))
        refusal = id_guard.require_existing("task", self.mine[:8])
        self.assertEqual([self.mine], refusal["matches"])
        self.assertIn("is a prefix", refusal["error"])

    def test_ambiguous_prefix_offers_only_in_scope_matches(self):
        shared = secrets.token_hex(4)
        mine = shared + str(uuid.uuid4())[8:]
        theirs = shared + str(uuid.uuid4())[8:]
        self.mocks["tracker"].side_effect = _tracker({
            mine: {"id": mine, "workspace_id": "W-MINE"},
            theirs: {"id": theirs, "workspace_id": "W-OTHER"},
        })
        refusal = id_guard.require_existing("task", shared)
        self.assertEqual([mine], refusal["matches"])
        self.assertNotIn(theirs, refusal["error"])
        near = id_guard.require_existing("task", shared + "-0000-0000")
        self.assertEqual([mine], near["matches"])
        self.assertNotIn(theirs, near["error"])

    def test_ambiguous_prefix_of_only_out_of_scope_tasks_is_unknown(self):
        shared = secrets.token_hex(4)
        first = shared + str(uuid.uuid4())[8:]
        second = shared + str(uuid.uuid4())[8:]
        self.mocks["tracker"].side_effect = _tracker({
            first: {"id": first, "workspace_id": "W-OTHER"},
            second: {"id": second, "workspace_id": "W-OTHER"},
        })
        refusal = id_guard.require_existing("task", shared)
        self.assertEqual("unknown-id", refusal["refusal"])
        self.assertNotIn("matches", refusal)

    def test_unlimited_caller_sees_every_match(self):
        _clear_workspaces()
        refusal = id_guard.require_existing("task", self.theirs[:8])
        self.assertEqual([self.theirs], refusal["matches"])


class TestTaskPreflight(_SubmitTestBase):
    """``task_id`` refuses a job whose task no longer needs doing."""

    def _task(self, **fields):
        task = {"id": _REAL_TASK, "title": "Fix it", "status": "open", "stage": "ready",
                "updated_at": "2026-12-19T00:00:00Z"}
        task.update(fields)
        self.mocks["tracker"].side_effect = _tracker({_REAL_TASK: task})

    def test_closed_task_is_refused(self):
        self._task(status="closed")
        result = self.submit("Fix the bug.", task_id=_REAL_TASK)
        self.assertFalse(result["ok"])
        self.assertEqual("preflight:task-closed", result["refusal"])
        self.mocks["post"].assert_not_called()

    def test_declined_task_is_refused(self):
        self._task(stage="declined")
        self.assertEqual("preflight:task-declined",
                         self.submit("Fix.", task_id=_REAL_TASK)["refusal"])

    def test_unknown_task_is_refused(self):
        result = self.submit("Fix.", task_id=_INVENTED_TASK)
        self.assertEqual("unknown-id", result["refusal"])

    def test_merge_after_last_update_is_refused(self):
        self._task(workstream_id="ws-9")
        with patch.object(server, "_resolve_github_repo",
                          return_value=("org", "repo", "feature/x", None)), \
                patch.object(server, "_find_pr_by_branch", return_value={
                    "ok": True, "found": True,
                    "pr": {"number": 1378, "merged_at": "2026-12-19T05:00:00Z"}}):
            result = self.submit("Fix.", task_id=_REAL_TASK)
        self.assertEqual("preflight:task-merged", result["refusal"])
        self.assertIn("#1378", result["error"])

    def test_open_task_is_submitted(self):
        self._task()
        self.assertTrue(self.submit("Fix.", task_id=_REAL_TASK)["ok"])

    def test_failed_merged_pr_lookup_is_refused_as_unverifiable(self):
        self._task(workstream_id="ws-9")
        with patch.object(server, "_resolve_github_repo",
                          return_value=("org", "repo", "feature/x", None)), \
                patch.object(server, "_find_pr_by_branch", return_value={
                    "ok": False, "error": "GitHub API error 502"}):
            result = self.submit("Fix.", task_id=_REAL_TASK)
        self.assertFalse(result["ok"])
        self.assertEqual("preflight:unverifiable", result["refusal"])
        self.assertIn("GitHub API error 502", result["error"])
        self.mocks["post"].assert_not_called()

    def test_unresolvable_repository_is_refused_as_unverifiable(self):
        self._task(workstream_id="ws-9")
        with patch.object(server, "_resolve_github_repo", return_value=(
                "", "", "", {"ok": False, "error": "Could not determine repository"})):
            result = self.submit("Fix.", task_id=_REAL_TASK)
        self.assertEqual("preflight:unverifiable", result["refusal"])
        self.assertIn("Could not determine repository", result["error"])
        self.mocks["post"].assert_not_called()

    def test_confirmed_absence_of_a_merge_is_submitted(self):
        self._task(workstream_id="ws-9")
        with patch.object(server, "_resolve_github_repo",
                          return_value=("org", "repo", "feature/x", None)), \
                patch.object(server, "_find_pr_by_branch", return_value={
                    "ok": True, "found": False, "branch": "feature/x"}):
            self.assertTrue(self.submit("Fix.", task_id=_REAL_TASK)["ok"])

    def test_closed_task_named_only_in_the_prompt_is_refused(self):
        self._task(status="closed")
        result = self.submit(f"Fix task {_REAL_TASK}.")
        self.assertFalse(result["ok"])
        self.assertEqual("preflight:task-closed", result["refusal"])
        self.assertIn("pass task_id", result["error"])
        self.mocks["post"].assert_not_called()

    def test_explicit_task_id_makes_other_prompt_tasks_context(self):
        closed = str(uuid.uuid4())
        self.mocks["tracker"].side_effect = _tracker({
            _REAL_TASK: {"id": _REAL_TASK, "title": "Fix it", "status": "open",
                         "stage": "ready"},
            closed: {"id": closed, "title": "Old", "status": "closed", "stage": "ready"}})
        self.assertTrue(self.submit(f"Fix it the way task {closed} did.",
                                    task_id=_REAL_TASK)["ok"])
        result = self.submit(f"Fix it the way task {closed} did.")
        self.assertEqual("preflight:task-closed", result["refusal"])
        self.assertEqual(closed, result["task_id"])

    def test_found_merge_without_its_record_is_refused_as_unverifiable(self):
        self._task(workstream_id="ws-9")
        for lookup in ({"ok": True, "found": True},
                       {"ok": True, "found": True, "pr": None},
                       {"ok": True, "found": True, "pr": "#1378"},
                       {"ok": True, "found": True, "pr": {"number": 1378}},
                       {"ok": True, "found": True, "pr": {"number": 1378, "merged_at": ""}}):
            with patch.object(server, "_resolve_github_repo",
                              return_value=("org", "repo", "feature/x", None)), \
                    patch.object(server, "_find_pr_by_branch", return_value=lookup):
                result = self.submit("Fix.", task_id=_REAL_TASK)
            self.assertFalse(result["ok"], lookup)
            self.assertEqual("preflight:unverifiable", result["refusal"], lookup)
            self.assertIn("without its merge time", result["error"], lookup)
        self.mocks["post"].assert_not_called()

    def test_unreadable_task_record_after_the_id_check_is_unverifiable(self):
        self._task(status="closed")
        verified = self.mocks["tracker"].side_effect
        for second in ({"ok": False, "error": "Tracker unreachable"}, {}, None,
                       {"ok": True}, {"ok": True, "task": None},
                       {"ok": True, "task": {"id": str(uuid.uuid4()), "status": "open"}}):
            answers = iter([verified(f"/v1/tasks/{_REAL_TASK}"), second])
            self.mocks["tracker"].side_effect = lambda path, *a, **k: next(answers)
            result = self.submit("Fix.", task_id=_REAL_TASK)
            self.assertFalse(result["ok"], second)
            self.assertEqual("preflight:unverifiable", result["refusal"], second)
            self.assertEqual(_REAL_TASK, result["task_id"], second)
        self.mocks["post"].assert_not_called()

    def test_task_id_with_surrounding_whitespace_is_checked(self):
        self._task(status="closed")
        result = self.submit("Fix.", task_id=f"  {_REAL_TASK}\n")
        self.assertEqual("preflight:task-closed", result["refusal"])

    def test_merge_before_last_update_is_submitted(self):
        self._task(workstream_id="ws-9", updated_at="2026-12-19T09:00:00Z")
        with patch.object(server, "_resolve_github_repo",
                          return_value=("org", "repo", "feature/x", None)), \
                patch.object(server, "_find_pr_by_branch", return_value={
                    "ok": True, "found": True,
                    "pr": {"number": 1378, "merged_at": "2026-12-19T05:00:00Z"}}):
            self.assertTrue(self.submit("Fix.", task_id=_REAL_TASK)["ok"])


class TestPlanStatus(_SubmitTestBase):
    """An implementation job needs a plan whose header approves it."""

    def _plan(self, status):
        text = f"---\nstatus: {status}\ncreated: 2026-12-20\n---\n# Plan\n"
        return {"content": base64.b64encode(text.encode()).decode()}

    def _submit_with_plan(self, status, prompt):
        with patch.object(server, "_resolve_github_repo",
                          return_value=("org", "repo", "project/x", None)), \
                patch.object(server, "_github_request", return_value=self._plan(status)):
            return self.submit(prompt)

    def test_proposed_plan_is_refused(self):
        result = self._submit_with_plan(
            "proposed", "Implement docs/plans/PLAN-x.md in full.")
        self.assertFalse(result["ok"])
        self.assertEqual("preflight:plan-not-approved", result["refusal"])
        self.mocks["post"].assert_not_called()

    def test_approved_plan_is_submitted(self):
        self.assertTrue(self._submit_with_plan(
            "approved", "Implement docs/plans/PLAN-x.md in full.")["ok"])

    def test_review_of_a_proposed_plan_is_not_an_implementation(self):
        self.assertTrue(self._submit_with_plan(
            "proposed", "Review docs/plans/PLAN-x.md against the code.")["ok"])

    def test_noun_and_descriptive_forms_are_not_implementation_requests(self):
        for prompt in ("Review the implementation section of docs/plans/PLAN-x.md.",
                       "Check whether the branch implements docs/plans/PLAN-x.md.",
                       "Note what was implemented from docs/plans/PLAN-x.md."):
            self.assertTrue(self._submit_with_plan("proposed", prompt)["ok"], prompt)

    def test_continuing_implementation_of_a_proposed_plan_is_refused(self):
        result = self._submit_with_plan(
            "proposed", "Continue implementing docs/plans/PLAN-x.md stage 2.")
        self.assertEqual("preflight:plan-not-approved", result["refusal"])

    def test_in_progress_plan_is_submitted(self):
        self.assertTrue(self._submit_with_plan(
            "in-progress", "Implement docs/plans/PLAN-x.md stage 3.")["ok"])

    def test_unrecognised_status_is_refused(self):
        result = self._submit_with_plan("draft", "Implement docs/plans/PLAN-x.md in full.")
        self.assertFalse(result["ok"])
        self.assertEqual("preflight:plan-not-approved", result["refusal"])
        self.assertEqual("invalid status 'draft'", result["status"])
        self.mocks["post"].assert_not_called()

    def test_plan_without_a_header_is_refused(self):
        text = "# Plan\nstatus: approved\n"
        with patch.object(server, "_resolve_github_repo",
                          return_value=("org", "repo", "project/x", None)), \
                patch.object(server, "_github_request", return_value={
                    "content": base64.b64encode(text.encode()).decode()}):
            result = self.submit("Implement docs/plans/PLAN-x.md.")
        self.assertFalse(result["ok"])
        self.assertEqual("missing front matter", result["status"])
        self.mocks["post"].assert_not_called()

    def test_unreadable_plan_is_not_refused(self):
        for answer in ({"ok": False, "error": "Not Found"}, None, {"content": ""}):
            with patch.object(server, "_resolve_github_repo",
                              return_value=("org", "repo", "project/x", None)), \
                    patch.object(server, "_github_request", return_value=answer):
                self.assertTrue(self.submit("Implement docs/plans/PLAN-x.md.")["ok"], answer)


class TestSubmitter(_SubmitTestBase):
    """Every submission records who made it."""

    def test_submitted_by_is_the_caller_label(self):
        self.assertTrue(self.submit("Fix.")["ok"])
        payload = self.mocks["post"].call_args[0][1]
        self.assertEqual("ar-manager:test", payload["submittedBy"])

    def test_submitter_identity_appends_the_client_session_id(self):
        request = MagicMock()
        request.headers = {"mcp-session-id": "sess-1"}
        context = MagicMock()
        context.request_context.request = request
        with patch.object(server.mcp, "get_context", return_value=context):
            self.assertEqual("ar-manager:test#sess-1", submit_preflight.submitter_identity())
        request.headers = {}
        with patch.object(server.mcp, "get_context", return_value=context):
            self.assertEqual("ar-manager:test", submit_preflight.submitter_identity())

    def test_schema_offers_the_new_arguments(self):
        properties = server.mcp._tool_manager._tools[
            "workstream_submit_task"].parameters["properties"]
        self.assertIn("concurrent_on_branch", properties)
        self.assertIn("task_id", properties)
        self.assertIn("deliverable", properties)


class TestDeliverable(_SubmitTestBase):
    """A declared deliverable is validated and forwarded to the controller."""

    def test_valid_deliverables_are_forwarded(self):
        for value in ("commit", "report", "commit:docs/research/hpc/**"):
            self.assertTrue(self.submit("Fix.", deliverable=value)["ok"])
            payload = self.mocks["post"].call_args[0][1]
            self.assertEqual(value, payload["deliverable"])

    def test_undeclared_deliverable_is_not_sent(self):
        self.assertTrue(self.submit("Fix.")["ok"])
        self.assertNotIn("deliverable", self.mocks["post"].call_args[0][1])

    def test_unknown_deliverable_is_refused_before_submitting(self):
        for value in ("pr", "commit:", "Commit", "artifact:x"):
            result = self.submit("Fix.", deliverable=value)
            self.assertFalse(result["ok"])
            self.assertEqual("invalid-deliverable", result["refusal"])
        self.mocks["post"].assert_not_called()


if __name__ == "__main__":
    unittest.main()
