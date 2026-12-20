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
SUDOERS_PATHS="${SUDOERS_PATHS:-/etc/sudoers /etc/sudoers.d}"
read -r -a SUDOERS <<< "${SUDOERS_PATHS}"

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
    for context in $(docker context ls --format '{{.Name}}' 2>/dev/null); do
        printf -- '-- docker context %s\n' "${context}"
        docker --context "${context}" ps --format '{{.Names}}\t{{.Ports}}' 2>&1 || true
    done
    if [ "${OS}" = Linux ] && sudo test -e "${DOCKER_DAEMON_JSON}"; then
        printf '$ network settings of %s\n' "${DOCKER_DAEMON_JSON}"
        if have python3; then
            sudo cat "${DOCKER_DAEMON_JSON}" | daemon_network_settings 2>/dev/null \
                || echo "(not valid JSON; not printed)"
        else
            echo "(python3 not installed; not printed, since it may hold credentials)"
        fi
    fi
else
    echo "docker not installed"
fi

section "Firewall"
if [ "${OS}" = Linux ]; then
    have ufw && run sudo ufw status verbose
    have nft && run sudo nft list ruleset
    have iptables && run sudo iptables -S DOCKER-USER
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
    for config in /etc/cloudflared/config.yml "${HOME}/.cloudflared/config.yml"; do
        [ -r "${config}" ] && run grep -E 'hostname|service' "${config}"
    done
else
    echo "cloudflared not installed"
fi

section "Root-equivalent accounts"
if [ "${OS}" = Linux ]; then
    for group in sudo wheel admin docker; do
        getent group "${group}" || echo "no ${group} group"
    done
else
    run dscl . -read /Groups/admin GroupMembership
fi
# Every sudoers rule, with or without a password: either grants root.
run sudo grep -rhvE '^[[:space:]]*(#|$)' "${SUDOERS[@]}"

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
