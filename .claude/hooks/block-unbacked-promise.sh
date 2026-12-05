#!/usr/bin/env bash
# Stop hook: refuse a reply that promises a future action nothing will trigger.
#
# An interactive assistant only runs again when the user sends a message, or
# when a mechanism it set up this session fires (a scheduled prompt, a Monitor,
# or a background Bash/Agent/Workflow). A reply that ends "I'll let you know
# when the job finishes" with none of those in place is a promise nobody will
# keep. This hook blocks the stop so the assistant rewrites the reply.
#
# Thin wrapper; the decision logic lives in
# .claude/hooks/lib/stop_promise_check.py (stdlib only, no network, no
# subprocess). See docs/internals/agent-hooks.md.
set -euo pipefail
exec python3 -I "$(cd "$(dirname "$0")" && pwd)/lib/stop_promise_check.py" --stdin
