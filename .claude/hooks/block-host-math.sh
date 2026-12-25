#!/usr/bin/env bash
# PreToolUse — Write/Edit/MultiEdit: block an edit that adds host-side Java math
# (Vector arithmetic, getX()/getY()/getZ() arithmetic, .evaluate() inside a
# func(...) lambda) to a .java file under any src/main tree.
#
# Thin wrapper; decision logic lives in .claude/hooks/lib/host_math_check.py.
set -euo pipefail
exec python3 "$(cd "$(dirname "$0")" && pwd)/lib/host_math_check.py" --stdin
