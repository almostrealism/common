#!/usr/bin/env bash
#
# Read-only security inventory of one fleet host: what it listens on, what it
# publishes, how its firewall and tailnet are set, and which accounts hold
# root-equivalent access. It changes nothing. Run it on each host as an
# administrator (it uses sudo to name the owners of listening sockets):
#
#   tools/fleet/security-inventory.sh > inventory-$(hostname -s).txt
#
# The output names this host's addresses and accounts. It is for the
# operator, not for a public issue or pull request.

set -uo pipefail

section() { printf '\n== %s ==\n' "$1"; }
have() { command -v "$1" >/dev/null 2>&1; }
run() { printf '$ %s\n' "$*"; "$@" 2>&1 || printf '(exit %s)\n' "$?"; }

OS="$(uname -s)"
DOCKER_DAEMON_JSON="${DOCKER_DAEMON_JSON:-/etc/docker/daemon.json}"
SUDOERS_FILE="${SUDOERS_FILE:-/etc/sudoers}"
CLOUDFLARED_SYSTEM_CONFIG="${CLOUDFLARED_SYSTEM_CONFIG:-/etc/cloudflared/config.yml}"
SUDOERS_SEEN="|"

# Daemon settings that decide what the Docker daemon exposes. Anything else in
# daemon.json (registry auth, proxy URLs with credentials) is never printed.
DAEMON_NETWORK_KEYS="hosts ip bip ipv6 fixed-cidr fixed-cidr-v6 default-address-pools
iptables ip6tables userland-proxy icc userns-remap live-restore no-new-privileges tls tlsverify"

# Prints only the DAEMON_NETWORK_KEYS settings of the daemon.json on stdin.
daemon_network_settings() {
    python3 -c '
import json, sys
keys = sys.argv[1].split()
settings = json.load(sys.stdin)
shown = {key: settings[key] for key in keys if key in settings}
print(json.dumps(shown, indent=2, sort_keys=True))
print("(%d other setting(s) not shown)" % (len(settings) - len(shown)))
' "${DAEMON_NETWORK_KEYS}"
}

# Copies stdin to stdout with every URL's credentials removed: the userinfo
# ("scheme://user:pass@host" becomes "scheme://(removed)@host") and the whole
# query and fragment ("?access_token=..." and "#..." become "?(removed)"),
# since either can carry a token. Text outside URLs, indentation included, is
# kept as it is.
redact_urls() {
    awk '{
        rest = $0
        out = ""
        while (match(rest, /:\/\/[^[:space:]"'"'"']*/)) {
            url = substr(rest, RSTART, RLENGTH)
            sub(/^:\/\/[^\/?#@]*@/, "://(removed)@", url)
            if (sub(/[?#].*$/, "", url)) url = url "?(removed)"
            out = out substr(rest, 1, RSTART - 1) url
            rest = substr(rest, RSTART + RLENGTH)
        }
        print out rest
    }'
}

# Sets PROBE to "present" or "absent" according to whether the path $1 exists
# as root sees it, or to "sudo failed with exit N" when sudo itself cannot run,
# so a failed lookup is never taken for a missing file.
sudo_probe() {
    local status
    if sudo test -e "$1"; then PROBE=present; return; fi
    sudo test -e /
    status=$?
    if [ "${status}" -ne 0 ]; then
        PROBE="sudo failed with exit ${status}"
    else
        PROBE=absent
    fi
}

# Succeeds when the path $2 exists as root sees it. Otherwise prints, under the
# label $1, whether it is absent or sudo itself failed, and fails.
sudo_present() {
    sudo_probe "$2"
    case "${PROBE}" in
        present) return 0 ;;
        absent) printf -- '-- %s (not found)\n' "$1" ;;
        *) printf -- '-- %s (%s; rules NOT listed)\n' "$1" "${PROBE}" ;;
    esac
    return 1
}

# Reads the file $1 as root into SUDO_CONTENT and returns the exit status of the
# read. What sudo writes to stderr goes to the report, never into the content.
sudo_read() {
    { SUDO_CONTENT="$(sudo cat "$1" 2>&3)"; } 3>&1
}

# Runs the account lookup given by the arguments after $1 and $2, whose lines
# hold the name in field 1 and the uid in field $2 when split on the awk field
# separator $1, and prints "uid 0: <name>" for each uid 0 account. A failed
# lookup is reported, so it never reads as a host with no uid 0 accounts.
uid_zero_accounts() {
    local separator="$1" field="$2" accounts status
    shift 2
    accounts="$("$@")"
    status=$?
    if [ "${status}" -ne 0 ]; then
        printf '(%s failed with exit %s; uid 0 accounts NOT listed)\n' "$*" "${status}"
        return
    fi
    awk -F "${separator}" -v field="${field}" \
        '$field == 0 { print "uid 0: " $1 }' <<< "${accounts}"
}

# Prints every rule of the sudoers file $1 and, as sudo itself does, of each
# file it includes: "#include"/"@include" name a file, "#includedir"/
# "@includedir" a directory whose names hold no "." and do not end in "~".
# A relative path is relative to the including file; %h is the short host
# name. A "#" followed by a digit is a numeric user id, not a comment. A file
# or directory that cannot be read is reported with its exit status, so an
# incomplete inventory never reads as a complete one. What sudo writes to
# stderr goes to the report, never into the rules or directory entries.
sudoers_rules() {
    local file="$1" line kind target entry content entries status
    local include_re='^[#@]include(dir)?[[:space:]]+(.*[^[:space:]])[[:space:]]*$'
    case "${SUDOERS_SEEN}" in *"|${file}|"*) return ;; esac
    SUDOERS_SEEN="${SUDOERS_SEEN}${file}|"
    sudo_present "${file}" "${file}" || return
    sudo_read "${file}"
    status=$?
    content="${SUDO_CONTENT}"
    if [ "${status}" -ne 0 ]; then
        printf -- '-- %s (read failed with exit %s; rules NOT listed)\n%s\n' \
            "${file}" "${status}" "${content}"
        return
    fi
    printf -- '-- %s\n' "${file}"
    while IFS= read -r line; do
        line="${line#"${line%%[![:space:]]*}"}"
        if [[ "${line}" =~ ${include_re} ]]; then
            kind="${BASH_REMATCH[1]}"
            target="${BASH_REMATCH[2]}"
            target="${target#\"}"
            target="${target%\"}"
            target="${target//%h/$(hostname -s)}"
            case "${target}" in /*) ;; *) target="${file%/*}/${target}" ;; esac
            if [ -z "${kind}" ]; then
                sudoers_rules "${target}"
            elif sudo_present "${target}/" "${target}"; then
                { entries="$(sudo ls -1 -- "${target}/" 2>&3)"; status=$?; } 3>&1
                if [ "${status}" -ne 0 ]; then
                    printf -- '-- %s/ (list failed with exit %s; rules NOT listed)\n%s\n' \
                        "${target}" "${status}" "${entries}"
                    continue
                fi
                while IFS= read -r entry; do
                    case "${entry}" in '' | *.* | *~) continue ;; esac
                    sudoers_rules "${target}/${entry}"
                done <<< "${entries}"
            fi
            continue
        fi
        case "${line}" in
            '' | '#' | '#'[!0-9]*) ;;
            *) printf '%s\n' "${line}" ;;
        esac
    done <<< "${content}"
}

section "Host"
run uname -srm
run hostname

section "Addresses"
if [ "${OS}" = Linux ]; then
    run ip -brief address
    run ip route
else
    ifconfig | awk '/^[a-z]/ { iface = $1 } $1 == "inet" || $1 == "inet6" { print iface, $2 }'
    run route -n get default
fi

section "Listening sockets (TCP and UDP)"
if [ "${OS}" = Linux ]; then
    run sudo ss -Htulnp
else
    run sudo lsof -nP -iTCP -sTCP:LISTEN
    run sudo lsof -nP -iUDP
fi

section "Container ports"
if have docker; then
    # Warnings (e.g. DOCKER_HOST overriding the context) go to the report, not into the names.
    { contexts="$(docker context ls --format '{{.Name}}' 2>&3)"; status=$?; } 3>&1
    if [ "${status}" -ne 0 ]; then
        printf '(docker context ls failed with exit %s; container ports NOT listed)\n' "${status}"
    elif [ -z "${contexts}" ]; then
        echo "(no docker contexts; container ports NOT listed)"
    else
        while IFS= read -r context; do
            [ -n "${context}" ] || continue
            printf -- '-- docker context %s\n' "${context}"
            docker --context "${context}" ps --format '{{.Names}}\t{{.Ports}}' 2>&1 \
                || printf '(exit %s; container ports NOT listed)\n' "$?"
        done <<< "${contexts}"
    fi
    if [ "${OS}" = Linux ]; then
        sudo_probe "${DOCKER_DAEMON_JSON}"
        case "${PROBE}" in
            absent) ;;
            present)
                printf '$ network settings of %s\n' "${DOCKER_DAEMON_JSON}"
                if ! have python3; then
                    echo "(python3 not installed; not printed, since it may hold credentials)"
                elif sudo_read "${DOCKER_DAEMON_JSON}"; then
                    daemon_network_settings <<< "${SUDO_CONTENT}" 2>/dev/null \
                        || echo "(not valid JSON; not printed)"
                else
                    printf '(read failed with exit %s; network settings NOT listed)\n' "$?"
                fi
                ;;
            *) printf '(%s; network settings of %s NOT listed)\n' "${PROBE}" "${DOCKER_DAEMON_JSON}" ;;
        esac
    fi
else
    echo "docker not installed"
fi

section "Firewall"
if [ "${OS}" = Linux ]; then
    inspected=0
    if have ufw; then run sudo ufw status verbose; inspected=1; fi
    if have firewall-cmd; then run sudo firewall-cmd --state; run sudo firewall-cmd --list-all-zones; inspected=1; fi
    if have nft; then run sudo nft list ruleset; inspected=1; fi
    if have iptables; then run sudo iptables -S DOCKER-USER; inspected=1; fi
    if [ "${inspected}" -eq 0 ]; then
        echo "(none of ufw, firewall-cmd, nft or iptables is installed; firewall state NOT listed)"
    fi
else
    run /usr/libexec/ApplicationFirewall/socketfilterfw --getglobalstate
    run /usr/libexec/ApplicationFirewall/socketfilterfw --getstealthmode
    run sudo pfctl -s info
    run sudo pfctl -s rules
fi

section "Tailscale"
if have tailscale; then
    run tailscale status --self --peers=false
    run tailscale serve status
    run tailscale funnel status
else
    echo "tailscale not installed"
fi

section "Public tunnels"
if have cloudflared; then
    for config in "${CLOUDFLARED_SYSTEM_CONFIG}" "${HOME}/.cloudflared/config.yml"; do
        sudo_probe "${config}"
        case "${PROBE}" in
            absent) continue ;;
            present) ;;
            *) printf '(%s; hostnames and services of %s NOT listed)\n' "${PROBE}" "${config}"; continue ;;
        esac
        sudo_read "${config}"
        status=$?
        if [ "${status}" -ne 0 ]; then
            printf '(read of %s failed with exit %s; hostnames and services NOT listed)\n' \
                "${config}" "${status}"
            continue
        fi
        printf '$ hostnames and services of %s (URL credentials, queries and fragments removed)\n' \
            "${config}"
        awk '/hostname|service/' <<< "${SUDO_CONTENT}" | redact_urls
    done
else
    echo "cloudflared not installed"
fi

section "Root-equivalent accounts"
if [ "${OS}" = Linux ]; then
    uid_zero_accounts : 3 getent passwd
    # getent exits 2 only when the key is not found; any other failure is a lookup error.
    for group in sudo wheel admin docker; do
        getent group "${group}"
        status=$?
        case "${status}" in
            0) ;;
            2) echo "no ${group} group" ;;
            *) printf '(getent group %s failed with exit %s; members NOT listed)\n' "${group}" "${status}" ;;
        esac
    done
else
    uid_zero_accounts ' ' 2 dscl . -list /Users UniqueID
    run dscl . -read /Groups/admin GroupMembership
fi
# Every sudoers rule, with or without a password: either grants root.
sudoers_rules "${SUDOERS_FILE}"

section "SSH server"
if have sshd; then
    sudo sshd -T 2>/dev/null | grep -E '^(passwordauthentication|permitrootlogin|pubkeyauthentication|listenaddress|allowusers) ' \
        || echo "sshd -T unavailable"
else
    echo "sshd not installed"
fi

section "Cloud accounts signed in"
if [ "${OS}" = Darwin ]; then
    # Whether an Apple account is signed in for the invoking user, not which one.
    if defaults read MobileMeAccounts Accounts >/dev/null 2>&1; then
        echo "an Apple account is signed in for $(id -un)"
    else
        echo "no Apple account signed in for $(id -un)"
    fi
fi

section "Done"
