#!/usr/bin/env python3
"""Tell a FlowTree job session apart from an interactive one.

A policy can be limited to job sessions through this test (see
``JOB_ONLY_POLICIES`` in git_command_check.py). The worktree policies are not:
work in a second git worktree escapes the hooks of the session's own tree in
any session, and in a job is also lost, since the harness stages, commits and
pushes only the job's own working tree while the job still reports success.

The harness marks every agent process it starts with ``AR_FLOWTREE_JOB=1``
(``AgentRunRequest.ENV_FLOWTREE_JOB``, set in
``AgentProcessRunner.applyRequestToProcessBuilder`` after the workstream's own
environment, so a workstream cannot clear it). A session is also treated as a
job when ``AR_WORKSTREAM_URL`` is set: the harness has always set it for a
job bound to a workstream, so nodes still running a harness from before the
marker existed stay covered. Neither variable is set in an interactive session,
and a hook reads the environment the session was started with, which nothing
inside the session can change.
"""

import os

JOB_MARKER = "AR_FLOWTREE_JOB"
LEGACY_JOB_VARIABLES = ("AR_WORKSTREAM_URL",)


def is_flowtree_job(environ=None):
    """True when the session was started by the FlowTree harness."""
    env = os.environ if environ is None else environ
    return any(env.get(name, "").strip() for name in (JOB_MARKER,) + LEGACY_JOB_VARIABLES)
