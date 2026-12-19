# shellcheck shell=bash
#
# ─── Runner roles shared by the host-runner fleets ────────────────────
#
# Sourced by tools/ci/macos/fleet.sh and tools/ci/linux/fleet.sh. A runner
# instance whose name names a role needs no env file written by hand: its
# install derives the registration from the name and asks for the one
# secret, the GitHub token.
#
#   deploy-agent-<server>   the runner that installs the FlowTree host Server
#   deploy-agent            on a host; <server> defaults to the short host name
#
# Its labels are self-hosted,<os>,ar-deploy-agent,ar-deploy-agent-<server>:
# the generic one for the workflow jobs that target "the" agent host of an
# OS, the per-server one for jobs that must reach one machine.
#
# Functions only; nothing runs at source time. The sourcing fleet provides
# untrusted_program OWNER PATH, which echoes where an account other than root
# or OWNER could change the program at PATH and nothing when none can;
# runner_role_program uses it to screen git, curl, hostname, tr and the file
# tools that write the token before any of them runs, and
# runner_role_repository to screen the checkout's .git, git directory and
# config before git follows or reads them.

# Echoes the absolute path of the program NAME found on PATH once
# untrusted_program finds no account other than root and you that could
# change it. Otherwise says why on stderr and returns 1, so the program never
# runs. NEED, which completes "it is needed ...", says what it is for.
runner_role_program() {
    local name="$1" need="$2" path bad
    path="$(command -v "${name}" 2>/dev/null || true)"
    case "${path}" in
        /*) ;;
        *)
            echo "ERROR: ${name} is not on PATH; it is needed ${need}." >&2
            return 1
            ;;
    esac
    bad="$(untrusted_program "$(id -un)" "${path}")"
    if [ -n "${bad}" ]; then
        echo "ERROR: ${bad}, on the way to ${path}, can be changed by an account other than you and root;" >&2
        echo "  it is needed ${need}, so it is not run." >&2
        return 1
    fi
    printf '%s\n' "${path}"
}

# Returns 0 when untrusted_program finds no account other than root and you
# that could change PATH, a piece of the checkout's git metadata that
# runner_role_repository follows to the origin. Otherwise says why on stderr
# and returns 1, so nothing is read through it.
runner_role_trusted_metadata() {
    local bad
    bad="$(untrusted_program "$(id -un)" "$1")"
    if [ -n "${bad}" ]; then
        echo "ERROR: ${bad}, on the way to $1, can be changed by an account other than you and root;" >&2
        echo "  it decides the repository the GitHub token is sent to, so it is not read." >&2
        return 1
    fi
}

# Whether INSTANCE names a role (status 0) or not (status 1), from the name
# alone: nothing runs, so it suits a check made before anything is screened.
runner_role_instance() {
    case "$1" in
        deploy-agent|deploy-agent-?*) return 0 ;;
        *) return 1 ;;
    esac
}

# The server a deploy-agent instance installs, or nothing (status 1) when the
# instance names no role. A bare deploy-agent names this host, through a
# hostname and tr that runner_role_program has screened, since install runs
# them as the administrator; one that fails the screen is reported on stderr
# and the status is 2, so nothing is installed under a name it chose.
runner_role_server() {
    local hostname_cmd tr_cmd
    case "$1" in
        deploy-agent)
            hostname_cmd="$(runner_role_program hostname "to name this host's deploy-agent server")" || return 2
            tr_cmd="$(runner_role_program tr "to name this host's deploy-agent server")" || return 2
            "${hostname_cmd}" -s | "${tr_cmd}" '[:upper:]' '[:lower:]'
            ;;
        deploy-agent-?*) printf '%s\n' "${1#deploy-agent-}" ;;
        *) return 1 ;;
    esac
}

# The OWNER/REPO the checkout at CHECKOUT was cloned from, read from its origin
# remote (an https or ssh GitHub URL). Only a URL whose host is exactly
# github.com and whose path is a plain OWNER/REPO counts. A checkout with no
# origin, or one this cannot read as such a URL, fails (status 1, the reason on
# stderr) rather than naming a default repository: the token would otherwise
# be checked against, and the host registered with, a repository the
# administrator never chose. The token is checked against, and the runner
# registered with, that repository, so the repository's config file, which
# names the origin, is screened with untrusted_program like the programs are:
# an account that could rewrite it could send the token to a repository of
# its own. The origin is then read from that file alone, without the includes
# or global settings that `git remote get-url` would also consult. git finds
# that file by following
# the checkout's .git (a directory, or in a worktree a file naming its git
# directory) and the git directory's commondir file, so each of those is
# screened before git is asked to follow it: an account that could replace
# one could point the lookup at a config file of its choosing. Only CHECKOUT's
# own .git counts; a repository found above it is never consulted. Fails
# (status 1, nothing printed) when git is missing or not trusted, or anything
# on the way to the config file is not.
runner_role_repository() {
    local git dot gitdir common config url="" slug
    git="$(runner_role_program git "to read the checkout's origin")" || return 1
    dot="${1%/}/.git"
    if [ -e "${dot}" ] || [ -L "${dot}" ]; then
        runner_role_trusted_metadata "${dot}" || return 1
        gitdir="$("${git}" -C "$1" rev-parse --absolute-git-dir 2>/dev/null || true)"
        common="$("${git}" -C "$1" rev-parse --git-common-dir 2>/dev/null || true)"
    fi
    if [ -n "${gitdir:-}" ] && [ -n "${common:-}" ]; then
        runner_role_trusted_metadata "${gitdir}" || return 1
        if [ -e "${gitdir}/commondir" ] || [ -L "${gitdir}/commondir" ]; then
            runner_role_trusted_metadata "${gitdir}/commondir" || return 1
        fi
        case "${common}" in
            /*) ;;
            *) common="$1/${common}" ;;
        esac
        config="${common%/}/config"
        if [ -f "${config}" ]; then
            runner_role_trusted_metadata "${config}" || return 1
            url="$("${git}" config --file "${config}" --get remote.origin.url 2>/dev/null || true)"
        fi
    fi
    case "${url}" in
        https://github.com/*) slug="${url#https://github.com/}" ;;
        git@github.com:*) slug="${url#git@github.com:}" ;;
        ssh://git@github.com/*) slug="${url#ssh://git@github.com/}" ;;
        *) slug="" ;;
    esac
    slug="${slug%.git}"
    case "${slug}" in
        */*/*|/*|*/|*[!A-Za-z0-9._/-]*) ;;
        ?*/?*) printf '%s\n' "${slug}"; return 0 ;;
    esac
    echo "ERROR: $1 has no origin remote that names a github.com OWNER/REPO (found: ${url:-none});" >&2
    echo "  the runner role registers with the repository the checkout was cloned from, so nothing is installed." >&2
    return 1
}

# Prints the env file for INSTANCE on a host whose runner label is OS_LABEL
# (macos, linux), registered against REPOSITORY (OWNER/REPO) with the token
# PAT. Values are written with %q so that sourcing the file reproduces them
# exactly, whatever characters the token holds.
runner_role_env() {
    local instance="$1" os_label="$2" repository="$3" pat="$4" server
    server="$(runner_role_server "${instance}")" || return 1
    printf '# Written by fleet install for the %s runner role. Re-running the\n' "${instance}"
    printf '# install reuses this file; delete it to be asked for a new token.\n'
    printf 'GITHUB_PAT=%q\n' "${pat}"
    printf 'GITHUB_OWNER=%q\n' "${repository%%/*}"
    printf 'GITHUB_REPO=%q\n' "${repository#*/}"
    printf 'RUNNER_NAME=%q\n' "deploy-agent-${server}"
    printf 'RUNNER_LABELS=%q\n' "self-hosted,${os_label},ar-deploy-agent,ar-deploy-agent-${server}"
}

# Sets ROLE_PAT to a GitHub token that may manage the self-hosted runners of
# REPOSITORY: GITHUB_PAT from the environment when set (an unattended
# install), otherwise one typed at the terminal without echo. The token is
# checked by requesting a registration token, the same POST runner.sh makes,
# so a wrong token, or one that can read runners but not register them, fails
# here rather than in a registration loop inside the service. The minted
# token is short-lived and discarded. It goes to curl through a config file on
# stdin, never on the command line, where `ps` would show it to every account.
# That curl is screened by runner_role_program before the token is read, so a
# curl that another account could replace never receives it.
runner_role_read_pat() {
    local repository="$1" status curl
    curl="$(runner_role_program curl "to check the GitHub token")" || return 1
    if [ -n "${GITHUB_PAT:-}" ]; then
        ROLE_PAT="${GITHUB_PAT}"
    else
        if ! { : < /dev/tty; } 2>/dev/null; then
            echo "ERROR: no terminal to ask for a GitHub token on; export GITHUB_PAT and run this again." >&2
            return 1
        fi
        printf 'GitHub token that can manage the runners of %s (input hidden): ' "${repository}" > /dev/tty
        IFS= read -rs ROLE_PAT < /dev/tty
        printf '\n' > /dev/tty
    fi
    if [ -z "${ROLE_PAT}" ]; then
        echo "ERROR: no token given." >&2
        return 1
    fi
    status="$(printf 'header = "Authorization: token %s"\n' "${ROLE_PAT}" \
        | "${curl}" -sS -o /dev/null -w '%{http_code}' --config - -X POST \
            -H "Accept: application/vnd.github+json" \
            "https://api.github.com/repos/${repository}/actions/runners/registration-token" 2>/dev/null || true)"
    if [ "${status}" != "201" ]; then
        echo "ERROR: GitHub refused the token for ${repository}'s runners (HTTP ${status:-no response})." >&2
        echo "  It needs the repo scope (classic), or Administration read/write on ${repository} (fine-grained)." >&2
        return 1
    fi
}

# Writes FILE, which must not exist, as the env file of role INSTANCE (see
# runner_role_env), asking for the token first. The caller has screened the
# path to FILE, so only you and root can add an entry beside it. Anything
# already at FILE (a file, a link, a FIFO, a device) is refused before the
# token is asked for. The token is never written through FILE itself: it goes
# into a fresh owner-only file that mktemp creates exclusively, which is then
# hard-linked to FILE. A link fails on any entry at FILE, where a redirection,
# even under noclobber, would open a FIFO or device and write the token to it.
# An INT or TERM while the temporary file exists removes it before exiting,
# and tools/ci/.gitignore ignores **.env.* should a KILL leave it behind.
# mktemp, ln and rm see the token-bearing file, so like curl they are screened
# by runner_role_program and run by absolute path. All three are screened
# before the token is read, so one that fails the screen stops the install
# before the token is asked for, sent to GitHub or written anywhere.
runner_role_write_env() {
    local file="$1" instance="$2" os_label="$3" repository="$4" tmp="" linked=true saved_int saved_term
    local mktemp_cmd ln_cmd rm_cmd
    if [ -e "${file}" ] || [ -L "${file}" ]; then
        echo "ERROR: ${file} already exists and is not a file this install wrote; remove it and run this again." >&2
        return 1
    fi
    if ! runner_role_server "${instance}" >/dev/null \
            || ! mktemp_cmd="$(runner_role_program mktemp "to create the env file")" \
            || ! ln_cmd="$(runner_role_program ln "to create the env file")" \
            || ! rm_cmd="$(runner_role_program rm "to remove the env file's temporary copy")" \
            || ! runner_role_read_pat "${repository}"; then
        ROLE_PAT=""
        return 1
    fi
    saved_int="$(trap -p INT)"
    saved_term="$(trap -p TERM)"
    trap '"${rm_cmd}" -f "${tmp}"; exit 130' INT
    trap '"${rm_cmd}" -f "${tmp}"; exit 143' TERM
    if ! tmp="$(umask 077 && "${mktemp_cmd}" "${file}.XXXXXX")"; then
        tmp=""
        echo "ERROR: could not create a file beside ${file}." >&2
        linked=false
    elif ! runner_role_env "${instance}" "${os_label}" "${repository}" "${ROLE_PAT}" > "${tmp}" \
            || ! "${ln_cmd}" "${tmp}" "${file}" 2>/dev/null; then
        linked=false
    fi
    [ -z "${tmp}" ] || "${rm_cmd}" -f "${tmp}"
    ROLE_PAT=""
    eval "${saved_int:-trap - INT}"
    eval "${saved_term:-trap - TERM}"
    if [ "${linked}" != true ]; then
        [ -z "${tmp}" ] || echo "ERROR: could not create ${file}." >&2
        return 1
    fi
    echo "  Wrote ${file} (mode 600) for the ${instance} role."
}
