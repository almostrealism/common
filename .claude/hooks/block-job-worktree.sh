#!/usr/bin/env bash
# PreToolUse — EnterWorktree / Agent / Task / Edit / Write / MultiEdit /
# NotebookEdit / Bash / MCP tools: in every session, interactive or FlowTree
# job, keep all work in the session's own working tree. Hooks load from and
# check only that tree, so work in another git worktree escapes them, and a
# job's harness captures nothing else.
#
# The decision logic lives in .claude/hooks/lib/job_worktree_check.py.
set -euo pipefail
exec python3 "$(cd "$(dirname "$0")" && pwd)/lib/job_worktree_check.py" --stdin
