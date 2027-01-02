#!/usr/bin/env bash
# ─── pom.xml structure lock ──────────────────────────────────────────
#
# The dependency and module structure of the Maven build may change only on a
# branch named structure/..., chosen before the work starts because the
# structure is its subject. Structure means <dependency>, <dependencies>,
# <dependencyManagement>, <module>, <modules> and <parent> entries added,
# removed or rewritten; a version, property or coordinate change to an
# existing entry is not structural and passes on every branch. The definition
# is .claude/hooks/lib/pom_structure_check.py, the same classifier the agent
# edit hook (block-pom-write.sh) uses, so the hook and CI cannot disagree.
#
# A structure/ branch does not unlock CI files: the CI file lock
# (check-ci-file-lock.sh) still accepts only ci/... for those. A structure/
# branch may carry the ordinary code changes its structural change requires.
#
# Trusted by construction: the classifier is read from the branch's merge base
# (or, when the merge base predates it, from the base branch), so a branch
# cannot exempt itself by editing the classifier or the prefix it names. The
# branch head's copy is used only while neither trusted tree has one, which is
# the branch introducing it. The pipeline reads this script the same way.
#
# Usage:
#   check-pom-structure.sh <base-ref> <branch>
#
# Exit codes:
#   0 - no structural change, the branch is a structure/ branch, or the
#       classifier exists nowhere (the check predates the branch and its base)
#   1 - the branch could not be compared (no evidence is not a pass)
#   4 - BLOCKED: structural pom.xml change outside a structure/ branch

set -euo pipefail

BASE_REF="${1:-}"
BRANCH="${2:-}"

if [ -z "$BASE_REF" ]; then
    echo "Usage: $0 <base-ref> <branch>" >&2
    exit 1
fi

CLASSIFIER_PATH=.claude/hooks/lib/pom_structure_check.py

if ! MERGE_BASE=$(git merge-base "$BASE_REF" HEAD 2>&1); then
    echo "::error::No merge base between ${BASE_REF} and HEAD — the pom.xml structure lock cannot be checked:"
    echo "$MERGE_BASE"
    exit 1
fi

TRUSTED=$(mktemp -d)
trap 'rm -rf "$TRUSTED"' EXIT
CLASSIFIER="$TRUSTED/pom_structure_check.py"

for REF in "$MERGE_BASE" "$BASE_REF" HEAD; do
    if git cat-file -e "${REF}:${CLASSIFIER_PATH}" 2>/dev/null; then
        git show "${REF}:${CLASSIFIER_PATH}" > "$CLASSIFIER"
        echo "Using ${CLASSIFIER_PATH} from ${REF}."
        break
    fi
done

if [ ! -s "$CLASSIFIER" ]; then
    echo "::notice::${CLASSIFIER_PATH} exists neither at the merge base, on ${BASE_REF} nor at HEAD — the pom.xml structure lock is not applied."
    exit 0
fi

python3 -I "$CLASSIFIER" --ci "$MERGE_BASE" "$BRANCH"
