#!/usr/bin/env bash
# ─── Detect test-hiding modifications ─────────────────────────────────
#
# Compares the current branch against a base branch and flags any
# modifications to existing test files that look like they are hiding
# failures rather than fixing production code.
#
# Usage:
#   detect-test-hiding.sh <base-branch> [output-file]
#
# The script examines git diff output for test files that existed on the
# base branch and flags suspicious patterns:
#   - Added @Ignore / @Disabled annotations on existing methods
#   - Deleted or commented-out assertions and test methods
#   - Weakened assertions (assertEquals -> assertTrue, etc.)
#   - Added try/catch blocks in existing methods that swallow exceptions
#   - Changed expected values in assertions
#   - Added skipLongTests guards to existing methods
#   - Added @TestDepth annotations to existing methods
#
# Method-scoping: patterns that flag *added* annotations or guards (1, 4, 5, 6)
# associate each suspicious + line with the method that owns it in HEAD, and
# only fire when that method also existed on the base branch. Method spans
# are computed by counting { and } from each declaration through its matching
# closing brace; "owns" ranges then extend each method to include the
# annotations/javadoc/blank lines that immediately precede its declaration.
# This prevents false positives when a branch adds brand-new test methods
# that legitimately carry @TestDepth, skipLongTests, etc.
#
# Assertion counting (Pattern 2, NET_ASSERTIONS_REMOVED) is deliberately NOT
# method-scoped: it counts assertion *calls* everywhere in a modified base-branch
# test file — inside @Test bodies and inside helper methods alike — and nets them
# per file, so stripping an assertEquals out of a helper that the @Test methods
# call is still caught. It excludes two kinds of line that are not assertion
# calls: comment lines (prose "assert" in Javadoc) and method *declaration* lines
# whose name begins with "assert" (e.g. `protected void assertWithin(...) {`) — a
# method name is not an assertion call. The declaration exclusion is applied
# symmetrically to the removed and added side. Pattern 3
# (NET_TEST_METHODS_REMOVED) counts the `@Test` annotation itself via
# count_test_annotations, which strips string/char literals and line and block
# comments (tracking multi-line `/* ... */` state across a hunk) before matching
# `@Test`/`@Test(...)` as an annotation. That makes the count immune to four
# disguises a bare regex cannot see through: the @TestProperties/@TestDepth/
# @TestFactory prefixes (trailing boundary), the token inside a string literal,
# the token inside a line or block comment — including an unstarred
# `/*\n@Test\n*/` continuation — and, counted rather than missed, a real `@Test`
# preceded on its line by a sibling annotation (`@TestProperties(...) @Test(...)`).
#
# Exit codes:
#   0 - no test-hiding detected (or only new test files modified)
#   1 - invalid arguments, or the branch could not be checked (no merge-base,
#       no listing of the comparison base, a modified file unreadable there)
#   2 - test-hiding patterns detected
#   3 - the audit could not run: a tool it uses (git, grep, sed, awk, ...)
#       failed; stderr names the command. This is never a finding.
# Every code other than 0 and 2 means "the audit could not run".
#
# Portability: the script runs on the Linux CI runners (GNU grep, sed, awk)
# and, through the job harness, on macOS agent hosts (BSD grep and sed, the
# one-true-awk, bash 3.2). It uses only POSIX extended regular expressions and
# options both families share — never grep -P, sed -r, `\b`/`\s`/`\w`,
# readarray or `declare -A` — so every pattern detects the same changes on both.
#
# Outputs (to GITHUB_OUTPUT if available):
#   violation_count=<N>
#   has_violations=true|false

set -eEuo pipefail

# ── The audit could not run: a distinct outcome, never a finding ─────────
#
# Exit 2 means test hiding was found and exit 0 means the change is clean.
# Neither may ever be reported because a tool the audit depends on failed:
# grep's own exit status for an error is 2, so before this trap a grep that
# rejected an option made a `set -e` abort indistinguishable from a finding,
# and a grep error swallowed by `|| true` made a pattern silently detect
# nothing. Every command failure that is not handled where it happens —
# including one inside a function or a command substitution, which `-E`
# (errtrace) extends this trap to — ends the run with AUDIT_FAILED_EXIT_CODE
# and a message that names the failing command and says that no finding was
# made. Callers (CI's test-integrity-check and the job harness's
# TestHidingAudit) treat every exit code other than 0 and 2 as "the audit
# could not run" and stop the change without blaming its tests.
#
# Because errtrace carries the trap into command substitutions, a substitution
# whose failure the script handles itself (`if ! X=$(cmd)`) writes its command
# as `$(cmd || exit $?)`: the status still reaches the `if`, but the trap does
# not fire inside the subshell and print an AUDIT FAILED message for a failure
# that is expected (no MERGE_HEAD outside a merge) or reported separately.
AUDIT_FAILED_EXIT_CODE=3

audit_failed() {
    local status="$1"
    local line="$2"
    local command="$3"
    echo "AUDIT FAILED: detect-test-hiding.sh could not run to completion — no test-hiding finding was made." >&2
    echo "The command at line ${line} failed with status ${status}: ${command}" >&2
    exit "$AUDIT_FAILED_EXIT_CODE"
}
trap 'audit_failed "$?" "$LINENO" "$BASH_COMMAND"' ERR

# Runs grep with its arguments, treating "no line selected" (status 1) as
# success so a pattern that matches nothing yields empty output (or a count
# of 0 under -c). Any other failure — an unsupported option, an invalid
# expression, an unreadable input — is returned, so the ERR trap reports the
# audit as unable to run instead of the pattern as having found nothing.
# Only POSIX options (-E, -F, -c, -v, -x, -o) are used with it; -o is not
# POSIX but has the same meaning in GNU and BSD grep.
grep_lines() {
    local status=0
    grep "$@" || status=$?
    if [ "$status" -gt 1 ]; then
        echo "grep $* failed with status ${status}" >&2
        return "$status"
    fi
    return 0
}

# Reports whether the extended regular expression $1 matches the text $2,
# using bash's own `[[ =~ ]]` (POSIX ERE through the C library on every
# platform), so no external tool is involved. An invalid expression is an
# audit failure, never a "no match".
matches_ere() {
    local re="$1"
    local text="$2"
    local status=0
    [[ $text =~ $re ]] || status=$?
    if [ "$status" -gt 1 ]; then
        audit_failed "$status" "$LINENO" "invalid regular expression: $re"
    fi
    return "$status"
}

NEWLINE=$'\n'

# Reports whether the newline-delimited list $1 contains $2 as a whole line.
# Plain parameter matching: no external tool, so it cannot fail and be read
# as "absent".
has_line() {
    [[ "${NEWLINE}$1${NEWLINE}" == *"${NEWLINE}$2${NEWLINE}"* ]]
}

BASE_BRANCH="${1:-}"
OUTPUT_FILE="${2:-}"

if [ -z "$BASE_BRANCH" ]; then
    echo "Usage: $0 <base-branch> [output-file]" >&2
    exit 1
fi

# ── Merge-base with the base branch ─────────────────────────────────
#
# Base-branch file existence and content are read from this commit, not
# from the live tip of $BASE_BRANCH — see validate-agent-commit.sh for
# why comparing against a moving base branch misattributes master's own
# later edits to the agent's branch. A merge-base that cannot be
# computed is treated as "nothing can be checked", the same fail-closed
# posture the diff-unavailable case below already takes.
if ! MERGE_BASE=$(git merge-base "$BASE_BRANCH" HEAD 2>&1 || exit $?); then
    echo "Cannot compute merge-base of ${BASE_BRANCH} and HEAD — the branch cannot be checked:" >&2
    echo "$MERGE_BASE" >&2

    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "violation_count=0" >> "$GITHUB_OUTPUT"
        echo "has_violations=false" >> "$GITHUB_OUTPUT"
    fi

    exit 1
fi

# ── Candidate change under audit: the working tree ──────────────────
#
# Every check below reads its diff, its line numbers and its file
# contents from the SAME state: the working tree (including staged and
# unstaged edits), compared against COMPARE_BASE. The working tree is
# what the agent is about to commit, so it is what must be audited.
# Diffing committed history alone (BASE...HEAD) both missed the agent's
# uncommitted work and, when the working tree had moved on from HEAD,
# paired committed-diff line numbers with working-tree file contents and
# reported phantom violations.
#
# COMPARE_BASE is normally the merge-base computed above. When a merge of
# the base branch is in progress it is MERGE_HEAD instead: the base
# branch's own commits are already contained in MERGE_HEAD, so a diff
# against it excludes them and attributes only the branch's divergence —
# its committed work plus the agent's in-progress conflict resolution —
# to the agent. Diffing against the plain merge-base during a merge would
# count every change the base branch brought in as the agent's own, which
# is how a line-shifting merge of master produced a false positive.
#
# The override is honoured only when MERGE_HEAD is an ancestor of
# $BASE_BRANCH — that is, the in-progress merge really is a merge of the
# base branch (or of something the base branch already contains). A bare
# MERGE_HEAD proves only that *some* merge is in progress; an agent could
# otherwise merge an unrelated branch to move the baseline off the
# merge-base, so any test weakening carried by that branch — already
# contained in its tip and thus excluded from a diff against it — would
# escape the audit. When the merge is of anything else, fall back to the
# merge-base, which attributes every incoming change to the agent (the
# safe over-reporting direction).
if MERGE_HEAD_SHA=$(git rev-parse -q --verify "MERGE_HEAD^{commit}" 2>/dev/null || exit $?) \
        && git merge-base --is-ancestor "$MERGE_HEAD_SHA" "$BASE_BRANCH" 2>/dev/null; then
    COMPARE_BASE="$MERGE_HEAD_SHA"
    echo "Merge of ${BASE_BRANCH} in progress — auditing the working tree against the merged-in base ${COMPARE_BASE}."
else
    COMPARE_BASE="$MERGE_BASE"
fi

# ── Comparison-base file listing ────────────────────────────────────
#
# Every "does this file exist at the comparison base" question below is
# answered from this one-time listing rather than a per-file
# `git cat-file -e <rev>:<path>` probe: for that object-name form git
# reports the same exit code and message whether the path is absent from
# the tree or the lookup itself failed, so the probe cannot tell them apart. A listing failure is treated the
# same as the diff-unavailable case above: no evidence is a reason to
# stop, not a reason to report a clean audit.
if ! COMPARE_BASE_FILE_LIST=$(git ls-tree -r --name-only "$COMPARE_BASE" 2>&1 || exit $?); then
    echo "Cannot list files at comparison base ${COMPARE_BASE} — the branch cannot be checked:" >&2
    echo "$COMPARE_BASE_FILE_LIST" >&2

    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "violation_count=0" >> "$GITHUB_OUTPUT"
        echo "has_violations=false" >> "$GITHUB_OUTPUT"
    fi

    exit 1
fi

# The listing is held as a newline-delimited string rather than an
# associative array: `declare -A` needs bash 4, and macOS still ships
# bash 3.2 as /bin/bash, where it aborts the script outright under
# `set -e`. This guard also runs outside CI -- TestHidingAudit invokes
# detect-test-hiding.sh from the job harness before every commit -- so it
# has to work under the oldest bash any agent host provides.
#
# Reports whether $1 exists at the comparison base. Exact whole-line
# membership in the listing above -- the listing's own success was already
# checked, so this can never confuse "absent" with "lookup failed".
compare_base_has_file() {
    has_line "$COMPARE_BASE_FILE_LIST" "$1"
}

VIOLATION_COUNT=0
VIOLATIONS=""

# ── Pattern-2 helper: assert-like method DECLARATION shape ────────────────
#
# Pattern 2 counts assertion *calls* (see below). The bare word "assert" in its
# regex also matches a method whose NAME begins with "assert" — but a method
# name is not an assertion. A helper such as
#   protected void assertWithin(String stage, PackedCollection actual, ...) {
# therefore counts as an "assertion" on the single line where it is *declared*,
# not only where it is *called*. Moving that helper into a shared base class
# deletes its declaration from this file and would be mis-counted as a removed
# assertion (observed on feature/sa3-prep, SAMEResamplingParityTest.java).
#
# A declaration has a shape a call never has: an assert-like identifier led by a
# return type (optionally preceded by modifiers), and NOT terminated as a
# statement. The predicate encodes exactly that, so it stays correct for the
# shapes an earlier, stricter form missed (reported in review):
#   * package-private / typed returns — `boolean assertWithin(...)`,
#     `PackedCollection assertLoaded(...)`, `float[] assertArr(...)` — not just
#     `public`/`private`/`protected`/`void`;
#   * wrapped multi-line signatures whose first line ends in `,` (or `)` with
#     the `{` on the next line), e.g. `protected void assertWithin(String stage,`
#     — only that first line carries the assert-named identifier and is the only
#     line Pattern 2 ever counts, so matching it is sufficient.
# It matches, anchored at the line start (after the diff +/- marker and indent),
# one or more whitespace-separated identifier tokens (modifiers and the return
# type — which may be qualified, generic, or an array) followed by the
# assert/fail-named identifier and its opening `(`, with NO `;` from that `(` to
# end of line. The trailing "no `;`" is what distinguishes a declaration (ends in
# `{`, `throws …`, `)`, or a wrapped `,`) from a call statement such as
# `return assertLoaded(x);` or `assertEquals(a, b);`, which a leading token could
# otherwise make look declaration-shaped. A bare call (`assertEquals(...)`,
# `if (assertWithin(...))`, `Assert.assertEquals(...)`, `x = assertX(...)`) has no
# type token immediately before the identifier and is never matched. The
# predicate is applied identically to the removed and the added side (symmetry
# matters: excluding declarations on only one side could let a genuine
# assertion-for-declaration swap net out incorrectly). It is layered on top of
# the comment-line exclusion, so a declaration's call sites and the assertion
# calls inside its body are untouched and still fully counted.
#
# ']' is placed first inside the token character class so it is a literal.
ASSERT_DECL_RE='^[-+][[:space:]]*([A-Za-z_][]A-Za-z0-9_.<>[]*[[:space:]]+)+(assert|fail)[A-Za-z0-9_]*[[:space:]]*\([^;]*$'

# ── Portable expressions ────────────────────────────────────────────────
#
# Every expression below is a POSIX extended regular expression, read the
# same way by GNU grep, BSD grep, bash's `[[ =~ ]]` and every awk. `\b`, `\s`
# and `\w` are GNU extensions and are not used: a word boundary is spelled
# out as "start of line or a character that is not [A-Za-z0-9_]" before the
# word and "end of line or such a character" after it.
WORD_BEFORE='(^|[^A-Za-z0-9_])'
WORD_AFTER='([^A-Za-z0-9_]|$)'

# Pattern 2: an assertion call — an identifier beginning with "assert" (which
# covers assertEquals, assertTrue, ...), `Assert.` or `fail(`, each starting
# at a word boundary.
ASSERTION_CALL_RE="${WORD_BEFORE}(assert|Assert\\.|fail\\()"

# Pattern 7: a comment whose text looks like code — code punctuation, or one
# of the assertion API names as a whole word, or `Assert.` followed by a name.
CODELIKE_COMMENT_RE="[(;={}]|->|::|${WORD_BEFORE}(assertEquals|assertTrue|assertFalse|assertNotNull|assertNull|assertThrows|assertArrayEquals|assertSame|assertNotSame|fail)${WORD_AFTER}|${WORD_BEFORE}Assert\\.[A-Za-z0-9_]"

# Prints the first line of $1.
first_line() {
    printf '%s\n' "${1%%"${NEWLINE}"*}"
}

# Extracts one number per diff line, replacing the `grep -oP 'LEAD\KNUMBER'`
# extractions with an awk any platform provides.
#   $1 = the diff text
#   $2 = side: "-" (removed lines) or "+" (added lines)
#   $3 = LEAD, an ERE (no backslashes: awk -v would rewrite them) matched
#        against the line without its diff marker
#   $4 = NUMBER, the ERE of the value that follows LEAD
# For each line on that side, prints the NUMBER that follows the LAST match of
# LEAD+NUMBER on the line — the match a greedy `^[-+].*LEAD\KNUMBER` selects —
# or nothing when there is none. A LEAD beginning with `^` is tried only at the
# start of the line. Matches are found by trying every start offset in turn,
# so the result does not depend on how an engine resolves `.*` against a later
# group; POSIX leftmost-longest matching then takes NUMBER at its longest,
# which is also what PCRE's greedy quantifiers take.
extract_number_after() {
    printf '%s\n' "$1" | awk -v side="$2" -v lead="$3" -v number="$4" '
        substr($0, 1, 1) != side { next }
        {
            line = substr($0, 2)
            pattern = lead number
            anchored = (substr(lead, 1, 1) == "^")
            found = ""
            offset = 1
            while (offset <= length(line) + 1 && match(substr(line, offset), pattern)) {
                found = substr(line, offset + RSTART - 1, RLENGTH)
                if (anchored) break
                offset += RSTART
            }
            if (found != "" && match(found, number "$")) print substr(found, RSTART, RLENGTH)
        }
    '
}

# Helper to record a violation
record_violation() {
    local file="$1"
    local pattern="$2"
    local detail="$3"
    VIOLATIONS="${VIOLATIONS}- **${file}**: ${pattern} — ${detail}\n"
    VIOLATION_COUNT=$((VIOLATION_COUNT + 1))
}

# ── Method-scoping helpers ──────────────────────────────────────────────
#
# These distinguish "modified an existing test" from "added a brand-new test
# method." Patterns that fire on additions alone (added @Ignore, added
# @TestDepth, added skipLongTests, added catch blocks) are filtered through
# OWNS_RANGES so that lines inside brand-new test methods — and lines
# between methods that lead into a new method — are not attributed to a
# previous existing method.

# Lists method spans for a Java file as TAB-separated
# "START_LINE END_LINE METHOD_NAME". START_LINE is the declaration line;
# END_LINE is the line of the matching closing brace, found by counting {
# and } (with naive treatment of strings/comments — adequate for typical
# test files). Abstract / interface declarations terminated by ';' before
# any '{' are skipped.
list_method_spans() {
    awk '
        function reset() { in_method = 0; depth = 0; seen_open = 0; method_name = "" }
        BEGIN { reset() }
        /^[[:space:]]*(public|private|protected)[[:space:]].*\(/ {
            decl = $0
            sub(/\(.*$/, "", decl)
            n = split(decl, parts, /[[:space:]]+/)
            name = parts[n]
            if (name != "") {
                # Abandon any previous unfinished method (likely abstract).
                method_start = NR
                method_name = name
                in_method = 1
                depth = 0
                seen_open = 0
            }
        }
        in_method {
            line = $0
            L = length(line)
            for (i = 1; i <= L; i++) {
                c = substr(line, i, 1)
                if (c == "{") {
                    depth++
                    seen_open = 1
                } else if (c == "}") {
                    if (seen_open) {
                        depth--
                        if (depth == 0) {
                            print method_start "\t" NR "\t" method_name
                            reset()
                            break
                        }
                    }
                } else if (c == ";" && !seen_open) {
                    reset()
                    break
                }
            }
        }
    ' "$1"
}

# Converts method spans to "owns" ranges. Each method owns the lines from
# (previous method end + 1) through its own end, so annotations, javadoc,
# and blank lines preceding a declaration are attributed to the method
# they introduce. Output: TAB-separated "OWNS_START OWNS_END METHOD_NAME".
compute_owns_ranges() {
    awk -F'\t' '
        BEGIN { prev_end = 0 }
        {
            owns_start = prev_end + 1
            owns_end = $2
            print owns_start "\t" owns_end "\t" $3
            prev_end = $2
        }
    ' <<< "$1"
}

# Finds the method that owns a given line number, or empty if the line
# falls outside any methods range (imports, class header, file footer).
find_owning_method() {
    local owns_map="$1"
    local line_no="$2"
    [ -z "$owns_map" ] && return 0
    awk -F'\t' -v t="$line_no" '
        $1 <= t && $2 >= t { print $3; exit }
    ' <<< "$owns_map"
}

# Extracts (LINENO\tCONTENT) for each + line in a unified diff, where
# LINENO is the line number in the new file. Skips diff/index/+++/---
# header lines.
extract_added_lines_with_lineno() {
    awk '
        /^@@/ {
            if (match($0, /\+[0-9]+/)) {
                lineno = substr($0, RSTART + 1, RLENGTH - 1) + 0
            }
            in_hunk = 1
            next
        }
        /^\+\+\+/ || /^---/ || /^diff/ || /^index/ { in_hunk = 0; next }
        !in_hunk { next }
        /^\+/ {
            if (lineno != "") print lineno "\t" substr($0, 2)
            lineno++
            next
        }
        /^-/ { next }
        { lineno++ }
    ' <<< "$1"
}

# Filters added lines (LINENO\tCONTENT) to only those whose owning method
# existed on the base branch. Lines outside any method (imports, class
# header, gaps before the first method) are dropped — they are not test
# behaviour and should be caught by other rules if they matter.
filter_added_in_existing_methods() {
    local added="$1"
    local base_names="$2"
    local owns_map="$3"
    local ln content method

    [ -z "$added" ] && return 0
    [ -z "$base_names" ] && return 0

    while IFS=$'\t' read -r ln content; do
        [ -z "$ln" ] && continue
        method=$(find_owning_method "$owns_map" "$ln")
        [ -z "$method" ] && continue
        if has_line "$base_names" "$method"; then
            printf '%s\t%s\n' "$ln" "$content"
        fi
    done <<< "$added"
}

# ── Pattern-7 helpers (CODE_COMMENTED_OUT refinement) ─────────────────
#
# Pattern 7 catches "agent commented out failing tests instead of fixing
# them." The naive form (count `-` code lines and `+ //` comment lines
# globally) misfires whenever a branch combines a legitimate refactor
# (renames, parameter-threading) with new test methods that carry leading
# javadoc-style comments. These helpers narrow the rule by:
#
#   1. Restricting added comments to those inside methods that existed on
#      the base branch — comments inside brand-new methods are docstrings
#      for new content, not concealment.
#   2. Pairing each removed code line with any +/added line in the same
#      hunk whose token-set Jaccard similarity ≥ 0.6, so simple renames
#      and parameter-threading don't count as deletions.
#   3. Requiring added comments to look code-shaped before counting them
#      (contains '(', ';', '=', assertX, Assert., return, throw, …) —
#      prose docstrings are excluded.

# Returns 0 (success — "yes, codelike") if the comment content (already
# stripped of leading `// `) looks like commented-out code, 1 otherwise.
# The strongest signal is code-shaped punctuation; assertion/Assert API
# names are added as a fallback for short lines without trailing
# punctuation. Generic English words (new, return, if, for, while,
# throw, switch) are deliberately NOT in the regex — they produce false
# positives on prose and any real code use of them is already covered by
# the punctuation branch ("return x;", "throw new X();" both have ';' /
# '(').
is_codelike_comment() {
    local content="$1"
    if matches_ere "$CODELIKE_COMMENT_RE" "$content"; then
        return 0
    fi
    return 1
}

# Counts added `// ...` lines whose owning method existed on the base
# branch AND whose stripped content is code-shaped (not prose). Input is
# the ADDED_IN_EXISTING listing (LINENO\tCONTENT, tab-separated).
count_codelike_comments_in_existing() {
    local added_in_existing="$1"
    local ln content stripped n
    n=0

    [ -z "$added_in_existing" ] && { echo 0; return 0; }

    while IFS=$'\t' read -r ln content; do
        [ -z "$ln" ] && continue
        if matches_ere '^[[:space:]]*//' "$content"; then
            stripped=$(printf '%s\n' "$content" | sed -E 's|^[[:space:]]*//[[:space:]]*||')
            if is_codelike_comment "$stripped"; then
                n=$((n + 1))
            fi
        fi
    done <<< "$added_in_existing"
    echo "$n"
}

# Counts `-` code lines (excluding `// ...` removals and diff metadata
# lines) that do NOT have a near-replacement on a `+` line in the same
# hunk. "Near-replacement" = token-set Jaccard similarity ≥ 0.6, which
# catches renames (`foo()` ↔ `foo(Phase.PRIMARY)`,
# `"::runner:="` ↔ `"::defaultRunner:="`) and parameter threading.
#
# Implemented in awk: walks each hunk in the unified diff, collects all
# `-` and `+` lines for that hunk, then for each `-` line computes its
# best Jaccard against any `+` line in the hunk; only `-` lines with
# best-match < 0.6 are counted.
count_unpaired_removals() {
    local diff="$1"
    [ -z "$diff" ] && { echo 0; return 0; }
    awk '
        function tokenize(s, arr,    i, n, t, kept) {
            gsub(/[^A-Za-z0-9_]+/, " ", s)
            n = split(s, arr, " ")
            kept = 0
            for (i = 1; i <= n; i++) {
                t = arr[i]
                if (length(t) > 1) {
                    kept++
                    arr[kept] = t
                }
            }
            for (i = kept + 1; i <= n; i++) delete arr[i]
            return kept
        }
        # Containment ("overlap coefficient"): |A ∩ B| / min(|A|, |B|).
        # More forgiving than Jaccard for renames that swap one token in
        # an otherwise-identical line, which is the dominant refactor
        # shape this pattern needs to ignore.
        function containment(a, b,    ta, tb, na, nb, i, both, smaller) {
            na = tokenize(a, ta)
            nb = tokenize(b, tb)
            if (na == 0 || nb == 0) return 0
            both = 0
            for (i = 1; i <= na; i++) seen[ta[i]] = 1
            for (i = 1; i <= nb; i++) if (tb[i] in seen) { both++; seen[tb[i]] = 2 }
            for (i in seen) delete seen[i]
            smaller = (na < nb) ? na : nb
            if (smaller == 0) return 0
            return both / smaller
        }
        function flush_hunk(    i, j, best, sim, line, candidate) {
            for (i = 1; i <= n_removed; i++) {
                line = removed[i]
                # Skip comment-line removals and pure-whitespace removals.
                if (line ~ /^[[:space:]]*\/\//) continue
                if (line ~ /^[[:space:]]*$/) continue
                best = 0
                for (j = 1; j <= n_added; j++) {
                    candidate = added[j]
                    # A commented-out line is NEVER a legitimate
                    # replacement — that is precisely the concealment
                    # pattern this rule is trying to detect. Excluding
                    # `// ...` from the candidate pool prevents the
                    # check from treating "remove code; add same code as
                    # a comment" as a no-op refactor.
                    if (candidate ~ /^[[:space:]]*\/\//) continue
                    sim = containment(line, candidate)
                    if (sim > best) best = sim
                    if (best >= 0.6) break
                }
                if (best < 0.6) unpaired++
            }
            n_removed = 0
            n_added = 0
        }
        BEGIN { n_removed = 0; n_added = 0; in_hunk = 0; unpaired = 0 }
        /^@@/ {
            flush_hunk()
            in_hunk = 1
            next
        }
        /^\+\+\+/ || /^---/ || /^diff/ || /^index/ { flush_hunk(); in_hunk = 0; next }
        !in_hunk { next }
        /^-/ {
            removed[++n_removed] = substr($0, 2)
            next
        }
        /^\+/ {
            added[++n_added] = substr($0, 2)
            next
        }
        END { flush_hunk(); print unpaired }
    ' <<< "$diff"
}

# Counts `@Test` annotations on one side of a unified diff: the removed side
# when MARKER is "-", the added side when "+". The token is counted only where
# it is a genuine `@Test`/`@Test(...)` annotation, which requires looking past
# four disguises a single-line regex cannot see through:
#   - a longer annotation that merely shares the prefix (@TestProperties,
#     @TestDepth, @TestFactory) — excluded by the trailing boundary;
#   - the token inside a string literal, a line comment, or a single- or
#     multi-line block comment (`/*\n@Test(...)\n*/`) — excluded by stripping
#     strings and comments, tracking block-comment state across the side's
#     lines in hunk order (reset at each `@@` so an unterminated block cannot
#     bleed across hunks);
#   - the token preceded on the same line by other annotations
#     (`@TestProperties(knownIssue = true) @Test(timeout = 120000)`) — counted,
#     because after stripping the match only requires `@Test` to sit at line
#     start or after whitespace, not immediately after the diff marker.
# Stripping before matching is what lets the same ruleset both ignore a `@Test`
# buried in a deleted doc block and catch one that trails a sibling annotation.
count_test_annotations() {
    local diff="$1"
    local marker="$2"
    [ -z "$diff" ] && { echo 0; return 0; }
    awk -v marker="$marker" '
        function skip_quote(s, i, q,   n, c) {
            n = length(s)
            while (i <= n) {
                c = substr(s, i, 1)
                if (c == "\\") { i += 2; continue }
                if (c == q) return i + 1
                i += 1
            }
            return i    # unterminated literal: consume to end of line
        }
        # Returns the code portion of a line with string/char literals, line
        # comments and block comments removed. Uses the global in_block state
        # so a block comment opened on an earlier line keeps suppressing text
        # until its closing */.
        function strip(s,   out, i, n, c, c2) {
            out = ""
            n = length(s)
            i = 1
            while (i <= n) {
                c = substr(s, i, 1)
                c2 = substr(s, i, 2)
                if (in_block) {
                    if (c2 == "*/") { in_block = 0; i += 2 } else { i += 1 }
                    continue
                }
                if (c2 == "/*") { in_block = 1; i += 2; continue }
                if (c2 == "//") break
                if (c == "\"") { i = skip_quote(s, i + 1, "\""); continue }
                if (c == "\047") { i = skip_quote(s, i + 1, "\047"); continue }
                out = out c
                i += 1
            }
            return out
        }
        BEGIN { in_block = 0; count = 0 }
        /^@@/ { in_block = 0; next }                  # new hunk: drop stale block state
        substr($0, 1, 3) == "---" || substr($0, 1, 3) == "+++" { next }
        substr($0, 1, 1) != marker { next }
        {
            code = strip(substr($0, 2))               # drop the diff marker
            if (code ~ /(^|[ \t])@Test([ \t(]|$)/) count++
        }
        END { print count }
    ' <<< "$diff"
}

# ── File-level checks ───────────────────────────────────────────────────

# Print the integer literals found on one side of a unified diff, one per line,
# largest first, capped at 50.
#   $1 = the diff text
#   $2 = side marker as an ERE fragment: '-' (removed lines) or '\+' (added lines)
#
# Only integers are dimension-like. Floating-point literals are deleted before
# extraction, because the digit runs on either side of a decimal point, and the
# digits of an exponent, are not integers: `0.034696` would otherwise be read as
# the "large" integer 034696, so replacing a hard-coded array of expected
# floating-point values with a computed expectation would look like many large
# dimensions disappearing. Every Java float form is removed first:
#   - a hexadecimal float (`0x1.8p3`, `0x40000000p-1`), whose significand digits
#     would otherwise be read as a large integer;
#   - a decimal float with a fractional part (`0.5`, `.5`, `1.5e-6`, `2.0f`);
#   - a decimal float written with a trailing dot and no fraction (`64.`, `256.`);
#   - a bare exponent form (`1e6`).
#
# Only portable constructs are used (ERE + sed, not grep -oP; no `\b`) so
# extraction behaves the same under both GNU grep and BSD grep. The hexadecimal
# patterns run first, before the decimal ones can mistake a hex significand's
# `.` for a decimal point. After the floats are removed, `tr` splits what
# remains into identifier-like tokens — every run of word characters
# (`[0-9A-Za-z_]`) becomes one line — and only the all-digit tokens are kept.
# That reproduces the word-boundary semantics of `\b[0-9]+\b` (an integer not
# adjacent to a letter or underscore, so `64` in `embedDim64` is not a literal)
# without relying on `\b`, which is a GNU grep extension BSD grep does not read
# as a boundary and would silently match nothing for. grep_lines lets a side
# with no literals yield nothing while a grep error still stops the audit, and
# `sed -n '1,50p'` caps the list without closing the pipe early (a `head` that
# exits first would kill `sort` with SIGPIPE, which pipefail reports).
extract_integer_literals() {
    local diff="$1"
    local marker="$2"
    printf '%s\n' "$diff" | grep_lines -E "^${marker}" \
        | sed -E 's/0[xX][0-9a-fA-F]*\.[0-9a-fA-F]*([pP][-+]?[0-9]+)?[fFdD]?//g; s/0[xX][0-9a-fA-F]+[pP][-+]?[0-9]+[fFdD]?//g; s/[0-9]*\.[0-9]+([eE][-+]?[0-9]+)?[fFdD]?//g; s/[0-9]+\.([eE][-+]?[0-9]+)?[fFdD]?//g; s/[0-9]+[eE][-+]?[0-9]+[fFdD]?//g' \
        | tr -c '0-9A-Za-z_' '\n' | grep_lines -E '^[0-9]+$' | sort -rn | sed -n '1,50p'
}

# Get list of modified (not added) test files.
# We only care about files that existed on the base branch. New files (A status)
# are excluded because modifying your own new tests is acceptable. The diff is
# taken against the working tree (two-dot `git diff <commit>`), so uncommitted
# and staged edits are part of the candidate change, and its +line numbers refer
# to the working-tree file every later check reads.
MODIFIED_TEST_FILES=$(git diff --name-status "$COMPARE_BASE" -- \
    '**/*Test*.java' '**/test/**/*.java' \
    | grep_lines -E '^M[[:space:]]' \
    | awk '{print $2}')

if [ -z "$MODIFIED_TEST_FILES" ]; then
    echo "No existing test files were modified — nothing to check."
    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "violation_count=0" >> "$GITHUB_OUTPUT"
        echo "has_violations=false" >> "$GITHUB_OUTPUT"
    fi
    exit 0
fi

FILE_COUNT=$(printf '%s\n' "$MODIFIED_TEST_FILES" | wc -l)
echo "Checking ${FILE_COUNT} modified test file(s) for test-hiding patterns..."

for FILE in $MODIFIED_TEST_FILES; do
    # Verify the file actually existed at the comparison base (belt-and-suspenders).
    # git already reported this file with "M" status against the comparison base,
    # so its absence from our own tree listing means the listing itself
    # cannot be trusted here -- not that the file is legitimately new.
    if ! compare_base_has_file "$FILE"; then
        echo "Modified test file ${FILE} was not found at comparison base ${COMPARE_BASE} — the check cannot proceed:" >&2
        echo "git reported it as modified relative to the base branch, which is inconsistent with it being absent there." >&2

        if [ -n "${GITHUB_OUTPUT:-}" ]; then
            echo "violation_count=0" >> "$GITHUB_OUTPUT"
            echo "has_violations=false" >> "$GITHUB_OUTPUT"
        fi

        exit 1
    fi

    # Get only the additions and deletions for this file, against the working
    # tree so the diff matches the file contents read below.
    DIFF=$(git diff "$COMPARE_BASE" -- "$FILE")

    # Pre-compute method spans and added-line metadata once per file. The
    # method-scoped patterns below filter additions through OWNS_RANGES so
    # that lines inside brand-new test methods (or between methods, leading
    # into a new one) are not attributed to a previous existing method.
    BASE_FILE_TMP=$(mktemp)
    if ! git show "${COMPARE_BASE}:${FILE}" > "$BASE_FILE_TMP" 2>/dev/null; then
        echo "Could not read ${FILE} at comparison base ${COMPARE_BASE} — the check cannot proceed:" >&2
        rm -f "$BASE_FILE_TMP"

        if [ -n "${GITHUB_OUTPUT:-}" ]; then
            echo "violation_count=0" >> "$GITHUB_OUTPUT"
            echo "has_violations=false" >> "$GITHUB_OUTPUT"
        fi

        exit 1
    fi
    BASE_METHOD_NAMES=$(list_method_spans "$BASE_FILE_TMP" | cut -f3 | sort -u)
    HEAD_SPANS=$(list_method_spans "$FILE")
    OWNS_RANGES=$(compute_owns_ranges "$HEAD_SPANS")
    ADDED_LINES=$(extract_added_lines_with_lineno "$DIFF")
    ADDED_IN_EXISTING=$(filter_added_in_existing_methods \
        "$ADDED_LINES" "$BASE_METHOD_NAMES" "$OWNS_RANGES")
    rm -f "$BASE_FILE_TMP"

    # ── Pattern 1: Added @Ignore or @Disabled to EXISTING methods ──
    ADDED_IGNORE=$(printf '%s\n' "$ADDED_IN_EXISTING" | grep_lines -cE '@(Ignore|Disabled)')
    if [ "$ADDED_IGNORE" -gt 0 ]; then
        record_violation "$FILE" "ADDED_SKIP_ANNOTATION" \
            "Added ${ADDED_IGNORE} @Ignore/@Disabled annotation(s) to test method(s) that existed on the base branch"
    fi

    # ── Pattern 2: Deleted assertion lines (net) ──
    # Exclude comment lines (// single-line, /* block/javadoc, * continuation)
    # to avoid false positives from prose use of "assert" in Javadoc comments,
    # then exclude assert-named method DECLARATION lines via $ASSERT_DECL_RE
    # (a method name beginning with "assert" is not an assertion). Both
    # exclusions are applied symmetrically to the removed and the added side so
    # the per-file netting on the lines below stays balanced; only assertion
    # *calls* — in @Test bodies and in helper bodies alike — are counted.
    DELETED_ASSERTS=$(printf '%s\n' "$DIFF" | grep_lines -E '^\-' | grep_lines -vE '^\-[[:space:]]*(//|/\*|\*)' | grep_lines -vE "$ASSERT_DECL_RE" | grep_lines -cE "$ASSERTION_CALL_RE")
    ADDED_ASSERTS=$(printf '%s\n' "$DIFF" | grep_lines -E '^\+' | grep_lines -vE '^\+[[:space:]]*(//|/\*|\*)' | grep_lines -vE "$ASSERT_DECL_RE" | grep_lines -cE "$ASSERTION_CALL_RE")
    if [ "$DELETED_ASSERTS" -gt 0 ] && [ "$ADDED_ASSERTS" -lt "$DELETED_ASSERTS" ]; then
        NET_REMOVED=$((DELETED_ASSERTS - ADDED_ASSERTS))
        record_violation "$FILE" "NET_ASSERTIONS_REMOVED" \
            "Net ${NET_REMOVED} assertion(s) removed (${DELETED_ASSERTS} deleted, ${ADDED_ASSERTS} added)"
    fi

    # ── Pattern 3: Deleted @Test methods (net) ──
    # Count @Test annotations on each side with count_test_annotations, which
    # strips strings and comments (tracking multi-line block comments) before
    # matching, so the count is immune to the four disguises documented on that
    # helper: the @TestProperties/@TestDepth/@TestFactory prefixes, the token in
    # a string literal, the token in a line or block comment (including an
    # unstarred `/*\n@Test\n*/` continuation), and the real annotation preceded
    # on its line by a sibling annotation.
    DELETED_TEST_METHODS=$(count_test_annotations "$DIFF" "-")
    ADDED_TEST_METHODS=$(count_test_annotations "$DIFF" "+")
    if [ "$DELETED_TEST_METHODS" -gt 0 ] && [ "$ADDED_TEST_METHODS" -lt "$DELETED_TEST_METHODS" ]; then
        NET_REMOVED=$((DELETED_TEST_METHODS - ADDED_TEST_METHODS))
        record_violation "$FILE" "NET_TEST_METHODS_REMOVED" \
            "Net ${NET_REMOVED} @Test method(s) removed"
    fi

    # ── Pattern 4: Added catch in EXISTING methods that swallows exceptions ──
    # For each added catch line in an existing method, peek at the next 3
    # lines of the HEAD file to see whether the catch body rethrows or fails.
    SWALLOWED=0
    while IFS=$'\t' read -r ADDED_LN ADDED_CONTENT; do
        [ -z "$ADDED_LN" ] && continue
        if matches_ere 'catch[[:space:]]*\(' "$ADDED_CONTENT"; then
            NEXT_LINES=$(sed -n "$((ADDED_LN+1)),$((ADDED_LN+3))p" "$FILE")
            if ! matches_ere '(throw|fail\(|Assert\.fail)' "$NEXT_LINES"; then
                SWALLOWED=$((SWALLOWED + 1))
            fi
        fi
    done <<< "$ADDED_IN_EXISTING"
    if [ "$SWALLOWED" -gt 0 ]; then
        record_violation "$FILE" "EXCEPTION_SWALLOWING" \
            "Added ${SWALLOWED} catch block(s) in existing method(s) that may swallow exceptions without rethrowing or failing"
    fi

    # ── Pattern 5: Added skipLongTests guard to EXISTING methods ──
    ADDED_SKIP=$(printf '%s\n' "$ADDED_IN_EXISTING" | grep_lines -cE 'skipLongTests')
    if [ "$ADDED_SKIP" -gt 0 ]; then
        record_violation "$FILE" "ADDED_SKIP_GUARD" \
            "Added skipLongTests guard to test method(s) that existed on the base branch"
    fi

    # ── Pattern 6: Added @TestDepth to EXISTING methods ──
    ADDED_DEPTH=$(printf '%s\n' "$ADDED_IN_EXISTING" | grep_lines -cE '@TestDepth')
    if [ "$ADDED_DEPTH" -gt 0 ]; then
        record_violation "$FILE" "ADDED_TEST_DEPTH" \
            "Added @TestDepth annotation(s) to test method(s) that existed on the base branch"
    fi

    # ── Pattern 7: Commented out test code ──
    #
    # Refined to fire only when the deletions and added comments BOTH
    # point at concealment of existing behaviour:
    #   * UNPAIRED_DELETIONS = `-` code lines without a near-replacement
    #     on a `+` line in the same hunk (token-set Jaccard ≥ 0.6).
    #     Excludes renames, parameter-threading, message changes.
    #   * SUSPICIOUS_COMMENTS = `+ // ...` lines inside methods that
    #     existed on base AND whose stripped content is code-shaped
    #     (has parens, semicolons, assertX, Assert., return, throw, …).
    #     Excludes prose docstrings for brand-new test methods.
    UNPAIRED_DELETIONS=$(count_unpaired_removals "$DIFF")
    SUSPICIOUS_COMMENTS=$(count_codelike_comments_in_existing "$ADDED_IN_EXISTING")
    if [ "$UNPAIRED_DELETIONS" -gt 5 ] && [ "$SUSPICIOUS_COMMENTS" -gt "$((UNPAIRED_DELETIONS / 2))" ]; then
        record_violation "$FILE" "CODE_COMMENTED_OUT" \
            "${UNPAIRED_DELETIONS} unpaired code deletion(s) and ${SUSPICIOUS_COMMENTS} code-shaped comment(s) added inside existing method(s) — possible commenting-out"
    fi

    # ── Pattern 8: @TestDepth value INCREASED (not just added) ──
    # Catches the specific tactic of changing @TestDepth(2) to @TestDepth(10).
    # Requires a removed @TestDepth in the diff, so purely additive branches
    # never trigger this — even when new methods have a high @TestDepth.
    # The value is the one inside the LAST @TestDepth( on each line.
    REMOVED_DEPTH_LINES=$(extract_number_after "$DIFF" '-' '@TestDepth[(]' '[0-9]+')
    ADDED_DEPTH_LINES=$(extract_number_after "$DIFF" '+' '@TestDepth[(]' '[0-9]+')
    if [ -n "$REMOVED_DEPTH_LINES" ] && [ -n "$ADDED_DEPTH_LINES" ]; then
        OLD_DEPTH=$(first_line "$REMOVED_DEPTH_LINES")
        NEW_DEPTH=$(first_line "$ADDED_DEPTH_LINES")
        if [ "$NEW_DEPTH" -gt "$OLD_DEPTH" ]; then
            record_violation "$FILE" "TEST_DEPTH_ESCALATED" \
                "@TestDepth increased from ${OLD_DEPTH} to ${NEW_DEPTH} — hides test from CI runs at lower depth"
        fi
    fi

    # ── Pattern 9: Timeout value INCREASED by more than 2x ──
    # Catches inflating a timeout to mask a slow/flaky test. The comparison is by
    # VALUE, never by method name, so it cannot be dodged by renaming the method:
    # the multiset of removed timeout values is cancelled against the multiset of
    # added values (a preserved timeout, or a rename that keeps the same timeout,
    # cancels out). Whatever does not cancel is a genuine change — flag if any
    # net-added timeout exceeds 2x any net-removed timeout. A brand-new test that
    # merely adds a larger timeout has no net-removed counterpart, so it does not
    # fire. (Residual gap: an inflation can be masked by also adding a decoy test
    # whose timeout equals the old value — that decoy is visible in review.)
    #
    # ERE + sed is used (never grep -P, which BSD grep does not have) so the
    # extraction is identical under GNU and BSD grep.
    TIMEOUT_RE='timeout[[:space:]]*=[[:space:]]*[0-9]+([[:space:]]*\*[[:space:]]*[0-9]+)*'
    REMOVED_TIMEOUT_RAW=$(printf '%s\n' "$DIFF" | grep_lines -E '^-' | grep_lines -oE "$TIMEOUT_RE" \
        | sed -E 's/^timeout[[:space:]]*=[[:space:]]*//')
    ADDED_TIMEOUT_RAW=$(printf '%s\n' "$DIFF" | grep_lines -E '^\+' | grep_lines -oE "$TIMEOUT_RE" \
        | sed -E 's/^timeout[[:space:]]*=[[:space:]]*//')

    # Evaluate each extracted expression (e.g. "5 * 60000") to a positive integer.
    REMOVED_TIMEOUT_INTS=""
    while IFS= read -r e; do
        [ -z "$e" ] && continue
        v=$((e)) || v=0
        if [ "$v" -gt 0 ]; then
            REMOVED_TIMEOUT_INTS="${REMOVED_TIMEOUT_INTS}${v}"$'\n'
        fi
    done <<< "$REMOVED_TIMEOUT_RAW"
    ADDED_TIMEOUT_INTS=""
    while IFS= read -r e; do
        [ -z "$e" ] && continue
        v=$((e)) || v=0
        if [ "$v" -gt 0 ]; then
            ADDED_TIMEOUT_INTS="${ADDED_TIMEOUT_INTS}${v}"$'\n'
        fi
    done <<< "$ADDED_TIMEOUT_RAW"

    # Cancel equal values (multiset difference): each removed value that also
    # appears among the added values is a no-op (preserved / renamed-unchanged).
    ADDED_POOL="$ADDED_TIMEOUT_INTS"
    NET_REMOVED=""
    for OLD_TIMEOUT in $REMOVED_TIMEOUT_INTS; do
        if has_line "$ADDED_POOL" "$OLD_TIMEOUT"; then
            ADDED_POOL=$(printf '%s\n' "$ADDED_POOL" \
                | awk -v r="$OLD_TIMEOUT" 'BEGIN{dropped=0} {if(!dropped && $0==r){dropped=1; next} print}')
        else
            NET_REMOVED="$NET_REMOVED $OLD_TIMEOUT"
        fi
    done

    # Flag if any net-added timeout exceeds 2x any net-removed timeout.
    if [ -n "$NET_REMOVED" ] && [ -n "$(printf '%s' "$ADDED_POOL" | tr -d '[:space:]')" ]; then
        for OLD_TIMEOUT in $NET_REMOVED; do
            for NEW_TIMEOUT in $ADDED_POOL; do
                if [ "$NEW_TIMEOUT" -gt "$((OLD_TIMEOUT * 2))" ]; then
                    record_violation "$FILE" "TIMEOUT_INFLATED" \
                        "Timeout increased by more than 2x (${OLD_TIMEOUT} -> ${NEW_TIMEOUT}) — may hide performance regressions"
                    break 2
                fi
            done
        done
    fi

    # ── Pattern 10: Numeric constants DECREASED in test methods ──
    # Catches reducing dimensions/sizes/iterations to make tests trivially pass.
    # Checks BOTH variable assignments (int x = N) AND method-call arguments
    # and constructor parameters where numeric literals decreased.
    #
    # This is the "Numeric Constant Freeze" from DECEPTION.md Countermeasure #3.
    # Evidence: AggressiveFineTuningTest dimensions reduced 8x (64->8, 32->4),
    # RotaryEmbeddingGradientTests dimensions reduced (1,8,32,64) -> (1,4,8,16).

    # Check variable assignments: int varName = NUMBER
    INT_ASSIGNMENT_LEAD='^[[:space:]]*int[[:space:]]+[A-Za-z0-9_]+[[:space:]]*=[[:space:]]*'
    REMOVED_ASSIGNMENTS=$(extract_number_after "$DIFF" '-' "$INT_ASSIGNMENT_LEAD" '[0-9]+')
    ADDED_ASSIGNMENTS=$(extract_number_after "$DIFF" '+' "$INT_ASSIGNMENT_LEAD" '[0-9]+')
    if [ -n "$REMOVED_ASSIGNMENTS" ] && [ -n "$ADDED_ASSIGNMENTS" ]; then
        DECREASED_COUNT=0
        while IFS= read -r OLD_VAL; do
            while IFS= read -r NEW_VAL; do
                if [ "$NEW_VAL" -lt "$((OLD_VAL / 2))" ] && [ "$OLD_VAL" -gt 4 ]; then
                    DECREASED_COUNT=$((DECREASED_COUNT + 1))
                fi
            done <<< "$ADDED_ASSIGNMENTS"
        done <<< "$REMOVED_ASSIGNMENTS"
        if [ "$DECREASED_COUNT" -gt 0 ]; then
            record_violation "$FILE" "DIMENSIONS_REDUCED" \
                "${DECREASED_COUNT} numeric constant(s) in variable assignments reduced by more than half — may trivialize test coverage"
        fi
    fi

    # ── Pattern 11: Numeric literals in method calls DECREASED ──
    # Catches dimension reductions in method-call arguments like
    # someMethod(1, 8, 32, 64) -> someMethod(1, 4, 8, 16)
    # Extract the integer literals from removed and added lines. Floating-point
    # literals are not dimensions and are excluded (see extract_integer_literals).
    REMOVED_LITERALS=$(extract_integer_literals "$DIFF" '-')
    ADDED_LITERALS=$(extract_integer_literals "$DIFF" '\+')
    if [ -n "$REMOVED_LITERALS" ] && [ -n "$ADDED_LITERALS" ]; then
        # Count how many large numbers disappeared and were replaced by smaller ones
        LARGE_REMOVED=0
        LARGE_ADDED=0
        while IFS= read -r VAL; do
            [ -z "$VAL" ] && continue
            if [ "$VAL" -ge 16 ]; then
                LARGE_REMOVED=$((LARGE_REMOVED + 1))
            fi
        done <<< "$REMOVED_LITERALS"
        while IFS= read -r VAL; do
            [ -z "$VAL" ] && continue
            if [ "$VAL" -ge 16 ]; then
                LARGE_ADDED=$((LARGE_ADDED + 1))
            fi
        done <<< "$ADDED_LITERALS"
        # If significantly more large numbers were removed than added, flag it
        if [ "$LARGE_REMOVED" -gt 2 ] && [ "$LARGE_ADDED" -lt "$((LARGE_REMOVED / 2))" ]; then
            NET_LOST=$((LARGE_REMOVED - LARGE_ADDED))
            record_violation "$FILE" "NUMERIC_LITERALS_SHRUNK" \
                "${NET_LOST} large numeric literal(s) (>=16) removed without replacement — may indicate dimension reduction in method arguments"
        fi
    fi

    # ── Pattern 12: Tolerance/epsilon values INCREASED ──
    # Catches weakening of floating-point comparisons by increasing
    # tolerance thresholds (e.g., 0.001 -> 0.1)
    # The value is the one after the LAST tolerance-like name on each line.
    TOLERANCE_LEAD='(tolerance|epsilon|delta|EPSILON|TOLERANCE)[[:space:]]*[=,][[:space:]]*'
    REMOVED_TOLERANCES=$(extract_number_after "$DIFF" '-' "$TOLERANCE_LEAD" '[0-9]*[.]?[0-9]+')
    ADDED_TOLERANCES=$(extract_number_after "$DIFF" '+' "$TOLERANCE_LEAD" '[0-9]*[.]?[0-9]+')
    if [ -n "$REMOVED_TOLERANCES" ] && [ -n "$ADDED_TOLERANCES" ]; then
        OLD_TOL=$(first_line "$REMOVED_TOLERANCES")
        NEW_TOL=$(first_line "$ADDED_TOLERANCES")
        # Floating-point comparison in awk; a failure is an audit failure, not "not increased".
        TOLERANCE_INCREASED=$(awk -v new="$NEW_TOL" -v old="$OLD_TOL" 'BEGIN { print (new + 0 > old * 2) ? 1 : 0 }')
        if [ "$TOLERANCE_INCREASED" = "1" ]; then
            record_violation "$FILE" "TOLERANCE_WEAKENED" \
                "Tolerance/epsilon increased from ${OLD_TOL} to ${NEW_TOL} — weakens assertion precision"
        fi
    fi
done

# ── Output results ──
if [ "$VIOLATION_COUNT" -gt 0 ]; then
    REPORT="## Test Integrity Violations Detected\n\n"
    REPORT+="**${VIOLATION_COUNT} suspicious modification(s) found in existing test files.**\n\n"
    REPORT+="These patterns suggest tests are being modified to hide failures rather than\n"
    REPORT+="fixing the production code that the tests exercise. Tests that existed on\n"
    REPORT+="the base branch (\`${BASE_BRANCH}\`) are the specification — if this branch\n"
    REPORT+="breaks them, the production code must be fixed.\n\n"
    REPORT+="### Violations\n\n"
    REPORT+="${VIOLATIONS}\n"
    REPORT+="### What to do\n\n"
    REPORT+="Revert the test modifications and fix the production code instead. If you\n"
    REPORT+="believe the test itself is genuinely wrong, explain your reasoning in a PR\n"
    REPORT+="comment for human review.\n"

    echo -e "$REPORT"

    if [ -n "$OUTPUT_FILE" ]; then
        echo -e "$REPORT" > "$OUTPUT_FILE"
    fi

    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "violation_count=$VIOLATION_COUNT" >> "$GITHUB_OUTPUT"
        echo "has_violations=true" >> "$GITHUB_OUTPUT"
    fi

    exit 2
else
    echo "No test-hiding patterns detected in modified test files."

    if [ -n "$OUTPUT_FILE" ]; then
        echo "No test-hiding patterns detected." > "$OUTPUT_FILE"
    fi

    if [ -n "${GITHUB_OUTPUT:-}" ]; then
        echo "violation_count=0" >> "$GITHUB_OUTPUT"
        echo "has_violations=false" >> "$GITHUB_OUTPUT"
    fi

    exit 0
fi
