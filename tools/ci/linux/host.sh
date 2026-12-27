#!/bin/bash
set -euo pipefail

# ─── Make this Linux machine a FlowTree agent host, in one command ───
#
#   tools/bin/fleet linux host [options]
#
# Run it once per machine, as an administrator (an account with sudo, not
# root), from a checkout that account owns. When it finishes, the machine
# runs a FlowTree host Server that is connected to the controller, and every
# later deploy of the Deploy Controller Stack workflow reinstalls it there
# with no further step on the machine. It:
#
#   1. Creates the service account (default: flowtree) when it does not exist.
#   2. Installs what the account needs: JDK 17, jq, Maven (from Apache when
#      the distribution's is older than 3.9, which jobs need) and the claude
#      CLI (from npm, under the account's home), and puts the account in the
#      docker group when the machine has docker Nodes. For podman Nodes it
#      installs podman and prepares the account to run rootless containers
#      under enforced limits (see prepare_podman); no group is needed.
#   3. Gives the account GitHub access over SSH, which jobs clone and push
#      with: records GitHub's host keys (read from its API over HTTPS) and,
#      when GitHub does not accept the account's key, generates one if there
#      is none, prints it to be added to GitHub and waits until it is.
#      Container Nodes get a copy of the same key (step 4), owned by the
#      account their image runs as, through SSH_KEY_DIR.
#   4. Detects the machine (CPUs, memory, NVIDIA GPU, Docker), proposes how
#      many Nodes to run and writes the account's nodes.properties and
#      agent.env from the answers. GPU Nodes need no configuration: the host
#      Server labels a Node that runs on a GPU machine itself (gpu=cuda).
#   5. Installs the account's deploy-agent runner (tools/ci/linux/fleet.sh
#      install --instance deploy-agent-<server>), which registers it with
#      GitHub and lists the machine for deploys in its own repository
#      variable, FLOWTREE_AGENT_HOST_<SERVER>; every deploy installs to each
#      host so listed.
#   6. Builds and installs the host Server as the account from a clone of the
#      repository, registers its systemd unit (the step that needs root), and
#      waits until it is connected to the controller.
#
# It asks only for what it cannot find out or should not assume: this host's
# name (proposing the short hostname), the controller's address, the number of
# Nodes (with a proposal), the Claude token and the GitHub token, and waits
# for the account's SSH key to be added to GitHub when it is not already.
# Each can be given up front instead, and --yes accepts every proposal, so a
# machine can be added unattended (a key GitHub does not accept is then
# printed with a warning, and the rest of the setup goes on).
#
# Re-running it is safe. Files it wrote before are kept (--reconfigure writes
# them again), the runner install is repeated (which is how it is updated),
# and a host Server that is already running is left to the deploy workflow,
# which drains the controller before it restarts one.
#
# Options:
#   --user NAME            the service account (default: flowtree)
#   --server NAME          this host's name in deploys and runner labels
#                          (asked otherwise, proposing this checkout's one
#                          deploy-agent runner or the short host name)
#   --controller HOST[:PORT]
#                          the controller's address as this machine reaches
#                          it (default: FLOWTREE_ROOT_HOST, else asked); the
#                          port defaults to 7766
#   --host-nodes N         Nodes that run jobs on the host itself, with its GPU
#   --container-nodes N    Nodes that run each job in a container
#   --container-engine E   what runs those containers: docker (the default,
#                          which must be installed already) or podman
#   --token-file FILE      read the Claude token from FILE instead of asking
#                          (or set CLAUDE_CODE_OAUTH_TOKEN)
#   --git-email ADDRESS    the email of the commits the agent makes
#   --ref BRANCH           the branch the first install builds (default:
#                          master; deploys always install master). Given
#                          explicitly, it is installed even over a running
#                          host Server, which is restarted onto it
#   --reconfigure          write agent.env and nodes.properties again
#   --yes                  accept every proposal without asking
#
# The GitHub token for the runner is asked for by the runner install, or
# taken from GITHUB_PAT; see tools/ci/linux/README.md.

PATH="/usr/bin:/bin:/usr/sbin:/sbin"
export PATH

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
CHECKOUT="$(cd "${SCRIPT_DIR}/../../.." && pwd)"
REGISTER_SCRIPT="${CHECKOUT}/flowtree/runtime/agent/linux/register-unit.sh"
MAVEN_DOCKERFILE="${CHECKOUT}/tools/ci/docker/Dockerfile"
AGENT_UNIT="almostrealism-flowtree-agent"
EXPECTED_JDK_MAJOR=17
# Each container Node's share of the machine, as written to nodes.properties.
CONTAINER_CPUS=4
CONTAINER_MEMORY_GB=8
# What the host keeps for its host Nodes, the Server and the OS.
RESERVED_CPUS=4
RESERVED_MEMORY_GB=16

usage() { sed -n '4,/^$/p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }

SERVICE_USER="flowtree"
SERVER=""
CONTROLLER="${FLOWTREE_ROOT_HOST:-}"
HOST_NODES=""
CONTAINER_NODES=""
CONTAINER_ENGINE="docker"
TOKEN_FILE=""
GIT_EMAIL=""
REF="master"
REF_GIVEN=false
RECONFIGURE=false
ASSUME_YES=false
while [ "$#" -gt 0 ]; do
    case "$1" in
        --user|--server|--controller|--host-nodes|--container-nodes|--container-engine|--token-file|--git-email|--ref)
            if [ "$#" -lt 2 ]; then
                echo "ERROR: $1 needs a value." >&2
                exit 2
            fi
            case "$1" in
                --user) SERVICE_USER="$2" ;;
                --server) SERVER="$2" ;;
                --controller) CONTROLLER="$2" ;;
                --host-nodes) HOST_NODES="$2" ;;
                --container-nodes) CONTAINER_NODES="$2" ;;
                --container-engine) CONTAINER_ENGINE="$2" ;;
                --token-file) TOKEN_FILE="$2" ;;
                --git-email) GIT_EMAIL="$2" ;;
                --ref) REF="$2"; REF_GIVEN=true ;;
            esac
            shift
            ;;
        --reconfigure) RECONFIGURE=true ;;
        --yes|-y) ASSUME_YES=true ;;
        -h|--help|help) usage; exit 0 ;;
        *)
            echo "ERROR: unknown argument '$1'." >&2
            echo "  See: tools/bin/fleet linux host --help" >&2
            exit 2
            ;;
    esac
    shift
done
case "${CONTAINER_ENGINE}" in
    docker|podman) ;;
    *)
        echo "ERROR: --container-engine must be docker or podman (got '${CONTAINER_ENGINE}')." >&2
        exit 2
        ;;
esac

if [ "$(uname -s)" != "Linux" ]; then
    echo "ERROR: this sets up a Linux agent host; on macOS see tools/ci/macos/README.md." >&2
    exit 1
fi
if [ "$(id -u)" -eq 0 ]; then
    echo "ERROR: run this as an administrator, not as root; it calls sudo where it needs to." >&2
    exit 1
fi
for cmd in apt-get systemctl sudo getent useradd usermod nproc awk sed git curl sha512sum; do
    if ! command -v "${cmd}" >/dev/null 2>&1; then
        echo "ERROR: ${cmd} is not available; this setup supports Debian and Ubuntu hosts with systemd." >&2
        exit 1
    fi
done

# Echoes the first component of the absolute PATH, from / down, that an
# account other than root and the administrator running this could change: a
# symlink, a component owned by a third account, one that is group- or
# world-writable, or one that carries an ACL. A component that cannot be
# examined is reported, never passed. Nothing when only root and the
# administrator can change any of them. These are the checks register-unit.sh
# makes on its own path, made here before sudo runs it: a replaced script
# would not make them.
changeable_by_others() {
    local path="$1" me prefix="" component uid mode acl
    local -a parts
    me="$(id -u)"
    IFS='/' read -r -a parts <<< "${path#/}"
    for component in "" ${parts[@]+"${parts[@]}"}; do
        if [ -n "${component}" ]; then
            prefix="${prefix}/${component}"
        elif [ -n "${prefix}" ]; then
            continue
        fi
        if [ -L "${prefix:-/}" ]; then
            echo "${prefix:-/}"
            return 0
        fi
        uid="$(stat -c '%u' "${prefix:-/}" 2>/dev/null)" || { echo "${prefix:-/}"; return 0; }
        mode="$(stat -c '%a' "${prefix:-/}" 2>/dev/null)" || { echo "${prefix:-/}"; return 0; }
        # The mode string is all that is read from ls, and it holds no file name.
        # shellcheck disable=SC2012
        acl="$(ls -ld "${prefix:-/}" 2>/dev/null | cut -c11)"
        if { [ "${uid}" != 0 ] && [ "${uid}" != "${me}" ]; } \
                || [ $(( 8#${mode} & 8#022 )) -ne 0 ] || [ "${acl}" = "+" ]; then
            echo "${prefix:-/}"
            return 0
        fi
    done
}

# Root runs REGISTER_SCRIPT, MAVEN_DOCKERFILE chooses what root installs, and
# fleet.sh (with the files it loads) acts as root through you, so each is screened
# before the machine is changed at all.
for TRUSTED_FILE in "${REGISTER_SCRIPT}" "${MAVEN_DOCKERFILE}" "${SCRIPT_DIR}/fleet.sh" \
        "${CHECKOUT}/tools/ci/runner-role.sh" "${CHECKOUT}/tools/ci/macos/runner.sh"; do
    if [ ! -f "${TRUSTED_FILE}" ]; then
        echo "ERROR: ${TRUSTED_FILE} is missing; is this a complete checkout?" >&2
        exit 1
    fi
    UNTRUSTED="$(changeable_by_others "${TRUSTED_FILE}")"
    if [ -n "${UNTRUSTED}" ]; then
        echo "ERROR: ${UNTRUSTED}, on the path to ${TRUSTED_FILE}, can be changed by an account" >&2
        echo "  other than you and root, and this setup runs it with root's authority; run this from a checkout only you and root can write." >&2
        exit 1
    fi
done

case "${SERVICE_USER}" in
    ""|root|*[!a-z0-9_-]*|[!a-z_]*)
        echo "ERROR: --user '${SERVICE_USER}' must be a plain account name, and not root." >&2
        exit 1
        ;;
esac
case "${REF}" in
    ""|-*|*[!A-Za-z0-9._/-]*)
        echo "ERROR: --ref '${REF}' is not a branch name." >&2
        exit 1
        ;;
esac

# Exits unless COUNT is a whole number from 0 to 99.
require_count() {
    case "$1" in
        [0-9]|[0-9][0-9]) ;;
        *)
            echo "ERROR: a Node count must be a whole number from 0 to 99 (got '$1')." >&2
            exit 1
            ;;
    esac
}
[ -z "${HOST_NODES}" ] || require_count "${HOST_NODES}"
[ -z "${CONTAINER_NODES}" ] || require_count "${CONTAINER_NODES}"

# Whether there is a terminal to ask on.
have_tty() { { : < /dev/tty; } 2>/dev/null; }

# Asks QUESTION on the terminal and echoes the answer, or DEFAULT when the
# answer is empty, --yes was given, or there is no terminal.
ask() {
    local question="$1" default="$2" answer=""
    if [ "${ASSUME_YES}" = true ] || ! have_tty; then
        printf '%s\n' "${default}"
        return 0
    fi
    printf '%s [%s]: ' "${question}" "${default}" > /dev/tty
    IFS= read -r answer < /dev/tty || true
    printf '%s\n' "${answer:-${default}}"
}

# Whether NAME can be a server name: lower-case letters, digits and '-', not leading.
valid_server() {
    case "$1" in
        ""|*[!a-z0-9-]*|-*) return 1 ;;
    esac
}

# The name this host goes by in deploys, runner labels and the controller's
# node list. It outlives a later hostname change, so it is never taken
# silently: without --server it is proposed and confirmed. The proposal is the
# server of this checkout's one deploy-agent runner, when there is exactly
# one, so a re-run keeps the name the host already has; otherwise the short
# hostname.
if [ -z "${SERVER}" ]; then
    PROPOSED_SERVER="$(hostname -s | tr '[:upper:]' '[:lower:]')"
    EXISTING_ROLES=("${SCRIPT_DIR}"/deploy-agent-*.env)
    if [ "${#EXISTING_ROLES[@]}" -eq 1 ] && [ -f "${EXISTING_ROLES[0]}" ]; then
        PROPOSED_SERVER="$(basename "${EXISTING_ROLES[0]}" .env)"
        PROPOSED_SERVER="${PROPOSED_SERVER#deploy-agent-}"
    fi
    while :; do
        SERVER="$(ask "This host's name in deploys and on the controller" "${PROPOSED_SERVER}")"
        valid_server "${SERVER}" && break
        echo "  '${SERVER}' may use only lower-case letters, digits and '-', not leading." >&2
        if [ "${ASSUME_YES}" = true ] || ! have_tty; then
            echo "ERROR: no usable server name; pass --server." >&2
            exit 1
        fi
    done
elif ! valid_server "${SERVER}"; then
    echo "ERROR: --server '${SERVER}' may use only lower-case letters, digits and '-', not leading." >&2
    exit 1
fi

# Runs a command as the service account, from its home, with a clean
# environment and the PATH its service will have. The command must not start
# in the administrator's directory: the account cannot enter a 750 home, and
# Maven's launcher then loops forever looking for its base directory.
as_service() {
    sudo -u "${SERVICE_USER}" -H env -i -C "${SERVICE_HOME}" \
        HOME="${SERVICE_HOME}" USER="${SERVICE_USER}" LANG=C.UTF-8 \
        PATH="${SERVICE_HOME}/.local/bin:${SERVICE_HOME}/.npm-global/bin:/usr/local/bin:/usr/bin:/bin" \
        ${JAVA_HOME:+JAVA_HOME="${JAVA_HOME}"} \
        "$@"
}

# Writes stdin to FILE as the service account, owner-only, replacing it.
# The content goes to a file mktemp creates exclusively beside FILE, never
# to a fixed name, so a link a job planted next to FILE is not written
# through; the system tools are found on a PATH the account cannot change,
# and the temporary file is removed when the write fails.
write_as_service() {
    as_service /bin/sh -c 'PATH=/usr/bin:/bin; umask 077
        tmp="$(mktemp "$1.XXXXXXXX")" || exit 1
        if cat > "${tmp}" && mv -fT "${tmp}" "$1"; then exit 0; fi
        rm -f "${tmp}"; exit 1' _ "$1"
}

# The major and minor version of the Maven at PATH ("3 9"), or "0 0".
maven_version() {
    local version
    version="$("$1" -v 2>/dev/null | sed -n '1s/^Apache Maven \([0-9][0-9]*\)\.\([0-9][0-9]*\).*/\1 \2/p' || true)"
    printf '%s\n' "${version:-0 0}"
}

# The first installed JDK of the expected major, or nothing.
jdk_dir() {
    local dir
    for dir in /usr/lib/jvm/java-"${EXPECTED_JDK_MAJOR}"-openjdk-*; do
        if [ -x "${dir}/bin/java" ]; then
            printf '%s\n' "${dir}"
            return 0
        fi
    done
}

# The branch this checkout has checked out, read from .git/HEAD rather than by
# running git in it; nothing when HEAD is detached or not a plain file.
checkout_branch() {
    local head
    [ -f "${CHECKOUT}/.git/HEAD" ] || return 0
    head="$(head -n 1 "${CHECKOUT}/.git/HEAD")"
    case "${head}" in
        "ref: refs/heads/"*) printf '%s\n' "${head#ref: refs/heads/}" ;;
    esac
}

# The GitHub account the service account's SSH key authenticates as, or
# nothing when GitHub refuses it or cannot be reached. GitHub's host key must
# already be known: an unknown one fails here rather than being trusted.
github_account() {
    local out
    out="$(as_service ssh -o BatchMode=yes -o StrictHostKeyChecking=yes -o ConnectTimeout=20 \
        -T git@github.com 2>&1 || true)"
    sed -n "s/^Hi \([^!]*\)! You've successfully authenticated.*/\1/p" <<< "${out}" | head -n 1
}

# Adds each "github.com <key>" line on stdin that FILE lacks to FILE, as the
# service account; lines already there are left as they are. FILE is made
# owner-only even when an earlier run left it looser, and a link is refused.
trust_github_host_keys() {
    as_service /bin/sh -c 'PATH=/usr/bin:/bin; umask 077
        [ ! -L "$1" ] && touch "$1" && chmod 600 "$1" || exit 1
        while IFS= read -r line; do
            grep -qxF "${line}" "$1" || printf "%s\n" "${line}" >> "$1" || exit 1
        done' _ "$1"
}

# Reads a nodes.properties on stdin and echoes a nodes.<i>.labels.server=SERVER
# line for each Node <i> that has a kind but no server label, in index order.
# A key ends where java.util.Properties ends it (`=`, `:` or whitespace), so an
# operator's `nodes.0.labels.server: studio` is seen and never overridden.
missing_server_labels() {
    awk -v server="$1" '
        { line = $0; sub(/^[ \t]+/, "", line) }
        line ~ /^nodes\.[0-9]+\.kind([ \t]*[=:]|[ \t])/ { split(line, part, "."); node[part[2]] = 1 }
        line ~ /^nodes\.[0-9]+\.labels\.server([ \t]*[=:]|[ \t])/ { split(line, part, "."); labelled[part[2]] = 1 }
        END { for (i in node) if (!(i in labelled)) printf "%d nodes.%s.labels.server=%s\n", i, i, server }
    ' | sort -n | cut -d' ' -f2-
}

# Makes the service account's existing private key FILE owner-only before it
# is used, as the service account. Fails when FILE is a link, is not a plain
# file, or belongs to another account: a key someone else could have written
# would make jobs act as a GitHub identity the account never chose. Succeeds
# without change when there is no FILE yet.
secure_github_key() {
    as_service /bin/sh -c 'PATH=/usr/bin:/bin
        [ ! -L "$1" ] || exit 1
        [ -e "$1" ] || exit 0
        [ -f "$1" ] && [ -O "$1" ] && chmod 600 "$1"' _ "$1"
}

# The numeric user ID that IMAGE's containers run as, or nothing when IMAGE
# is not on this machine (it is never pulled) or is not a plain image name.
container_uid() {
    local uid
    case "$1" in
        ""|-*|*[!A-Za-z0-9._/:@-]*) return 0 ;;
    esac
    sudo docker image inspect "$1" >/dev/null 2>&1 || return 0
    uid="$(sudo docker run --rm --network none --entrypoint id "$1" -u 2>/dev/null || true)"
    case "${uid}" in
        ""|*[!0-9]*) return 0 ;;
    esac
    printf '%s\n' "${uid}"
}

# Writes stdin to FILE as root, owned by the numeric user ID OWNER (and the
# group of the same number) with MODE, replacing it. FILE's directory must be
# one only root can write: the temporary file is then changed and renamed
# where no other account can swap it for a link.
write_owned_by() {
    sudo /bin/sh -c 'PATH=/usr/bin:/bin; umask 077
        tmp="$(mktemp "$1.XXXXXXXX")" || exit 1
        if cat > "${tmp}" && chown "$2:$2" "${tmp}" && chmod "$3" "${tmp}" \
                && mv -fT "${tmp}" "$1"; then exit 0; fi
        rm -f "${tmp}"; exit 1' _ "$1" "$2" "$3"
}

# Whether the nodes.properties on stdin has a docker Node driven by ENGINE; one
# that names no engine is driven by docker.
has_engine_node() {
    awk -v engine="$1" '
        { line = $0; sub(/^[ \t]+/, "", line); value = line }
        line ~ /^nodes\.[0-9]+\.(kind|engine)([ \t]*[=:]|[ \t])/ {
            sub(/^[^ \t=:]+[ \t]*[=:]?[ \t]*/, "", value)
            sub(/[ \t]+$/, "", value)
            split(line, part, /[. \t=:]+/)
            if (part[3] == "kind") kind[part[2]] = tolower(value)
            else driven[part[2]] = tolower(value)
        }
        END {
            for (i in kind)
                if (kind[i] == "docker" && ((i in driven) ? driven[i] : "docker") == engine) found = 1
            exit !found
        }'
}

# Echoes the first subordinate ID above every range already given out in FILES,
# where a new range can start without overlapping another account's.
next_subordinate_id() {
    { cat "$@" 2>/dev/null || true; } \
        | awk -F: 'BEGIN { next_id = 100000 } $2 + $3 > next_id { next_id = $2 + $3 } END { print next_id }'
}

# Prepares the machine for the service account's rootless podman containers:
#   - podman, the setuid helpers that map its users, and crun, the one OCI
#     runtime that can keep the account's device groups;
#   - a range of subordinate user and group IDs, when the account has none;
#   - lingering, so its systemd manager (which owns its podman service and its
#     containers) runs from boot without a login;
#   - the cpu and memory controllers delegated to that manager. systemd leaves
#     some of them out by default, and the containers' limits are then refused.
prepare_podman() {
    local uid first dropin content
    if ! command -v podman >/dev/null 2>&1 || ! command -v newuidmap >/dev/null 2>&1 \
            || ! command -v crun >/dev/null 2>&1 || [ ! -e /usr/lib/systemd/user/dbus.socket ]; then
        echo "  Installing podman"
        sudo apt-get update -qq
        # With what it recommends: its network and storage helpers are among that.
        sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq podman crun uidmap dbus-user-session
    fi
    if ! grep -q "^${SERVICE_USER}:" /etc/subuid 2>/dev/null \
            || ! grep -q "^${SERVICE_USER}:" /etc/subgid 2>/dev/null; then
        first="$(next_subordinate_id /etc/subuid /etc/subgid)"
        echo "  Giving ${SERVICE_USER} the subordinate IDs ${first}-$((first + 65535))"
        sudo usermod --add-subuids "${first}-$((first + 65535))" \
            --add-subgids "${first}-$((first + 65535))" "${SERVICE_USER}"
    fi
    sudo loginctl enable-linger "${SERVICE_USER}"

    uid="$(id -u "${SERVICE_USER}")"
    dropin="/etc/systemd/system/user@${uid}.service.d/50-flowtree-delegate.conf"
    content="$(printf '[Service]\nDelegate=cpu cpuset io memory pids\n')"
    if [ "$(cat "${dropin}" 2>/dev/null || true)" != "${content}" ]; then
        echo "  Delegating the cpu and memory controllers to ${SERVICE_USER} (${dropin})"
        sudo install -d -o root -g root -m 755 "${dropin%/*}"
        printf '%s\n' "${content}" | sudo tee "${dropin}" >/dev/null
        sudo systemctl daemon-reload
        # Only a restarted manager has the new controllers; its services restart with it.
        sudo systemctl restart "user@${uid}.service"
    fi
    echo "  ✓ podman is ready for ${SERVICE_USER} ($(podman --version))"
}

# ── 1. Account ──────────────────────────────────────────────────────

echo "Setting up ${SERVER} as a FlowTree agent host (service account: ${SERVICE_USER})"
# The host Server is built from a fresh clone of --ref, never from this
# checkout, so a fix on the checkout's branch is not what gets installed.
CHECKOUT_BRANCH="$(checkout_branch)"
echo "  The host Server will be built from ${REF}, cloned fresh (not from this checkout)."
if [ -n "${CHECKOUT_BRANCH}" ] && [ "${CHECKOUT_BRANCH}" != "${REF}" ]; then
    echo "  WARNING: this checkout is on ${CHECKOUT_BRANCH}, but ${REF} is what will be installed." >&2
    echo "    To install ${CHECKOUT_BRANCH} instead, stop now (Ctrl-C) and add --ref ${CHECKOUT_BRANCH}." >&2
fi
sudo -v

if ! getent passwd "${SERVICE_USER}" >/dev/null; then
    echo "  Creating the ${SERVICE_USER} account"
    sudo useradd --create-home --user-group --shell /bin/bash "${SERVICE_USER}"
fi
SERVICE_HOME="$(getent passwd "${SERVICE_USER}" | cut -d: -f6)"
AGENT_HOME="${SERVICE_HOME}/flowtree-agent"
JAVA_HOME=""
as_service /bin/sh -c 'umask 022 && mkdir -p "$1"' _ "${AGENT_HOME}"

# ── 2. Tools ────────────────────────────────────────────────────────

PACKAGES=()
[ -n "$(jdk_dir)" ] || PACKAGES+=("openjdk-${EXPECTED_JDK_MAJOR}-jdk-headless")
for tool in jq:jq ss:iproute2 ps:procps ssh:openssh-client; do
    command -v "${tool%%:*}" >/dev/null 2>&1 || PACKAGES+=("${tool#*:}")
done
NEED_CLAUDE=false
if ! as_service /bin/sh -c 'command -v claude' >/dev/null; then
    NEED_CLAUDE=true
    command -v npm >/dev/null 2>&1 || PACKAGES+=(nodejs npm)
fi
if [ "${#PACKAGES[@]}" -gt 0 ]; then
    echo "  Installing ${PACKAGES[*]}"
    sudo apt-get update -qq
    sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends "${PACKAGES[@]}"
fi
JAVA_HOME="$(jdk_dir)"
if [ -z "${JAVA_HOME}" ]; then
    echo "ERROR: no JDK ${EXPECTED_JDK_MAJOR} under /usr/lib/jvm after installing it." >&2
    exit 1
fi
echo "  ✓ JDK ${EXPECTED_JDK_MAJOR} at ${JAVA_HOME}"

# Maven: the version the CI image builds with, from Apache, unless a 3.9 or
# later Maven is already where the service account's PATH finds it first.
MVN_FOUND="$(as_service /bin/sh -c 'command -v mvn' || true)"
MVN_MAJOR=0
MVN_MINOR=0
[ -z "${MVN_FOUND}" ] || read -r MVN_MAJOR MVN_MINOR <<< "$(maven_version "${MVN_FOUND}")"
if [ "${MVN_MAJOR}" -lt 3 ] || { [ "${MVN_MAJOR}" -eq 3 ] && [ "${MVN_MINOR}" -lt 9 ]; }; then
    MAVEN_VERSION="$(sed -n 's/^ARG MAVEN_VERSION=//p' "${MAVEN_DOCKERFILE}" | head -1)"
    if ! [[ "${MAVEN_VERSION}" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
        echo "ERROR: could not read a MAVEN_VERSION of the form MAJOR.MINOR.PATCH from ${MAVEN_DOCKERFILE}." >&2
        exit 1
    fi
    echo "  Installing Apache Maven ${MAVEN_VERSION} (found: ${MVN_FOUND:-none}, which jobs cannot use)"
    WORK="$(mktemp -d)"
    trap 'rm -rf "${WORK}"' EXIT
    # Maven Central's CDN first; archive.apache.org is throttled and can stall for many minutes.
    MAVEN_FETCHED=false
    for MAVEN_URL in \
            "https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/${MAVEN_VERSION}/apache-maven-${MAVEN_VERSION}-bin.tar.gz" \
            "https://archive.apache.org/dist/maven/maven-3/${MAVEN_VERSION}/binaries/apache-maven-${MAVEN_VERSION}-bin.tar.gz"; do
        echo "    from ${MAVEN_URL%%/maven*}"
        if curl -fSL --progress-bar --connect-timeout 20 --max-time 900 -o "${WORK}/maven.tar.gz" "${MAVEN_URL}" \
                && curl -fsSL --connect-timeout 20 --max-time 60 -o "${WORK}/maven.tar.gz.sha512" "${MAVEN_URL}.sha512"; then
            MAVEN_FETCHED=true
            break
        fi
        echo "    that download failed; trying the next source" >&2
    done
    if [ "${MAVEN_FETCHED}" != true ]; then
        echo "ERROR: Apache Maven ${MAVEN_VERSION} could not be downloaded from any source." >&2
        exit 1
    fi
    if [ "$(sha512sum "${WORK}/maven.tar.gz" | cut -d' ' -f1)" != "$(cut -d' ' -f1 "${WORK}/maven.tar.gz.sha512")" ]; then
        echo "ERROR: the Maven download does not match its published checksum." >&2
        exit 1
    fi
    sudo tar -xzf "${WORK}/maven.tar.gz" -C /opt
    sudo chown -R root:root "/opt/apache-maven-${MAVEN_VERSION}"
    sudo ln -sfn "/opt/apache-maven-${MAVEN_VERSION}" /opt/maven
    sudo ln -sfn /opt/maven/bin/mvn /usr/local/bin/mvn
fi
echo "  ✓ $(as_service mvn -v 2>/dev/null | head -1)"

# The claude CLI goes under the account's own npm prefix, which the host
# Server's launcher puts on PATH, so updating it never needs root.
if [ "${NEED_CLAUDE}" = true ]; then
    echo "  Installing the claude CLI for ${SERVICE_USER}"
    as_service /bin/sh -c 'npm install -g -s --prefix "$HOME/.npm-global" @anthropic-ai/claude-code'
fi
echo "  ✓ claude $(as_service claude --version 2>/dev/null | head -1)"

# ── 3. GitHub access ────────────────────────────────────────────────

# Jobs clone and push over SSH as the service account, with its own key. The
# host keys come from GitHub's API over HTTPS, so a job's first clone neither
# stops at the unknown-host question nor trusts whatever key it is shown.
SSH_DIR="${SERVICE_HOME}/.ssh"
GITHUB_KEY="${SSH_DIR}/id_ed25519"  # temporary-identifier-ok: an SSH key type, not an id
as_service /bin/sh -c 'umask 077 && mkdir -p "$1" && chmod 700 "$1"' _ "${SSH_DIR}"
GITHUB_HOST_KEYS="$(curl -fsSL --connect-timeout 20 --max-time 60 https://api.github.com/meta \
    | jq -r '.ssh_keys[]? | "github.com " + .' || true)"
if [ -z "${GITHUB_HOST_KEYS}" ]; then
    echo "ERROR: could not read GitHub's SSH host keys from https://api.github.com/meta." >&2
    exit 1
fi
trust_github_host_keys "${SSH_DIR}/known_hosts" <<< "${GITHUB_HOST_KEYS}"
if ! secure_github_key "${GITHUB_KEY}"; then
    echo "ERROR: ${GITHUB_KEY} is a link, not a plain file, or not owned by ${SERVICE_USER}." >&2
    echo "  Remove it (a new key is then generated) or give it to ${SERVICE_USER}, and run this again." >&2
    exit 1
fi

GITHUB_ACCOUNT="$(github_account)"
if [ -z "${GITHUB_ACCOUNT}" ]; then
    if ! sudo test -f "${GITHUB_KEY}"; then
        echo "  Generating an SSH key for ${SERVICE_USER} (${GITHUB_KEY})"
        as_service ssh-keygen -q -t ed25519 -N "" -C "${SERVICE_USER}@${SERVER}" -f "${GITHUB_KEY}"
    fi
    echo ""
    echo "  GitHub does not accept ${SERVICE_USER}'s SSH key yet. Add this public key to the"
    echo "  account the agents push as (Settings > SSH and GPG keys > New SSH key), or to the"
    echo "  repository as a deploy key with write access:"
    echo ""
    echo "    $(as_service ssh-keygen -y -f "${GITHUB_KEY}") ${SERVICE_USER}@${SERVER}"
    echo ""
    while [ -z "${GITHUB_ACCOUNT}" ] && [ "${ASSUME_YES}" != true ] && have_tty; do
        printf '  Press Enter once it is added, or type skip: ' > /dev/tty
        REPLY_TEXT=""
        IFS= read -r REPLY_TEXT < /dev/tty || REPLY_TEXT=skip
        [ "${REPLY_TEXT}" != skip ] || break
        GITHUB_ACCOUNT="$(github_account)"
        [ -n "${GITHUB_ACCOUNT}" ] || echo "  GitHub still refuses the key." >&2
    done
fi
if [ -n "${GITHUB_ACCOUNT}" ]; then
    echo "  ✓ ${SERVICE_USER} reaches GitHub over SSH as ${GITHUB_ACCOUNT}"
else
    echo "  WARNING: jobs here cannot clone until GitHub accepts that key; run this again to check." >&2
fi

# ── 4. Nodes and agent settings ─────────────────────────────────────

CPUS="$(nproc)"
MEMORY_GB="$(awk '/^MemTotal:/ { print int($2 / 1048576) }' /proc/meminfo)"
GPU="none"
if [ -r /proc/driver/nvidia/version ]; then
    GPU="NVIDIA $(nvidia-smi --query-gpu=name --format=csv,noheader 2>/dev/null | head -1 || true)"
fi
DOCKER="no"
command -v docker >/dev/null 2>&1 && DOCKER="yes"

# What the host Server takes up only when it restarts, if this run changes it.
RESTART_FOR=""
NODES_FILE="${AGENT_HOME}/nodes.properties"
ENV_FILE="${AGENT_HOME}/agent.env"
if [ "${RECONFIGURE}" = true ] || ! sudo test -f "${NODES_FILE}"; then
    echo ""
    echo "  Detected: ${CPUS} CPUs, ${MEMORY_GB} GB memory, GPU: ${GPU}, Docker: ${DOCKER}"
    proposed=0
    if [ "${DOCKER}" = yes ] || [ "${CONTAINER_ENGINE}" = podman ]; then
        by_cpu=$(( (CPUS - RESERVED_CPUS) / CONTAINER_CPUS ))
        by_memory=$(( (MEMORY_GB - RESERVED_MEMORY_GB) / CONTAINER_MEMORY_GB ))
        proposed=$(( by_cpu < by_memory ? by_cpu : by_memory ))
        [ "${proposed}" -ge 0 ] || proposed=0
    fi
    HOST_NODES="${HOST_NODES:-$(ask "  Nodes that run jobs on this host (with its GPU)" 1)}"
    require_count "${HOST_NODES}"
    CONTAINER_NODES="${CONTAINER_NODES:-$(ask "  Nodes that run each job in a container (${CONTAINER_CPUS} CPUs, ${CONTAINER_MEMORY_GB} GB each)" "${proposed}")}"
    require_count "${CONTAINER_NODES}"
    if [ "$(( HOST_NODES + CONTAINER_NODES ))" -eq 0 ]; then
        echo "ERROR: a host needs at least one Node." >&2
        exit 1
    fi
    if [ "${CONTAINER_NODES}" -gt 0 ] && [ "${CONTAINER_ENGINE}" = docker ] && [ "${DOCKER}" != yes ]; then
        echo "ERROR: container Nodes need Docker, which is not installed here." >&2
        echo "  To run them with podman instead, add --container-engine podman." >&2
        exit 1
    fi
    {
        echo "# Written by tools/bin/fleet linux host for ${SERVER} (${CPUS} CPUs, ${MEMORY_GB} GB, GPU: ${GPU})."
        echo "# Run it again with --reconfigure to change the Nodes; see"
        echo "# flowtree/runtime/agent/linux/nodes.properties.example for what each key means."
        i=0
        while [ "${i}" -lt "${HOST_NODES}" ]; do
            printf '\nnodes.%d.kind=native\n' "${i}"
            i=$((i + 1))
        done
        n=0
        while [ "${n}" -lt "${CONTAINER_NODES}" ]; do
            printf '\nnodes.%d.kind=docker\n' "${i}"
            printf 'nodes.%d.labels.platform=linux\n' "${i}"
            if [ "${CONTAINER_ENGINE}" = podman ]; then
                printf 'nodes.%d.engine=podman\n' "${i}"
                printf 'nodes.%d.image=localhost/flowtree/agent:latest\n' "${i}"
            else
                printf 'nodes.%d.image=flowtree/agent:latest\n' "${i}"
            fi
            printf 'nodes.%d.cpus=%d\n' "${i}" "${CONTAINER_CPUS}"
            printf 'nodes.%d.memory=%dg\n' "${i}" "${CONTAINER_MEMORY_GB}"
            i=$((i + 1))
            n=$((n + 1))
        done
    } | write_as_service "${NODES_FILE}"
    echo "  ✓ Wrote ${NODES_FILE}: ${HOST_NODES} host Node(s), ${CONTAINER_NODES} container Node(s)"
else
    echo "  ✓ Keeping ${NODES_FILE} (--reconfigure writes it again)"
fi

# Each Node is labelled with this host's name, so a job can require one host's
# Nodes (server:<name>, with node-kind:docker for its containers alone); a
# file kept from an earlier run gets the label added to each Node lacking it.
SERVER_LABELS="$(missing_server_labels "${SERVER}" < <(as_service cat "${NODES_FILE}"))"
if [ -n "${SERVER_LABELS}" ]; then
    {
        as_service cat "${NODES_FILE}"
        printf '\n# Added by tools/bin/fleet linux host: this host'"'"'s name, on each Node.\n%s\n' \
            "${SERVER_LABELS}"
    } | write_as_service "${NODES_FILE}"
    echo "  ✓ Labelled each Node in ${NODES_FILE} server=${SERVER}"
    RESTART_FOR="${RESTART_FOR:+${RESTART_FOR} and }the Node labels"
fi

# The docker group is as good as root, so an account whose container Nodes all
# use podman is never put in it. A host runs its container Nodes with one engine:
# their GitHub key copy (step 4) belongs to the image's account under docker but
# to the service account under podman, and one copy cannot belong to both.
DOCKER_DRIVEN=false
PODMAN_DRIVEN=false
if has_engine_node docker < <(as_service cat "${NODES_FILE}"); then DOCKER_DRIVEN=true; fi
if has_engine_node podman < <(as_service cat "${NODES_FILE}"); then PODMAN_DRIVEN=true; fi
if [ "${DOCKER_DRIVEN}" = true ] && [ "${PODMAN_DRIVEN}" = true ]; then
    echo "ERROR: ${NODES_FILE} has container Nodes driven by docker and by podman." >&2
    echo "  A host runs all its container Nodes with one engine; give every docker Node the" >&2
    echo "  same nodes.<i>.engine, or run this again with --reconfigure." >&2
    exit 1
fi
if [ "${PODMAN_DRIVEN}" = true ]; then prepare_podman; fi

if sudo grep -q '^nodes\.[0-9]*\.kind=docker' "${NODES_FILE}" && [ "${DOCKER_DRIVEN}" = true ] \
        && ! grep -qx docker <<< "$(id -nG "${SERVICE_USER}" | tr ' ' '\n')"; then
    echo "  Adding ${SERVICE_USER} to the docker group, for its container Nodes"
    sudo usermod -aG docker "${SERVICE_USER}"
fi

if [ "${RECONFIGURE}" = true ] || ! sudo test -f "${ENV_FILE}"; then
    if [ -z "${CONTROLLER}" ]; then
        if [ "${ASSUME_YES}" = true ] || ! have_tty; then
            echo "ERROR: give the controller's address with --controller (or FLOWTREE_ROOT_HOST)." >&2
            exit 1
        fi
        printf '  Controller host, as this machine reaches it: ' > /dev/tty
        IFS= read -r CONTROLLER < /dev/tty
    fi
    ROOT_HOST="${CONTROLLER%%:*}"
    ROOT_PORT="7766"
    case "${CONTROLLER}" in *:*) ROOT_PORT="${CONTROLLER##*:}" ;; esac
    case "${ROOT_HOST}" in
        ""|*[!A-Za-z0-9.-]*)
            echo "ERROR: the controller must be HOST or HOST:PORT (got '${CONTROLLER}')." >&2
            exit 1
            ;;
    esac
    case "${ROOT_PORT}" in
        ""|*[!0-9]*)
            echo "ERROR: the controller must be HOST or HOST:PORT (got '${CONTROLLER}')." >&2
            exit 1
            ;;
    esac
    TOKEN="${CLAUDE_CODE_OAUTH_TOKEN:-}"
    if [ -n "${TOKEN_FILE}" ]; then
        TOKEN="$(head -1 "${TOKEN_FILE}")"
    elif [ -z "${TOKEN}" ]; then
        if ! have_tty; then
            echo "ERROR: no terminal to ask for the Claude token on; pass --token-file." >&2
            exit 1
        fi
        printf '  Claude token for the agent (from "claude setup-token"; input hidden): ' > /dev/tty
        IFS= read -rs TOKEN < /dev/tty
        printf '\n' > /dev/tty
    fi
    if [ -z "${TOKEN}" ]; then
        echo "ERROR: the agent needs a Claude token." >&2
        exit 1
    fi
    {
        echo "# Written by tools/bin/fleet linux host for ${SERVER}. Holds a credential: keep it"
        echo "# owner-only. See flowtree/runtime/agent/linux/agent.env.example for every setting."
        printf 'CLAUDE_CODE_OAUTH_TOKEN=%q\n' "${TOKEN}"
        printf 'FLOWTREE_ROOT_HOST=%q\n' "${ROOT_HOST}"
        printf 'FLOWTREE_ROOT_PORT=%q\n' "${ROOT_PORT}"
        printf 'FLOWTREE_NODE_ID=%q\n' "${SERVER}"
        printf 'JAVA_HOME=%q\n' "${JAVA_HOME}"
        # The launcher runs the java it finds first; this one is the JDK above,
        # whatever the system's default java is. The rest is its default list.
        printf 'FLOWTREE_AGENT_PATH=%q\n' \
            "${JAVA_HOME}/bin:/usr/local/bin:${SERVICE_HOME}/.local/bin:${SERVICE_HOME}/.npm-global/bin"
        echo "AGENT_JVM_OPTS=-Xmx2048m"
        echo 'GIT_USER_NAME="Flowtree Coding Agent"'
        printf 'GIT_USER_EMAIL=%q\n' "${GIT_EMAIL}"
    } | write_as_service "${ENV_FILE}"
    TOKEN=""
    echo "  ✓ Wrote ${ENV_FILE} (controller ${ROOT_HOST}:${ROOT_PORT})"
else
    echo "  ✓ Keeping ${ENV_FILE} (--reconfigure writes it again)"
fi

# Container Nodes clone with the same key, through SSH_KEY_DIR, which each
# container mounts read-only at /home/agent/.ssh. A container runs as its
# image's account, not the service account, so it gets a copy owned by that
# account's ID, in a directory only root can write. The key is read as the
# service account, so a link left in its place yields nothing it cannot read.
# Podman maps the service account itself to the image's, so there the copy
# belongs to the service account.
AGENT_SSH_ROOT="/var/lib/flowtree-agent"
AGENT_SSH_DIR="${AGENT_SSH_ROOT}/${SERVICE_USER}-ssh"
if sudo grep -q '^nodes\.[0-9]*\.kind=docker' "${NODES_FILE}"; then
    CONTAINER_IMAGE="$(sudo sed -n 's/^nodes\.[0-9]*\.image=//p' "${NODES_FILE}" | head -n 1)"
    if [ "${DOCKER_DRIVEN}" = true ]; then
        CONTAINER_UID="$(container_uid "${CONTAINER_IMAGE}")"
    else
        CONTAINER_UID="$(id -u "${SERVICE_USER}")"
    fi
    if [ -z "${CONTAINER_UID}" ]; then
        echo "  WARNING: the container image '${CONTAINER_IMAGE}' is not on this machine, so container" >&2
        echo "    Nodes are not given the GitHub key; build it and run this again." >&2
    elif ! sudo test -f "${GITHUB_KEY}"; then
        echo "  WARNING: ${GITHUB_KEY} does not exist, so container Nodes are not given a GitHub key." >&2
    else
        sudo install -d -o root -g root -m 755 "${AGENT_SSH_ROOT}" "${AGENT_SSH_DIR}"
        as_service cat "${GITHUB_KEY}" | write_owned_by "${AGENT_SSH_DIR}/id_ed25519" "${CONTAINER_UID}" 600  # temporary-identifier-ok: an SSH key type, not an id
        write_owned_by "${AGENT_SSH_DIR}/known_hosts" "${CONTAINER_UID}" 644 <<< "${GITHUB_HOST_KEYS}"
        if ! sudo grep -qxF "SSH_KEY_DIR=${AGENT_SSH_DIR}" "${ENV_FILE}"; then
            {
                as_service grep -v '^SSH_KEY_DIR=' "${ENV_FILE}" || true
                printf 'SSH_KEY_DIR=%q\n' "${AGENT_SSH_DIR}"
            } | write_as_service "${ENV_FILE}"
            RESTART_FOR="${RESTART_FOR:+${RESTART_FOR} and }the container Nodes' GitHub key"
        fi
        echo "  ✓ Container Nodes clone with the same key (${AGENT_SSH_DIR}, user ID ${CONTAINER_UID})"
    fi
fi

# ── 5. Deploy runner ────────────────────────────────────────────────

echo ""
"${SCRIPT_DIR}/fleet.sh" install --instance "deploy-agent-${SERVER}" --user "${SERVICE_USER}"

# ── 6. First install of the host Server ─────────────────────────────

echo ""
SERVER_RUNNING=false
if [ "$(systemctl show -p ActiveState --value "${AGENT_UNIT}.service" 2>/dev/null)" = active ]; then
    SERVER_RUNNING=true
fi
if [ "${SERVER_RUNNING}" = true ] && [ "${REF_GIVEN}" = false ]; then
    if [ -n "${RESTART_FOR}" ]; then
        echo "The host Server takes up ${RESTART_FOR} when it restarts."
        case "$(ask "Restart it now? Jobs running on this host stop (yes/no)" no)" in
            y|yes)
                sudo systemctl restart "${AGENT_UNIT}.service"
                echo "  ✓ Restarted ${AGENT_UNIT}"
                ;;
            *)
                echo "  It restarts at the next deploy, or now with: sudo systemctl restart ${AGENT_UNIT}"
                ;;
        esac
    fi
    echo "The host Server is already running here. Deploys of the Deploy Controller Stack"
    echo "workflow update it, after draining the controller; nothing more to do."
    exit 0
fi

# An explicit --ref asks for that build here now. The installer restarts the
# running process onto it, so the Server is never stopped by hand first: a
# stopped unit stays down, and the installer cannot start it without root.
if [ "${SERVER_RUNNING}" = true ]; then
    echo "The host Server is running; installing ${REF} restarts it onto the new build${RESTART_FOR:+, which also takes up ${RESTART_FOR}}."
    case "$(ask "Install ${REF} and restart it now? Jobs running on this host stop (yes/no)" yes)" in
        y|yes) ;;
        *)
            echo "  Left running as it is. Deploys of the Deploy Controller Stack workflow update it."
            exit 0
            ;;
    esac
fi

# The origin decides what the service account clones and runs, so it is read
# the way the runner install reads it: only through git metadata that no
# account but root and you can change (fleet.sh repository).
if ! REPOSITORY="$("${SCRIPT_DIR}/fleet.sh" repository)"; then
    echo "ERROR: ${CHECKOUT} has no trusted github.com origin to build the host Server from (see above)." >&2
    exit 1
fi
# Jobs run as the service account and can rewrite a clone left by an earlier
# run (its origin, its checkout), so it is never reused: SOURCE is recloned
# from the origin read above, with the account's global git config ignored.
SOURCE="${AGENT_HOME}/source"
echo "Installing the host Server from ${REPOSITORY} ${REF} (into ${SOURCE})"
as_service /bin/rm -rf "${SOURCE}"
as_service GIT_CONFIG_GLOBAL=/dev/null git clone -q --depth 1 --branch "${REF}" \
    "https://github.com/${REPOSITORY}.git" "${SOURCE}"

# The first run builds, stages everything and stops because the unit is not
# registered. Registering it is the one step that needs root; it runs from
# this checkout, which the service account cannot change, never from SOURCE.
# The installer renders the unit only after a successful build and staging,
# so a unit left by an earlier run is removed first: the file existing then
# proves this run got that far, whatever the installer's status says.
INSTALLER="${SOURCE}/flowtree/runtime/agent/linux/install.sh"
if [ "$(systemctl show -p LoadState --value "${AGENT_UNIT}.service" 2>/dev/null)" != loaded ]; then
    RENDERED="${AGENT_HOME}/conf/${AGENT_UNIT}.service"
    as_service /bin/rm -f "${RENDERED}"
    as_service /bin/bash "${INSTALLER}" || true
    if ! sudo test -f "${RENDERED}"; then
        echo "ERROR: the install did not get as far as rendering ${RENDERED}; see its output above." >&2
        exit 1
    fi
    sudo "${REGISTER_SCRIPT}" "${AGENT_UNIT}" "${RENDERED}"
    as_service /bin/bash "${INSTALLER}" --no-build
else
    as_service /bin/bash "${INSTALLER}"
fi

echo ""
echo "Done: ${SERVER} runs a FlowTree host Server connected to the controller, and"
echo "every deploy of the Deploy Controller Stack workflow now installs to it."
echo "  Agent log: ${AGENT_HOME}/logs/agent.log"
echo "  Runner:    tools/bin/fleet linux status --instance deploy-agent-${SERVER}"
