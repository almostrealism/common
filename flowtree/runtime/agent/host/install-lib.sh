# shellcheck shell=bash
#
# Steps shared by the native host installers (../macos/install.sh and
# ../linux/install.sh). Sourced, never executed: each installer owns its
# service manager (launchd, systemd) and calls these for the parts that do
# not depend on one — reading the operator's env file, probing Maven, the
# build, and the atomic build/stage/swap of the runtime JARs.
#
# The functions read the caller's globals rather than taking arguments,
# because every installer already defines them under the same names:
#   SCRIPT_DIR    the installer's own directory (for agent.env.example)
#   MODULE_DIR    flowtree/runtime
#   PROJECT_ROOT  the repository root
#   AGENT_HOME    the install directory
#   ENV_FILE      the operator's env file
#   NODES_FILE    the operator's typed node list (optional)
#   BUILD         true unless --no-build was given

# ── Env file ───────────────────────────────────────────────────────
#
# Checked before the build so a misconfigured host fails immediately. The
# env file is the operator's, kept outside the checkout because it holds a
# credential; no installer ever creates or edits it.

# Read only the keys the checks need. The file is sourced in a subshell so
# nothing in it leaks into the installer's environment — the service gets
# it from its service manager via FLOWTREE_AGENT_ENV, not from here.
read_env_key() {
    # shellcheck source=/dev/null
    ( set +u; set -a; . "${ENV_FILE}"; set +a; printf '%s' "${!1:-}" )
}

# Puts the tool path the service will run with ahead of PATH, so the tool
# probes and the image builds find what the service finds: run.sh prepends
# FLOWTREE_AGENT_PATH from the env file, or else its platform default, which
# the caller passes as $1 and keeps identical to the one in its run.sh.
apply_agent_tool_path() {
    local agent_tool_path
    agent_tool_path="$(read_env_key FLOWTREE_AGENT_PATH)"
    export PATH="${agent_tool_path:-$1}:${PATH}"
}

# Fails unless the env file exists and names a controller and a credential.
# Sets ROOT_HOST and ROOT_PORT for the caller.
# shellcheck disable=SC2034 # ROOT_HOST and ROOT_PORT are the caller's
require_agent_env() {
    if [ ! -f "${ENV_FILE}" ]; then
        echo "ERROR: agent env file not found at ${ENV_FILE}" >&2
        echo "  Create it from ${SCRIPT_DIR}/agent.env.example, or point" >&2
        echo "  FLOWTREE_AGENT_ENV at an existing one." >&2
        exit 1
    fi

    ROOT_HOST="$(read_env_key FLOWTREE_ROOT_HOST)"
    ROOT_PORT="$(read_env_key FLOWTREE_ROOT_PORT)"
    ROOT_PORT="${ROOT_PORT:-7766}"

    if [ -z "${ROOT_HOST}" ]; then
        echo "ERROR: FLOWTREE_ROOT_HOST is not set in ${ENV_FILE}." >&2
        exit 1
    fi
    if [ -z "$(read_env_key CLAUDE_CODE_OAUTH_TOKEN)" ] && [ -z "$(read_env_key ANTHROPIC_API_KEY)" ]; then
        echo "ERROR: neither CLAUDE_CODE_OAUTH_TOKEN nor ANTHROPIC_API_KEY is set in ${ENV_FILE}." >&2
        echo "  Generate a token with: claude setup-token" >&2
        exit 1
    fi
}

# Fails unless only the owner can read or write the env file. It holds the
# agent's credential, and on a host where other accounts can traverse the
# home directory an ordinary 0644 copy of the example would hand it to them.
# Called before require_agent_env sources the file, so a group/world-writable
# one is rejected before any command it contains can run as the installer. A
# missing file is left for require_agent_env to report with its fuller message.
# The mode is tested with `find -perm` (following a symlink to the file it
# names) because stat's flags differ between GNU and BSD.
# Only ../linux/install.sh calls it so far: enabling it in ../macos/install.sh
# would refuse existing 0644 deploys there, so that rollout is a separate
# tracked task rather than part of the Linux install path.
require_private_env_file() {
    local exposed
    [ -e "${ENV_FILE}" ] || return 0
    exposed="$(find -L "${ENV_FILE}" -prune \( -perm -040 -o -perm -020 \
        -o -perm -004 -o -perm -002 \) -print)"
    if [ -n "${exposed}" ]; then
        echo "ERROR: ${ENV_FILE} is readable or writable by other accounts." >&2
        echo "  It holds the agent's credential; restrict it with: chmod 600 ${ENV_FILE}" >&2
        exit 1
    fi
}

# ── Maven ──────────────────────────────────────────────────────────
#
# Jobs isolate their installed artifacts with Maven's split local repository
# (MavenInstallSpace), which Maven older than 3.9 silently ignores. Sets
# MVN_SPLIT_SUPPORTED to true or false from the mvn on PATH; the caller
# decides whether an unsupported Maven is a warning or a failure.
# shellcheck disable=SC2034 # MVN_SPLIT_SUPPORTED is the caller's
probe_mvn_split_repository() {
    local version major minor
    MVN_SPLIT_SUPPORTED=true
    version="$(mvn --version 2>/dev/null | sed -n 's/^Apache Maven \([0-9]*\)\.\([0-9]*\).*/\1 \2/p')"
    read -r major minor <<< "${version}"
    if [ -z "${version}" ] || [ "${major}" -lt 3 ] \
            || { [ "${major}" -eq 3 ] && [ "${minor}" -lt 9 ]; }; then
        MVN_SPLIT_SUPPORTED=false
    fi
}

# ── Build ──────────────────────────────────────────────────────────
#
# Identical to the build rebuild.sh performs for the container images, and
# for the same reasons: `install` so upstream modules land in ~/.m2 before
# copy-dependencies reads them, and an absolute outputDirectory because the
# plugin resolves a relative one against the module, not the reactor.
build_runtime() {
    if [ "${BUILD}" = true ]; then
        echo "Building flowtree module..."
        (
            cd "${PROJECT_ROOT}" || exit 1
            mvn install -pl flowtree/runtime -am -DskipTests
            mvn dependency:copy-dependencies -pl flowtree/runtime \
                -DoutputDirectory="${PROJECT_ROOT}/flowtree/runtime/target/dependency"
        )
    fi
}

# ── Stage and swap ─────────────────────────────────────────────────
#
# A new lib directory is assembled in full (assemble_runtime) and moved into
# place in one step (stage_runtime), so the service never sees a half-copied
# classpath, and the JARs a running JVM has open are moved aside rather than
# truncated under it. Between the two, the installer checks what can only be
# checked against the new JARs (require_account_access), so a failed check
# leaves the installed runtime exactly as it was.
#
# Assembles AGENT_HOME/lib.staging and creates AGENT_HOME/bin, conf and logs.
assemble_runtime() {
    local runtime_jar="" candidate staging provenance_clean
    # The first runtime JAR in name order that is not a sources, javadoc or
    # tests attachment.
    for candidate in "${MODULE_DIR}"/target/ar-flowtree-runtime-*.jar; do
        case "${candidate}" in
            *-sources.jar|*-javadoc.jar|*-tests.jar) continue ;;
        esac
        if [ -f "${candidate}" ]; then
            runtime_jar="${candidate}"
            break
        fi
    done
    if [ -z "${runtime_jar}" ] || [ ! -d "${MODULE_DIR}/target/dependency" ]; then
        echo "ERROR: no built runtime JAR under ${MODULE_DIR}/target — run without --no-build." >&2
        exit 1
    fi

    mkdir -p "${AGENT_HOME}/bin" "${AGENT_HOME}/conf" "${AGENT_HOME}/logs"
    # Repairs a directory an earlier run made under a looser umask; register-unit.sh refuses those.
    chmod go-w "${AGENT_HOME}" "${AGENT_HOME}/bin" "${AGENT_HOME}/conf" "${AGENT_HOME}/logs"

    staging="${AGENT_HOME}/lib.staging"
    rm -rf "${staging}"
    mkdir -p "${staging}"
    cp "${runtime_jar}" "${staging}/"
    cp "${MODULE_DIR}"/target/dependency/*.jar "${staging}/"

    # ── Build provenance ───────────────────────────────────────────
    #
    # Written into the staging directory so it is swapped into place by the
    # same mv as the JARs it describes. Written afterwards, it could survive
    # a failed swap and name a build that is not the one installed.
    #
    # What it proves and what it does not: it records the commit this
    # checkout was on and whether the checkout was clean when the JARs were
    # built. It does NOT prove the JARs were compiled from that commit — only
    # a reproducible build proves that, and this is not one. It is enough to
    # catch the realistic failure, a deploy from a stale or dirty tree, and
    # it must not be read as more than that.
    #
    # `built` records whether this run compiled anything. Under --no-build
    # the JARs may predate the checked-out commit entirely, so a consumer
    # that treats the SHA as describing the binary has to know to distrust it.
    #
    # Living in lib/ alongside the JARs is what buys the atomic swap, and it
    # is inert there: the launchers pass `-cp "${AGENT_HOME}/lib/*"` to the
    # JVM, whose classpath wildcard expands to .jar files only.
    provenance_clean=true
    if [ -n "$(git -C "${PROJECT_ROOT}" status --porcelain 2>/dev/null)" ]; then
        provenance_clean=false
    fi
    {
        echo "sha=$(git -C "${PROJECT_ROOT}" rev-parse HEAD 2>/dev/null || echo unknown)"
        echo "branch=$(git -C "${PROJECT_ROOT}" rev-parse --abbrev-ref HEAD 2>/dev/null || echo unknown)"
        echo "clean=${provenance_clean}"
        echo "built=${BUILD}"
        echo "installed_at=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
        echo "installed_by=$(id -un)"
        echo "host=$(hostname)"
    } > "${staging}/BUILD_PROVENANCE"
}

# Swaps the lib directory assemble_runtime built into place; the caller
# installs the launcher and properties afterwards.
stage_runtime() {
    local staging="${AGENT_HOME}/lib.staging"
    rm -rf "${AGENT_HOME}/lib.previous"
    if [ -d "${AGENT_HOME}/lib" ]; then
        mv "${AGENT_HOME}/lib" "${AGENT_HOME}/lib.previous"
    fi
    mv "${staging}" "${AGENT_HOME}/lib"
}

# ── Typed node list ────────────────────────────────────────────────
#
# A host Server runs every Node listed in NODES_FILE (see
# ../linux/nodes.properties.example): native Nodes run jobs in-process, and
# docker/colima Nodes start one container per job from the agent worker
# image, with docker or, for nodes.<i>.engine=podman, with podman. The runtime reads the file with java.util.Properties, which ends a
# key at the first `=`, `:` or whitespace; NodeKind matches the kind
# case-insensitively while keys stay lowercase. The parser below follows the
# same rules.

# Prints one line per Node in NODES_FILE: "<index> <kind> <context> <image>
# <account>", the kind lowercased, and "-" for every value not configured. An
# entry whose engine is not docker goes on with "<engine> <limits> <cpus>
# <memory>", the engine lowercased.
# Prints nothing when there is no node list.
node_entries() {
    [ -f "${NODES_FILE:-}" ] || return 0
    awk '
        {
            line = $0
            sub(/^[ \t]+/, "", line)
            if (line == "" || line ~ /^[#!]/) next
            if (!match(line, /^nodes\.[0-9]+\.(kind|image|context|account|engine|limits|cpus|memory)([ \t]*[=:][ \t]*|[ \t]+)/)) next
            key = substr(line, 1, RLENGTH)
            value = substr(line, RLENGTH + 1)
            sub(/[ \t]+$/, "", value)
            sub(/[ \t]*[=:][ \t]*$/, "", key)
            sub(/[ \t]+$/, "", key)
            split(key, parts, ".")
            field[parts[2] SUBSEP parts[3]] = value
            indices[parts[2]] = 1
        }
        END {
            for (i in indices) {
                kind = tolower(field[i SUBSEP "kind"])
                if (kind == "") continue
                out = i " " kind
                engine = field[i SUBSEP "engine"] = tolower(field[i SUBSEP "engine"])
                n = split("context image account engine limits cpus memory", names, " ")
                if (engine == "" || engine == "docker") n = 3
                for (k = 1; k <= n; k++) {
                    v = field[i SUBSEP names[k]]
                    out = out " " (v == "" ? "-" : v)
                }
                print out
            }
        }
    ' "${NODES_FILE}" | sort -n
}

# Prints one line per container Node in NODES_FILE: "<index> <kind> <context>
# <image> <engine>", where <context> is the docker context the Node drives ("-"
# for the ambient one), <image> its worker image ("-" when none is configured)
# and <engine> the engine it names, left out for docker. A colima Node with no context drives Colima's own `colima` context, exactly as
# NodeKind.COLIMA resolves it. Prints nothing when there is no node list.
container_nodes() {
    local index kind context image account engine
    node_entries | while read -r index kind context image account engine _; do
        case "${kind}" in
            docker) ;;
            colima) [ "${context}" = "-" ] && context="colima" ;;
            *) continue ;;
        esac
        echo "${index} ${kind} ${context} ${image}${engine:+ ${engine}}"
    done
}

# Prints one line per account Node in NODES_FILE: "<index> <account>", with
# "-" when the entry names no account.
account_nodes() {
    local index kind context image account
    node_entries | while read -r index kind context image account _; do
        if [ "${kind}" = "account" ]; then
            echo "${index} ${account}"
        fi
    done
}

# Runs the docker CLI against a context, where "-" is the ambient one.
docker_in_context() {
    local context="$1"
    shift
    if [ "${context}" = "-" ]; then
        docker "$@"
    else
        docker --context "${context}" "$@"
    fi
}

# Runs the podman CLI against this account's own podman service, as
# PodmanCliContainerLauncher does: this script may run from a unit that
# forbids gaining privileges, where podman cannot set up a user namespace.
podman_service() {
    podman --url "unix://${XDG_RUNTIME_DIR}/podman/podman.sock" "$@"
}

# Prints "<cpus> <memory in MiB>", the sums of the limits of every podman Node,
# or "invalid <index>" for one that must have both limits and does not. Whether
# the limits work is for require_podman_nodes; only the sum is decided here, so
# every form podman reads (1.5g, 8gb, 512MiB) has to be read here too.
podman_limits() {
    node_entries | awk '
        $2 == "docker" && $6 == "podman" {
            size = tolower($9)
            if ($8 !~ /^([0-9]+\.?[0-9]*|\.[0-9]+)$/ || size !~ /^[0-9]+(\.[0-9]+)?([kmgt]i?)?b?$/) {
                if ($7 != "optional") invalid = $1 ""
                next
            }
            unit = size
            gsub(/[0-9.ib]/, "", unit)
            scale = unit == "t" ? 1048576 : unit == "g" ? 1024 : unit == "m" ? 1 : unit == "k" ? 1 / 1024 : 1 / 1048576
            cpus += $8
            memory += $9 * scale
        }
        END {
            if (invalid != "") print "invalid " invalid
            else printf "%.2f %d\n", cpus, memory
        }
    '
}

# Fails unless this account can run podman containers as podman Node $1 needs:
# podman is installed and new enough to map the account to the image's, its
# service answers, and the limits of all podman Nodes together leave part of
# the machine to whatever else runs on it.
require_podman() {
    local index="$1" version major minor cpus memory
    if [ "$(uname -s)" != "Linux" ]; then
        echo "ERROR: ${NODES_FILE} gives Node ${index} engine=podman, which needs a Linux host." >&2
        exit 1
    fi
    if ! command -v podman >/dev/null 2>&1; then
        echo "ERROR: ${NODES_FILE} gives Node ${index} engine=podman, but podman is not on PATH for $(id -un)." >&2
        exit 1
    fi
    version="$(podman --version 2>/dev/null | sed -n 's/^podman version \([0-9]*\)\.\([0-9]*\).*/\1 \2/p')"
    read -r major minor <<< "${version}"
    if [ -z "${version}" ] || [ "${major}" -lt 4 ] || { [ "${major}" -eq 4 ] && [ "${minor}" -lt 3 ]; }; then
        echo "ERROR: a podman Node needs podman 4.3 or later, to map $(id -un) to the image's account." >&2
        exit 1
    fi

    export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
    if ! systemctl --user enable --now podman.socket >/dev/null 2>&1 \
            || ! podman_service info >/dev/null 2>&1; then
        echo "ERROR: ${NODES_FILE} gives Node ${index} engine=podman, but the podman service of" >&2
        echo "  $(id -un) does not answer at ${XDG_RUNTIME_DIR}/podman/podman.sock." >&2
        echo "  An administrator runs 'loginctl enable-linger $(id -un)' once, so that the account's" >&2
        echo "  systemd manager runs without a login; podman.socket comes with the podman package." >&2
        exit 1
    fi

    read -r cpus memory <<< "$(podman_limits)"
    if [ "${cpus}" = "invalid" ]; then
        echo "ERROR: podman Node ${memory} needs nodes.${memory}.cpus and nodes.${memory}.memory (such as 4 and" >&2
        echo "  8g), so that it cannot starve what else runs on this host. To accept a Node without" >&2
        echo "  limits, set nodes.${memory}.limits=optional." >&2
        exit 1
    fi
    if ! awk -v cpus="${cpus}" -v memory="${memory}" -v all_cpus="$(getconf _NPROCESSORS_ONLN)" '
            /^MemTotal:/ { all = $2 / 1024 }
            END { exit !(cpus < all_cpus && memory < all) }' /proc/meminfo; then
        echo "ERROR: the podman Nodes in ${NODES_FILE} together may use ${cpus} CPUs and ${memory} MiB," >&2
        echo "  which is this whole machine or more. Lower nodes.<i>.cpus and nodes.<i>.memory, or" >&2
        echo "  the number of Nodes, so that something is left for the rest of the host." >&2
        exit 1
    fi
}

# Fails unless every podman Node can run a container as it is configured: under
# both limits, with its devices open to the image's account, its standard input
# delivered and the env file's SSH keys and transcript root mounted. The runtime
# in the given lib directory makes the check, the one the Server makes when it
# starts, so running it on the staged runtime leaves the installed Server alone
# when a Node is refused.
require_podman_nodes() {
    local lib="$1" keys transcripts
    case "$(container_nodes)" in
        *" podman"*) ;;
        *) return 0 ;;
    esac
    keys="$(read_env_key SSH_KEY_DIR)"
    transcripts="$(read_env_key TRANSCRIPT_DIR_HOST)"
    echo "Starting a container for each podman Node to check its limits and devices"
    echo "  (the first container of a new image can take minutes)..."
    if ! SSH_KEY_DIR="${keys}" TRANSCRIPT_DIR_HOST="${transcripts}" \
            java -cp "${lib}/*" io.flowtree.node.ContainerEngine "${NODES_FILE}"; then
        echo "ERROR: a podman Node in ${NODES_FILE} cannot run on this host; see the reason above." >&2
        exit 1
    fi
}

# Fails unless every container Node can reach its daemon and names an image.
# A Node whose daemon this account cannot drive would accept work it can
# never run, so this is found out at install, not at the first job.
require_container_runtimes() {
    local index kind context image engine
    while read -r index kind context image engine; do
        if [ "${engine}" = "podman" ]; then
            require_podman "${index}"
        elif [ -n "${engine}" ]; then
            echo "ERROR: ${NODES_FILE} gives Node ${index} the unknown engine '${engine}'; use docker or podman." >&2
            exit 1
        elif ! command -v docker >/dev/null 2>&1; then
            echo "ERROR: ${NODES_FILE} configures a ${kind} Node, but docker is not on PATH for $(id -un)." >&2
            exit 1
        elif ! docker_in_context "${context}" info >/dev/null 2>&1; then
            echo "ERROR: ${NODES_FILE} configures ${kind} Node ${index}, but 'docker info' fails for" >&2
            echo "  $(id -un) in docker context '${context}' ('-' is the ambient context)." >&2
            echo "  The account must be able to reach that daemon (for Docker on Linux, be in" >&2
            echo "  the docker group; for Colima, have started 'colima start' as this account)." >&2
            exit 1
        fi
        if [ "${image}" = "-" ]; then
            echo "ERROR: ${NODES_FILE} configures ${kind} Node ${index} without nodes.${index}.image." >&2
            exit 1
        fi
    done < <(container_nodes)
}

# Builds the agent worker image into every daemon a container Node drives,
# once per distinct context and image. The image is what each Node starts per
# job, so it must exist in that Node's own daemon — a Colima VM does not see
# images built by Docker Desktop, nor by another account's Colima. It bundles
# the JARs build_runtime produced, so it is rebuilt whenever they are; under
# --no-build the images already in those daemons are left as they are.
build_worker_images() {
    local index kind context image engine built=" "
    while read -r index kind context image engine; do
        case "${built}" in
            *" ${engine}|${context}|${image} "*) continue ;;
        esac
        built="${built}${engine}|${context}|${image} "
        if [ "${BUILD}" != true ]; then
            echo "Skipping the worker image ${image} for context '${context}' (--no-build)"
            continue
        fi
        if [ "${engine}" = "podman" ]; then
            echo "Building the agent worker image ${image} with podman..."
            podman_service build \
                -f "${PROJECT_ROOT}/flowtree/runtime/agent/Dockerfile" \
                -t "${image}" "${PROJECT_ROOT}"
            continue
        fi
        echo "Building the agent worker image ${image} in docker context '${context}'..."
        docker_in_context "${context}" build \
            -f "${PROJECT_ROOT}/flowtree/runtime/agent/Dockerfile" \
            -t "${image}" "${PROJECT_ROOT}"
    done < <(container_nodes)
}

# Installs the account worker script to AGENT_HOME/bin, where run.sh points
# FLOWTREE_ACCOUNT_WORKER and the sudoers grant names it. It is installed
# ahead of the runtime swap because require_account_access must run it from
# that path; its run/kill interface is the one the running Server already
# uses. Replaced by rename, so a job starting meanwhile never runs a partial
# copy.
install_account_worker() {
    local worker_script
    worker_script="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/account-worker.sh"
    mkdir -p "${AGENT_HOME}/bin"
    cp "${worker_script}" "${AGENT_HOME}/bin/account-worker.sh.new"
    chmod 755 "${AGENT_HOME}/bin/account-worker.sh.new"
    mv "${AGENT_HOME}/bin/account-worker.sh.new" "${AGENT_HOME}/bin/account-worker.sh"
}

# Fails unless every account Node can run a worker as its account: the
# sudoers grant is in place for the installed account worker script, and the
# account can read the JARs in the given lib directory and create its
# workspace (account-worker.sh check). Run after install_account_worker,
# since the grant names the installed path, and against the staged lib
# directory before stage_runtime swaps it in, so a refusal leaves the
# installed runtime alone. A Node whose account cannot run the worker would
# accept work it can never run, so this is found out at install, not at the
# first job.
require_account_access() {
    local lib="$1" index account script="${AGENT_HOME}/bin/account-worker.sh"
    while read -r index account; do
        if [ "${account}" = "-" ]; then
            echo "ERROR: ${NODES_FILE} configures account Node ${index} without nodes.${index}.account." >&2
            exit 1
        fi
        if ! sudo -n -H -u "${account}" -- "${script}" check "${lib}"; then
            echo "ERROR: account Node ${index} cannot run its worker as ${account}." >&2
            echo "  $(id -un) needs a sudoers grant to run ${script} as ${account}" >&2
            echo "  (see nodes.properties.example), and ${account} must be able to traverse" >&2
            echo "  ${AGENT_HOME} and read bin/ and lib/ under it." >&2
            exit 1
        fi
    done < <(account_nodes)
}

# ── MCP server environment ─────────────────────────────────────────
#
# An agent session starts every stdio MCP server .mcp.json declares with the
# interpreter of ~/.flowtree/venv of the account the job runs as
# (EnvironmentManagedJob.getPythonCommand), and nothing else installs those
# servers' requirements on a native host: the python3 on its PATH has none of
# them, so a session whose job did not create the venv itself could start no
# server at all. tools/mcp/host_environment.py creates or updates the venv
# from every MCP requirements file (again whenever one changes) and then
# starts each declared server, failing with the host, account and server
# names when one does not answer.
#
# The files it needs are staged under AGENT_HOME/mcp, because account Nodes
# run as accounts that can read AGENT_HOME but not this checkout. The stage is
# swapped in whole, like lib/, so an account never reads half a copy.

# The installed copy of the MCP server sources every account provisions from.
mcp_source() {
    printf '%s' "${AGENT_HOME}/mcp"
}

# Copies .mcp.json, .claude/settings.json, tools/mcp and docs/mcp from the
# checkout to $(mcp_source), leaving out run records and caches, together with
# the files ar-commit imports from outside tools/mcp (SUPPORT_PATHS of
# host_environment.py): the hook checks, their allowlist and the
# temporary-identifier script.
stage_mcp_source() {
    local staging="${AGENT_HOME}/mcp.staging" target
    target="$(mcp_source)"
    rm -rf "${staging}"
    mkdir -p "${staging}"
    (cd "${PROJECT_ROOT}" && tar --exclude runs --exclude __pycache__ --exclude .pytest_cache \
        -cf - .mcp.json .claude/settings.json tools/mcp docs/mcp .claude/hooks/lib \
        .claude/hooks/exfil-allowlist.txt scripts/check-temporary-identifiers.py) | tar -C "${staging}" -xf -
    rm -rf "${target}.previous"
    if [ -d "${target}" ]; then
        mv "${target}" "${target}.previous"
    fi
    mv "${staging}" "${target}"
    rm -rf "${target}.previous"
}

# Installs the MCP requirements into this account's venv, then checks that
# each server starts.
provision_own_mcp_environment() {
    python3 "$(mcp_source)/tools/mcp/host_environment.py" install --source "$(mcp_source)" \
        && check_own_mcp_environment ""
}

# Checks, without installing anything, that each MCP server starts for this
# account; appends the result to the summary file $1 unless it is empty.
check_own_mcp_environment() {
    local script
    script="$(mcp_source)/tools/mcp/host_environment.py"
    if [ -n "$1" ]; then
        python3 "${script}" check --source "$(mcp_source)" --summary "$1"
    else
        python3 "${script}" check --source "$(mcp_source)"
    fi
}

# Runs the MCP check as every account Node's account, through the installed
# account worker (`account-worker.sh mcp <mode>`), the way the Server starts
# its jobs. $1 is install-and-check or check; each account's per-server result
# lines are appended to the summary file $2 unless it is empty or absent.
account_mcp_environments() {
    local mode="$1" summary="${2:-}" index account failed="" output status
    local script="${AGENT_HOME}/bin/account-worker.sh"
    while read -r index account; do
        [ "${account}" = "-" ] && continue
        status=0
        # stdin is the node list; a prompting pip or server must not consume the accounts after this one.
        output="$(sudo -n -H -u "${account}" -- "${script}" mcp "${mode}" 2>&1 < /dev/null)" || status=$?
        printf '%s\n' "${output}"
        if [ -n "${summary}" ]; then
            # The account cannot write the summary file itself; its result lines go in as a code block.
            {
                printf '\n#### MCP servers for account %s\n\n' "${account}"
                printf '%s\n' "${output}" | grep -E '^(host=|ERROR)' | sed 's/^/    /' || true
            } >> "${summary}"
        fi
        if [ "${status}" -ne 0 ]; then
            failed="${failed} ${account}"
        fi
    done < <(account_nodes)
    if [ -n "${failed}" ]; then
        echo "ERROR: on host $(hostname), the MCP servers do not start for account(s)${failed}; see above." >&2
        return 1
    fi
}

# The install step: stages the sources, provisions this account's venv and
# every account Node's, and fails (naming host, account and server) unless
# every declared MCP server starts for each of them. Run before the runtime is
# swapped in, so a host that cannot serve its MCP servers is not restarted
# into accepting jobs it cannot do properly.
provision_mcp_environments() {
    echo "Provisioning the MCP server environment for $(id -un) and every account Node..."
    stage_mcp_source
    if ! provision_own_mcp_environment; then
        echo "ERROR: on host $(hostname), the MCP servers do not start for $(id -un); see above." >&2
        exit 1
    fi
    account_mcp_environments install-and-check || exit 1
}

# Installs the module's agent.properties with the operator's node list
# appended. Assembled beside its destination and moved over it, so a Server
# restarting at this moment reads either the old file or the new one. A
# temporary file an interrupted install left behind is removed first and the
# new one given a set mode, so a loose mode it carried is never renamed into
# the agent.properties the Server trusts.
install_agent_properties() {
    rm -f "${AGENT_HOME}/conf/agent.properties.new"
    {
        cat "${MODULE_DIR}/conf/agent.properties"
        if [ -f "${NODES_FILE:-}" ]; then
            echo ""
            echo "# Typed node list, appended by install.sh from ${NODES_FILE}"
            cat "${NODES_FILE}"
        fi
    } > "${AGENT_HOME}/conf/agent.properties.new"
    chmod 644 "${AGENT_HOME}/conf/agent.properties.new"
    mv -f "${AGENT_HOME}/conf/agent.properties.new" "${AGENT_HOME}/conf/agent.properties"
}
