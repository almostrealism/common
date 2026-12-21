"""Tools withheld from agent jobs refuse a job's token on the server as well.

The harnesses keep the operator-only ar-manager tools
(``tool_capabilities.EXCLUDED_TOOLS``) off an agent session's allowlist, but a
job's token is a bearer that reaches this server over HTTP whatever its harness
offers. So every excluded tool that can change anything refuses an agent
binding itself, before any controller, tracker or GitHub call and before any
file is written: the tracker tools and the operator-only workspace, workstream
and controller tools through ``_require_person``, the project tools through the
``pipeline`` scope a job's token never carries, and the two dispatch tools
through the dispatch-capable gate.

The walk over ``EXCLUDED_TOOLS`` holds a tool added to that list later to the
same rule, unless it only reads and is named in ``_READ_ONLY_EXCLUDED_TOOLS``,
whose members are checked to change nothing when a job calls them.

Every test here restores the request context it changed, because the suite
runs in one process and the next module must not inherit an agent binding.
"""

import inspect
import os
import sys
import tempfile
import time
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_scopes, _set_workspaces, _clear_workspaces,
    _reset_workspace_cache,
)
import auth  # noqa: E402
import github_api  # noqa: E402
import tool_capabilities  # noqa: E402

# Excluded tools that only read: withheld because their audience is the
# operator, not because a job may not see what they return.
_READ_ONLY_EXCLUDED_TOOLS = (
    "workspace_get_config",
    "workspace_secret_list_names",
    "workstream_introspect",
)

# The helpers through which a tool reaches the controller or the tracker.
_OUTBOUND_HELPERS = (
    "_controller_get",
    "_controller_post",
    "_tracker_get",
    "_tracker_post",
    "_tracker_put",
    "_tracker_delete",
)

# The subset of those helpers that changes state.
_WRITE_HELPERS = ("_controller_post", "_tracker_post", "_tracker_put", "_tracker_delete")

_SHARED_SECRET = "test-shared-secret"
_AGENT_WORKSPACE = "T-agent"
_AGENT_WORKSTREAM = "ws-agent"
_AGENT_JOB = "job-agent"


def _controller_reads(path: str, *args, **kwargs):
    """Answer a controller read the way a controller holding one workstream,
    in the agent's workspace, with one declared secret would."""
    if path.startswith("/api/workstreams"):
        return [{"workstreamId": _AGENT_WORKSTREAM, "workspaceId": _AGENT_WORKSPACE}]
    if path.startswith("/api/secrets"):
        return {"names": ["deploy-key"], "payload": {"value": "not-a-secret"}}
    if path.startswith("/api/workspaces/"):
        return {"ok": True, "workspaceId": _AGENT_WORKSPACE}
    return {}


def _act_as_agent_job(workspace_scoped: bool) -> None:
    """Bind the request context to a job's token, as the auth middleware does.

    The token is minted and validated by the server's own temp-token code, so
    the scopes it carries are the ones a controller-issued job token carries
    today, and the walk keeps pace if they change.

    Args:
        workspace_scoped: True for a multi-workspace deployment, where a job's
            token is limited to its workstream's workspace; False for a
            single-workspace one, where it is unscoped.
    """
    token = server._mint_temp_token(_AGENT_WORKSTREAM, _AGENT_JOB, ttl_seconds=60)
    scopes, label, workstream_id, job_id = server._validate_temp_token(token)
    server._set_scopes(scopes, label)
    server._set_workspace_scopes([_AGENT_WORKSPACE] if workspace_scoped else None)
    server._set_token_context(workstream_id, job_id)


def _act_as_person(*scopes: str) -> None:
    """Bind the request context to a static token holding *scopes*, which the
    auth middleware records with an empty workstream and job binding."""
    _grant_scopes(*scopes)
    server._set_token_context("", "")


def _warm_dispatch_cache_without_the_agent() -> None:
    """Make the dispatch gate's answer for the agent's workstream a fresh
    "not dispatch-capable", with no controller round-trip."""
    server._dispatch_capable_cache["ids"] = set()
    server._dispatch_capable_cache["fetched"] = time.monotonic()


def _reset_dispatch_cache() -> None:
    """Return the dispatch cache to its cold state."""
    server._dispatch_capable_cache["ids"] = None
    server._dispatch_capable_cache["fetched"] = 0.0


class _RequestContextTestBase(unittest.TestCase):
    """Patches every outbound helper and restores the request context.

    Subclasses read ``self.outbound`` (helper name to mock), ``self.github``
    and ``self.output_dir``, a temporary directory a refused call must leave
    empty.
    """

    def setUp(self):
        scope_snapshot = auth._snapshot_scopes()
        self.addCleanup(auth._restore_scopes, scope_snapshot)
        self.addCleanup(server._set_token_context, None, None)
        self.addCleanup(_clear_workspaces)
        self.addCleanup(_reset_workspace_cache)
        self.addCleanup(_reset_dispatch_cache)
        _clear_workspaces()
        _reset_workspace_cache()
        _warm_dispatch_cache_without_the_agent()

        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.output_dir = temporary.name

        self._start(patch.object(server, "SHARED_SECRET", _SHARED_SECRET))
        self.outbound = {}
        for name in _OUTBOUND_HELPERS:
            reply = {"side_effect": _controller_reads} if name == "_controller_get" \
                else {"return_value": {"ok": True}}
            self.outbound[name] = self._start(patch.object(server, name, **reply))
        self.github = self._start(
            patch.object(server, "_github_request", return_value={"ok": True}))
        self._start(patch.object(github_api, "_github_request", new=self.github))

    def _start(self, patcher):
        """Start *patcher*, stop it on cleanup, and return what it patched in."""
        started = patcher.start()
        self.addCleanup(patcher.stop)
        return started

    def _reset_observations(self) -> None:
        """Forget the calls recorded and the files written so far, so that
        each subtest is judged only by what its own call did."""
        for mock in self.outbound.values():
            mock.reset_mock()
        self.github.reset_mock()
        for entry in os.listdir(self.output_dir):
            os.remove(os.path.join(self.output_dir, entry))

    def _assert_nothing_reached(self) -> None:
        """Assert no outbound helper ran and no file was written."""
        for name, mock in self.outbound.items():
            self.assertEqual(mock.call_count, 0, f"{name} was called")
        self.assertEqual(self.github.call_count, 0, "_github_request was called")
        self.assertEqual(os.listdir(self.output_dir), [])


class TestExcludedToolsRefuseAgentJobTokens(_RequestContextTestBase):
    """The server-side half of the agent allowlist, for every excluded tool."""

    def _arguments(self, name: str) -> dict:
        """Return arguments for *name*: a placeholder for every parameter it
        requires, and the values that would carry the call to its side effect
        if nothing refused it."""
        overrides = {
            "controller_update_config": {"accept_automated_jobs": "false"},
            "workspace_update_config": {"workspace_id": _AGENT_WORKSPACE, "name": "renamed"},
            "workspace_secret_render_file": {
                "workstream_id": _AGENT_WORKSTREAM,
                "secret_name": "deploy-key",
                "template": "plain",
                "output_path": os.path.join(self.output_dir, "rendered"),
            },
            "workstream_archive_many": {"workstream_ids": _AGENT_WORKSTREAM},
            "workstream_unarchive_many": {"workstream_ids": _AGENT_WORKSTREAM},
            "workspace_get_config": {"workspace_id": _AGENT_WORKSPACE},
            "workspace_secret_list_names": {"workstream_id": _AGENT_WORKSTREAM},
            "workstream_introspect": {"workstream_id": _AGENT_WORKSTREAM},
        }
        arguments = {}
        for parameter in inspect.signature(getattr(server, name)).parameters.values():
            if parameter.default is not inspect.Parameter.empty:
                continue
            if parameter.annotation is bool:
                arguments[parameter.name] = False
            elif parameter.annotation is int:
                arguments[parameter.name] = 1
            else:
                arguments[parameter.name] = "placeholder"
        arguments.update(overrides.get(name, {}))
        return arguments

    def test_every_excluded_tool_that_can_change_state_refuses_a_job_token(self):
        """Each such tool raises PermissionError for a job's token, in either
        deployment mode, before it contacts anything or writes a file."""
        guarded = [name for name in tool_capabilities.EXCLUDED_TOOLS
                   if name not in _READ_ONLY_EXCLUDED_TOOLS]
        self.assertTrue(guarded)
        for workspace_scoped in (False, True):
            for name in guarded:
                with self.subTest(tool=name, workspace_scoped=workspace_scoped):
                    self._reset_observations()
                    arguments = self._arguments(name)
                    _act_as_agent_job(workspace_scoped)
                    with self.assertRaises(PermissionError):
                        getattr(server, name)(**arguments)
                    self._assert_nothing_reached()

    def test_read_only_exemptions_are_excluded_tools_that_change_nothing(self):
        """A tool exempt from the walk above is still withheld from agents,
        and a job's call to it writes nothing anywhere."""
        self.assertTrue(set(_READ_ONLY_EXCLUDED_TOOLS) <= set(tool_capabilities.EXCLUDED_TOOLS))
        for name in _READ_ONLY_EXCLUDED_TOOLS:
            with self.subTest(tool=name):
                self._reset_observations()
                arguments = self._arguments(name)
                _act_as_agent_job(workspace_scoped=False)
                getattr(server, name)(**arguments)
                for helper in _WRITE_HELPERS:
                    self.assertEqual(self.outbound[helper].call_count, 0, f"{helper} was called")
                self.assertEqual(self.github.call_count, 0)
                self.assertEqual(os.listdir(self.output_dir), [])

    def test_the_guard_refuses_either_half_of_an_agent_binding(self):
        """Only a caller bound to neither a workstream nor a job is a person,
        matching how the auth middleware records a static token."""
        _act_as_person("read", "write")
        server._require_person("tool", "reason")
        server._set_token_context(None, None)
        server._require_person("tool", "reason")
        for workstream_id, job_id in ((_AGENT_WORKSTREAM, None), (None, _AGENT_JOB),
                                      (_AGENT_WORKSTREAM, _AGENT_JOB)):
            with self.subTest(workstream_id=workstream_id, job_id=job_id):
                server._set_token_context(workstream_id, job_id)
                with self.assertRaises(PermissionError) as refused:
                    server._require_person("tool", "reason")
                self.assertIn("tool is left to people: reason", str(refused.exception))


class TestHostSideSecretRendering(_RequestContextTestBase):
    """Rendering a secret into a file on the ar-manager host is an operator's
    write: a job's token and a read-only token are both refused before the
    secret is fetched."""

    def _render(self) -> dict:
        """Render the declared secret into the temporary directory."""
        return server.workspace_secret_render_file(
            workstream_id=_AGENT_WORKSTREAM,
            secret_name="deploy-key",
            template="value={{value}}\n",
            output_path=os.path.join(self.output_dir, "rendered"),
        )

    def test_a_job_token_is_refused_before_the_secret_is_fetched(self):
        """A job is pointed at ar-secrets, and nothing is fetched or written."""
        _act_as_agent_job(workspace_scoped=True)
        with self.assertRaises(PermissionError) as refused:
            self._render()
        self.assertIn("ar-secrets", str(refused.exception))
        self._assert_nothing_reached()

    def test_a_read_only_token_is_refused_before_the_secret_is_fetched(self):
        """Reading a secret is not enough: writing the file needs ``write``."""
        _act_as_person("read")
        with self.assertRaises(PermissionError):
            self._render()
        self._assert_nothing_reached()

    def test_a_person_holding_read_and_write_renders_the_file(self):
        """The operator path the refusals leave in place still works."""
        _act_as_person("read", "write")
        result = self._render()
        self.assertTrue(result["ok"], msg=result)
        self.assertEqual(os.listdir(self.output_dir), ["rendered"])


class TestWorkspaceConfigUpdateScope(_RequestContextTestBase):
    """A workspace-scoped token changes only its own workspace's configuration,
    as it may read only its own with ``workspace_get_config``."""

    def test_a_scoped_token_is_refused_for_another_workspace(self):
        """The refusal comes before the controller is contacted."""
        _act_as_person("read", "write")
        _set_workspaces(_AGENT_WORKSPACE)
        with self.assertRaises(PermissionError):
            server.workspace_update_config(workspace_id="T-other", name="renamed")
        self._assert_nothing_reached()

    def test_a_scoped_token_updates_its_own_workspace(self):
        """Only the named fields reach the controller, for the token's workspace."""
        _act_as_person("read", "write")
        _set_workspaces(_AGENT_WORKSPACE)
        result = server.workspace_update_config(workspace_id=_AGENT_WORKSPACE, name="renamed")
        self.assertTrue(result["ok"], msg=result)
        path, payload = self.outbound["_controller_post"].call_args[0]
        self.assertIn(_AGENT_WORKSPACE, path)
        self.assertEqual(payload, {"name": "renamed"})


if __name__ == "__main__":
    unittest.main()
