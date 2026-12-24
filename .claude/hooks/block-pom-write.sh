#!/usr/bin/env bash
# PreToolUse — Write/Edit/MultiEdit: block pom.xml changes that affect the
# dependency or module structure, except on a structure/... branch.
#
# Non-structural changes (versions, properties, group and artifact ids,
# exclusions, plugin configuration) are allowed on every branch.
# Structural: additions or removals of <dependency>, <dependencies>,
#             <dependencyManagement>, <module>, <modules>, <parent> elements.
#
# A structural change is allowed only when the repository holding the pom.xml
# is on a branch whose name starts with structure/. The branch is read from
# that repository (a job's checkout, or a dependent repository beside it); when
# it cannot be determined (detached HEAD, no repository) the change is refused.
#
# The decision lives in .claude/hooks/lib/pom_structure_check.py, which the
# Bash-route guard (source_write_check.py) and the CI check
# (tools/ci/agent-protection/check-pom-structure.sh) share.
#
# Exit 0  → allow
# Exit 2  → BLOCK (structural change outside a structure/ branch)
set -euo pipefail

HOOK_DIR="$(cd "$(dirname "$0")" && pwd)"

exec python3 "$HOOK_DIR/lib/pom_structure_check.py" --stdin
