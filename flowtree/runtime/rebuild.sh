#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")/../.."

# The host directory every piece of the stack's state lives under: secrets,
# data, configuration. Every host path below derives from it, so a rehearsal
# (--rehearse) on a machine that is not the deploy host points it at a scratch
# directory and touches nothing else.
FLOWTREE_HOST_DIR="${FLOWTREE_HOST_DIR:-/Users/Shared/flowtree}"
SECRETS_DIR="${SECRETS_DIR:-${FLOWTREE_HOST_DIR}/secrets}"
# The agent env file --with-llm records its OPENCODE_* settings in. Container
# Nodes forward settings only from the host Server's own environment, so the
# default is the file the macOS and Linux installers configure that Server to
# load (FLOWTREE_AGENT_HOME/agent.env, as in agent/*/install.sh).
AGENT_ENV="${FLOWTREE_AGENT_ENV:-${FLOWTREE_AGENT_HOME:-${HOME}/flowtree-agent}/agent.env}"

# The controller stack's operator settings file. The compose project's own
# env file (COMPOSE_ENV_FILE below) is gitignored, and a deploy runs from a
# fresh checkout whose `actions/checkout` clean step (git clean -ffdx) deletes
# ignored files — so any operator setting left only in that file is erased by
# every deploy, which is how AR_CONSULTANT_BACKEND silently reset to its
# compose default. This file lives OUTSIDE the working tree (beside the deploy
# secrets by default) so a checkout clean never touches it, and the operator
# edits it without a commit. Every non-FLEET_BIND_ADDR line it holds is carried
# into COMPOSE_ENV_FILE on each rebuild (see write_compose_env), which is what
# compose actually interpolates. One file for every operator setting, rather
# than a repository variable per setting: it mirrors the agent pool's env file,
# needs no CI change when a new setting is added, and can hold a value a
# repository variable should not. Overridable like AGENT_ENV.
CONTROLLER_ENV="${FLOWTREE_CONTROLLER_ENV:-${SECRETS_DIR}/controller.env}"

# ── Usage ──────────────────────────────────────────────────────────
usage() {
  cat <<'EOF'
Usage: flowtree/runtime/rebuild.sh [services...] [--agents] [--with-llm]

  No args        Rebuild all controller-stack containers
  --agents       Also build the per-job agent worker image and retire any
                 Server-in-a-container agent pool still running here
  --agents-only  Only the --agents work (skip controller stack)
  --cache        Allow Docker to reuse cached build layers (omit --no-cache).
                 Use this to sidestep transient apt/GPG signature errors from
                 ports.ubuntu.com when a previously cached layer is usable.
  --with-llm     Also start a local OpenAI-compatible LLM server (ollama)
                 and pull the default model. Used by the OpencodeRunner.
                 Override the model with LLM_MODEL (default: qwen3-coder:30b).
                 Override the host port with LLM_PORT (default: 11434).
  --rehearse     Do everything a deploy does up to and including the
                 preflight - the Maven build, every image build with the same
                 flags, and the isolated preflight of the new images - then
                 stop: nothing running is stopped, replaced or pruned. Images
                 are built under a separate compose project name
                 (REHEARSAL_PROJECT, default flowtree-rehearsal) so a
                 rehearsal never retags the images a live stack runs. CI runs
                 this on every pull request and every push to master, and the
                 deploy workflow refuses a commit whose rehearsal did not pass.
  --publish=PREFIX
                 After a rehearsal passed, push the rehearsal's controller-stack
                 images to PREFIX-<service>:<commit> and write the image
                 manifest (IMAGE_MANIFEST, default
                 flowtree/runtime/target/rehearsed-images.manifest): the line
                 "commit <sha>", then "<service> <repository>@sha256:<digest>"
                 for each of PREFLIGHT_SERVICES. Builds, starts and stops
                 nothing. CI runs it in master's push run, after the rehearsal.
  --images=FILE  Deploy the images an image manifest names instead of building
                 any: no Maven build and no docker build. Every image is pulled
                 by its digest and must carry exactly that digest before
                 anything running is touched; then the same preflight, swap and
                 rollback as a build deploy run. The containers that come up
                 must run those images. On success FILE is recorded as
                 ${FLOWTREE_HOST_DIR}/deploy/current.manifest, and the manifest
                 it replaced as previous.manifest. Deploys the whole controller
                 stack, so it takes no service names.
  service names  Rebuild specific controller-stack services

Examples:
  flowtree/runtime/rebuild.sh                        # controller stack only
  flowtree/runtime/rebuild.sh --agents               # controller stack + agents
  flowtree/runtime/rebuild.sh --agents-only          # agents only
  flowtree/runtime/rebuild.sh --agents --with-llm    # full stack + agents + local LLM
  flowtree/runtime/rebuild.sh flowtree-controller    # just the controller service
  flowtree/runtime/rebuild.sh --images=/Users/Shared/flowtree/deploy/previous.manifest
                                                     # roll back to the digests deployed before

Agents are not containers running a Server any more. Each machine runs one
host Server (installed by flowtree/runtime/agent/macos/install.sh or
flowtree/runtime/agent/linux/install.sh) whose docker/colima Nodes start one
container per job from the agent image. --agents therefore needs no agent
credentials: it builds that image on this daemon, proving it builds, and
removes the agent-N containers an older deploy left behind. Restarting the
host Server, and building the image into the daemons its Nodes use, is the
host install's job.


Every image is built before any running container is replaced. The new
controller-stack images must then pass a preflight in an isolated compose
project, and a replacement that does not become healthy is rolled back to
the images that were running before.

Environment variables consulted on every run:
  FLOWTREE_HOST_DIR      the host directory the stack's secrets, data and
                         configuration live under (default:
                         /Users/Shared/flowtree); every other host path
                         defaults beneath it
  FLOWTREE_CONTROLLER_ENV
                         path to the controller stack's operator settings file
                         (default: ${SECRETS_DIR}/controller.env). It lives
                         outside the working tree so a deploy's checkout clean
                         never deletes it. Every setting in it (for example
                         AR_CONSULTANT_BACKEND=openrouter) is carried into the
                         compose project's env file, which compose interpolates.
                         Precedence for a value this script also computes
                         (FLEET_BIND_ADDR): an exported environment variable
                         wins, then this file, then the computed default — so a
                         value the operator sets always wins over the default.
  DEPLOY_WAIT_TIMEOUT    seconds the preflight, the swap and a rollback each
                         wait for services to become healthy (default: 6000)
  PREFLIGHT_TMP_ROOT     directory for the preflight's throwaway state
                         (default: /tmp)
  BUILD_CACHE_MAX_USED_SPACE
                         Docker build cache kept after the post-deploy prune
                         (default: 20gb). Superseded untagged images are
                         always removed.

Environment variables consulted by --with-llm:
  FLOWTREE_AGENT_ENV     path to the agent env file the OPENCODE_* settings
                         are written to (default: the installed host Server's
                         ${FLOWTREE_AGENT_HOME:-~/flowtree-agent}/agent.env,
                         which must already exist). Set it when the host
                         Server runs as a different account than this script.
                         Restart the host Server afterwards so its container
                         Nodes forward the new values.
  LLM_MODEL          ollama model identifier (default: qwen3-coder:30b)
  LLM_PORT           host port the ollama server listens on (default: 11434)
  OLLAMA_HOST_OVERRIDE   override the URL written into the agent env file
                         (default: http://host.docker.internal:${LLM_PORT}/v1)
EOF
  exit 0
}

# ── Parse flags ────────────────────────────────────────────────────

AGENTS=false
AGENTS_ONLY=false
WITH_LLM=false
USE_CACHE=false
REHEARSE=false
IMAGES_MANIFEST=""
PUBLISH_PREFIX=""
SERVICES=()

for arg in "$@"; do
  case "${arg}" in
    --help|-h)      usage ;;
    --rehearse)     REHEARSE=true ;;
    --images=?*)    IMAGES_MANIFEST="${arg#--images=}" ;;
    --publish=?*)   PUBLISH_PREFIX="${arg#--publish=}" ;;
    --images*|--publish*)
      echo "ERROR: ${arg} needs a value: --images=FILE or --publish=PREFIX." >&2
      exit 1
      ;;
    --agents)       AGENTS=true ;;
    --agents-only)  AGENTS_ONLY=true ;;
    --with-llm|--llm) WITH_LLM=true ;;
    --cache)        USE_CACHE=true ;;
    *)              SERVICES+=("${arg}") ;;
  esac
done

# The controller-stack services built from this repository. fleet-db and
# fleet-grafana run pinned public images and are never preflighted: a second
# Postgres on the live data directory would corrupt it. These are also the
# services an image manifest names, one line each.
PREFLIGHT_SERVICES=(ar-memory ar-tracker flowtree-controller ar-manager)

# ── Image manifests ────────────────────────────────────────────────
#
# A deploy ships the images the rehearsal of its commit built and
# preflighted, identified by content digest, rather than rebuilding them: a
# rebuild re-pulls base images and re-resolves unpinned dependencies, so what
# it ships is not what was tested. The rehearsal in master's push run pushes
# its images (--publish) and records them in a manifest; the deploy gate
# (tools/ci/require_rehearsed_commit.py) fetches that manifest from the same
# run and checks that it names the commit being deployed; --images deploys
# it. The format, one record per line:
#
#   commit <40-hex commit the rehearsal built>
#   <service> <repository>@sha256:<64-hex digest>   (one per PREFLIGHT_SERVICES)

MANIFEST_COMMIT_PATTERN='^[0-9a-f]{40}$'
MANIFEST_REPOSITORY_PATTERN='^[a-z0-9][a-z0-9._/:-]*$'
MANIFEST_REF_PATTERN='^[a-z0-9][a-z0-9._/:-]*@sha256:[0-9a-f]{64}$'

# read_image_manifest FILE: validate FILE and load it into IMAGE_COMMIT and the
# parallel arrays IMAGE_SERVICES/IMAGE_REFS. Refuses (exit 1) a file that is
# not a regular readable file, lacks the commit line, names a service twice or
# one that is not in PREFLIGHT_SERVICES, misses one, or carries a reference
# that is not pinned by a sha256 digest.
read_image_manifest() {
  local file="$1" first=true service ref extra known listed
  IMAGE_COMMIT=""
  IMAGE_SERVICES=()
  IMAGE_REFS=()
  if [ ! -f "${file}" ] || [ ! -r "${file}" ]; then
    echo "ERROR: the image manifest ${file} is not a readable file." >&2
    exit 1
  fi
  while read -r service ref extra || [ -n "${service}" ]; do
    if [ -z "${service}" ]; then
      continue
    fi
    if [ "${first}" = true ]; then
      first=false
      if [ "${service}" != commit ] || [ -n "${extra}" ] || ! [[ "${ref}" =~ ${MANIFEST_COMMIT_PATTERN} ]]; then
        echo "ERROR: the image manifest ${file} does not start with the commit it was built from." >&2
        exit 1
      fi
      IMAGE_COMMIT="${ref}"
      continue
    fi
    if [ -n "${extra}" ] || ! [[ "${ref}" =~ ${MANIFEST_REF_PATTERN} ]]; then
      echo "ERROR: the image manifest names ${service} with a reference that is not pinned to one sha256 digest." >&2
      exit 1
    fi
    known=false
    for listed in "${PREFLIGHT_SERVICES[@]}"; do
      [ "${listed}" != "${service}" ] || known=true
    done
    for listed in ${IMAGE_SERVICES[@]+"${IMAGE_SERVICES[@]}"}; do
      if [ "${listed}" = "${service}" ]; then
        echo "ERROR: the image manifest names ${service} twice." >&2
        exit 1
      fi
    done
    if [ "${known}" = false ]; then
      echo "ERROR: the image manifest names ${service}, which is not a controller-stack service." >&2
      exit 1
    fi
    IMAGE_SERVICES+=("${service}")
    IMAGE_REFS+=("${ref}")
  done < "${file}"
  if [ -z "${IMAGE_COMMIT}" ]; then
    echo "ERROR: the image manifest ${file} does not start with the commit it was built from." >&2
    exit 1
  fi
  for service in "${PREFLIGHT_SERVICES[@]}"; do
    if ! printf '%s\n' ${IMAGE_SERVICES[@]+"${IMAGE_SERVICES[@]}"} | grep -qx "${service}"; then
      echo "ERROR: the image manifest names no image for ${service}." >&2
      exit 1
    fi
  done
}

# repo_digest_of IMAGE REPOSITORY: the REPOSITORY@sha256:... content digest
# IMAGE carries, or nothing.
repo_digest_of() {
  docker image inspect -f '{{range .RepoDigests}}{{println .}}{{end}}' "$1" 2>/dev/null \
    | awk -v p="$2@sha256:" 'index($0, p) == 1 && length($0) == length(p) + 64 { print; exit }' \
    || true
}

# publish_rehearsed_images PREFIX OUT: push the rehearsal project's images to
# PREFIX-<service>:<commit> and write the manifest of their digests to OUT.
publish_rehearsed_images() {
  local prefix="$1" out="$2" project commit service repo digest tmp
  project="${REHEARSAL_PROJECT:-flowtree-rehearsal}"
  commit="$(git rev-parse HEAD)"
  if ! [[ "${prefix}" =~ ${MANIFEST_REPOSITORY_PATTERN} ]]; then
    echo "ERROR: --publish=${prefix} is not a lower-case image repository prefix." >&2
    exit 1
  fi
  mkdir -p "$(dirname "${out}")"
  tmp="${out}.tmp"
  echo "commit ${commit}" > "${tmp}"
  for service in "${PREFLIGHT_SERVICES[@]}"; do
    repo="${prefix}-${service}"
    docker tag "${project}-${service}" "${repo}:${commit}"
    docker push "${repo}:${commit}"
    digest="$(repo_digest_of "${repo}:${commit}" "${repo}")"
    if [ -z "${digest}" ]; then
      rm -f "${tmp}"
      echo "ERROR: ${repo}:${commit} was pushed but carries no ${repo} digest." >&2
      exit 1
    fi
    echo "${service} ${digest}" >> "${tmp}"
  done
  mv "${tmp}" "${out}"
  echo "Published the rehearsed images of ${commit}:"
  cat "${out}"
}

if [ -n "${PUBLISH_PREFIX}" ]; then
  if [ -n "${IMAGES_MANIFEST}" ] || [ "${REHEARSE}" = true ] || [ ${#SERVICES[@]} -gt 0 ]; then
    echo "ERROR: --publish runs alone, after a rehearsal has passed." >&2
    exit 1
  fi
  publish_rehearsed_images "${PUBLISH_PREFIX}" \
    "${IMAGE_MANIFEST:-flowtree/runtime/target/rehearsed-images.manifest}"
  exit 0
fi

if [ -n "${IMAGES_MANIFEST}" ]; then
  if [ "${REHEARSE}" = true ] || [ "${AGENTS_ONLY}" = true ] || [ ${#SERVICES[@]} -gt 0 ]; then
    echo "ERROR: --images deploys the whole controller stack; it takes no service names" >&2
    echo "  and cannot be combined with --rehearse or --agents-only." >&2
    exit 1
  fi
  # Validated before anything is generated, pulled or started, and copied as
  # validated: a rollback reads previous.manifest, which the record rewrites.
  read_image_manifest "${IMAGES_MANIFEST}"
  IMAGES_SNAPSHOT="$(mktemp)"
  cp "${IMAGES_MANIFEST}" "${IMAGES_SNAPSHOT}"
fi

# ── Agent env file for --with-llm ──────────────────────────────────
#
# The defaulted AGENT_ENV is only right when this account is the one the host
# Server runs as. Where the two are different accounts (the Colima deploy host:
# <service-user> runs this script, <agent-user> runs the Server), the default
# names a file no Server loads, and creating it would record the OPENCODE_*
# settings where nothing reads them. So a defaulted path must already exist,
# which an installed host Server's env file does; an explicit
# FLOWTREE_AGENT_ENV is honoured as given and created if absent. Checked
# before anything is built or started, so a wrong target changes nothing.
if [ "${WITH_LLM}" = true ] && [ -z "${FLOWTREE_AGENT_ENV:-}" ] \
   && [ ! -f "${AGENT_ENV}" ]; then
  echo "ERROR: --with-llm records OPENCODE_* settings in the host Server's agent" >&2
  echo "  env file, but ${AGENT_ENV} does not exist, so no host Server" >&2
  echo "  installed under this account loads it. Set FLOWTREE_AGENT_ENV to the" >&2
  echo "  env file of the account the host Server runs as (for example" >&2
  echo "  ~<agent-user>/flowtree-agent/agent.env) and make sure this account" >&2
  echo "  can write it, or run install.sh for this account first." >&2
  exit 1
fi

# ── Rehearsal ──────────────────────────────────────────────────────
#
# A rehearsal builds and preflights exactly what a deploy would, under its own
# compose project name: compose names the images it builds after the project,
# so the live stack's image tags are never touched. The agent worker image is
# built but never started, and its compose file interpolates nothing.
if [ "${REHEARSE}" = true ]; then
  export COMPOSE_PROJECT_NAME="${REHEARSAL_PROJECT:-flowtree-rehearsal}"
  echo "Rehearsal: building and preflighting under compose project ${COMPOSE_PROJECT_NAME};" \
    "nothing running will be stopped or replaced."
fi

# When --cache is set, drop --no-cache so Docker reuses existing build
# layers. This sidesteps transient "GPG error ... is not signed" failures
# from ports.ubuntu.com that occur when apt-get runs in a fresh layer.
if [ "${USE_CACHE}" = true ]; then
  NO_CACHE_FLAG=""
else
  NO_CACHE_FLAG="--no-cache"
fi

# ── Shared secret ──────────────────────────────────────────────────

if [ ! -f "$SECRETS_DIR/shared-secret" ]; then
  echo "Generating ar-manager shared secret..."
  mkdir -p "$SECRETS_DIR"
  openssl rand -base64 32 > "$SECRETS_DIR/shared-secret"
  chmod 600 "$SECRETS_DIR/shared-secret"
  echo "Shared secret written to $SECRETS_DIR/shared-secret"
fi

# ── Fleet monitoring: credentials, data directories, bind address ──
#
# fleet-db and fleet-grafana (see docker-compose.yml) take their passwords
# from files, never from an environment variable with an empty default, so
# the files have to exist before compose can start them. Generated once,
# like the shared secret above. The Postgres password is alphanumeric so it
# can be pasted into a URL without escaping.
#
# Skipped entirely on --agents-only: that mode never starts the controller
# stack (see the `AGENTS_ONLY` guard below), so a host with no tailnet
# address configured must still be able to rebuild the agent pool alone
# without this block's hard stop on a missing FLEET_BIND_ADDR.
#
# Also skipped when specific, non-fleet services were named: `rebuild.sh
# flowtree-controller` never touches fleet-db/fleet-grafana, so a host with
# no tailnet address must still be able to rebuild that unrelated service
# without this block's hard stop, and compose must not interpolate the
# fleet port variables for an invocation that never selects those services.

FLEET_SERVICES_SELECTED=false
if [ ${#SERVICES[@]} -eq 0 ] || printf '%s\n' "${SERVICES[@]}" | grep -qwE "fleet-db|fleet-grafana"; then
  FLEET_SERVICES_SELECTED=true
fi

FLEET_DB_DATA_DIR="${FLEET_DB_DATA_DIR:-${FLOWTREE_HOST_DIR}/fleet-db}"
FLEET_GRAFANA_DATA_DIR="${FLEET_GRAFANA_DATA_DIR:-${FLOWTREE_HOST_DIR}/grafana}"

# docker compose interpolates the whole file on EVERY invocation from the
# project directory — `exec`, `logs`, `ps`, the deploy workflow's own
# post-deploy checks — not only the one that starts fleet-db/fleet-grafana,
# and each of those needs the mandatory ${FLEET_BIND_ADDR:?} resolved. An
# exported variable lives only in this script's process, so the address is
# also written to the compose project's `.env` file (gitignored), which
# compose reads for interpolation automatically. The `:?` in the compose
# file still fails closed on a host where this script has never run.
#
# Overridable like SECRETS_DIR and the data directories, and for the same
# reason: the regression suite (test-rebuild.sh) runs this script from the
# real checkout, and a run that wrote the checkout's own .env would hand
# its value to the next run — and leave it behind for the next deploy.
COMPOSE_ENV_FILE="${FLEET_COMPOSE_ENV_FILE:-flowtree/runtime/controller/.env}"

# write_compose_env ADDR: rewrite the compose project's env file from the
# operator settings file (CONTROLLER_ENV) plus the computed FLEET_BIND_ADDR.
# The compose env file is fully derived — it is NOT where operator settings are
# kept, because a deploy deletes it; CONTROLLER_ENV is. Every line of
# CONTROLLER_ENV except its own FLEET_BIND_ADDR is carried through verbatim, and
# FLEET_BIND_ADDR is appended from ADDR (which already reflects an operator
# override, see the detection below), so the operator's address wins and is
# never duplicated.
#
# The operator file may hold credentials, so the derived file is created 0600
# (umask 077 before it exists, then an explicit chmod) and keeps that mode when
# it is moved into place. A settings file that exists but cannot be read stops
# the rebuild: carrying only FLEET_BIND_ADDR would silently reset every
# operator setting to its compose default — the failure this file prevents.
# grep's status 1 (every line was FLEET_BIND_ADDR) is not an error.
write_compose_env() {
  local tmp="${COMPOSE_ENV_FILE}.tmp" status=0
  rm -f "${tmp}"
  ( umask 077 && : > "${tmp}" )
  chmod 600 "${tmp}"
  if [ -f "${CONTROLLER_ENV}" ]; then
    grep -v '^FLEET_BIND_ADDR=' "${CONTROLLER_ENV}" >> "${tmp}" || status=$?
    if [ "${status}" -gt 1 ]; then
      rm -f "${tmp}"
      echo "ERROR: could not read the operator settings file ${CONTROLLER_ENV};" \
        "refusing to deploy with every operator setting reset to its default" >&2
      exit 1
    fi
  fi
  echo "FLEET_BIND_ADDR=$1" >> "${tmp}"
  mv "${tmp}" "${COMPOSE_ENV_FILE}"
}

# require_readable_controller_env: validate the operator settings file once,
# before either operator_setting or write_compose_env reads it. An absent file
# is the legitimate "operator set nothing" case and is allowed. But a path that
# exists and is NOT a readable regular file — a directory, a dangling symlink,
# or a file whose permissions deny reading — must stop the deploy here: reading
# no further would carry only FLEET_BIND_ADDR into the compose env and reset
# every operator setting to its compose default, the exact failure this file
# prevents. Validating up front also means the refusal is reported with this
# clear message rather than as a raw sed/grep read error from whichever lookup
# happened to touch the file first (operator_setting runs before
# write_compose_env on the fleet path and would otherwise abort the script
# under set -e with an opaque "Permission denied").
require_readable_controller_env() {
  # Neither a regular path nor a symlink present. This is either the legitimate
  # "operator set nothing" case or a path that cannot be stat-ed because its
  # directory is not searchable. Tell them apart: a directory that exists but
  # has no execute bit hides whatever is at the path, so treating it as absent
  # would carry only FLEET_BIND_ADDR and reset every operator setting — the
  # failure this guard exists to prevent. Fail closed for that. A directory
  # that is genuinely missing (a fresh host that never created the file) is the
  # allowed absent case and still proceeds.
  if [ ! -e "${CONTROLLER_ENV}" ] && [ ! -L "${CONTROLLER_ENV}" ]; then
    local parent
    parent="$(dirname "${CONTROLLER_ENV}")"
    if [ -d "${parent}" ] && [ ! -x "${parent}" ]; then
      echo "ERROR: the operator settings file ${CONTROLLER_ENV} cannot be reached because its" >&2
      echo "  directory ${parent} is not searchable; refusing to deploy with every operator" >&2
      echo "  setting reset to its default." >&2
      exit 1
    fi
    return 0
  fi
  if [ ! -f "${CONTROLLER_ENV}" ]; then
    echo "ERROR: the operator settings file ${CONTROLLER_ENV} exists but is not a regular" >&2
    echo "  file; refusing to deploy with every operator setting reset to its default." >&2
    exit 1
  fi
  if [ ! -r "${CONTROLLER_ENV}" ]; then
    echo "ERROR: could not read the operator settings file ${CONTROLLER_ENV};" >&2
    echo "  refusing to deploy with every operator setting reset to its default." >&2
    exit 1
  fi
}

# operator_setting KEY: the last value KEY is assigned in the operator settings
# file, or empty when the file has none. Used so an operator-set FLEET_BIND_ADDR
# in that file wins over detection, matching the env-var override.
operator_setting() {
  # Return empty-and-successful when the file is absent, not a non-zero exit:
  # the caller assigns this in a bare `FLEET_BIND_ADDR="$(operator_setting ...)"`
  # under `set -e`, where a failing command substitution aborts the script
  # before detection can run.
  [ -f "${CONTROLLER_ENV}" ] || return 0
  sed -n "s/^$1=//p" "${CONTROLLER_ENV}" | tail -1
}

persisted_fleet_bind_addr() {
  [ -f "${COMPOSE_ENV_FILE}" ] && sed -n 's/^FLEET_BIND_ADDR=//p' "${COMPOSE_ENV_FILE}" | tail -1
}

# Both branches below read the operator settings file (operator_setting and
# write_compose_env). Validate it once, before either does, so an unreadable or
# non-regular file fails closed with a clear message instead of an opaque read
# error. --agents-only touches neither branch and so never needs the file.
if [ "${AGENTS_ONLY}" = false ]; then
  require_readable_controller_env
fi

if [ "${AGENTS_ONLY}" = false ] && [ "${FLEET_SERVICES_SELECTED}" = true ]; then
  for secret_pair in "fleet-db-password:${FLEET_DB_DATA_DIR}" "grafana-admin-password:${FLEET_GRAFANA_DATA_DIR}"; do
    secret="${secret_pair%%:*}"
    data_dir="${secret_pair#*:}"
    # `-s`, not `-f`: a zero-byte file (e.g. from an interrupted write) must
    # be treated exactly like a missing one, not like a present-but-blank
    # password. Postgres's POSTGRES_PASSWORD_FILE rejects an empty file
    # outright, so falling through to the chmod-only path below would leave
    # the service unable to start instead of regenerating or failing closed.
    if [ ! -s "$SECRETS_DIR/$secret" ]; then
      # A non-empty data directory with no matching secret file means the
      # service already initialized with a password we no longer have:
      # Postgres and Grafana both bake the credential into their state at
      # first start, so minting a new one here would not match it and would
      # turn the next rebuild into an authentication outage. Fail closed
      # instead of silently generating a value that cannot possibly work.
      if [ -d "$data_dir" ] && [ -n "$(ls -A "$data_dir" 2>/dev/null)" ]; then
        echo "ERROR: $SECRETS_DIR/$secret is missing, but $data_dir already" >&2
        echo "  contains initialized state. Generating a new password here would not" >&2
        echo "  match the credential already baked into that service and would break" >&2
        echo "  authentication on the next start. Restore the original secret file, or" >&2
        echo "  rotate the credential explicitly (change it inside the running service" >&2
        echo "  first, then write the matching value to $SECRETS_DIR/$secret)." >&2
        exit 1
      fi
      echo "Generating $secret..."
      mkdir -p "$SECRETS_DIR"
      openssl rand -hex 24 > "$SECRETS_DIR/$secret"
      echo "Written to $SECRETS_DIR/$secret"
    fi
    # Enforced unconditionally, not only on the create branch above: a
    # secret left over from before this mode was enforced, or loosened by
    # some other process, must not silently stay group/world-readable.
    chmod 600 "$SECRETS_DIR/$secret"
  done
  mkdir -p "${FLEET_DB_DATA_DIR}" "${FLEET_GRAFANA_DATA_DIR}"

  # The fleet services publish only on the tailnet address. Detect it unless
  # the operator set FLEET_BIND_ADDR (127.0.0.1 is the value for a machine
  # without Tailscale, where nothing else should reach them anyway). No
  # address at all is a hard stop: the compose file refuses to start the
  # stack without one, and silently binding to every interface is exactly
  # what the fleet design forbids.
  # An operator value set in the settings file wins over detection, just as an
  # exported FLEET_BIND_ADDR does (the guard above already honours that): the
  # operator declares the address once, in the file that survives a deploy.
  if [ -z "${FLEET_BIND_ADDR:-}" ]; then
    FLEET_BIND_ADDR="$(operator_setting FLEET_BIND_ADDR)"
  fi
  if [ -z "${FLEET_BIND_ADDR:-}" ]; then
    if command -v tailscale >/dev/null 2>&1; then
      FLEET_BIND_ADDR="$(tailscale ip -4 2>/dev/null | head -1 || true)"
    fi
    if [ -z "${FLEET_BIND_ADDR:-}" ] && [ -x /Applications/Tailscale.app/Contents/MacOS/Tailscale ]; then
      FLEET_BIND_ADDR="$(/Applications/Tailscale.app/Contents/MacOS/Tailscale ip -4 2>/dev/null | head -1 || true)"
    fi
    if [ -z "${FLEET_BIND_ADDR:-}" ]; then
      # Tailscale's CGNAT range, 100.64.0.0/10, is the only 100.x address a
      # host normally carries.
      FLEET_BIND_ADDR="$(ifconfig 2>/dev/null | awk '/inet 100\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\./{print $2; exit}' || true)"
    fi
  fi
  if [ -z "${FLEET_BIND_ADDR:-}" ]; then
    echo "ERROR: no tailnet address found for the fleet services." >&2
    echo "  Set FLEET_BIND_ADDR to this host's Tailscale IPv4 address (or to 127.0.0.1 on a host" >&2
    echo "  without Tailscale) and run again. The fleet-db and fleet-grafana ports are never" >&2
    echo "  published on every interface." >&2
    exit 1
  fi
  # An operator override can undo the guarantee the detection above exists
  # to provide; reject a wildcard address explicitly rather than letting a
  # typo (or a deliberate but mistaken value) publish these ports everywhere.
  case "${FLEET_BIND_ADDR}" in
    0.0.0.0|::|"::0"|"[::]")
      echo "ERROR: FLEET_BIND_ADDR=${FLEET_BIND_ADDR} is a wildcard address." >&2
      echo "  fleet-db and fleet-grafana must bind to a specific address (this host's" >&2
      echo "  tailnet address, or 127.0.0.1 on a host without Tailscale), never to every" >&2
      echo "  interface. Set FLEET_BIND_ADDR to a non-wildcard value." >&2
      exit 1
      ;;
  esac
  export FLEET_BIND_ADDR
  write_compose_env "${FLEET_BIND_ADDR}"
  echo "Fleet services will bind to ${FLEET_BIND_ADDR}"
elif [ "${AGENTS_ONLY}" = false ]; then
  # docker compose interpolates every service definition in the file before
  # selecting which ones to build/start, even for a single named non-fleet
  # service, so the fleet ports' mandatory ${FLEET_BIND_ADDR:?} still needs a
  # value here even though fleet-db/fleet-grafana are not being touched.
  # An operator value wins, then the address a full rebuild persisted; only a
  # host that never ran a full rebuild falls back to loopback, and that value
  # is never used to publish anything in this branch. The compose env file is
  # still rewritten from the operator settings so this service sees them too.
  export FLEET_BIND_ADDR="${FLEET_BIND_ADDR:-$(operator_setting FLEET_BIND_ADDR)}"
  export FLEET_BIND_ADDR="${FLEET_BIND_ADDR:-$(persisted_fleet_bind_addr)}"
  export FLEET_BIND_ADDR="${FLEET_BIND_ADDR:-127.0.0.1}"
  write_compose_env "${FLEET_BIND_ADDR}"
fi

# ── Maven build (needed by both controller and agent images) ───────

NEEDS_BUILD=false

# An --images deploy builds nothing: its images were built by the rehearsal.
if [ -n "${IMAGES_MANIFEST}" ]; then
  NEEDS_BUILD=false
elif [ "${AGENTS_ONLY}" = true ] || [ "${AGENTS}" = true ]; then
  NEEDS_BUILD=true
elif [ ${#SERVICES[@]} -eq 0 ] || printf '%s\n' "${SERVICES[@]}" | grep -qwE "flowtree-controller|ar-manager"; then
  NEEDS_BUILD=true
fi

if [ "${NEEDS_BUILD}" = true ]; then
  echo "Building flowtree module..."
  # Use `install` (not `package`) so each upstream module's freshly built jar
  # lands in ~/.m2 before `dependency:copy-dependencies` pulls from there.
  # `package` leaves the jars in each module's target/ dir but does not install
  # them, so the dependency copy would pick up stale cached jars and the agent
  # image would run with outdated transitive code.
  mvn install -pl flowtree/runtime -am -DskipTests
  # `dependency:copy-dependencies` with `-pl <module>` resolves
  # -DoutputDirectory relative to the module's basedir, not the reactor cwd —
  # passing `flowtree/runtime/target/dependency` would create
  # `flowtree/runtime/flowtree/runtime/target/dependency/` and the
  # controller/agent Dockerfile COPY would fail with "no such file or
  # directory". Use an absolute path to pin it to the expected location.
  mvn dependency:copy-dependencies -pl flowtree/runtime \
      -DoutputDirectory="$(pwd)/flowtree/runtime/target/dependency"
fi

# ── Safe replacement of running containers ─────────────────────────
#
# A deploy must not take the running stack down until it is as sure as it
# can be that the new one will come up. Three things provide that:
#
#   1. Every image — controller stack and agent pool — is built before any
#      container is stopped, so a failed build leaves everything running.
#   2. The new controller-stack images are started first in an isolated
#      compose project (preflight_controller_stack): no published ports,
#      throwaway state, and an empty workstream configuration, so it cannot
#      reach Slack, take agent connections, or touch live data. It must pass
#      every healthcheck before the real stack is touched.
#   3. The real swap waits for every service to be running and healthy
#      (`up --wait`). If it is not, the images that were running before the
#      deploy are re-tagged and started again (swap_stack/rollback_stack).
#
# The preflight cannot prove the new images work against the live
# configuration and data; the rollback covers what it cannot.

CONTROLLER_COMPOSE="flowtree/runtime/controller/docker-compose.yml"
AGENT_COMPOSE="flowtree/runtime/agent/docker-compose.yml"
# Seconds `up --wait` allows every service to become healthy, for the
# preflight, the swap and a rollback alike.
DEPLOY_WAIT_TIMEOUT="${DEPLOY_WAIT_TIMEOUT:-6000}"
# Host paths the preflight shares read-only (or, for the model cache, as a
# download cache only). They match the mounts in ${CONTROLLER_COMPOSE}.
HOST_FLOWTREE_DIR="${FLOWTREE_HOST_DIR}"

# compose_project FILE: the compose project name FILE runs under, which is
# also the prefix of the image names compose gives the services it builds.
compose_project() {
  local name="${COMPOSE_PROJECT_NAME:-}"
  [ -z "${name}" ] || { echo "${name}"; return 0; }
  name="$(docker compose -f "$1" config 2>/dev/null | sed -n 's/^name: *//p' | head -1 || true)"
  echo "${name:-$(basename "$(dirname "$1")")}"
}

# snapshot_running FILE OUT [SERVICES...]: record "<service> <image ref>
# <image id>" for every running container of FILE (or of the named
# services) in OUT, so swap_stack can restore exactly what was running.
snapshot_running() {
  local file="$1" out="$2" id
  shift 2
  : > "${out}"
  for id in $(docker compose -f "${file}" ps -q ${@+"$@"} 2>/dev/null || true); do
    docker inspect -f '{{index .Config.Labels "com.docker.compose.service"}} {{.Config.Image}} {{.Image}}' \
      "${id}" >> "${out}" 2>/dev/null || true
  done
}

# rollback_stack FILE SNAPSHOT LABEL: point each image ref recorded in
# SNAPSHOT back at the image it named before the deploy, and recreate those
# services from it.
rollback_stack() {
  local file="$1" snapshot="$2" label="$3" service ref id
  local services=()
  local retag_failed=false
  if [ ! -s "${snapshot}" ]; then
    echo "ERROR: nothing of the ${label} was running before this deploy, so there is" >&2
    echo "  no previous version to restore." >&2
    return 0
  fi
  while read -r service ref id; do
    if [ -z "${service}" ] || [ -z "${ref}" ] || [ -z "${id}" ]; then
      continue
    fi
    # Fail closed: a service whose ref cannot be pointed back at its previous
    # image is NOT recreated, because `up --no-build` would otherwise resolve
    # that ref to the just-built image the swap failed on and bring the broken
    # version back up while this function reported success.
    if docker tag "${id}" "${ref}"; then
      services+=("${service}")
    else
      echo "ERROR: could not re-tag ${ref} to its previous image ${id}; ${service} will" >&2
      echo "  not be recreated and needs manual attention." >&2
      retag_failed=true
    fi
  done < "${snapshot}"
  # With no service successfully re-tagged there is nothing to restore, and an
  # empty service list would make `up` recreate EVERY service in the file from
  # the just-built broken images. Stop here instead and report it, exactly as
  # the retag_failed branch below would.
  if [ "${#services[@]}" -eq 0 ]; then
    echo "ERROR: none of the previous ${label} images could be restored; the stack" >&2
    echo "  needs manual attention." >&2
    docker compose -f "${file}" ps -a >&2 || true
    return 0
  fi
  echo "Restoring the previous ${label}: ${services[*]}" >&2
  if docker compose -f "${file}" up -d --force-recreate --no-build \
      --wait --wait-timeout "${DEPLOY_WAIT_TIMEOUT}" "${services[@]}" \
      && [ "${retag_failed}" = false ]; then
    echo "The previous ${label} is running again." >&2
  else
    echo "ERROR: the previous ${label} did not come back either; it needs manual attention." >&2
    docker compose -f "${file}" ps -a >&2 || true
  fi
}

# swap_stack FILE SNAPSHOT LABEL [UP ARGS...]: recreate FILE's containers
# from the new images and wait until they are running and healthy. On
# failure, print their state and logs, restore SNAPSHOT, and exit non-zero.
swap_stack() {
  local file="$1" snapshot="$2" label="$3"
  shift 3
  if docker compose -f "${file}" up -d --force-recreate \
      --wait --wait-timeout "${DEPLOY_WAIT_TIMEOUT}" ${@+"$@"}; then
    return 0
  fi
  echo "ERROR: the new ${label} did not become healthy within ${DEPLOY_WAIT_TIMEOUT}s." >&2
  docker compose -f "${file}" ps -a >&2 || true
  docker compose -f "${file}" logs --no-color --tail 100 >&2 || true
  rollback_stack "${file}" "${snapshot}" "${label}"
  exit 1
}

# preflight_controller_stack: start the newly built controller-stack images
# (those of PREFLIGHT_SERVICES that this run selected) in an isolated compose
# project and require every one to pass its healthcheck. The project is torn
# down whatever the outcome. On failure the deploy stops here, with nothing
# running replaced.
preflight_controller_stack() {
  local selected=() service
  for service in "${PREFLIGHT_SERVICES[@]}"; do
    if [ ${#SERVICES[@]} -eq 0 ] || printf '%s\n' "${SERVICES[@]}" | grep -qx "${service}"; then
      selected+=("${service}")
    fi
  done
  if [ ${#selected[@]} -eq 0 ]; then
    return 0
  fi

  local project preflight_project dir status=0
  project="$(compose_project "${CONTROLLER_COMPOSE}")"
  preflight_project="${project}-preflight"
  dir="$(mktemp -d "${PREFLIGHT_TMP_ROOT:-/tmp}/flowtree-preflight.XXXXXX")"
  mkdir -p "${dir}/memory-data" "${dir}/tracker" "${dir}/controller" "${dir}/manager-state"
  # An empty workstream list: the controller starts with no Slack
  # workspaces, no GitHub organisations and nothing to schedule.
  printf 'workstreams: []\n' > "${dir}/controller/workstreams.yaml"
  # A rehearsal runs on a machine with no stack state; the shared read-only
  # mounts below must still exist. The deploy host already has them.
  # ar-manager refuses to start without a token file, so a rehearsal makes a
  # throwaway one; the preflight publishes no ports, so it reaches nothing.
  if [ "${REHEARSE}" = true ]; then
    mkdir -p "${HOST_FLOWTREE_DIR}/manager" "${HOST_FLOWTREE_DIR}/memory-data/model-cache" "${SECRETS_DIR}"
    if [ ! -s "${HOST_FLOWTREE_DIR}/manager/manager-tokens.json" ]; then
      AR_MANAGER_TOKEN_FILE="${HOST_FLOWTREE_DIR}/manager/manager-tokens.json" \
        tools/mcp/manager/generate-token.sh rehearsal read >/dev/null
    fi
  fi

  # Each service runs the image just built for the real project, never
  # rebuilds or pulls, publishes nothing, and keeps its writable state in
  # ${dir}. `!reset`/`!override` replace the base file's lists instead of
  # merging into them.
  cat > "${dir}/override.yml" <<EOF
services:
  ar-memory:
    image: ${project}-ar-memory
    pull_policy: never
    restart: "no"
    ports: !reset []
    volumes: !override
      - ${dir}/memory-data:/data
      - ${HOST_FLOWTREE_DIR}/memory-data/model-cache:/data/model-cache
  ar-tracker:
    image: ${project}-ar-tracker
    pull_policy: never
    restart: "no"
    ports: !reset []
    volumes: !override
      - ${dir}/tracker:/data
  flowtree-controller:
    image: ${project}-flowtree-controller
    pull_policy: never
    restart: "no"
    ports: !reset []
    volumes: !override
      - ${dir}/controller:/config
      - ${SECRETS_DIR}:/secrets:ro
  ar-manager:
    image: ${project}-ar-manager
    pull_policy: never
    restart: "no"
    ports: !reset []
    volumes: !override
      - ${HOST_FLOWTREE_DIR}/manager:/config:ro
      - ${SECRETS_DIR}:/secrets:ro
      - ${dir}/manager-state:/state
EOF

  local preflight=(docker compose -p "${preflight_project}" -f "${CONTROLLER_COMPOSE}" -f "${dir}/override.yml")
  echo "Preflight: starting the new images in the isolated project ${preflight_project}: ${selected[*]}"
  "${preflight[@]}" up -d --no-build --wait --wait-timeout "${DEPLOY_WAIT_TIMEOUT}" "${selected[@]}" \
    || status=$?
  # The new ar-manager must carry its documentation corpus: without it the
  # server starts and passes its healthcheck but answers consult from nothing.
  # The deploy workflow checks the live stack the same way after the swap.
  if [ "${status}" -eq 0 ] && printf '%s\n' "${selected[@]}" | grep -qx ar-manager; then
    local docs
    # The find command runs inside the container, so AR_DOCS_DIR must stay
    # unexpanded here and be resolved by the container's shell.
    # shellcheck disable=SC2016
    docs="$("${preflight[@]}" exec -T ar-manager sh -c \
      'find "$AR_DOCS_DIR" -name "*.md" -o -name "*.html" | wc -l' 2>/dev/null | tr -d '[:space:]' || true)"
    echo "Preflight: ${docs:-0} documentation files in the new ar-manager image"
    if [ "${docs:-0}" -lt 50 ]; then
      echo "ERROR: the new ar-manager image has no usable documentation corpus (${docs:-0} files)." >&2
      status=1
    fi
  fi
  if [ "${status}" -ne 0 ]; then
    "${preflight[@]}" ps -a >&2 || true
    "${preflight[@]}" logs --no-color --tail 100 >&2 || true
  fi
  "${preflight[@]}" down -v --remove-orphans >/dev/null 2>&1 \
    || echo "WARNING: could not remove the preflight project ${preflight_project}" >&2
  rm -rf "${dir}" 2>/dev/null || true

  if [ "${status}" -ne 0 ]; then
    echo "ERROR: the new controller-stack images did not pass the preflight." >&2
    echo "  Nothing running was stopped or replaced; the current stack is untouched." >&2
    exit 1
  fi
  echo "Preflight passed: ${selected[*]}"
}

# ── Controller stack ───────────────────────────────────────────────
#
# `build --no-cache` followed by `up --force-recreate` is the only
# reliable way to get a fresh deploy. Plain `up -d --build` reuses
# cached COPY layers if Docker decides the source mtimes are
# unchanged, which can silently ship a stale JAR or stale bundled
# tool source. We hit exactly that bug shipping the ar-secrets
# Python source — the rebuild "succeeded" but the running image was
# the previous one. Always-fresh defaults are worth the few extra
# seconds of cold build per deploy.

# transfer_manifest_images: pull every image of the manifest by its digest,
# require each to carry exactly that digest, and only then give each the name
# the compose project runs it under. A failed or partial transfer exits here,
# before the preflight, with nothing running stopped or replaced: a running
# container references its image by id, never by the name retagged here.
transfer_manifest_images() {
  local project index ref repo digest
  project="$(compose_project "${CONTROLLER_COMPOSE}")"
  echo "Transferring the rehearsed images of ${IMAGE_COMMIT}..."
  for index in "${!IMAGE_REFS[@]}"; do
    if ! docker pull "${IMAGE_REFS[${index}]}"; then
      echo "ERROR: could not transfer ${IMAGE_REFS[${index}]}." >&2
      echo "  Nothing running was stopped or replaced; the current stack is untouched." >&2
      exit 1
    fi
  done
  for index in "${!IMAGE_REFS[@]}"; do
    ref="${IMAGE_REFS[${index}]}"
    repo="${ref%@*}"
    digest="$(repo_digest_of "${ref}" "${repo}")"
    if [ "${digest}" != "${ref}" ]; then
      echo "ERROR: the image transferred for ${IMAGE_SERVICES[${index}]} is not the digest the" >&2
      echo "  rehearsal of ${IMAGE_COMMIT} recorded (${ref}); refusing to deploy it." >&2
      echo "  Nothing running was stopped or replaced; the current stack is untouched." >&2
      exit 1
    fi
  done
  for index in "${!IMAGE_REFS[@]}"; do
    docker tag "${IMAGE_REFS[${index}]}" "${project}-${IMAGE_SERVICES[${index}]}"
  done
}

# verify_running_manifest_images: after the swap, require every service of the
# manifest to run, from exactly the image its digest names.
verify_running_manifest_images() {
  local index id running expected
  for index in "${!IMAGE_REFS[@]}"; do
    id="$(docker compose -f "${CONTROLLER_COMPOSE}" ps -q "${IMAGE_SERVICES[${index}]}" 2>/dev/null | head -1 || true)"
    running=""
    if [ -n "${id}" ]; then
      running="$(docker inspect -f '{{.Image}}' "${id}" 2>/dev/null || true)"
    fi
    expected="$(docker image inspect -f '{{.Id}}' "${IMAGE_REFS[${index}]}" 2>/dev/null || true)"
    if [ -z "${running}" ] || [ "${running}" != "${expected}" ]; then
      echo "ERROR: ${IMAGE_SERVICES[${index}]} is not running the rehearsed image ${IMAGE_REFS[${index}]}." >&2
      return 1
    fi
  done
  echo "Every controller-stack service runs the rehearsed image of ${IMAGE_COMMIT}."
}

# record_deployed_manifest: keep the manifest just deployed as current.manifest
# and the one it replaced as previous.manifest, so a rollback to the digests
# deployed before is one command: rebuild.sh --images=<dir>/previous.manifest.
record_deployed_manifest() {
  local dir="${FLOWTREE_HOST_DIR}/deploy"
  mkdir -p "${dir}"
  cp "${IMAGES_SNAPSHOT}" "${dir}/incoming.manifest.tmp"
  if [ -f "${dir}/current.manifest" ] && ! cmp -s "${dir}/current.manifest" "${dir}/incoming.manifest.tmp"; then
    mv "${dir}/current.manifest" "${dir}/previous.manifest"
  fi
  mv "${dir}/incoming.manifest.tmp" "${dir}/current.manifest"
  rm -f "${IMAGES_SNAPSHOT}"
  echo "Deployed images recorded in ${dir}/current.manifest; roll back with" \
    "flowtree/runtime/rebuild.sh --images=${dir}/previous.manifest"
}

if [ -n "${IMAGES_MANIFEST}" ]; then
  transfer_manifest_images
elif [ "${AGENTS_ONLY}" = false ]; then
  # The ar-manager image records which commit its documentation corpus and
  # snapshot index were built from (the CORPUS_COMMIT build argument in
  # docker-compose.yml). The build context excludes .git/, so the commit is
  # read here. A caller may set CORPUS_COMMIT itself; outside a git checkout
  # it stays unset and the image records "unknown".
  if [ -z "${CORPUS_COMMIT:-}" ]; then
    CORPUS_COMMIT="$(git rev-parse HEAD 2>/dev/null || true)"
  fi
  export CORPUS_COMMIT
  # The snapshot index also records when each file last changed, so consult
  # can treat a note about a since-rewritten file as history. The window must
  # equal PATH_DATES_WINDOW_DAYS in snapshot_index.py (test_dockerfile_packaging
  # checks it); outside a checkout the file is empty and no dates are recorded.
  PATH_DATES_FILE="tools/mcp/manager/snapshot-path-dates.txt"
  git log --since=90.days.ago --format=@%aI --name-only --no-renames \
    > "${PATH_DATES_FILE}" 2>/dev/null || : > "${PATH_DATES_FILE}"
  # Build only. Nothing running is stopped until every image of this deploy
  # (the agent pool's too) has been built and the new controller images have
  # passed the preflight — see "Swap" below.
  if [ ${#SERVICES[@]} -eq 0 ]; then
    echo "Building all controller-stack images (cache=${USE_CACHE})..."
    docker compose -f "${CONTROLLER_COMPOSE}" build ${NO_CACHE_FLAG} --pull
  else
    echo "Building (cache=${USE_CACHE}): ${SERVICES[*]}"
    docker compose -f "${CONTROLLER_COMPOSE}" build ${NO_CACHE_FLAG} --pull "${SERVICES[@]}"
  fi
fi

# ── Local LLM server (opt-in via --with-llm) ───────────────────────
#
# Provisions an ollama daemon on the host and pulls a coding-capable
# model. The agent containers reach it via host.docker.internal on
# macOS / Windows Docker Desktop; on Linux you need to expose the host
# differently (e.g. add `--add-host=host.docker.internal:host-gateway`
# to the agent compose file or set OLLAMA_HOST_OVERRIDE to your LAN IP).
#
# All state lives under $HOME/.ollama (managed by ollama itself); this
# script never writes to system-owned paths.

LLM_MODEL="${LLM_MODEL:-qwen3-coder:30b}"
LLM_PORT="${LLM_PORT:-11434}"

if [ "${WITH_LLM}" = true ]; then
  echo "── LLM server (--with-llm) ─────────────────────────────────"

  if ! command -v ollama >/dev/null 2>&1; then
    echo "ERROR: ollama is not installed or not on PATH."
    echo "  Install from https://ollama.ai or pass --with-llm only on a"
    echo "  machine that already has it. For llama.cpp or other"
    echo "  OpenAI-compatible servers, omit --with-llm and set"
    echo "  OPENCODE_PROVIDER_URL directly in ${AGENT_ENV}."
    exit 1
  fi

  # Probe whether something is already listening on the requested port.
  # Tolerant: curl exits non-zero if no listener, which is what we want.
  if curl -sS --max-time 2 "http://127.0.0.1:${LLM_PORT}/api/tags" >/dev/null 2>&1; then
    echo "ollama already responding on :${LLM_PORT} — leaving it running"
  else
    echo "Starting ollama serve on :${LLM_PORT}..."
    mkdir -p "${HOME}/.ollama"
    OLLAMA_HOST="127.0.0.1:${LLM_PORT}" nohup ollama serve \
        >"${HOME}/.ollama/server.log" 2>&1 &
    # Wait for the server to become reachable. Short polls; ollama
    # comes up in well under a second on a warm install.
    for _ in 1 2 3 4 5 6 7 8 9 10; do
      if curl -sS --max-time 2 "http://127.0.0.1:${LLM_PORT}/api/tags" \
          >/dev/null 2>&1; then
        break
      fi
      sleep 1
    done
    if ! curl -sS --max-time 2 "http://127.0.0.1:${LLM_PORT}/api/tags" \
        >/dev/null 2>&1; then
      echo "ERROR: ollama did not become reachable on :${LLM_PORT} within 10s."
      echo "  Check ${HOME}/.ollama/server.log for details."
      exit 1
    fi
    echo "ollama is up on :${LLM_PORT}"
  fi

  # Detect whether the requested model is already present. `ollama list`
  # prints tab-separated NAME ... lines; grep tolerates the colon form.
  if OLLAMA_HOST="127.0.0.1:${LLM_PORT}" ollama list 2>/dev/null \
      | awk 'NR>1 {print $1}' \
      | grep -Fxq "${LLM_MODEL}"; then
    echo "Model already present: ${LLM_MODEL}"
  else
    echo "Pulling model: ${LLM_MODEL} (this can take several minutes for first run)..."
    OLLAMA_HOST="127.0.0.1:${LLM_PORT}" ollama pull "${LLM_MODEL}"
  fi

  # Compute the URL that the *agent containers* should use to reach the
  # host's ollama. On Docker Desktop (macOS / Windows) host.docker.internal
  # is the well-known alias; on Linux it requires the
  # --add-host=host.docker.internal:host-gateway compose option, so we
  # let operators override the URL explicitly via OLLAMA_HOST_OVERRIDE.
  OLLAMA_AGENT_URL="${OLLAMA_HOST_OVERRIDE:-http://host.docker.internal:${LLM_PORT}/v1}"
  echo "Agent containers will use OPENCODE_PROVIDER_URL=${OLLAMA_AGENT_URL}"

  # Persist OPENCODE_* values into the agent env file so subsequent runs
  # without --with-llm still point at the same endpoint. Existing keys
  # are replaced in place; other operator-set values are preserved.
  mkdir -p "$(dirname "${AGENT_ENV}")"
  # Owner-only when created here: the host installers refuse an env file
  # other accounts can read, and the operator adds credentials to it.
  (umask 077 && touch "${AGENT_ENV}")
  set_env_var() {
    local key="$1" value="$2"
    if grep -q "^${key}=" "${AGENT_ENV}"; then
      # macOS sed needs -i ''; Linux sed needs -i without arg. Use a
      # rewrite-via-temp-file approach that works on both.
      local tmp
      tmp="$(mktemp)"
      awk -v k="${key}" -v v="${value}" '
        BEGIN { kp = k "=" }
        index($0, kp) == 1 { print kp v; next }
        { print }
      ' "${AGENT_ENV}" > "${tmp}"
      mv "${tmp}" "${AGENT_ENV}"
    else
      printf '%s=%s\n' "${key}" "${value}" >> "${AGENT_ENV}"
    fi
  }
  set_env_var OPENCODE_PROVIDER_URL "${OLLAMA_AGENT_URL}"
  set_env_var OPENCODE_API_KEY ""
  # We intentionally do NOT write OPENCODE_DEFAULT_MODEL. The OpencodeRunner
  # falls back to the literal alias "default", which works with llama.cpp
  # (it ignores the model field on the wire) but NOT with ollama, which
  # dispatches by name. Operators using the ollama path provisioned here
  # must add the matching key to ${AGENT_ENV} themselves, e.g.
  #     OPENCODE_DEFAULT_MODEL=${LLM_MODEL}
  # See flowtree/docs/operations/OPENCODE.md for context.
  echo ""
  echo "NOTE: ollama dispatches by model name, but OPENCODE_DEFAULT_MODEL was"
  echo "      NOT written automatically. Add the following line to ${AGENT_ENV}"
  echo "      so jobs without an explicit model field reach this ollama pull:"
  echo "          OPENCODE_DEFAULT_MODEL=${LLM_MODEL}"
  echo "      Then restart the host Server so its container Nodes forward the"
  echo "      new settings (rerun flowtree/runtime/agent/macos/install.sh or"
  echo "      flowtree/runtime/agent/linux/install.sh)."
fi

# ── Agent worker image ─────────────────────────────────────────────
#
# The image is what a host Server's docker/colima Node starts once per job;
# its entrypoint runs one CodingAgentJobWorker and exits. Building it here
# proves it builds (the rehearsal relies on this) before anything running is
# replaced. No agent credentials are needed: no agent runs on this daemon.

# An --images deploy builds no image at all: the rehearsal of its commit built
# this one, and each host install builds it into the daemons its Nodes use.
if [ -z "${IMAGES_MANIFEST}" ] && { [ "${AGENTS}" = true ] || [ "${AGENTS_ONLY}" = true ]; }; then
  echo "Building the agent worker image (cache=${USE_CACHE})..."
  docker compose -f "${AGENT_COMPOSE}" build ${NO_CACHE_FLAG} --pull
fi

# ── Preflight ──────────────────────────────────────────────────────
#
# Every image is built. Before anything running is stopped, prove the new
# controller-stack images start and pass their healthchecks.

if [ "${AGENTS_ONLY}" = false ]; then
  preflight_controller_stack
fi

# A rehearsal ends here: everything a deploy builds was built, and the new
# controller-stack images passed the same preflight a deploy requires.
if [ "${REHEARSE}" = true ]; then
  echo "Rehearsal passed: every image built and the preflight passed; nothing running was touched."
  exit 0
fi

# ── Swap ───────────────────────────────────────────────────────────
#
# Only now is anything running replaced. Each swap waits for its services
# to be running and healthy, and on failure restores the images that were
# running before this deploy (see swap_stack).

if [ "${AGENTS_ONLY}" = false ]; then
  CONTROLLER_SNAPSHOT="$(mktemp)"
  snapshot_running "${CONTROLLER_COMPOSE}" "${CONTROLLER_SNAPSHOT}" ${SERVICES[@]+"${SERVICES[@]}"}
  echo "Replacing the controller stack..."
  if [ -n "${IMAGES_MANIFEST}" ]; then
    swap_stack "${CONTROLLER_COMPOSE}" "${CONTROLLER_SNAPSHOT}" "controller stack" --no-build
    if ! verify_running_manifest_images; then
      rollback_stack "${CONTROLLER_COMPOSE}" "${CONTROLLER_SNAPSHOT}" "controller stack"
      exit 1
    fi
    record_deployed_manifest
  else
    swap_stack "${CONTROLLER_COMPOSE}" "${CONTROLLER_SNAPSHOT}" "controller stack" ${SERVICES[@]+"${SERVICES[@]}"}
  fi
  rm -f "${CONTROLLER_SNAPSHOT}"
fi

if [ "${AGENTS}" = true ] || [ "${AGENTS_ONLY}" = true ]; then
  # The agent compose project no longer defines a long-running service, so
  # --remove-orphans removes the flowtree-agent-N Server containers an older
  # deploy started. Nothing is started in their place: a host Server's
  # container Nodes start one container per job.
  echo "Retiring the Server-in-a-container agent pool..."
  docker compose -f "${AGENT_COMPOSE}" down --remove-orphans
fi

# ── Reclaim superseded images and build cache ──────────────────────
#
# Every deploy builds with --no-cache --pull and recreates the containers,
# so the images it replaced are left untagged and each build writes a fresh
# set of BuildKit cache records. None of that is ever reused, and on Docker
# Desktop it all lives on the same fixed-size VM disk as every container's
# writable layer — which is where agents clone, build and test. Left alone
# it filled that disk and agents failed with "No space left on device".
#
# `image prune` removes only dangling (untagged) images, so nothing a
# container still runs — and no other project's tagged image — is touched.
# It frees little by itself: the superseded layers stay referenced by the
# build cache, which is what `builder prune` reclaims. The cache is trimmed
# to a budget rather than emptied, so a later --cache run still has the most
# recent layers to fall back on. BUILD_CACHE_MAX_USED_SPACE overrides it.
#
# Reached only after every build and restart above succeeded (set -e). A
# failed prune is reported but does not fail a deploy that already worked.

BUILD_CACHE_MAX_USED_SPACE="${BUILD_CACHE_MAX_USED_SPACE:-20gb}"
echo "Pruning superseded images and build cache beyond ${BUILD_CACHE_MAX_USED_SPACE}..."
docker image prune -f \
  || echo "WARNING: docker image prune failed; superseded images were not removed"
docker builder prune -f --max-used-space "${BUILD_CACHE_MAX_USED_SPACE}" \
  || echo "WARNING: docker builder prune failed; build cache was not trimmed"
docker system df || true

echo "Done."

# ── Public endpoint health check (non-fatal) ──────────────────────
#
# Verifies that the ar-manager MCP server is reachable over the PUBLIC
# internet at its Cloudflare Tunnel hostname. Purely informational —
# failures never block the script exit code.
#
# We deliberately resolve via a public DNS resolver (1.1.1.1) instead of
# the system resolver. An earlier outage went undiagnosed for hours because
# the old Tailscale Funnel ts.net name resolved to a private 100.x tailnet
# IP via MagicDNS on this host — so a local curl looked "UP" while the name
# was NXDOMAIN (and unreachable) for every external client (ChatGPT,
# claude.ai). Checking public DNS is the only way to catch that class of
# failure from the server box itself.
#
# A 401 is the HEALTHY response: the unauthenticated probe is correctly
# rejected by the bearer/OAuth layer, which proves the whole path —
# public DNS -> Cloudflare edge -> cloudflared tunnel -> ar-manager — works.

PUBLIC_HOST="${AR_MANAGER_PUBLIC_HOST:-mcp.almostrealism.ai}"

check_public_endpoint() {
  local host="${PUBLIC_HOST}"
  local url="https://${host}"

  # Require a PUBLIC DNS answer (not the system/MagicDNS resolver).
  local public_ip=""
  if command -v dig >/dev/null 2>&1; then
    public_ip="$(dig +short +time=3 @1.1.1.1 "${host}" A 2>/dev/null \
      | grep -E '^[0-9]' | head -1 || true)"
  else
    echo "Public endpoint check: SKIP — dig not found (cannot verify public DNS)"
    return 0
  fi

  if [ -z "${public_ip}" ]; then
    echo "Public endpoint check: DOWN — ${host} has no public DNS record (@1.1.1.1)"
    echo "  External clients (ChatGPT, claude.ai) cannot reach it."
    echo "  Check the Cloudflare DNS record and that the tunnel is running:"
    echo "    cloudflared tunnel info ar-manager"
    echo "    launchctl print system/com.cloudflare.cloudflared | grep -iE 'state|last exit'"
    return 0
  fi

  # Test the public edge, pinned to the publicly-resolved IP.
  local code
  code="$(curl -sS -o /dev/null -w '%{http_code}' \
    --resolve "${host}:443:${public_ip}" \
    --connect-timeout 5 --max-time 10 \
    "${url}/" 2>/dev/null || echo "000")"

  if [ "${code}" = "000" ]; then
    echo "Public endpoint check: DOWN — ${url} (${public_ip}) did not respond"
    echo "  Public DNS resolves but the edge/tunnel is not serving. Check:"
    echo "    cloudflared tunnel info ar-manager   (expect an active connector)"
  elif [ "${code}" = "401" ]; then
    echo "Public endpoint check: UP — ${url} responded HTTP 401 (auth required, as expected)"
  else
    echo "Public endpoint check: UP — ${url} responded HTTP ${code}"
  fi
}

check_public_endpoint || true
