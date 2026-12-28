#!/bin/bash
set -euo pipefail

# ─── Install, start, stop, and inspect a Linux host runner ───────────
#
# Runs a GitHub Actions runner directly on a Linux host, as a service account,
# under systemd: the Linux counterpart of tools/ci/macos/fleet.sh, for runners
# that must act on the host itself (the deploy-agent runner that installs the
# FlowTree host Server) rather than inside the container fleets of rocm and
# cuda. Normally reached through the fleet entry point:
#
#   tools/bin/fleet linux install   [--instance NAME] [--user worker] [--env FILE]
#   tools/bin/fleet linux up        [--instance NAME] [--user worker] [--env FILE]
#   tools/bin/fleet linux start     [--instance NAME]
#   tools/bin/fleet linux stop      [--instance NAME] [--if-idle]
#   tools/bin/fleet linux down      [--instance NAME] [--if-idle]
#   tools/bin/fleet linux restart   [--instance NAME]
#   tools/bin/fleet linux status    [--instance NAME]
#   tools/bin/fleet linux logs      [--instance NAME] [-f]
#   tools/bin/fleet linux uninstall [--instance NAME]
#   tools/bin/fleet linux repository
#
# up is install and down is stop; a host runs one runner per instance.
# repository prints the GitHub OWNER/REPO this checkout was cloned from, read
# only through git metadata no account but root and you can change.
#
# Run it as an administrator (an account with sudo), from a checkout that
# account owns. Not as root.
#
# install does the whole setup, and re-running it is how a runner is updated
# (after a git pull, or an edit to the env file):
#
#   1. For a role instance (deploy-agent-<server>, see tools/ci/runner-role.sh)
#      with no env file yet, writes one, asking for the GitHub token.
#   2. Checks everything before changing anything: the env file, the runner
#      account, the tools the runner needs on the PATH the service will have,
#      and that no other account can change what the service runs.
#   3. Stages runner.sh, cpu-watcher.sh (from tools/ci/macos, shared by both
#      host fleets) and the env file (mode 600) into the runner account's
#      home, at ~<user>/ci-runner[-NAME], and renders ci-runner.service there.
#   4. Registers it as the system unit almostrealism-ci-runner[-NAME] through
#      flowtree/runtime/agent/linux/register-unit.sh, which replaces an
#      existing registration, and waits until GitHub lists the runner online.
#
# Options:
#   --instance NAME    a second runner on the same host: unit
#                      almostrealism-ci-runner-NAME, env file NAME.env beside
#                      this script, stage directory ~<user>/ci-runner-NAME,
#                      default runner directory ~<user>/actions-runner-NAME.
#                      A role instance, deploy-agent-<server>, needs no env
#                      file: install writes it.
#   --user NAME        the account the runner, and every job, runs as
#                      (default: worker, or AR_CI_USER). install only; the
#                      other commands read it from the registered unit.
#   --env FILE         the env file to install (default: .env, or NAME.env
#                      with --instance, beside this script)
#   --if-idle          stop: do nothing if the runner is in the middle of a job
#   -f                 logs: follow
#
# stop disables the unit and stops it, which lets runner.sh deregister the
# runner from GitHub; it stays stopped across reboots until start. uninstall
# also removes the unit, and leaves the stage and runner directories in place.

# PATH is anchored to the system directories before anything runs, for the
# reason tools/ci/macos/fleet.sh gives: this script runs sudo, systemctl and
# the rest by name, as the administrator.
PATH="/usr/bin:/bin:/usr/sbin:/sbin:${PATH}"
export PATH

# Exits unless every named command resolves to a program directly in one of
# the system directories PATH starts with, and records each in SYSTEM_TOOLS for
# screen_system_tools. The caller's PATH still follows them, so a command
# missing from them would be found in a directory nobody screened and run as
# the administrator; sudo found there would control every privileged step. The
# match is exact, so an inherited entry such as /usr/bin/../../tmp, which only
# starts like a system directory, is refused. An exported shell function of
# the same name, which bash would run in place of the program, does not
# resolve to a path and is refused too. curl and jq are not held to this: they
# are screened by untrusted_program instead.
SYSTEM_TOOLS=()
require_system_tools() {
    local cmd resolved
    for cmd in "$@"; do
        resolved="$(command -v "${cmd}" 2>/dev/null || true)"
        case "${resolved}" in
            "/usr/bin/${cmd}"|"/bin/${cmd}"|"/usr/sbin/${cmd}"|"/sbin/${cmd}")
                SYSTEM_TOOLS+=("${resolved}")
                ;;
            "")
                echo "ERROR: ${cmd} is not available; this host runner needs it (and systemd)." >&2
                exit 1
                ;;
            *)
                echo "ERROR: ${cmd} resolves to ${resolved}, outside /usr/bin, /bin, /usr/sbin and /sbin;" >&2
                echo "  this script runs it as you, and trusts only those directories for that." >&2
                exit 1
                ;;
        esac
    done
}

# Until screen_system_tools has run, only bash builtins do anything: the paths,
# the help text and the Linux and root checks below run no program, so none
# runs before it has been screened.
SCRIPT_PATH="${BASH_SOURCE[0]}"
case "${SCRIPT_PATH}" in
    */*) ;;
    *) SCRIPT_PATH="./${SCRIPT_PATH}" ;;
esac
SCRIPT_DIR="$(cd "${SCRIPT_PATH%/*}/" && pwd)"
SCRIPT_FILE="${SCRIPT_DIR}/${SCRIPT_PATH##*/}"
CHECKOUT="$(cd "${SCRIPT_DIR}/../../.." && pwd)"
REGISTER_SCRIPT="${CHECKOUT}/flowtree/runtime/agent/linux/register-unit.sh"
RUNNER_SCRIPT="${CHECKOUT}/tools/ci/macos/runner.sh"
WATCHER_SCRIPT="${CHECKOUT}/tools/ci/macos/cpu-watcher.sh"
ROLE_LIB="${CHECKOUT}/tools/ci/runner-role.sh"
TEMPLATE="${SCRIPT_DIR}/ci-runner.service"
UNIT_DIR="/etc/systemd/system"
UNIT_BASE="almostrealism-ci-runner"
ONLINE_TIMEOUT_SECONDS=180
# The programs runner.sh and the jobs need on the service's PATH.
REQUIRED_TOOLS=(java mvn curl jq git)
# The system commands the staged runner.sh and cpu-watcher.sh run by name
# under that PATH before any job does; install requires and screens them too.
RUNNER_HELPERS=(dirname uname sed head tail tar rm mkdir hostname id find ls awk ps tr sleep renice)

# Prints the header comment, from line 4 to the first empty line, without
# each line's leading "# ".
usage() {
    local line n=0
    while IFS= read -r line; do
        n=$((n + 1))
        [ "${n}" -ge 4 ] || continue
        [ -n "${line}" ] || break
        case "${line}" in
            "#"*) line="${line#\#}"; line="${line# }" ;;
        esac
        printf '%s\n' "${line}"
    done < "${SCRIPT_FILE}"
}

COMMAND="${1:-}"
case "${COMMAND}" in
    ""|-h|--help|help) usage; exit 0 ;;
esac
shift

RUNNER_USER="${AR_CI_USER:-worker}"
INSTANCE=""
ENV_FILE=""
IF_IDLE=false
FOLLOW=false
while [ "$#" -gt 0 ]; do
    case "$1" in
        --user|--instance|--env)
            if [ "$#" -lt 2 ]; then
                echo "ERROR: $1 needs a value." >&2
                exit 2
            fi
            case "$1" in
                --user) RUNNER_USER="$2" ;;
                --instance) INSTANCE="$2" ;;
                --env) ENV_FILE="$2" ;;
            esac
            shift
            ;;
        --if-idle) IF_IDLE=true ;;
        -f|--follow) FOLLOW=true ;;
        -h|--help) usage; exit 0 ;;
        *)
            echo "ERROR: unknown argument '$1'." >&2
            echo "  See: $0 --help" >&2
            exit 2
            ;;
    esac
    shift
done

# Both reach file paths and a unit name.
case "${RUNNER_USER}" in
    ""|root|*[!a-z0-9_.-]*|[!a-z_]*)
        echo "ERROR: --user '${RUNNER_USER}' must be a valid account name, and must not be root." >&2
        exit 1
        ;;
esac
case "${INSTANCE}" in
    *[!a-z0-9-]*|-*)
        echo "ERROR: --instance '${INSTANCE}' may use only lower-case letters, digits and '-'." >&2
        exit 1
        ;;
esac

SUFFIX="${INSTANCE:+-${INSTANCE}}"
UNIT_NAME="${UNIT_BASE}${SUFFIX}"
INSTALLED_UNIT="${UNIT_DIR}/${UNIT_NAME}.service"
ENV_FILE_ARG="${ENV_FILE}"
if [ -n "${ENV_FILE}" ]; then
    case "${ENV_FILE}" in
        /*) ;;
        *) ENV_FILE="${PWD}/${ENV_FILE}" ;;
    esac
elif [ -n "${INSTANCE}" ]; then
    ENV_FILE="${SCRIPT_DIR}/${INSTANCE}.env"
else
    ENV_FILE="${SCRIPT_DIR}/.env"
fi

case "${OSTYPE:-}" in
    linux*) ;;
    *)
        echo "ERROR: this is the Linux host runner; on macOS use: tools/bin/fleet macos ${COMMAND}" >&2
        exit 1
        ;;
esac
if [ "${EUID}" -eq 0 ]; then
    echo "ERROR: run this as an administrator, not as root; it calls sudo where it needs to." >&2
    exit 1
fi
require_system_tools systemctl journalctl sudo getent stat awk cut head find ls ps \
    hostname env sleep readlink rm dirname basename sed id cat chmod mv mkdir
# The child shells are started by absolute path, so they are recorded as named.
SYSTEM_TOOLS+=(/bin/sh /bin/bash)

# Every path from here on is absolute; `sudo -u <runner>` keeps the working
# directory, which the runner account may not be able to enter.
cd /

# ---------- Helpers ----------

# Echoes PATH when an account other than root or OWNER could change it: it is
# a symlink, is group- or world-writable, is owned by a third account, or
# carries an ACL (any ACL is refused rather than interpreted, as
# register-unit.sh does). Nothing when only root and OWNER can. A path that
# cannot be examined is reported, never passed. PRIV is "sudo" to stat a path
# under a home the administrator cannot enter.
untrusted_path() {
    local path="$2" priv="${3:-}"
    if ${priv} test -L "${path}"; then
        echo "${path}"
        return 0
    fi
    untrusted_target "$@"
}

# untrusted_path without its refusal of a symlink: a link is judged by what it
# points to. Only whoever can write the directory holding a link can replace
# it, so this suits a walk that checks that directory, and the link's target,
# separately (untrusted_program).
untrusted_target() {
    local owner="$1" path="$2" priv="${3:-}" owner_uid uid mode acl
    owner_uid="$(id -u "${owner}")"
    uid="$(${priv} stat -L -c '%u' "${path}" 2>/dev/null)" || { echo "${path}"; return 0; }
    mode="$(${priv} stat -L -c '%a' "${path}" 2>/dev/null)" || { echo "${path}"; return 0; }
    # The mode string is all that is read from ls, and it holds no file name.
    # shellcheck disable=SC2012
    acl="$(${priv} ls -ldL "${path}" 2>/dev/null | cut -c11)"
    if { [ "${uid}" != 0 ] && [ "${uid}" != "${owner_uid}" ]; } \
            || [ $(( 8#${mode} & 8#022 )) -ne 0 ] || [ "${acl}" = "+" ]; then
        echo "${path}"
    fi
}

# Echoes the first component of the absolute PATH, from / down, that CHECK
# (default untrusted_path) flags for OWNER, and nothing when none is. A
# component that does not exist yet ends the walk: only whoever could write
# the last existing directory, already checked, can create it.
untrusted_ancestor() {
    local owner="$1" path="$2" priv="${3:-}" check="${4:-untrusted_path}" prefix="" component
    local -a parts
    if [ -n "$("${check}" "${owner}" / "${priv}")" ]; then
        echo /
        return 0
    fi
    IFS='/' read -r -a parts <<< "${path#/}"
    for component in ${parts[@]+"${parts[@]}"}; do
        [ -n "${component}" ] || continue
        prefix="${prefix}/${component}"
        ${priv} test -e "${prefix}" -o -L "${prefix}" || return 0
        if [ -n "$("${check}" "${owner}" "${prefix}" "${priv}")" ]; then
            echo "${prefix}"
            return 0
        fi
    done
}

# Echoes the first place on the way to the program at the absolute PATH where
# an account other than root or OWNER could change what runs: along PATH
# itself, along every symlink it passes through, and along what it finally
# resolves to. A trusted directory can still hold a writable program, or a
# link to one elsewhere, so screening the search path alone is not enough. A
# program whose links cannot be followed (a loop, a dangling link) is
# reported, never passed, and so is one whose path, any directory it resolves
# through or any link target on the way holds a newline: the hops are passed
# back one per line, so such a name would split into paths that were never
# the ones screened. Command substitution also drops a target's trailing
# newline, so each link must resolve to the same file (-ef) as the target the
# walk read from it. Nothing when the program is safe. PRIV is as for
# untrusted_path. The Linux counterpart of the macOS fleet's untrusted_program.
# The dirname, basename and readlink its walk runs are held to the system
# directories by require_system_tools.
untrusted_program() {
    local owner="$1" path="$2" priv="${3:-}" hops hop bad
    # The script is single-quoted on purpose: the child shell expands it.
    # shellcheck disable=SC2016
    hops="$(${priv} /bin/bash -c '
        p=$1 n=0 nl="
"
        while :; do
            case "$p" in *"$nl"*) exit 1 ;; esac
            d=$(cd -P "$(dirname "$p")" 2>/dev/null && pwd -P && echo .) || exit 1
            d=${d%.} && d=${d%"$nl"}
            case "$d" in *"$nl"*) exit 1 ;; esac
            c="${d%/}/$(basename "$p")"
            echo "$c"
            [ "$c" = "$p" ] || echo "$p"
            p=$c
            [ -L "$p" ] || break
            n=$((n + 1))
            [ "$n" -le 40 ] || exit 1
            t=$(readlink "$p") || exit 1
            case "$t" in
                /*) p=$t ;;
                *) p="${d%/}/$t" ;;
            esac
            [ "$c" -ef "$p" ] || exit 1
        done
        [ -e "$p" ] || exit 1' _ "${path}")" || { echo "${path}"; return 0; }
    while IFS= read -r hop; do
        bad="$(untrusted_ancestor "${owner}" "${hop}" "${priv}" untrusted_target)"
        if [ -n "${bad}" ]; then
            echo "${bad}"
            return 0
        fi
    done <<EOF
${hops}
EOF
}

# Prints the path of a regular file (not a link) that sits directly in
# /usr/bin, /bin, /usr/sbin or /sbin and that PATH resolves TOOL to, judged by
# bash builtins alone; nothing, with status 1, otherwise. Only root can
# replace such a file.
system_regular_file() {
    local path dir
    path="$(command -v "$1" 2>/dev/null || true)"
    [ -n "${path}" ] && [ -f "${path}" ] && [ ! -L "${path}" ] || return 1
    dir="$(cd -P -- "${path%/*}" 2>/dev/null && pwd -P)" || return 1
    case "${dir}" in
        /usr/bin|/bin|/usr/sbin|/sbin) echo "${path}" ;;
        *) return 1 ;;
    esac
}

# Succeeds when every component on the way to PATH, through each link it
# meets, is owned by root, and every directory and file among them is
# writable by root alone, so that only root can redirect or replace what PATH
# leads to; the walk runs in PERL, which needs nothing else to read links.
root_only_chain() {
    local perl="$1" path="$2"
    # The script is single-quoted on purpose: perl reads it, not the shell.
    # shellcheck disable=SC2016
    PERL5LIB="" PERL5OPT="" "${perl}" -e '
        my ($p, $n, $cur) = ($ARGV[0], 0, "");
        sub safe { my @s = lstat $_[0] or exit 1; exit 1 if $s[4] != 0 || (!-l _ && ($s[2] & 022)); }
        sub parts { return grep { length && $_ ne "." } split m{/}, $_[0]; }
        exit 1 unless $p =~ m{^/};
        safe("/");
        my @todo = parts($p);
        while (@todo) {
            my $c = shift @todo;
            if ($c eq "..") { $cur =~ s{/[^/]*\z}{}; next; }
            my $q = "$cur/$c";
            safe($q);
            if (-l _) {
                exit 1 if ++$n > 40;
                my $t = readlink $q;
                exit 1 unless defined $t;
                $cur = "" if $t =~ m{^/};
                unshift @todo, parts($t);
            } else {
                $cur = $q;
            }
        }
        exit((-f $cur && !-l $cur) ? 0 : 1);' "${path}"
}

# Exits unless each program untrusted_program's walk and the checks it calls
# run (id, dirname, basename, readlink, stat, ls and cut), and /bin/bash, the
# shell that runs the walk, sits directly in a system directory, judged
# without running any of them: the walk cannot vouch for the programs it runs
# to do the vouching. Each must be a regular file there, or a link there whose
# whole chain only root can change (root_only_chain, run by a perl that is
# itself a regular file in a system directory), as the coreutils of some
# distributions are links to one shared program. A link that could lead
# anywhere is refused before any of them runs; the walk then screens each of
# them again like every other recorded tool. That perl is held to the same
# bootstrap rule as the walk tools, and is recorded in SYSTEM_TOOLS once, the
# first time it runs, so that the walk screens it too.
screen_walk_tools() {
    local tool path dir perl recorded=""
    for tool in id dirname basename readlink stat ls cut /bin/bash; do
        system_regular_file "${tool}" >/dev/null && continue
        path="$(command -v "${tool}" 2>/dev/null || true)"
        dir=""
        if [ -n "${path}" ] && [ -L "${path}" ]; then
            dir="$(cd -P -- "${path%/*}" 2>/dev/null && pwd -P)" || dir=""
        fi
        case "${dir}" in
            /usr/bin|/bin|/usr/sbin|/sbin)
                perl="$(system_regular_file perl)" || perl=""
                if [ -n "${perl}" ] && root_only_chain "${perl}" "${path}"; then
                    if [ -z "${recorded}" ]; then
                        SYSTEM_TOOLS+=("${perl}")
                        recorded="${perl}"
                    fi
                    continue
                fi
                echo "ERROR: ${path} is a link in ${dir} that an account other than root could redirect," >&2
                echo "  or no perl in a system directory can follow it; this script runs it to screen every other program." >&2
                exit 1
                ;;
        esac
        echo "ERROR: ${path:-${tool}} is not a regular file directly in /usr/bin, /bin, /usr/sbin or /sbin," >&2
        echo "  nor a link there; this script runs it to screen every other program." >&2
        exit 1
    done
}

# Exits unless every program require_system_tools recorded passes
# untrusted_program for the administrator. A system directory is trusted, but
# a link in it can still lead to a file another account could replace, and
# this script runs that file as the administrator, some of it through sudo.
# The checks the walk itself runs (stat, ls, cut, id, readlink and the rest)
# were matched to the system directories before it starts.
screen_system_tools() {
    local admin_user tool bad
    screen_walk_tools
    admin_user="$(id -un)"
    for tool in ${SYSTEM_TOOLS[@]+"${SYSTEM_TOOLS[@]}"}; do
        bad="$(untrusted_program "${admin_user}" "${tool}")"
        if [ -n "${bad}" ]; then
            echo "ERROR: ${bad}, on the way to ${tool}, can be changed by an account other than you" >&2
            echo "  (${admin_user}) and root, or its links cannot be followed; this script runs it as you." >&2
            exit 1
        fi
    done
}

# Echoes the `ls -ld` line of the first file under the directory DIR that
# carries an ACL, else the first file another account could write by its
# mode (a group or world write bit), else nothing. ACLs are looked for first
# because an ACL entry turns the group bits into its mask, so a file with an
# ACL granting write also looks group-writable; the ACL line names the cause.
# Links, whose own mode means nothing (untrusted_link_in_tree follows them
# instead), and everything under PRUNE (the job
# work tree, which each job replaces) are skipped. A tree that cannot be
# scanned is reported as DIR, never passed. The service runs config.sh,
# run.sh and the runner binaries from this tree, so ownership by the runner
# alone does not keep another account from changing them. PRIV is as for
# untrusted_path.
writable_in_tree() {
    local dir="$1" prune="$2" priv="${3:-}" found
    # The mode string is all that is matched; the name is only reported.
    found="$(${priv} find "${dir}" -path "${prune}" -prune -o ! -type l -exec ls -ld {} + 2>/dev/null \
        | awk 'substr($0, 11, 1) == "+" { print; exit }' || true)"
    if [ -z "${found}" ]; then
        found="$(${priv} find "${dir}" -path "${prune}" -prune \
            -o ! -type l \( -perm -g+w -o -perm -o+w \) -print -quit 2>/dev/null)" || {
            echo "${dir}"
            return 0
        }
    fi
    printf '%s' "${found}"
}

# Echoes the first place where an account other than root or OWNER could
# change what a symlink under the directory DIR leads to, skipping everything
# under PRUNE as writable_in_tree does, and nothing when every link is safe.
# writable_in_tree passes over links because their own mode means nothing,
# but the service runs whatever a config.sh, run.sh or runner binary link
# leads to, so each link is followed by untrusted_program: its target, every
# link on the way, and their directories. A tree that cannot be scanned is
# reported as DIR. PRIV is as for untrusted_path.
untrusted_link_in_tree() {
    local owner="$1" dir="$2" prune="$3" priv="${4:-}" link bad
    ${priv} find "${dir}" -maxdepth 0 >/dev/null 2>&1 || { echo "${dir}"; return 0; }
    while IFS= read -r -d '' link; do
        bad="$(untrusted_program "${owner}" "${link}" "${priv}")"
        if [ -n "${bad}" ]; then
            echo "${bad}"
            return 0
        fi
    done < <(${priv} find "${dir}" -path "${prune}" -prune -o -type l -print0 2>/dev/null)
}

# Echoes PATH when the credential file there could be read or changed by an
# account other than root or OWNER.
exposed_secret() {
    local owner="$1" path="$2" mode
    if [ -n "$(untrusted_ancestor "${owner}" "${path}")" ]; then
        echo "${path}"
        return 0
    fi
    mode="$(stat -c '%a' "${path}" 2>/dev/null)" || { echo "${path}"; return 0; }
    [ $(( 8#${mode} & 8#044 )) -eq 0 ] || echo "${path}"
}

# Reads the env file into ENV_* variables, sourcing it in a clean shell whose
# HOME is the runner account's, as runner.sh will under systemd.
# ENV_PATH_OVERRIDE is the PATH the file assigns, if any.
read_env() {
    local values
    # The script is single-quoted on purpose: the clean child shell expands it.
    # shellcheck disable=SC2016
    values="$(env -i HOME="${RUNNER_HOME}" PATH=/usr/bin:/bin /bin/bash -c '
        set -a
        . "$1" >/dev/null
        for v in GITHUB_PAT GITHUB_OWNER GITHUB_REPO RUNNER_SCOPE RUNNER_NAME RUNNER_DIR RUNNER_WORKDIR RUNNER_LABELS RUNNER_PATH EXPECTED_JDK_MAJOR JAVA_HOME; do
            eval "x=\${$v-}"
            printf "ENV_%s=%q\n" "$v" "$x"
        done
        [ "${PATH}" = /usr/bin:/bin ] && x="" || x="${PATH}"
        printf "ENV_PATH_OVERRIDE=%q\n" "$x"' _ "$1")" || {
        echo "ERROR: could not read $1." >&2
        exit 1
    }
    eval "${values}"
}

# Sets API_BASE from the env file's scope, as runner.sh does.
resolve_api_base() {
    case "${ENV_RUNNER_SCOPE:-repo}" in
        repo) API_BASE="https://api.github.com/repos/${ENV_GITHUB_OWNER}/${ENV_GITHUB_REPO}" ;;
        org)  API_BASE="https://api.github.com/orgs/${ENV_GITHUB_OWNER}" ;;
        *)    API_BASE="" ;;
    esac
}

# GitHub's view of the runner: "online ...", "offline ...", or nothing. The
# token reaches curl through a config file on stdin, never the command line,
# and only a curl and jq that untrusted_program passes for you run: curl
# receives the token and jq decides what the answer says. For any other it
# says why on stderr and returns 1 without asking GitHub.
github_status() {
    [ -n "${API_BASE:-}" ] || return 0
    local name curl jq program bad
    curl="$(command -v curl 2>/dev/null || true)"
    jq="$(command -v jq 2>/dev/null || true)"
    case "${curl}:${jq}" in
        /*:/*) ;;
        *) return 0 ;;
    esac
    for program in "${curl}" "${jq}"; do
        bad="$(untrusted_program "$(id -un)" "${program}")"
        if [ -n "${bad}" ]; then
            echo "ERROR: ${bad}, on the way to ${program}, can be changed by an account other than you and root;" >&2
            echo "  it would handle the GitHub token or its answer, so GitHub is not asked." >&2
            return 1
        fi
    done
    # The jq filters are single-quoted on purpose: $n is a jq variable.
    # shellcheck disable=SC2016
    name="$("${jq}" -rn --arg n "${ENV_RUNNER_NAME}" '$n | @uri')"
    # shellcheck disable=SC2016
    printf 'header = "Authorization: token %s"\n' "${ENV_GITHUB_PAT}" \
        | "${curl}" -fsS --config - -H "Accept: application/vnd.github+json" \
        "${API_BASE}/actions/runners?per_page=100&name=${name}" 2>/dev/null \
        | "${jq}" -r --arg n "${ENV_RUNNER_NAME}" \
            '.runners[]? | select(.name == $n) | "\(.status) \(.busy) [\([.labels[].name] | join(","))]"' \
        | head -1 || true
}

# The value of KEY= in the unit file FILE (default: the installed unit).
unit_value() {
    sed -n "s/^$1=//p" "${2:-${INSTALLED_UNIT}}" | head -1
}

# Echoes the absolute PATH with ".", ".." and repeated slashes removed and
# every directory on it that exists, and can be entered, replaced by its
# physical location, so a link is judged by where it leads. Components that do
# not exist yet are kept as written. This is what GNU `realpath -m` gives, done
# with bash builtins alone: no program from PATH runs, and it behaves the same
# on the developer machines the tests run on.
resolved_path() {
    local cur="" part real
    local -a parts
    IFS='/' read -r -a parts <<< "${1#/}"
    for part in ${parts[@]+"${parts[@]}"}; do
        case "${part}" in
            ""|.) continue ;;
            ..) cur="${cur%/*}"; continue ;;
        esac
        cur="${cur}/${part}"
        if [ -d "${cur}" ] && real="$(cd -P -- "${cur}" 2>/dev/null && pwd -P)"; then
            cur="${real%/}"
        fi
    done
    printf '%s\n' "${cur:-/}"
}

# Whether directory A is directory B, lies inside it, or holds it, compared
# after both are resolved; a job writing anywhere in one could reach the other.
paths_overlap() {
    local a b
    a="$(resolved_path "$1")"
    b="$(resolved_path "$2")"
    case "${a%/}/" in "${b%/}/"*) return 0 ;; esac
    case "${b%/}/" in "${a%/}/"*) return 0 ;; esac
    return 1
}

# Everything the other commands need is in the registered unit.
load_installed() {
    if [ ! -f "${INSTALLED_UNIT}" ]; then
        echo "ERROR: ${UNIT_NAME} is not installed (no ${INSTALLED_UNIT})." >&2
        echo "  Install it with: tools/bin/fleet linux install${INSTANCE:+ --instance ${INSTANCE}}" >&2
        exit 1
    fi
    RUNNER_USER="$(unit_value User)"
    STAGE_DIR="$(unit_value WorkingDirectory)"
    RUNNER_DIR="$(unit_value ExecStart | awk '{print $4}')"
    RUNNER_HOME="$(getent passwd "${RUNNER_USER}" | cut -d: -f6)"
}

# True while the runner is in the middle of a job: Runner.Worker exists only then.
runner_busy() {
    ps -eo user:32=,args= | awk -v u="${RUNNER_USER}" -v p="${RUNNER_DIR}/bin/Runner.Worker" \
        '$1 == u && index($0, p) {found = 1} END {exit !found}'
}

# The directory of the first installed JDK of MAJOR under /usr/lib/jvm (the
# Debian and Ubuntu packages, and Temurin's), or nothing.
jdk_bin_dir() {
    local dir
    for dir in /usr/lib/jvm/java-"$1"-openjdk-*/bin /usr/lib/jvm/temurin-"$1"-jdk-*/bin; do
        if [ -x "${dir}/java" ]; then
            echo "${dir}"
            return 0
        fi
    done
}

# Echoes the search path SEARCH with each system directory it lacks appended,
# so the commands runner.sh and cpu-watcher.sh run by name (RUNNER_HELPERS)
# resolve under a custom RUNNER_PATH that lists only the job tools. Appended,
# not prepended, so a custom entry still comes first for java and mvn; the
# default RUNNER_PATH, which lists them all, comes back unchanged. The macOS
# fleet keeps its daemon PATH the same way.
with_system_dirs() {
    local search="$1" sysdir
    for sysdir in /usr/bin /bin /usr/sbin /sbin; do
        case ":${search}:" in
            *":${sysdir}:"*) ;;
            *) search="${search}:${sysdir}" ;;
        esac
    done
    printf '%s\n' "${search}"
}

# The ` version "..."` line of `java -version` OUTPUT, or its first line when
# none names a version. A JVM prints notices such as "Picked up
# _JAVA_OPTIONS: ..." before that line, so the first line is not read blindly.
jdk_version_line() {
    local line
    line="$(printf '%s\n' "$1" | sed -n '/ version "/{p;q;}')"
    printf '%s\n' "${line:-${1%%$'\n'*}}"
}

# The major version in the ` version "..."` line of `java -version` OUTPUT (17
# from 'openjdk version "17.0.9" 2023-10-17'), or nothing when it names none.
jdk_major() {
    printf '%s\n' "$1" | sed -n '/ version "/{s/.* version "\([0-9][0-9]*\).*/\1/p;q;}'
}

# Waits for GitHub to list the runner online, so a successful install means a
# runner that can take jobs, not merely a process systemd started. A runner
# that never comes up is stopped and disabled, so a failed install leaves
# nothing retrying in the background.
wait_online() {
    echo "Waiting for ${ENV_RUNNER_NAME} to come online in GitHub..."
    local waited=0 status reason=""
    while [ "${waited}" -lt "${ONLINE_TIMEOUT_SECONDS}" ]; do
        if ! status="$(github_status)"; then
            reason="could not be checked in GitHub, because a program it needs is not trusted (see above)"
            break
        fi
        case "${status}" in
            online*)
                echo "  ✓ ${ENV_RUNNER_NAME}: ${status}"
                return 0
                ;;
        esac
        sleep 5
        waited=$((waited + 5))
    done
    echo "ERROR: ${ENV_RUNNER_NAME} ${reason:-is not online in GitHub after ${ONLINE_TIMEOUT_SECONDS}s}. Last lines of its log:" >&2
    sudo journalctl -u "${UNIT_NAME}.service" -n 30 --no-pager >&2 || true
    echo "Stopping the half-installed ${UNIT_NAME} so systemd stops retrying it..." >&2
    sudo systemctl disable --now "${UNIT_NAME}.service" || true
    exit 1
}

# Sources ROLE_LIB once untrusted_ancestor finds no account other than root
# and you that could change it: it is sourced as you, so whoever could change
# it could run commands as you. Exits otherwise.
load_role_lib() {
    local admin_user bad
    admin_user="$(id -un)"
    bad="$(untrusted_ancestor "${admin_user}" "${ROLE_LIB}")"
    if [ -n "${bad}" ]; then
        echo "ERROR: ${bad}, on the path to ${ROLE_LIB}, can be changed by an account other than you (${admin_user}) and root." >&2
        exit 1
    fi
    # shellcheck source=../runner-role.sh
    . "${ROLE_LIB}"
}

# ---------- repository ----------

# Prints the OWNER/REPO this checkout was cloned from, read the way a role
# install reads it (runner_role_repository): through git metadata that only
# root and you can change. Exits 1, the reason on stderr, otherwise.
cmd_repository() {
    load_role_lib
    runner_role_repository "${CHECKOUT}" || exit 1
}

# ---------- install ----------

cmd_install() {
    local errors=0 admin_user bad wrote_env=false
    admin_user="$(id -un)"

    echo "Preflight"

    if ! id "${RUNNER_USER}" >/dev/null 2>&1; then
        echo "ERROR: there is no account named '${RUNNER_USER}' on this host." >&2
        echo "  Create it (sudo useradd --create-home ${RUNNER_USER}), or pass --user." >&2
        exit 1
    fi
    RUNNER_HOME="$(getent passwd "${RUNNER_USER}" | cut -d: -f6)"
    RUNNER_GROUP="$(id -gn "${RUNNER_USER}")"
    if [ -z "${RUNNER_HOME}" ] || ! sudo test -d "${RUNNER_HOME}"; then
        echo "ERROR: ${RUNNER_USER} has no home directory." >&2
        exit 1
    fi

    # The env file is sourced as you too, so whoever could change it could
    # run commands as you.
    load_role_lib
    if [ ! -f "${ENV_FILE}" ] && [ -z "${ENV_FILE_ARG}" ] && runner_role_instance "${INSTANCE}"; then
        bad="$(untrusted_ancestor "${admin_user}" "${ENV_FILE}")"
        if [ -n "${bad}" ]; then
            echo "ERROR: ${bad}, on the path to ${ENV_FILE}, can be changed by an account other than you (${admin_user}) and root;" >&2
            echo "  it is not safe to create the env file there." >&2
            exit 1
        fi
        local repository
        repository="$(runner_role_repository "${CHECKOUT}")" || exit 1
        runner_role_write_env "${ENV_FILE}" "${INSTANCE}" linux "${repository}" || exit 1
        wrote_env=true
    fi
    if [ ! -f "${ENV_FILE}" ]; then
        echo "ERROR: ${ENV_FILE} not found. Start from ${SCRIPT_DIR}/.env.example, or install a role" >&2
        echo "  instance (--instance deploy-agent-<server>), which writes its own." >&2
        exit 1
    fi
    bad="$(untrusted_ancestor "${admin_user}" "${ENV_FILE}")"
    if [ -n "${bad}" ]; then
        echo "ERROR: ${bad}, on the path to ${ENV_FILE}, can be changed by an account other than you (${admin_user}) and root." >&2
        echo "  The env file is sourced with your privileges." >&2
        exit 1
    fi
    if [ -n "$(exposed_secret "${admin_user}" "${ENV_FILE}")" ]; then
        echo "ERROR: ${ENV_FILE} can be read by an account other than you (${admin_user}) and root; it holds GITHUB_PAT." >&2
        echo "  Fix: chmod 600 ${ENV_FILE} (and remove any ACL: setfacl -b ${ENV_FILE})." >&2
        exit 1
    fi

    read_env "${ENV_FILE}"
    resolve_api_base
    if [ -n "${ENV_PATH_OVERRIDE}" ]; then
        echo "ERROR: ${ENV_FILE} sets PATH; set RUNNER_PATH instead, which install screens." >&2
        exit 1
    fi
    if [ -z "${ENV_RUNNER_NAME}" ] && [ -n "${INSTANCE}" ]; then
        echo "ERROR: instance '${INSTANCE}' needs its own RUNNER_NAME in ${ENV_FILE}; the default name" >&2
        echo "  belongs to the default runner, whose GitHub registration it would replace." >&2
        exit 1
    fi
    STAGE_DIR="${RUNNER_HOME}/ci-runner${SUFFIX}"
    RUNNER_DIR="${ENV_RUNNER_DIR:-${RUNNER_HOME}/actions-runner${SUFFIX}}"
    ENV_RUNNER_NAME="${ENV_RUNNER_NAME:-$(hostname)-linux}"
    EXPECTED_JDK_MAJOR="${ENV_EXPECTED_JDK_MAJOR:-17}"
    local jdk_dir
    jdk_dir="$(jdk_bin_dir "${EXPECTED_JDK_MAJOR}")"
    RUNNER_PATH="$(with_system_dirs \
        "${ENV_RUNNER_PATH:-${RUNNER_HOME}/.local/bin${jdk_dir:+:${jdk_dir}}:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin}")"

    echo "  Unit:         ${UNIT_NAME}, runs as ${RUNNER_USER}"
    echo "  Config:       ${ENV_FILE}"
    echo "  Runner name:  ${ENV_RUNNER_NAME}"
    echo "  Labels:       ${ENV_RUNNER_LABELS:-self-hosted,linux,ar-ci,ar-build}"
    echo "  Runner dir:   ${RUNNER_DIR}"
    echo "  Stage dir:    ${STAGE_DIR}"
    echo "  PATH:         ${RUNNER_PATH}"

    local var value
    for var in GITHUB_PAT GITHUB_OWNER; do
        eval "value=\${ENV_${var}}"
        if [ -z "${value}" ] || [ "${value}" = "ghp_your_token_here" ]; then
            echo "  ✗ ${var} is not set in ${ENV_FILE}" >&2
            errors=$((errors + 1))
        fi
    done
    if [ -z "${API_BASE}" ]; then
        echo "  ✗ RUNNER_SCOPE must be 'repo' or 'org' (got '${ENV_RUNNER_SCOPE}')" >&2
        errors=$((errors + 1))
    elif [ "${ENV_RUNNER_SCOPE:-repo}" = "repo" ] && [ -z "${ENV_GITHUB_REPO}" ]; then
        echo "  ✗ GITHUB_REPO is required when RUNNER_SCOPE=repo" >&2
        errors=$((errors + 1))
    fi

    # These values are written into the unit, where systemd would split a
    # space and expand a %; a plain path keeps what is checked what runs.
    # WORK_DIR is held to the same form so the screen below walks the path
    # runner.sh will create, not a relative one resolved from elsewhere.
    WORK_DIR="${ENV_RUNNER_WORKDIR:-${RUNNER_DIR}/_work}"
    for value in "${RUNNER_HOME}" "${RUNNER_DIR}" "${STAGE_DIR}" "${WORK_DIR}" "${RUNNER_PATH}"; do
        case "${value}" in
            /*[!A-Za-z0-9/._:+-]*|[!/]*)
                echo "  ✗ '${value}' must be an absolute path of letters, digits and / . _ : + -" >&2
                errors=$((errors + 1))
                ;;
        esac
    done
    # The runner tree scan skips the work tree, and jobs may write anywhere in
    # it, so a work tree holding the runner directory would leave run.sh and
    # the runner binaries unscanned and changeable by any job.
    local work_real
    work_real="$(resolved_path "${WORK_DIR}")"
    work_real="${work_real%/}"
    case "$(resolved_path "${RUNNER_DIR}")/" in
        "${work_real}"/*)
            echo "  ✗ RUNNER_WORKDIR '${WORK_DIR}' must not be ${RUNNER_DIR} or a directory above it" >&2
            errors=$((errors + 1))
            ;;
    esac
    # Only the default RUNNER_DIR carries the instance suffix, so a custom one
    # can name the directory of another installed unit. Two runners sharing a
    # runner or work directory share .runner and checkouts, and each install's
    # config.sh --replace takes over the other's registration. The other unit
    # claims its runner directory, which holds its default work tree, and the
    # RUNNER_WORKDIR its unit records. Jobs write anywhere in a work tree, so a
    # directory inside or holding a claim collides as surely as the claim itself.
    # Neither directory may overlap a stage directory, this unit's or another's,
    # where its jobs could rewrite the staged runner.sh, env file and unit.
    # This unit's stage directory, which install writes, must not overlap the
    # other unit's directories either, or staging would overwrite its live
    # runner files. Each of this unit's directories is reported once per unit.
    local other_unit other_dir other_stage other_work claimed mine hint
    local -a claims
    for mine in "${RUNNER_DIR}" "${WORK_DIR}"; do
        if paths_overlap "${mine}" "${STAGE_DIR}"; then
            echo "  ✗ ${mine} overlaps this unit's stage directory ${STAGE_DIR}" >&2
            errors=$((errors + 1))
        fi
    done
    for other_unit in "${UNIT_DIR}/${UNIT_BASE}"*.service; do
        if [ ! -f "${other_unit}" ] || [ "${other_unit}" = "${INSTALLED_UNIT}" ]; then
            continue
        fi
        other_stage="$(unit_value WorkingDirectory "${other_unit}")"
        other_dir="$(unit_value ExecStart "${other_unit}" | awk '{print $4}')"
        other_work="$(unit_value Environment=RUNNER_WORKDIR "${other_unit}")"
        # A unit from before RUNNER_WORKDIR was recorded still uses the default.
        [ -n "${other_work}" ] || [ -z "${other_dir}" ] || other_work="${other_dir}/_work"
        claims=()
        [ -z "${other_dir}" ] || claims=("${other_dir}")
        [ -z "${other_work}" ] || claims+=("${other_work}")
        for mine in "${RUNNER_DIR}" "${WORK_DIR}" "${STAGE_DIR}"; do
            if [ "${mine}" = "${STAGE_DIR}" ]; then
                hint="this instance's stage directory is fixed; choose another --instance, or move ${other_unit##*/}'s directories"
            else
                hint="give this instance its own RUNNER_DIR and RUNNER_WORKDIR, or unset them for the defaults"
            fi
            if [ -n "${other_stage}" ] && paths_overlap "${mine}" "${other_stage}"; then
                echo "  ✗ ${mine} overlaps ${other_unit##*/}'s stage directory ${other_stage};" >&2
                echo "      ${hint}" >&2
                errors=$((errors + 1))
                continue
            fi
            for claimed in ${claims[@]+"${claims[@]}"}; do
                if paths_overlap "${mine}" "${claimed}"; then
                    echo "  ✗ ${mine} overlaps a directory ${other_unit##*/} uses (as ${claimed});" >&2
                    echo "      ${hint}" >&2
                    errors=$((errors + 1))
                    break
                fi
            done
        done
    done
    # systemd runs the service from STAGE_DIR, where an empty or relative
    # RUNNER_PATH entry would name a directory nobody screened.
    local entry
    local -a entries
    IFS=':' read -r -a entries <<< "${RUNNER_PATH}:"
    for entry in ${entries[@]+"${entries[@]}"}; do
        case "${entry}" in
            /*) ;;
            *)
                echo "  ✗ RUNNER_PATH entry '${entry}' must be a non-empty absolute directory" >&2
                errors=$((errors + 1))
                ;;
        esac
    done

    sudo -v

    # The tools, looked up the way the service will look them up: as the
    # runner account, with the service's PATH. Only looked up: nothing found
    # there runs until the screens below have passed it.
    local missing
    missing="$(sudo -u "${RUNNER_USER}" env -i HOME="${RUNNER_HOME}" PATH="${RUNNER_PATH}" /bin/bash -c '
        for c in "$@"; do command -v "$c" >/dev/null 2>&1 || printf "%s " "$c"; done' \
        _ "${REQUIRED_TOOLS[@]}" "${RUNNER_HELPERS[@]}" 2>/dev/null || true)"
    if [ -n "${missing}" ]; then
        echo "  ✗ not on ${RUNNER_USER}'s service PATH: ${missing}" >&2
        echo "      Install with: sudo apt-get install openjdk-${EXPECTED_JDK_MAJOR}-jdk-headless maven jq curl git" >&2
        echo "      or set RUNNER_PATH in ${ENV_FILE} to where they are." >&2
        errors=$((errors + 1))
    fi
    local screened_errors="${errors}"

    # A PATH directory another account can write lets it shadow java or mvn.
    # An entry may be a link (Ubuntu's /bin): it is judged by its target, and
    # the directory it resolves to is walked too.
    local dir real
    local -a dirs
    IFS=':' read -r -a dirs <<< "${RUNNER_PATH}"
    for dir in ${dirs[@]+"${dirs[@]}"}; do
        bad="$(untrusted_ancestor "${RUNNER_USER}" "${dir}" sudo untrusted_target)"
        if [ -z "${bad}" ]; then
            real="$(sudo /bin/sh -c 'cd -P "$1" 2>/dev/null && pwd -P' _ "${dir}" || true)"
            [ -z "${real}" ] || bad="$(untrusted_ancestor "${RUNNER_USER}" "${real}" sudo)"
        fi
        if [ -n "${bad}" ]; then
            echo "  ✗ ${bad}, on RUNNER_PATH, can be written by an account other than root and ${RUNNER_USER}" >&2
            errors=$((errors + 1))
        fi
    done

    # runner.sh runs the java under a JAVA_HOME the env file sets. It must be a
    # plain absolute path, counted with the screens, so a relative one never
    # reaches the version check below unscreened.
    case "${ENV_JAVA_HOME}" in
        "") ;;
        /*[!A-Za-z0-9/._+-]*|[!/]*)
            echo "  ✗ JAVA_HOME '${ENV_JAVA_HOME}' must be an absolute path of letters, digits and / . _ + -" >&2
            errors=$((errors + 1))
            ;;
    esac

    # A trusted directory can still hold a program another account can
    # rewrite, or a link to one elsewhere, so each tool the service will run
    # is screened too: the file and every link on the way to it. The paths come
    # back one per line, so one holding a newline comes back as "!NAME" and is
    # refused rather than split into records that were never the path found.
    local programs program
    programs="$(sudo -u "${RUNNER_USER}" env -i HOME="${RUNNER_HOME}" PATH="${RUNNER_PATH}" /bin/bash -c '
        nl="
"
        for c in "$@"; do
            p="$(command -v "$c" 2>/dev/null && echo .)" || continue
            p="${p%.}" && p="${p%"$nl"}"
            case "$p" in *"$nl"*) printf "!%s\n" "$c" ;; *) printf "%s\n" "$p" ;; esac
        done' \
        _ "${REQUIRED_TOOLS[@]}" "${RUNNER_HELPERS[@]}" || true)"
    # runner.sh runs the java under a JAVA_HOME the env file sets, and Maven
    # builds every job with it, so that java is screened like the rest.
    [ -z "${ENV_JAVA_HOME}" ] || programs="${programs}
${ENV_JAVA_HOME}/bin/java"
    while IFS= read -r program; do
        case "${program}" in
            /*) ;;
            !*)
                echo "  ✗ the path to ${program#!} on ${RUNNER_USER}'s service PATH holds a newline, so it cannot be screened" >&2
                errors=$((errors + 1))
                continue
                ;;
            *) continue ;;
        esac
        bad="$(untrusted_program "${RUNNER_USER}" "${program}" sudo)"
        if [ -n "${bad}" ]; then
            echo "  ✗ ${bad}, on the way to ${program}, can be changed by an account other than root and" >&2
            echo "      ${RUNNER_USER}, or its links cannot be followed; the service would run it as ${RUNNER_USER}." >&2
            errors=$((errors + 1))
        fi
    done <<EOF
${programs}
EOF

    # Running java is the first time this install executes anything from
    # RUNNER_PATH, so it waits until every tool was found and every directory
    # and program on the way to them passed the screens above.
    if [ "${errors}" -eq "${screened_errors}" ] && [ -z "${missing}" ]; then
        local version_output version_line
        version_output="$(sudo -u "${RUNNER_USER}" env -i HOME="${RUNNER_HOME}" PATH="${RUNNER_PATH}" /bin/bash -c \
            'java -version 2>&1' 2>/dev/null || true)"
        version_line="$(jdk_version_line "${version_output}")"
        if [ "$(jdk_major "${version_output}")" = "${EXPECTED_JDK_MAJOR}" ]; then
            echo "  ✓ ${REQUIRED_TOOLS[*]} found for ${RUNNER_USER} (JDK ${EXPECTED_JDK_MAJOR})"
        else
            echo "  ✗ ${RUNNER_USER}'s service PATH needs JDK ${EXPECTED_JDK_MAJOR} exactly (java -version said: ${version_line})" >&2
            errors=$((errors + 1))
        fi
        if [ -n "${ENV_JAVA_HOME}" ]; then
            version_output="$(sudo -u "${RUNNER_USER}" env -i HOME="${RUNNER_HOME}" PATH="${RUNNER_PATH}" /bin/bash -c \
                '"$1/bin/java" -version 2>&1' _ "${ENV_JAVA_HOME}" 2>/dev/null || true)"
            version_line="$(jdk_version_line "${version_output}")"
            if [ "$(jdk_major "${version_output}")" != "${EXPECTED_JDK_MAJOR}" ]; then
                echo "  ✗ JAVA_HOME ${ENV_JAVA_HOME} must be a JDK ${EXPECTED_JDK_MAJOR}, which runner.sh demands" >&2
                echo "      (its java -version said: ${version_line}); remove JAVA_HOME from ${ENV_FILE} or fix it." >&2
                errors=$((errors + 1))
            fi
        fi
    fi

    # register-unit.sh accepts a unit only when nobody but root and its owner
    # can change it or any directory above it; the stage and runner
    # directories are held to the same standard, since the service runs what
    # they hold, and so is the work directory every job checks out and runs in.
    # Each is made with mkdir -p, which fails on an existing non-directory.
    for dir in "${STAGE_DIR}" "${RUNNER_DIR}" "${WORK_DIR}"; do
        bad="$(untrusted_ancestor "${RUNNER_USER}" "${dir}" sudo)"
        if [ -n "${bad}" ]; then
            echo "  ✗ ${bad}, on the path to ${dir}, can be changed by an account other than root and ${RUNNER_USER}" >&2
            echo "      (a symlink, a group or world write bit, another owner, or an ACL)." >&2
            errors=$((errors + 1))
        elif sudo test -e "${dir}" && ! sudo test -d "${dir}"; then
            echo "  ✗ ${dir} exists but is not a directory; remove or relocate it" >&2
            errors=$((errors + 1))
        fi
    done
    if sudo test -d "${RUNNER_DIR}"; then
        local foreign
        foreign="$(sudo find "${RUNNER_DIR}" ! -user "${RUNNER_USER}" -print -quit 2>/dev/null || true)"
        if [ -n "${foreign}" ]; then
            echo "  ✗ ${RUNNER_DIR} holds files not owned by ${RUNNER_USER} (first: ${foreign})" >&2
            echo "      Fix: sudo chown -R ${RUNNER_USER} ${RUNNER_DIR}" >&2
            errors=$((errors + 1))
        fi
        local writable
        writable="$(writable_in_tree "${RUNNER_DIR}" "${WORK_DIR}" sudo)"
        if [ -n "${writable}" ]; then
            echo "  ✗ ${RUNNER_DIR} holds a file another account can write, by mode or ACL (first: ${writable})" >&2
            echo "      Fix: sudo chmod -R go-w ${RUNNER_DIR} && sudo setfacl -R -b ${RUNNER_DIR}" >&2
            errors=$((errors + 1))
        fi
        local link_bad
        link_bad="$(untrusted_link_in_tree "${RUNNER_USER}" "${RUNNER_DIR}" "${WORK_DIR}" sudo)"
        if [ -n "${link_bad}" ]; then
            echo "  ✗ ${RUNNER_DIR} holds a link that leads through ${link_bad}, which an account other than" >&2
            echo "      root and ${RUNNER_USER} can change, or the link cannot be followed; the service would run it." >&2
            errors=$((errors + 1))
        fi
    fi

    # Root runs register-unit.sh, and the runner runs the staged scripts with
    # the token beside them, so none may be changeable by a third account.
    local source
    for source in "${REGISTER_SCRIPT}" "${RUNNER_SCRIPT}" "${WATCHER_SCRIPT}" "${TEMPLATE}"; do
        if [ ! -f "${source}" ]; then
            echo "  ✗ ${source} is missing; is this a complete checkout?" >&2
            errors=$((errors + 1))
            continue
        fi
        bad="$(untrusted_ancestor "${admin_user}" "${source}")"
        if [ -n "${bad}" ]; then
            echo "  ✗ ${bad}, on the path to ${source}, can be changed by an account other than you (${admin_user}) and root." >&2
            errors=$((errors + 1))
        fi
    done

    if [ "${errors}" -gt 0 ]; then
        echo "" >&2
        if [ "${wrote_env}" = true ]; then
            echo "Only ${ENV_FILE} (mode 600) was written, so the next run need not ask for the" >&2
            echo "  token again; delete it to discard the token. Fix the ${errors} problem(s) above and run this again." >&2
        else
            echo "Nothing was changed. Fix the ${errors} problem(s) above and run this again." >&2
        fi
        exit 1
    fi

    echo ""
    echo "Installing ${UNIT_NAME}"

    # Everything under STAGE_DIR is written as the runner, never through sudo,
    # so a link the runner planted there can only redirect a write to a place
    # the runner could already write.
    sudo -u "${RUNNER_USER}" /bin/sh -c 'PATH=/usr/bin:/bin && export PATH && umask 022 && mkdir -p "$1/bin" && chmod 755 "$1" "$1/bin"' _ "${STAGE_DIR}"
    stage_file "${STAGE_DIR}/bin/runner.sh" 755 < "${RUNNER_SCRIPT}"
    stage_file "${STAGE_DIR}/bin/cpu-watcher.sh" 755 < "${WATCHER_SCRIPT}"
    stage_file "${STAGE_DIR}/runner.env" 600 < "${ENV_FILE}"
    sed -e "s|@UNIT_NAME@|${UNIT_NAME}|g" \
        -e "s|@RUNNER_USER@|${RUNNER_USER}|g" \
        -e "s|@RUNNER_GROUP@|${RUNNER_GROUP}|g" \
        -e "s|@RUNNER_HOME@|${RUNNER_HOME}|g" \
        -e "s|@RUNNER_PATH@|${RUNNER_PATH}|g" \
        -e "s|@RUNNER_DIR@|${RUNNER_DIR}|g" \
        -e "s|@WORK_DIR@|${WORK_DIR}|g" \
        -e "s|@STAGE_DIR@|${STAGE_DIR}|g" \
        "${TEMPLATE}" | stage_file "${STAGE_DIR}/${UNIT_NAME}.service" 644

    sudo "${REGISTER_SCRIPT}" "${UNIT_NAME}" "${STAGE_DIR}/${UNIT_NAME}.service"
    wait_online
    runner_role_publish_instance "${INSTANCE}" linux "${ENV_GITHUB_OWNER}/${ENV_GITHUB_REPO}" \
        "${ENV_GITHUB_PAT}" "${RUNNER_USER}" || exit 1

    echo ""
    echo "Done. Check on it with: tools/bin/fleet linux status${INSTANCE:+ --instance ${INSTANCE}}"
}

# Writes stdin to DEST with MODE, as the runner account. The content goes to
# a temporary file beside DEST that is then renamed over it, so a runner.sh
# the running service is still reading keeps its old, complete copy until
# register-unit.sh stops the service. The child shell sets its own PATH to the
# system directories before running anything: stdin can be runner.env, which
# holds the token, and a cat found on an inherited PATH would receive it.
# That PATH is the first two directories of the script's own, so /bin/sh and
# the cat, chmod, mv and rm it finds there are the ones require_system_tools
# recorded and screen_system_tools screened before install began.
stage_file() {
    sudo -u "${RUNNER_USER}" /bin/sh -c '
        PATH=/usr/bin:/bin
        export PATH
        umask 077
        tmp="$1.staging.$$"
        if cat > "${tmp}" && chmod "$2" "${tmp}" && mv -f "${tmp}" "$1"; then
            exit 0
        fi
        rm -f "${tmp}"
        exit 1' _ "$1" "$2"
}

# ---------- start / stop / uninstall ----------

cmd_start() {
    load_installed
    sudo systemctl enable --now "${UNIT_NAME}.service"
    echo "Started ${UNIT_NAME}."
}

cmd_stop() {
    load_installed
    if runner_busy; then
        if [ "${IF_IDLE}" = true ]; then
            echo "Not stopping: ${UNIT_NAME} is running a job."
            return 1
        fi
        echo "NOTE: ${UNIT_NAME} is running a job; it will be cancelled. Runners are"
        echo "  ephemeral, so stopping once it finishes costs nothing:"
        echo "    tools/bin/fleet linux stop${INSTANCE:+ --instance ${INSTANCE}} --if-idle"
    fi
    # systemd sends runner.sh SIGTERM; its trap stops the runner agent and
    # deregisters it from GitHub before it exits.
    echo "Stopping ${UNIT_NAME} (deregistering from GitHub)..."
    sudo systemctl disable --now "${UNIT_NAME}.service"
    echo "Stopped. It stays stopped across reboots until: tools/bin/fleet linux start${INSTANCE:+ --instance ${INSTANCE}}"
}

cmd_uninstall() {
    cmd_stop
    sudo rm -f "${INSTALLED_UNIT}"
    sudo systemctl daemon-reload
    echo "Removed ${INSTALLED_UNIT}. Left in place: ${STAGE_DIR} and ${RUNNER_DIR}."
}

# ---------- status / logs ----------

cmd_status() {
    load_installed
    echo "Runner ${UNIT_NAME} (runs as ${RUNNER_USER})"
    echo "  systemd:  $(systemctl show -p ActiveState --value "${UNIT_NAME}.service"), $(systemctl is-enabled "${UNIT_NAME}.service" 2>/dev/null || true)"
    if runner_busy; then
        echo "  activity: running a job"
    fi
    if [ -r "${ENV_FILE}" ] && [ -z "$(exposed_secret "$(id -un)" "${ENV_FILE}")" ]; then
        read_env "${ENV_FILE}"
        resolve_api_base
        ENV_RUNNER_NAME="${ENV_RUNNER_NAME:-$(hostname)-linux}"
        local status
        if status="$(github_status)"; then
            echo "  GitHub:   ${ENV_RUNNER_NAME}: ${status:-not registered}"
        else
            echo "  GitHub:   not checked; the curl or jq on your PATH is not trusted (see above)"
        fi
    else
        echo "  GitHub:   not checked; ${ENV_FILE} is missing, unreadable, or readable by another account"
    fi
    echo "  log:      tools/bin/fleet linux logs${INSTANCE:+ --instance ${INSTANCE}}"
}

cmd_logs() {
    load_installed
    if [ "${FOLLOW}" = true ]; then
        exec sudo journalctl -u "${UNIT_NAME}.service" -n 50 -f
    fi
    sudo journalctl -u "${UNIT_NAME}.service" -n 50 --no-pager
}

# ---------- Dispatch ----------

# Before any command runs sudo or a systemd tool. Only the screen's own checks
# have run a program before this point.
screen_system_tools

case "${COMMAND}" in
    install|up) cmd_install ;;
    uninstall)  cmd_uninstall ;;
    start)      cmd_start ;;
    stop|down)  cmd_stop ;;
    restart)    load_installed; sudo systemctl restart "${UNIT_NAME}.service"; echo "Restarted ${UNIT_NAME}." ;;
    status)     cmd_status ;;
    logs)       cmd_logs ;;
    repository) cmd_repository ;;
    *) echo "Unknown command: ${COMMAND}" >&2; echo >&2; usage >&2; exit 2 ;;
esac
