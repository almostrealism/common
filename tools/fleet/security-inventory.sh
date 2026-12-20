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

section "Host"
run uname -srm
run hostname

section "Addresses"
if [ "${OS}" = Linux ]; then
    run ip -brief address
    run ip route
else
    ifconfig | awk '/^[a-z]/ { iface = $1 } /inet / { print iface, $2 }'
    run route -n get default
fi

section "Listening TCP sockets"
if [ "${OS}" = Linux ]; then
    run sudo ss -Htlnp
else
    run sudo lsof -nP -iTCP -sTCP:LISTEN
fi

section "Container ports"
if have docker; then
    for context in $(docker context ls --format '{{.Name}}' 2>/dev/null); do
        printf -- '-- docker context %s\n' "${context}"
        docker --context "${context}" ps --format '{{.Names}}\t{{.Ports}}' 2>&1 || true
    done
    if [ "${OS}" = Linux ]; then
        run sudo cat /etc/docker/daemon.json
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
    run getent group sudo
    run getent group docker
    run sudo grep -rh NOPASSWD /etc/sudoers /etc/sudoers.d
else
    run dscl . -read /Groups/admin GroupMembership
    run sudo grep -rh NOPASSWD /etc/sudoers /etc/sudoers.d
fi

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
