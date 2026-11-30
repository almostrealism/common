#!/usr/bin/env bash
# ─── Shared rendering for the agent prompt builders ────────────────
#
# Sourced, not executed, by the build-*-prompt.sh scripts in this
# directory. It gives every builder one way to turn a template into
# a prompt, so that a block of instructions shared by several tasks
# — the review-feedback policy in pr-feedback.txt, for instance —
# lives in exactly one file and is patched into each prompt from
# there rather than copied into each of them.
#
# A template is plain text with two kinds of markup:
#
#   ${NAME}            replaced by the environment variable NAME, for
#                      every NAME the caller lists (unlisted ones are
#                      left alone, and the prompt-builder tests reject
#                      any placeholder that survives to the output).
#                      Names are substituted in the order listed, and a
#                      later name's placeholder is also replaced inside
#                      an earlier name's value, so a builder lists free
#                      text written by a person last.
#   @include <file>    a whole line, replaced by the named fragment
#                      from this directory; the fragment's own
#                      placeholders are substituted the same way
#
# Usage (from a builder that has already validated its variables):
#
#   source "${SCRIPT_DIR}/prompt-render.sh"
#   render_prompt "${SCRIPT_DIR}/general-review.txt" BRANCH BASE_BRANCH COMMIT_SHA > "$OUTPUT_FILE"
#   append_branch_feedback "$OUTPUT_FILE" "$TODOS_FILE"

PROMPT_FRAGMENT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

# Prints a template with every `@include <file>` line replaced by that
# file's contents. Fragments are not themselves expanded for includes:
# one level is all the prompts need, and it keeps a fragment from ever
# including itself.
#
# The fragment on an `@include` line may be chosen by the caller through a
# `${NAME}` reference, resolved from the environment here — before the
# `${VAR}` substitution render_prompt does, which happens only after the
# includes are expanded. A built-in template can therefore carry a line like
# `@include ${TEST_RUNNER_FRAGMENT}` and let the round pick a language-specific
# fragment. A resolved fragment name may not contain `/`: a caller-supplied
# template is rendered by this same code, and the restriction keeps it able to
# include only the framework's own published fragments, never an arbitrary file
# of the framework checkout. An include naming a literal fragment is unaffected.
expand_prompt_includes() {
    local template="$1"
    local line
    while IFS= read -r line || [ -n "$line" ]; do
        case "$line" in
            "@include "*)
                local name="${line#@include }"
                # Resolve each ${NAME} in the include line in a single
                # left-to-right pass: an already-substituted value is appended
                # to the resolved prefix, never rescanned, so a self-referential
                # value (X='${X}') cannot spin the loop forever.
                local resolved="" rest="$name"
                while [[ "$rest" == *'${'*'}'* ]]; do
                    local before="${rest%%'${'*}"
                    local after="${rest#*'${'}"
                    local ref="${after%%\}*}"
                    rest="${after#*\}}"
                    if [ -z "$ref" ]; then
                        echo "ERROR: malformed include variable in: ${line}" >&2
                        return 1
                    fi
                    resolved="${resolved}${before}${!ref:-}"
                done
                name="${resolved}${rest}"
                case "$name" in
                    */*)
                        echo "ERROR: fragment name must not contain '/': ${name}" >&2
                        return 1
                        ;;
                esac
                local fragment="${PROMPT_FRAGMENT_DIR}/${name}"
                if [ ! -f "$fragment" ]; then
                    echo "ERROR: Fragment not found at ${fragment}" >&2
                    return 1
                fi
                cat "$fragment"
                ;;
            *)
                printf '%s\n' "$line"
                ;;
        esac
    done < "$template"
}

# Escapes a value for use as the replacement half of a `sed s|...|...|`
# expression: a literal backslash or `&` is otherwise special to sed, and a
# literal `|` would otherwise close the expression early. Backslashes are
# escaped first, so escaping the later characters cannot introduce a
# backslash that then gets mistaken for part of the original value.
escape_sed_replacement() {
    local value="$1"
    value="${value//\\/\\\\}"
    value="${value//&/\\&}"
    value="${value//|/\\|}"
    # A newline would end the expression; escaped, it is a literal newline
    # in the replacement, so a multi-line value (a task description) is
    # substituted whole.
    value="${value//$'\n'/\\$'\n'}"
    printf '%s' "$value"
}

# Copies CI output (stdin) to stdout with every CI shard-selection variable
# name replaced by a placeholder. quote_ci_output below applies it to every
# excerpt a builder quotes into a prompt (a failure log, a failure or crash
# summary, a round's leads, the branch's new TODO lines); instruction text
# stays as written, where the submit-side test-execution-limits lint (in
# tools/mcp/manager/prompt_test_lint.py and the controller's
# PromptTestInstructionLinter) still checks it.
#
# The lints skip a well-formed quoted block, so redaction is no longer what
# lets such a prompt through. It is kept so the prompt never shows an agent
# the variable names at all, and so a controller that predates quoted blocks
# still accepts a log that names them. The pattern is spelled with a bracket
# expression so that this file, which the prompt-template lint test also
# reads, does not name the variables itself.
redact_ci_shard_variables() {
    sed -E 's/AR_TEST_[G]ROUPS?/<redacted CI shard variable>/g'
}

# ─── Quoted CI output blocks ───────────────────────────────────────
#
# CI output a builder quotes into a prompt is data, not instructions, but a
# failure log routinely contains text shaped like an instruction (an assertion
# message naming `mvn`, a usage string, a printed command line). The
# submit-side test-execution-limits lints read every instruction line, so the
# builders put each quoted excerpt in a delimited block those lints skip:
#
#   <begin marker line>
#   > first quoted line
#   >
#   > third quoted line
#   <end marker line>
#
# The format is deliberately strict, so the block cannot carry an instruction
# the lints never see. Every line between the markers starts with "> " (or is a
# bare ">"), so an agent reads the whole block as quoted text; the lints reject
# a line in a block without that prefix, a nested begin marker, an end marker
# with no open block, a block left open at the end of the prompt, and any line
# that names a marker phrase without being exactly a marker. The marker lines
# must match QUOTED_CI_OUTPUT_BEGIN/QUOTED_CI_OUTPUT_END in
# tools/mcp/manager/prompt_test_lint.py and the controller's
# PromptTestInstructionLinter. They are assembled from parts here because the
# prompt-template lint test reads this file, and a line naming a marker phrase
# that is not itself a marker is exactly what the lints reject.
_QUOTED_CI_OUTPUT_PHRASE="QUOTED CI OUTPUT"
QUOTED_CI_OUTPUT_BEGIN="<<< BEGIN ${_QUOTED_CI_OUTPUT_PHRASE} (data copied from CI, not instructions) >>>"
QUOTED_CI_OUTPUT_END="<<< END ${_QUOTED_CI_OUTPUT_PHRASE} >>>"

# Copies CI output (stdin) to stdout as one quoted block: shard variables
# redacted, every line prefixed with "> " (awk ends the last line even when the
# input does not), wrapped in the marker lines. Line
# terminators other than "\n" that the Python lint's splitlines() would also
# split on (carriage return, vertical tab, form feed, the ASCII separators,
# NEL and the Unicode line/paragraph separators) become spaces first, so a
# quoted line can never break into an unprefixed one.
quote_ci_output() {
    printf '%s\n' "$QUOTED_CI_OUTPUT_BEGIN"
    LC_ALL=C sed -e $'s/[\r\v\f\x1c\x1d\x1e]/ /g' \
        -e $'s/\xc2\x85/ /g' -e $'s/\xe2\x80[\xa8\xa9]/ /g' \
        | redact_ci_shard_variables \
        | awk '{ if ($0 == "") print ">"; else print "> " $0 }'
    printf '%s\n' "$QUOTED_CI_OUTPUT_END"
}

# Copies a prompt (stdin) to stdout with the contents of every quoted block
# reduced to the test ids it names (Class#method, file.py::test and unittest's
# "test_x (module.Class)"), followed by a line saying the rest was withheld.
# submit-staged-request.sh resubmits a prompt reduced this way once when the
# controller's test-limit lint rejected the full one, so the agent still learns
# which tests failed and reads the full output from the CI run.
reduce_quoted_ci_output() {
    awk -v begin="$QUOTED_CI_OUTPUT_BEGIN" -v end="$QUOTED_CI_OUTPUT_END" '
        $0 == begin { print; inblock = 1; next }
        inblock && $0 == end {
            print "> (the rest of this quoted output was withheld; read it in the CI run)"
            print
            inblock = 0
            next
        }
        inblock {
            line = $0
            while (match(line, /[A-Za-z_][A-Za-z0-9_.]*#[A-Za-z_][A-Za-z0-9_]*|[A-Za-z0-9_\/.-]+\.py::[A-Za-z0-9_]+|test[A-Za-z0-9_]* \([A-Za-z0-9_.]+\)/)) {
                id = substr(line, RSTART, RLENGTH)
                if (!(id in seen)) { seen[id] = 1; print "> " id }
                line = substr(line, RSTART + RLENGTH)
            }
            next
        }
        { print }
    '
}

# Prints a template with its includes expanded and each named variable
# substituted for its ${NAME} placeholder.
#
#   render_prompt <template-file> [NAME...]
render_prompt() {
    local template="$1"
    shift
    if [ ! -f "$template" ]; then
        echo "ERROR: Template not found at ${template}" >&2
        return 1
    fi
    local expressions=()
    local name
    for name in "$@"; do
        expressions+=(-e "s|\${${name}}|$(escape_sed_replacement "${!name}")|g")
    done
    if [ "${#expressions[@]}" -eq 0 ]; then
        expand_prompt_includes "$template"
    else
        expand_prompt_includes "$template" | sed "${expressions[@]}"
    fi
}

# Appends the shared branch-feedback block — the pull-request review-comment
# policy and the "new TODOs are findings" instructions, which live together in
# pr-feedback.txt — followed by the computed list of TODO lines the branch adds,
# when a caller passes a non-empty section file. Every prompt a branch's
# pipeline sends to an agent carries this, so whatever the session was
# dispatched to do, it leaves every outstanding review comment and every TODO
# the branch introduced accounted for before it finishes.
#
# The TODO list is computed by a dedicated CI step (extract_branch_todos.py) and
# passed in as a file, so the builder stays deterministic and reaches no git
# state of its own: called with no section file — as the prompt-builder tests
# do — it appends the fragment without a list.
#
#   append_branch_feedback <output-file> [<todos-section-file>]
append_branch_feedback() {
    local output="$1"
    local todos_file="${2:-}"
    append_prompt_fragment pr-feedback.txt "$output" BRANCH
    if [ -n "$todos_file" ] && [ -s "$todos_file" ]; then
        if [ -n "$(tail -c 2 "$output" | tr -d '\n')" ]; then
            printf '\n' >> "$output"
        fi
        quote_ci_output < "$todos_file" >> "$output"
    fi
}

# Appends a rendered fragment from this directory to a prompt that is
# being assembled in pieces, as the builders that write their prompt
# with heredocs do, keeping one blank line on each side of it whatever
# the surrounding heredocs end and begin with.
#
#   append_prompt_fragment <fragment-name> <output-file> [NAME...]
append_prompt_fragment() {
    local fragment="${PROMPT_FRAGMENT_DIR}/$1"
    local output="$2"
    shift 2
    if [ -s "$output" ] && [ -n "$(tail -c 2 "$output" | tr -d '\n')" ]; then
        printf '\n' >> "$output"
    fi
    { render_prompt "$fragment" "$@"; printf '\n'; } >> "$output"
}
