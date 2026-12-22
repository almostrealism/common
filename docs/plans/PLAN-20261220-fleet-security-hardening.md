---
status: proposed
created: 2026-12-20
closed:
tracker: []
---

# Plan: Harden the FlowTree Fleet Against Remote Attack

## Why

FlowTree's central feature is running work it receives over the network:
shell commands, agent instructions, and the code those agents write, on
every host in the fleet. Every path by which work reaches the fleet is
therefore a path to remote code execution, and the fleet is connected to
the internet. The code is open source, so this plan assumes an attacker
knows how FlowTree works in general; what it can deny them is knowledge of
a particular deployment, a way in, and time.

This is open-ended work. The plan sets a direction and a first set of
changes; it is not a finish line.

This document describes platform capabilities and deployment practice in
general terms. Facts about a particular deployment (host names, addresses,
which hosts hold what) do not belong in it, or anywhere else in this public
repository.

## Where the platform stands

What the code on master does by default, as any reader of this repository
can see; how a particular deployment is configured on top of it stays in
the operator's own records:

| Surface | Platform default |
|---|---|
| Controller HTTP API (`FlowTreeApiEndpoint`) | No authentication of its own; it relies on whatever fronts it. The controller compose file publishes it on every interface of the controller host, not only loopback. Submitting a job here runs code on the fleet. |
| Memory and tracker services (ar-memory, ar-tracker) | The controller compose file publishes both on every interface of the controller host, like the controller API. Each checks a bearer token only when its `AR_MEMORY_AUTH_TOKEN` / `AR_TRACKER_AUTH_TOKEN` is set, and the compose file defaults both to empty, so by default anyone who reaches the port reads and writes the fleet's memories and tasks, which agents act on. |
| Node transport (`NodeProxy`) | Plaintext TCP. Only the controller listens (host Servers set `server.port=-1` and connect outbound), and the controller compose file publishes the port on every interface. Confidentiality rests on the network underneath. The optional `group.proxy.password` mode is `PBEWithMD5AndDES`, which is classically weak and not a fix. Deserialization is locked down (`PeerObjectInputStream` refuses every class descriptor), so the exposure is impersonation, not object injection: anyone who can connect can act as a peer, receive jobs and the credentials serialized with them, and possibly send jobs. |
| ar-manager | Built to be reachable from outside the operator's network, by remote MCP clients and by agents. Jobs authenticate with an HMAC temporary token; interactive clients with OAuth. It is the front door for remote submission. |
| Overlay network | A deployment that carries FlowTree traffic over an overlay VPN inherits that network's reach: without access rules, every device on it can reach the controller's ports. |
| GitHub | Agents act on PR descriptions, review comments, Copilot threads and CI output: text that strangers can write to a public repository. Several workflows that reach self-hosted runners check `head.repo.full_name == github.repository`, but not all have been audited. The fleet's deploy path installs what merges to master. |
| Slack | Messages can start jobs. |
| Host privilege | On Linux, the service account the host install creates is in the `docker` group (root-equivalent), and native Nodes run jobs as that account. The agent image grants its agent account passwordless sudo. |
| Credentials | Hosts push with SSH keys of their own; the Claude token is serialized into each job. |
| Egress | Unrestricted. The exfiltration guard is a hook inside the agent's tools, not a network control. |

## Direction

### 1. The switch is the network

When the hosts share a physical switch, FlowTree traffic addressed by
overlay-network names can still leave the switch when it does not have to. The target is a mode in
which a FlowTree host talks only on its wired interface, only to the private
subnet, and reaches the internet (where it must) only through a proxy that
the operator controls.

- **Controller address.** `FLOWTREE_ROOT_HOST` is already passed by name to
  every container, so pointing it at the controller's wired address is a
  configuration change, not a code change: no DNS override is needed, and a
  container on the Docker bridge reaches a LAN address through NAT. A DNS
  override would work for the hosts but not for containers, which do not
  read the host's `/etc/hosts` (a container Node adds no `extra_hosts`).
  The controller's wired address needs a DHCP reservation.
- **Binding.** The controller compose file publishes 7766 and 7780, and the
  ar-memory and ar-tracker ports (8020 and 8030 by default), on the wired
  address and loopback only, not on every interface; the two services also
  get an auth token each, since their compose defaults leave them open.
  ar-manager stays reachable by design (it authenticates its callers). Host Servers
  already listen on nothing. How a specific host address behaves under the
  controller host's container runtime (some runtimes forward published
  ports through a process of their own) is checked before this changes; a
  host firewall rule achieves the same and does not depend on it.
- **Host firewall.** Inbound: only the private subnet, only the ports in use.
  Outbound: only the private subnet. nftables on Linux, pf on macOS, both
  written by `fleet linux host` / its macOS counterpart. Docker publishes
  ports through its own iptables chains, which bypass ordinary INPUT rules,
  so the Linux rules go in `DOCKER-USER`.
- **Plaintext on the switch.** Leaving an overlay network removes the only
  encryption the Node transport has in such a deployment. That is sound
  only where every device on the switch is trusted and the switch's path
  out accepts nothing inbound; the owner has decided that holds until
  section 2 lands. The subnet's gateway is the natural place for the
  egress controls of section 7.

### 2. Mutual TLS, with post-quantum key exchange

FlowTree is a small service mesh without the mesh's standards. Adopting
them:

- **A fleet certificate authority** (offline root, intermediate on the
  controller host). `fleet linux host` issues each host a key and
  certificate at install, naming the server; the controller accepts only
  certificates the fleet CA issued, and a host only the controller's.
  Revocation is a short certificate lifetime plus a deny list.
- **Hybrid post-quantum key exchange** (X25519 with ML-KEM-768). This is the
  main reason to terminate TLS ourselves rather than at an edge provider.
  The quickest route is a TLS sidecar in front of 7766 and 7780 built on an
  OpenSSL release whose default TLS 1.3 groups include the hybrid (the exact
  release is pinned in the deployment configuration, not here); the Java code
  keeps its plain sockets, bound to loopback. The native route is
  JSSE with a provider that offers the hybrid group (Bouncy Castle's TLS
  provider today; the JDK as its support lands), which removes the sidecar.
  The post-quantum cryptography plan already inventories this transport
  (`NodeProxy`), and this work closes its open item for it.
- **Peer identity becomes the authorization key.** Once each peer presents a
  certificate, the controller can bind Node registrations to the server name
  in it (a host cannot claim another host's labels) and stop serializing the
  Claude token into jobs (each host holds its own, delivered at install).

### 3. Authenticated, authorized submission

- Every caller of the controller API presents a credential of its own:
  ar-manager, the CI workflows, Slack, and operators. mTLS client
  certificates serve machines; signed bearer tokens serve the rest.
- Each credential carries what it may do: which job types (shell jobs are
  their own permission), which workstreams, which labels. The controller
  refuses the rest and records every refusal.

### 4. Text from GitHub is untrusted input

- Agents act only on content whose author GitHub reports as trusted: an
  allowlist of logins (the owner, the repository's bots). The author comes
  from the API's `user.login` (which GitHub authenticates), never from
  anything written in the text. That keeps commenting from the mobile app
  working, with no signature in each comment.
- What makes this sound is the owner's account itself: a hardware security
  key for two-factor authentication, and no long-lived personal access
  tokens with write access lying on fleet hosts.
- Trust is not laundered: an agent quoting an untrusted comment in its own
  comment must not turn that text into trusted input for the next agent.
  Copilot reviews are useful but read attacker-controllable diffs, so their
  suggestions are weighed, not obeyed.
- Every workflow that reaches a self-hosted runner or dispatches an agent is
  audited for a fork guard, with a test that fails when a new one lacks it.

### 5. Less privilege where possible

The fleet needs real power, so this is about cutting what is not used:

- **User-namespace remapping** (`userns-remap`) on container hosts, so root
  inside a container is an unprivileged user outside it. This keeps `sudo`
  inside the image usable while removing most of its value to an attacker.
  Rootless Docker is the stronger option; GPU support there needs checking
  per host.
- **Native jobs off the service account.** On Linux the Server account needs
  `docker`; the account that runs native jobs does not. The `account` Node
  kind (`AccountNode`) already runs jobs as another account, and can be
  used for exactly this.
- **Hosts that hold personal data stay out of the blast radius.** Root on
  a fleet host reaches everything any account on it holds, including an
  owner account signed in to a personal cloud keychain: the agent accounts
  never see that keychain, but root on the machine can. On such a host,
  either the personal account signs out of the cloud keychain, or nothing
  that runs agent work can reach root there: no `docker` group, no
  passwordless sudo, no administrator membership for any account that runs
  jobs.

### 6. Narrow credentials

- GitHub access from a GitHub App installed on the one repository, issuing
  short-lived tokens per job, instead of per-host SSH keys with push access.
- Branch protection so only reviewed changes reach master, since master
  deploys everywhere.
- Token rotation that is a routine, scripted operation.

### 7. Egress through a proxy

Most of these hosts run nothing but agents, which makes strict egress
practical:

- Hosts that need no direct internet get none: outbound to the private
  subnet only, plus an HTTP(S) proxy on a gateway host with a domain
  allowlist (GitHub, the Claude API, Maven Central, package mirrors) and a
  log of every connection. Git over SSH goes through the proxy with
  `ProxyCommand`, or switches to HTTPS with the App tokens of section 6.
- The proxy log is a monitoring source in its own right: a host reaching
  anything off the list is an alert.

### 8. Monitoring early enough to intervene

- **Job audit log**, append-only, off the job hosts: who submitted (which
  credential), from where, job type, prompt or command, labels, the Node
  that ran it, outcome. Alerts on the unusual: shell jobs from an unexpected
  caller, bursts, labels nothing normally targets, activity at odd hours.
- **Peer inventory** on the controller: every connected peer with its
  certificate name, and an alert when an unknown one connects.
- **Host signals**, shipped to a collector the fleet accounts cannot write:
  sudo use, changes to `docker` group membership and `authorized_keys`,
  processes that outlive their job, egress outside the allowlist.
- **GitHub signals**: pushes to master or `ci/` branches from unexpected
  identities, new deploy keys or runners, workflow runs from forks.
- **Canaries**: decoy credentials on every host and in the job environment
  that alert when used.
- **A kill switch**: one tested command that drains the controller and stops
  every host Server.

## Phases

**Phase 0: now, mostly configuration.**

1. Inventory exposure on every host with `tools/fleet/security-inventory.sh`
   (read-only: TCP and UDP listeners, published container ports, firewall,
   overlay-network serve/funnel, public tunnels, root-equivalent accounts,
   SSH settings), keep its output in the operator's own records, and check
   from outside the network that nothing answers.
2. Overlay-network access rules: only the operator's administration devices
   and the fleet reach the fleet, and only the fleet reaches the
   controller's ports.
3. Bind the controller host's published ports (the controller API, the Node
   transport, ar-memory and ar-tracker) to the addresses that need them,
   and set the ar-memory and ar-tracker auth tokens.
4. Host firewalls: inbound from the private subnet (and the overlay
   network, while it carries administration) only.
5. Hardware-key two-factor authentication on the owner's GitHub account;
   remove long-lived write tokens from fleet hosts.
6. Audit workflows for fork guards.
7. Canary credentials on every host.
8. Keep root out of reach of agent work on any host where a personal
   account is signed in to a cloud keychain (section 5).
9. The kill switch.

**Phase 1: weeks.**

1. Author allowlist for GitHub-originated agent work.
2. `userns-remap` on container hosts; native jobs through `AccountNode`.
3. `server.bind` for host Servers; wired-only routing to the controller,
   gated on the decision in section 1.
4. Egress proxy and outbound firewall on agent-only hosts.
5. Job audit log and peer inventory.

**Phase 2: the larger builds.**

1. Fleet CA and mutual TLS with hybrid post-quantum key exchange, by sidecar
   first and natively later.
2. Per-caller authentication and authorization on the controller API.
3. GitHub App tokens per job; the Claude token held per host.
4. Host signal collection and alerting.

## Owner decisions

1. Decided: the switch is trusted to carry plaintext job traffic until
   mutual TLS lands.
2. Which hosts lose direct internet access in phase 1?
3. The allowlist of GitHub logins whose text agents act on.
4. Where the audit log and host signals are collected, given that the
   collector must be outside the fleet's reach.
