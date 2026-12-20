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
# the generic one for a job any agent host may run (the post-deploy canary),
# the per-server one for the deploy leg that must reach this machine. Once the
# runner is online the install lists the server in its own repository
# variable, FLOWTREE_AGENT_HOST_<SERVER> (runner_role_publish_instance), which is how the
# deploy workflow learns of the host.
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
        echo "  It needs the repo scope (classic), or Administration and Variables read/write on ${repository} (fine-grained)." >&2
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

# Echoes the name of the repository variable that lists SERVER for deploys:
# FLOWTREE_AGENT_HOST_ and the server upper-cased, '-' becoming '_'. The
# server grammar has no '_', so no two servers share a variable. The tr that
# upper-cases it is screened by runner_role_program first, since the name
# decides which variable the token writes; one that fails the screen is
# reported on stderr and the status is 1, so no name is echoed.
runner_role_host_variable() {
    local server="${1//-/_}" tr_cmd upper
    tr_cmd="$(runner_role_program tr "to name this host's deploy variable")" || return 1
    upper="$(printf '%s' "${server}" | LC_ALL=C "${tr_cmd}" '[:lower:]' '[:upper:]')" || return 1
    printf 'FLOWTREE_AGENT_HOST_%s\n' "${upper}"
}

# Lists SERVER for the Deploy Controller Stack workflow, which deploys the
# FlowTree host Server to every agent host, by writing REPOSITORY's variable
# runner_role_host_variable names for it: the JSON object {"server", "os",
# "account"}. The workflow gathers every such variable into its deploy-agent
# matrix. OS_LABEL (macos, linux) picks the installer and ACCOUNT is the
# account the deploy-agent runner runs as, which the deploy checks before
# installing; re-running an install that changed the account replaces the
# entry. PAT is the runner role's token; it goes to curl through a config file
# on stdin, as everywhere in this file. Fails (status 1, the reason on stderr)
# when GitHub refuses the token, when the entry would not be one the deploy
# accepts (server in the fleet scripts' --instance grammar, account a plain
# name other than root, os macos or linux: each becomes a runner label and a
# deploy check), or when the variable already holds something other than an
# entry for SERVER, which is left for an administrator to fix or delete.
#
# Each host writes only its own variable. GitHub offers no conditional write
# of a variable, so hosts sharing one list could each read it and write it
# back without the other's entry; with a variable per host, installs of
# different hosts never write the same one. A write is still followed, after
# a settle delay with jitter (RUNNER_ROLE_HOSTS_SETTLE seconds when set), by a
# fresh read, and repeated until that read holds this entry, which covers two
# installs of the same host at once: a POST answered 409 (the variable
# created meanwhile) is retried the same way. When the entry still is not
# there after RUNNER_ROLE_HOSTS_ATTEMPTS writes, each confirmed by the read
# that follows it (the last by a read that writes nothing), the install fails
# rather than leave the host silently out of every deploy.
runner_role_publish_host() {
    local repository="$1" pat="$2" server="$3" os_label="$4" account="$5"
    local curl jq sleep api name attempt attempts written=0 read_only=false
    curl="$(runner_role_program curl "to list this host for deploys")" || return 1
    jq="$(runner_role_program jq "to list this host for deploys")" || return 1
    sleep="$(runner_role_program sleep "to list this host for deploys")" || return 1
    api="https://api.github.com/repos/${repository}/actions/variables"
    name="$(runner_role_host_variable "${server}")" || return 1
    attempts="${RUNNER_ROLE_HOSTS_ATTEMPTS:-5}"
    for (( attempt = 1; ; attempt++ )); do
        if [ "${attempt}" -gt "${attempts}" ]; then
            read_only=true
        fi
        runner_role_update_hosts || return 1
        if [ "${written}" = listed ]; then
            return 0
        fi
        if [ "${read_only}" = true ]; then
            break
        fi
        "${sleep}" "${RUNNER_ROLE_HOSTS_SETTLE:-$(( 2 + RANDOM % 4 ))}"
    done
    if [ "${written}" = 0 ]; then
        echo "ERROR: ${server} could not be written to ${repository}'s ${name}: each of ${attempts}" >&2
        echo "  attempt(s) to create the variable lost to another install creating it first. The runner itself" >&2
    else
        echo "ERROR: ${server} was written to ${repository}'s ${name} ${written} time(s), and each" >&2
        echo "  time another install replaced the variable before it could be read back. The runner itself" >&2
    fi
    echo "  is installed and online; run this install again once the other installs have finished." >&2
    return 1
}

# One read-and-update of this host's variable for runner_role_publish_host,
# whose locals it uses. Sets written to "listed" when the read already holds
# the entry wanted, and otherwise writes it and counts the write in written.
# With read_only true it only reads: the confirmation of the last write,
# which writes nothing more. A 409 on POST, the variable created by another
# install since the read, writes nothing and is left for the next attempt.
# Fails (status 1, the reason on stderr) on a refused read or write, an entry
# the deploy would refuse, or a variable that is not an entry for SERVER.
runner_role_update_hosts() {
    local response status current entry method url body
    local host='if type == "object" and (keys | sort) == ["account", "os", "server"]
            and (.server | type == "string" and test("^[a-z0-9][a-z0-9-]*$"))
            and (.account | type == "string" and test("^[a-z_][a-z0-9._-]*$") and . != "root")
            and (.os == "macos" or .os == "linux") then . else error("not a host") end'
    if ! entry="$("${jq}" -cnS --arg s "${server}" --arg o "${os_label}" --arg a "${account}" \
            "{server: \$s, os: \$o, account: \$a} | ${host}" 2>/dev/null)"; then
        echo "ERROR: ${server} (${os_label}, ${account}) is not an agent host the deploy accepts: the server" >&2
        echo "  must be lower-case letters, digits and '-', the os macos or linux, and the account a plain" >&2
        echo "  name other than root." >&2
        return 1
    fi
    response="$(printf 'header = "Authorization: token %s"\n' "${pat}" \
        | "${curl}" -sS --config - -w '\n%{http_code}' \
            -H "Accept: application/vnd.github+json" "${api}/${name}" 2>/dev/null || true)"
    status="${response##*$'\n'}"
    case "${status}" in
        200)
            current="$(printf '%s' "${response%$'\n'*}" | "${jq}" -r '.value')" || current=""
            if ! current="$(printf '%s' "${current}" | "${jq}" -cS --arg s "${server}" \
                    "${host} | if .server == \$s then . else error(\"another server\") end" 2>/dev/null)" \
                    || [ -z "${current}" ]; then
                echo "ERROR: ${repository}'s ${name} variable is not an agent host entry for ${server}," >&2
                echo "  {\"server\": \"${server}\", \"os\": macos or linux, \"account\"}." >&2
                echo "  Fix or delete it (Settings -> Secrets and variables -> Actions -> Variables), then run this again." >&2
                return 1
            fi
            method=PATCH
            url="${api}/${name}"
            ;;
        404)
            current=""
            method=POST
            url="${api}"
            ;;
        *)
            runner_role_hosts_refused "${repository}" "${name}" "${status}"
            return 1
            ;;
    esac
    if [ "${current}" = "${entry}" ]; then
        if [ "${written}" = 0 ]; then
            echo "  ✓ ${server} is listed for deploys (${name})"
        else
            echo "  ✓ ${server} added for deploys (${name}); every deploy now installs the host Server here"
        fi
        written=listed
        return 0
    fi
    if [ "${read_only}" = true ]; then
        return 0
    fi
    # shellcheck disable=SC2016
    body="$("${jq}" -cn --arg n "${name}" --arg v "${entry}" '{name: $n, value: $v}')"
    status="$(printf 'header = "Authorization: token %s"\n' "${pat}" \
        | "${curl}" -sS -o /dev/null -w '%{http_code}' --config - -X "${method}" \
            -H "Accept: application/vnd.github+json" -d "${body}" "${url}" 2>/dev/null || true)"
    case "${status}" in
        201|204)
            written=$(( written + 1 ))
            ;;
        409)
            if [ "${method}" != POST ]; then
                runner_role_hosts_refused "${repository}" "${name}" "${status}"
                return 1
            fi
            ;;
        *)
            runner_role_hosts_refused "${repository}" "${name}" "${status}"
            return 1
            ;;
    esac
}

# Explains a refused read or write of REPOSITORY's variable NAME with HTTP STATUS.
runner_role_hosts_refused() {
    echo "ERROR: GitHub refused to update ${1}'s ${2} variable (HTTP ${3:-no response})." >&2
    echo "  The token needs the repo scope (classic), or Variables read/write on ${1} (fine-grained)," >&2
    echo "  besides the runner permission. The runner itself is installed and online; until this host" >&2
    echo "  is listed there, deploys do not reach it. Grant the permission and run this install again." >&2
}

# After a runner INSTANCE is installed and online: when it is a deploy-agent
# role, lists its server for deploys (runner_role_publish_host),
# so the next deploy installs the host Server there with no edit to the
# workflow. Any other instance deploys nothing and is left out (status 0).
# OS_LABEL, REPOSITORY, PAT and ACCOUNT are as for runner_role_publish_host.
runner_role_publish_instance() {
    local instance="$1" os_label="$2" repository="$3" pat="$4" account="$5" server
    runner_role_instance "${instance}" || return 0
    server="$(runner_role_server "${instance}")" || return 1
    runner_role_publish_host "${repository}" "${pat}" "${server}" "${os_label}" "${account}"
}
