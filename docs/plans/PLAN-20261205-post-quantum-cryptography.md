---
status: in-progress
created: 2026-12-05
closed:
tracker: [4f308086-c136-4722-b4c7-6a89df34e7ca, d82a4ee6-c313-42ce-9dfe-f3f306488748, 596cecb0-00c9-40f9-afba-f38ed8600556, d193f97b-47a6-4ea8-af0b-19f8fee49d07, 70e92687-ca8d-4b8a-b24f-e3b56c0c8450, 5d813db0-c3f7-4957-a4ce-b60d51e480ed, 1a47668b-4571-441a-9bf6-4dd10c70bb00]
---

# Plan: Investigate and Inventory Cryptography for a Post-Quantum Migration

## Summary

This is the first deliverable of the post-quantum workstream: an inventory. Its
purpose is to say, concretely and with evidence, where this system's
cryptography would be broken by a cryptographically relevant quantum computer,
how urgent each case is, and what a standardized replacement would be. Every
later phase — the ones that change platform behaviour — becomes its own
follow-up job on this workstream.

**What the implementation pass on this branch changed.** Once the plan was
approved, the in-repository fixes that need neither an owner decision nor a
platform upgrade were made here, with tests: the `Encryptor` RSA-1024 keypair
is now RSA-3072 and `KMSEngine.genKeyPair` refuses RSA keys below 3072 bits
(`KMSEngineKeySizeTest`, item 1/5), and asset downloads now fail closed on a
digest mismatch and verify a SHA-256 checksum in preference to MD5
(`AssetIntegrityTest`, item 8 / Phase 4). A download is streamed to a
temporary file and moved into place only once complete and verified, so a
stream that fails part way through no longer leaves a truncated file that a
checksum-less asset would later accept (`SystemUtilsDownloadTest`). The remaining phases depend on owner
decisions, on a JDK and base-image upgrade, or on external parties, and are
tracked as follow-up tasks rather than done here.

Two facts frame everything below.

1. **The urgent risk is confidentiality, not signatures.** An adversary can
   record encrypted traffic today and decrypt it later once a quantum computer
   exists ("harvest now, decrypt later", HNDL). That makes the *key exchange*
   protecting any long-lived secret the thing to fix first. Forgery of a
   signature, by contrast, only matters once the quantum computer actually
   exists — you cannot forge a signature retroactively. So signature and MAC
   migrations are real but second in line.
2. **Symmetric primitives and hashes at adequate sizes are not the core
   quantum risk.** Their quantum weakening depends on the property in use.
   Grover's algorithm halves the strength of a key search or a preimage
   search: AES-256 and HMAC-SHA-256 (a keyed MAC whose forgery needs the
   secret key) stand at roughly 128-bit quantum security, and SHA-256
   preimage resistance at roughly 128 bits. **Collision** resistance falls
   further in theory: the Brassard–Høyer–Tapp algorithm takes SHA-256 from
   128-bit to roughly 85-bit collision resistance, although its memory cost
   makes it no better than classical parallel collision search in practice.
   No use inventoried here depends on SHA-256 collision resistance as a
   security boundary — the HMACs are keyed, and the SHA-256 identity hashes
   (§4) are not security boundaries — so the floor below stands; a future
   use that does (e.g. hash-then-sign of attacker-supplied content) should
   take SHA-384 or larger. This document lists them so the
   inventory is complete, and says plainly that they are **not** broken. Where
   a symmetric or hash choice *is* a problem it is because the primitive is
   obsolete (MD5, single DES), not because of quantum computing. The same is
   true of one asymmetric case, RSA-1024, which is too small even against
   classical attack.

The standardized replacements referenced throughout are the NIST selections:
**FIPS 203 ML-KEM** (key encapsulation, the HNDL fix), **FIPS 204 ML-DSA** and
**FIPS 205 SLH-DSA** (signatures), and the hybrid constructions that pair a
classical primitive with a PQ one so a flaw in either still leaves the other —
OpenSSH's `mlkem768x25519-sha256` key exchange, and TLS's `X25519MLKEM768`
named group.

## Scope and the cross-repository assumption

The inventory covers this repository (`common`) and the way the system is
*operated*: the agent fleet, the FlowTree controller and jobs, CI, and the MCP
tooling under `tools/`. The owner's working assumption is that what is true of
cryptography here is also true of the downstream closed-source product
repositories that build on this platform. That assumption is reasonable for
shared code, but it breaks in predictable places, and those are called out in
their own section rather than silently inherited. (Those downstream products
are deliberately not named in this public repository; they are referred to as
"the downstream product repositories" throughout.)

A note on reachability. Several of the Java findings below live in
`io.flowtree.aws` and `io.flowtree.msg`, the original distributed-compute layer
reachable from `io.flowtree.Server`. That layer is gated on environment
(`AWS_ACCESS_KEY_ID`) and predates the current agent-fleet operating model, so
whether it runs in production today is an **owner question**, flagged where it
arises. A primitive that is compiled but never executed is a lower risk than
one on the live path — but it is still a liability if the path can be switched
on, and it still sets a bad example for new code.

---

## 1. SSH keys and host-key verification

The system is a *consumer* of SSH, not a generator of it: no code in the
repository runs `ssh-keygen`. Keys are provisioned outside the repository and
mounted or referenced. That means the key *type and key-exchange algorithm in
effect are decided by the operator's `ssh-keygen` choices and the installed
OpenSSH, not by anything committed here* — which is itself the central finding,
because it means the PQ posture of the fleet's SSH is invisible to this repo and
unverifiable from it.

Where SSH is configured or referenced:

| Location | What it does | Key / KEX in effect |
|---|---|---|
| `io.flowtree.git.GitOperations` (`SSH_COMMAND`) | Sets `GIT_SSH_COMMAND=ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes` for git over SSH | No key type or KEX pinned — OpenSSH defaults and the mounted key decide |
| `flowtree/runtime/agent/docker-compose.yml` (`x-ro-ssh`) | Mounts `${SSH_KEY_DIR}:/home/agent/.ssh:ro` into each agent | Whatever key the operator placed in that directory |
| `flowtree/runtime/agent/Dockerfile`, `entrypoint.sh` | Installs `openssh-client` from the base image's distribution archive, creates `~/.ssh`; no keys baked in | The base is `eclipse-temurin:${JDK_MAJOR}-jdk-jammy` (Ubuntu 22.04), whose archive OpenSSH is the 8.9 series — older than `mlkem768x25519-sha256` (see below). This bounds which PQ KEX is even *available* |
| `tools/ci/sync-music-samples.sh` | rsync-over-ssh with `accept-new`, optional `-i "$SSH_KEY"` | Default identity or operator key |
| `tools/fleet/systemd/install.sh`, `tools/fleet/launchd/install.sh` (`--store-from`) | Bare `scp` (no `-o` flags) of another host's `~/fleet/store-url` — the fleet store's Postgres URL, password included. The systemd variant runs it as the human behind `sudo` | Invoker's keys and `known_hosts`. This is the one place a secret travels *directly* over an SSH session this repository opens, so the SSH KEX is its HNDL protection (§3). The installers document the `--store-from` host as a tailnet name, so that session normally also rides inside the tailnet's WireGuard (§6), and a recorder of the wire must break both. Both are classical today, so the rotation question (owner decision 9) stands |
| `io.almostrealism.persist.ScpDownloader` (`graphpersist`) | SSH/SCP via the JSch library; password auth, no passphrase; `promptYesNo` always answers yes, so any host key is accepted. Only caller: the legacy `io.flowtree.fs.ImageResource` `scp://host\|user\|password/path` loader | JSch's negotiated KEX/host-key/cipher set |
| `docs/internals/agent-host-setup.md` | Tells operators each account needs its own SSH key registered with the Git host, host key in `known_hosts` | Does not specify a key type — **should** |

Two things protect confidentiality here: the SSH key exchange (the HNDL risk)
and the host key / host-key verification (an authentication risk, i.e. forgery,
only exploitable once a quantum computer exists). `StrictHostKeyChecking=accept-new`
is a deliberate, documented choice (see `flowtree/runtime/docs/git-operations.md`)
and is fine on its own terms; it is orthogonal to the PQ question.

The JSch dependency in `graphpersist` is a distinct liability. The original
JSch project is unmaintained (see the pinned version in
`flowtree/graphpersist/pom.xml` — read the pom for the exact version) and never
gained `curve25519-sha256` or any PQ key exchange; a maintained fork exists.
This is already flagged in the Java-upgrade plan ([PLAN-20261121-java-25-upgrade.md](PLAN-20261121-java-25-upgrade.md))
for unrelated reasons, and the two efforts should share the JSch decision.

Before anyone migrates it, note what `ScpDownloader` actually does today: its
`download` method has the file transfer commented out (the `ScpFromMessage`
class it called is missing), so it opens and authenticates an SSH session and
then transfers nothing. Its only caller is the legacy `ImageResource` `scp://`
loader, which carries the password inside the URI. With no host-key check and
no working transfer, this looks like dead legacy code of the same kind as the
`io.flowtree.aws` path (§5), and removal is likely the right fix rather than a
move to the JSch fork. That is part of the Phase 0 reachability decision.

**Standardized replacement available today:** yes, for the key exchange —
OpenSSH added the hybrid `mlkem768x25519-sha256` KEX in 9.9 and made it the
default in 10.0, so the fleet gets the HNDL fix by *upgrading OpenSSH on every
host and in the agent image* and confirming the client negotiates it. **But** the
server side must also offer it: GitHub's SSH endpoint (the busiest SSH peer the
fleet has) is an external dependency, recorded in §6. For PQ SSH *host keys*
(authentication), there is no standardized SSH host-key algorithm yet, so that
half stays classical for now — consistent with signatures being the
less-urgent half.

Two facts about the current images sharpen this:

- **The agent image cannot negotiate ML-KEM today.** Its OpenSSH comes from the
  Ubuntu 22.04 archive (8.9 series), which predates `mlkem768x25519-sha256`.
  Upgrading "OpenSSH in the agent image" therefore means moving the base image
  to a distribution release that ships OpenSSH 9.9 or later (or building
  OpenSSH separately), not a package bump. The Java-upgrade plan changes only
  the JDK major and keeps the `-jammy` base, so it does **not** deliver this.
  The controller image (`eclipse-temurin:${JDK_MAJOR}-jre-jammy`) and the CI
  runner images (`ubuntu:22.04` in `tools/ci/docker` and `tools/ci/rocm`) share
  the same release.
- **There is an older, non-NIST hybrid in between.** OpenSSH has shipped
  `sntrup761x25519-sha512@openssh.com` (Streamlined NTRU Prime + X25519) since
  8.5 and made it the preferred default in 9.0. The 8.9 client in the agent
  image implements it but ranks it below the classical `curve25519-sha256`, so
  against a server that offers both, the classical KEX wins. Preferring the
  sntrup hybrid (an explicit `KexAlgorithms` ordering, or a 9.x base image) is
  an HNDL mitigation available *before* ML-KEM, provided the peer accepts it.
  It is not a FIPS 203 algorithm; whether it counts as an acceptable interim
  step is an owner decision (see "Decisions the owner must make").

---

## 2. TLS: clients and servers

The decisive finding is uniform: **no HTTP client or server in the repository
configures its own `SSLContext`, pins a TLS version, or selects a named group.**
Every TLS endpoint therefore inherits the JDK default (for Java) or the OpenSSL
default (for Python). That is good hygiene — it means a single platform upgrade
flips the whole system's TLS posture — and it means the PQ question for TLS
reduces almost entirely to *"what do the JDK and OpenSSL defaults negotiate, and
do the peers support `X25519MLKEM768`?"*

### Servers (all plaintext at the app layer; any TLS is deployment-dependent)

| Server | Library | TLS here? |
|---|---|---|
| FlowTree controller API, `io.flowtree.api.FlowTreeApiEndpoint` | NanoHTTPD, port 7780 | No. `flowtree/runtime/controller/docker-compose.yml` publishes `7780:7780` directly and its header warns that the services are plain HTTP. Whether a TLS ingress sits in front is a property of the deployment, not of this repository |
| FlowTree node transport, `io.flowtree.msg.NodeProxy` | Raw Java sockets, port 7766 (also published by the controller compose file) | No. This is the live controller ↔ agent connection. It is plaintext unless `group.proxy.password` is set, which enables the optional legacy PBE mode (§5); `NodeGroup` passes `null` when the property is absent |
| `ar-manager` (MCP over HTTP), `ar-memory` | Python HTTP servers (Uvicorn), ports 8010 / 8020 | No — plaintext; `ar-manager` is published to agents through a TLS tunnel (`AR_MANAGER_URL` defaults to an `https://` host in the controller compose file), while `ar-memory` is reached in plain HTTP |
| `tools/tracker/server.py` (`ar-tracker`) | Starlette/Uvicorn, port 8030 | No — plaintext; callers default to `http://ar-tracker:8030` |
| `org.almostrealism.event.SimpleEventServer`, `studio/.../AudioServer` | JDK `com.sun.net.httpserver` | No — dev/LAN only |
| MCP tools run as subprocesses (`ar-secrets`, `ar-jmx`, `ar-test-runner`, …) | MCP **stdio** transport | N/A — local pipes, not a network socket |

Only `ar-manager` has a documented TLS ingress (a tunnel); for every other
server above, whether its traffic crosses a TLS-terminating proxy, the tailnet's
WireGuard (§6), only a Docker bridge or loopback, or an untrusted network in
plain HTTP is decided by how the host is deployed. **Until an operator verifies
the ingress boundary for each one, treat 7780, 7766, 8020 and 8030 as directly
exposed plain HTTP/TCP.** Where a proxy does terminate TLS, the *server-side*
PQ KEX for that inbound traffic is a property of the proxy, not of this code —
another external dependency (§6). Plaintext on a hop is acceptable **only** as
long as that hop is genuinely local or tailnet-confined.

### Clients (these make outbound TLS connections whose KEX is the HNDL surface)

| Client | Library | TLS config |
|---|---|---|
| GitHub API (`io.flowtree.github.GitHubProxyHandler`) | `java.net.http.HttpClient` and `HttpURLConnection` | None — JDK default |
| Tracker client (`io.flowtree.tracker.TrackerService`) | `HttpURLConnection` | None — JDK default |
| Event delivery (`org.almostrealism.event.DefaultHttpEventDelivery`) | `java.net.http.HttpClient` | None — JDK default |
| Slack (`io.flowtree.slack.SlackNotifier`) | Slack SDK → OkHttp | None — SDK/JDK default |
| `ar-secrets` → controller, MCP manager → controller/tracker/memory | Python `urllib` | **Plain HTTP by default.** `tools/mcp/manager/config.py` defaults `AR_CONTROLLER_URL` to `http://localhost:7780` and `AR_TRACKER_URL` to `http://ar-tracker:8030`, and the controller compose file points at `http://ar-memory:8020`. TLS (OpenSSL default, cert verification on) applies only where an operator configures an `https://` URL |

On these default plain-HTTP hops there is no TLS and no certificate
verification, so the bearer tokens (`armt_tmp_*`, the tracker token) and the
workspace secrets fetched from the controller (§3) cross them in the clear.
That is a present-day confidentiality issue on any hop that is not loopback or
a private Docker network, and it is *worse* than HNDL: no future computer is
needed. It is recorded as its own ranked item (item 3a) and fixed by deployment
(TLS or tailnet-only binding), not by a PQ algorithm.

Where TLS *is* used, no `verify=False`, no trust-all `TrustManager`, no
`setDefaultSSLSocketFactory` override was found — certificate verification is on
for every HTTPS connection. No Bouncy Castle or Conscrypt is on the classpath;
the JDK's SunJSSE provider is the only TLS stack.

**Standardized replacement available today:** the JDK gained ML-KEM as a
`KEM`/`KeyPairGenerator` algorithm in JDK 24 (JEP 496), so Java 25 has the
primitive. TLS support for the `X25519MLKEM768` hybrid group in SunJSSE is a
**separate** JDK enhancement (JEP 527) that, as far as this investigation could
establish, is not part of JDK 25 — confirm its target release before relying on
it. The current runtime is Java 17 (`<release>17</release>` in the root
`pom.xml`, `JDK_MAJOR=17` in the images; see
[PLAN-20261121-java-25-upgrade.md](PLAN-20261121-java-25-upgrade.md)), which has
**no** ML-KEM and **no** PQ TLS group. So the TLS PQ fix is gated on the JDK, and
the Java-25 upgrade already in flight is *necessary but probably not
sufficient*: unless JEP 527 is in 25 (or backported to it), PQ TLS from Java
waits for a later JDK. The two plans must be sequenced together either way.

On the Python side, PQ TLS groups depend on the OpenSSL the interpreter is
linked against: OpenSSL 3.5 added ML-KEM and offers `X25519MLKEM768` by default,
negotiated automatically once both ends support it. The `python3` in the agent
image is the Ubuntu 22.04 system interpreter, linked against that release's
OpenSSL 3.0 series, which has no ML-KEM — the same base-image constraint as SSH
in §1. The tracker and MCP manager/memory images use the `python:3.11-slim`
tag, whose OpenSSL is whatever Debian release that tag resolves to at build
time; it is not pinned and was not inspected.

---

## 3. Secrets and credentials

How each secret is protected at rest and in transit, and what the quantum
exposure is:

| Secret | At rest | In transit | Quantum exposure |
|---|---|---|---|
| Workspace secrets (`SecretsRequestHandler`, controller `/api/secrets/*`) | **Plaintext JSON**, `0600`, one file per `{workspace}__{name}.json` | HTTP (plaintext app-layer) to the controller — `ar-secrets` uses whatever `AR_CONTROLLER_URL` names, plain `http://` in the default deployment (§2) — auth by `armt_tmp_*` bearer token | Confidentiality rests entirely on filesystem perms + whatever the hop offers: TLS/WireGuard of §2/§6 where present (HNDL), **nothing** on a plain-HTTP hop outside loopback/private networks (item 3a) |
| Bearer tokens (`~/.config/ar/manager-tokens.json`, `AR_MANAGER_TOKENS`) | Plaintext file / env var | — | Same: protected by transport, not by its own crypto |
| Shared HMAC secret (`AR_MANAGER_SHARED_SECRET[_FILE]`) | Plaintext file / env var | — | It is an HMAC key (§4); symmetric, not a quantum break |
| GitHub / Slack / OpenRouter & LLM API keys | Plaintext mounted files / env (see `tools/mcp/SECRETS.md`, `docker-compose`) | TLS to the provider (§2, §6) | HNDL on the TLS hop to each provider |
| Fleet credentials (`tools/fleet/credentials.py`: Postgres URL, GitHub token) | Plaintext files, `0600` strictly enforced | The store URL is copied host-to-host by the fleet installers' `--store-from` `scp` (§1); in use, the Postgres connection runs over the tailnet (§6) | HNDL on the SSH KEX of that copy (itself normally inside WireGuard, since the host is a tailnet name) and on WireGuard for the Postgres connection — the secret is recorded on the wire, so fixing the KEX later does not protect copies already made |

The pattern is consistent and important: **nothing in this system encrypts a
secret with its own asymmetric crypto.** Secrets are plaintext-at-rest guarded
by Unix permissions, and plaintext-in-transit guarded by the transport layer.
Therefore the secrets' PQ exposure *is* the PQ exposure of §2 (TLS) and §6
(WireGuard/Tailscale) — fix those and the secrets inherit the fix. There is no
separate "encrypt secrets with a PQ KEM" project unless the owner wants
envelope encryption at rest, which is a defence against disk/backup theft and
only incidentally a PQ topic.

The one place secrets meet asymmetric crypto is the legacy AWS path (§5), which
is almost certainly not the live secret store.

---

## 4. Signing and integrity

Everything in this category is **HMAC-SHA-256 or a SHA-256 digest** — symmetric
authentication, not public-key signatures. That is the good news: HMAC-SHA-256
is not a quantum break (a symmetric MAC with a secret key is only Grover-weakened,
and the key is already 256-bit-class material). There is **no** public-key
signing to migrate — no JWT signing with an asymmetric key, no commit signing,
no artifact/release signing was found.

| Mechanism | Primitive | What it protects |
|---|---|---|
| `armt_tmp_*` agent bearer tokens (`tools/mcp/manager/auth.py`) | HMAC-SHA-256 over `{workstream}:{job}:{expiry}`, constant-time compare | Scoped, short-lived agent authorization |
| `AR_AGENT_BYPASS_SECRET` → `Sensitive-File-Bypass` trailer (`io.flowtree.jobs.SensitiveFileBypassTrailer`, `SecretsRequestHandler`) | HMAC-SHA-256 | Controller-signed grant to edit sensitive files / accept merge resolutions; agent cannot forge |
| GitHub webhook verification (`io.flowtree.github.GitHubWebhookSignature`) | HMAC-SHA-256 (`X-Hub-Signature-256`), `MessageDigest.isEqual` | Authenticity of inbound webhooks |
| OAuth 2.1 PKCE (`tools/mcp/manager/oauth.py`) | SHA-256 S256 challenge; `secrets.token_urlsafe` codes | Authorization-code binding |
| Content fingerprints (`io.almostrealism.uml.Signature.sha256`) | SHA-256 | Content identity — not a security boundary |
| Message dedup IDs (`messaging_tools.py`) | SHA-256 | Idempotency — not a security boundary |

**Assessment:** no action required for quantum resistance in this category as it
stands today. HMAC-SHA-256 and SHA-256 are adequate. The only forward-looking
note: *if* any of these ever becomes a public-key signature (e.g. the bypass
grant moves from a shared-secret HMAC to an asymmetric signature so verifiers
need not hold the secret), that new signature should be ML-DSA (FIPS 204), or
SLH-DSA (FIPS 205) where a hash-based, conservative choice is wanted. Flag any
such design change back to this plan.

One correction to a tempting conclusion: an earlier sweep noted "no MD5/SHA-1"
and that is true of the Python and of the signing paths — but MD5 *is* used in
Java (§5): for downloaded-asset integrity, and as a content-addressing identity
hash (`Signature.md5`, asset and audio-library identifiers). Both are integrity
or identity uses, not authentication, which is why they do not appear here.

---

## 5. Direct crypto-API use (Java and Python) and third-party libraries

Exactly one third-party library performs cryptography: **JSch**, the SSH
implementation in `flowtree/graphpersist` that negotiates the key exchange,
host-key and cipher suite for `ScpDownloader` (§1, risk item 6). It is
unmaintained and is a migration target in its own right, not an incidental
dependency. Beyond it there is no general-purpose third-party crypto library: no
Bouncy Castle, no Conscrypt, no Python `cryptography`, `PyJWT`, `paramiko`,
`bcrypt`, or `passlib`. Everything else is the JDK's
`java.security`/`javax.crypto` and the Python stdlib (`hashlib`, `hmac`,
`secrets`, `ssl`, `base64`).

The asymmetric uses — the ones quantum computing actually breaks — are all in
the legacy `io.flowtree.aws` path; the table also lists `NodeProxy`'s optional
password mode, which is symmetric:

| Location | Primitive & parameters | What it protects | Risk class |
|---|---|---|---|
| `io.flowtree.aws.Encryptor` | Was **RSA-1024** (hard-coded `initialize(1024)`); **now RSA-3072**, generated through `KMSEngine.genKeyPair` at `KMSEngine.MIN_RSA_KEY_SIZE`, for an ephemeral S3 encryption-materials keypair | Client-side S3 object encryption on the legacy AWS path | HNDL — quantum-breakable like all RSA. The classical weakness (RSA-1024) is fixed on this branch; removal is still Phase 0's question |
| `io.flowtree.aws.KMSEngine.genKeyPair` | Was RSA-2048 with the `bitLength` argument ignored; **now honours `bitLength` and refuses any RSA size below 3072**, persisted as X.509/PKCS#8 `public.key`/`private.key` by `doKeys` | Key material for the KMS/S3 path | HNDL — quantum-breakable like all RSA |
| `io.flowtree.msg.NodeProxy` **optional** password mode | Password-based encryption (`PBEKeySpec`/`PBEParameterSpec`, fixed salt + iteration count) over the node socket, enabled only when `group.proxy.password` is set; the default cipher (overridable with `group.proxy.crypt`) is **`PBEWithMD5AndDES`** | Confidentiality of node traffic in deployments that set a password | Symmetric/PBE — not a public-key quantum break, but `PBEWithMD5AndDES` is **classically weak independent of quantum**: single DES is a 56-bit cipher and the MD5-based KDF is obsolete |
| `io.flowtree.msg.NodeProxy` **default** mode | **None** — plaintext TCP on port 7766 | The live controller ↔ agent job transport (job definitions, prompts, status) | Not a cryptographic weakness but an absence: confidentiality rests entirely on the network the socket crosses (Docker bridge, tailnet WireGuard §6, or an untrusted network). HNDL applies only through that outer layer |

`NodeProxy` itself is **not** legacy: it is the socket layer the controller and
the agents use today on port 7766 (`Server.defaultPort`, `AgentEntry`). Only its
password (PBE) mode is legacy, and the decision for it is about
`group.proxy.password`/`group.proxy.crypt`, never about deleting the class.

The `io.flowtree.aws` classes are reachable from `io.flowtree.Server` (the
`Encryptor` is constructed when `AWS_ACCESS_KEY_ID` is set), i.e. the legacy
distributed-compute path. **Owner question:** is `io.flowtree.aws` operated
today, and does any deployment set `group.proxy.password`? If not, the correct
fix is *removal* of the AWS path and of the PBE mode — a dormant keygen is a
latent liability and an attractive nuisance for copy-paste. The RSA-1024 keygen
was replaced with RSA-3072 on this branch regardless, because that change is
safe whether the path is live or not (the keypair is ephemeral, generated per
`Encryptor`).

Hashes / symmetric, for completeness (not quantum breaks):

| Location | Primitive | Purpose | Note |
|---|---|---|---|
| `org.almostrealism.io.SystemUtils.download(...)` | Was **MD5** only; now SHA-256 when the asset carries one, MD5 otherwise | Checksum of files downloaded by `org.almostrealism.persist.assets.Asset.getFile()` (`engine/ml`: model weights, tokenizers, datasets), checked against the asset's `AssetInfo` | The check used to **fail open** (warn and still return the file). **Fixed on this branch:** a mismatch deletes the file and returns `null`, and `AssetInfo.sha256` is preferred over `md5`. Not a quantum issue — a present-day one. Remaining: SHA-256 values in the published asset metadata (Phase 4) |
| `io.almostrealism.uml.Signature.md5`, `SystemUtils.md5(File)` (e.g. `ProducerComputationBase` cache keys, `Asset`/audio-library content identifiers) | **MD5** | Content-addressing — cache keys and content identity | Not a security boundary and not a quantum issue: a collision here forges an *identity*, not a signature or a trusted download. Leave as-is unless the owner wants a uniform SHA-256 identity hash |
| `io.almostrealism.uml.Signature`, `GitOperations`, test digests | SHA-256 | Fingerprints, content IDs | Fine |
| All HMAC sites (§4) | HMAC-SHA-256 | Authentication | Fine |
| `secrets.token_urlsafe`, `SecureRandom` | CSPRNG | Token/code/key generation | Fine; PQ key generation would use these same CSPRNGs |

---

## 6. External network-layer crypto the fleet depends on (not owned here)

These protect the fleet's traffic but are not fixable by changing this
repository. They are recorded so the migration plan does not falsely claim
coverage it cannot deliver.

| Dependency | Crypto today | HNDL? | Who owns the fix |
|---|---|---|---|
| **Tailscale / WireGuard** (tailnet between controller, hosts, DB; Funnel for public controller access) | WireGuard Noise handshake over Curve25519 (classical ECDH) | **Yes** — tailnet-confined secrets ride this | Tailscale/WireGuard upstream; operator tracks their PQ rollout and upgrades clients |
| **GitHub SSH endpoint** (`git@github.com`) | Whatever GitHub's SSH server negotiates | Yes, for the SSH KEX | GitHub; the fleet can only offer PQ KEX, GitHub must accept it |
| **GitHub HTTPS / API** | GitHub's TLS termination | Yes, for the TLS KEX | GitHub (+ their CDN) |
| **LLM provider APIs** (Anthropic, OpenRouter, and any other provider endpoints) | Provider TLS termination | Yes — prompts/keys ride this | Each provider (+ their CDN) |
| **Reverse proxy / Tailscale Funnel in front of the controller** | The proxy's TLS stack | Yes, for inbound public TLS | Operator (proxy config) — this *is* within operator control even though it is not in this repo |

The honest consequence: for the externally-terminated hops, the migration is
"adopt the peer's PQ support when it ships, and upgrade our client to negotiate
it" — it is a *tracking and upgrade* task, not a code change in `common`.

---

## Where the cross-repository assumption is likely to break

The owner assumes `common`'s findings carry to the downstream product
repositories. For shared infrastructure that is sound, but these are the places
to check rather than inherit:

- **A product may own TLS/SSL config that `common` does not.** `common`'s
  clients and servers all take platform defaults; a product with its own HTTP
  server, a pinned cipher list, a bundled TLS stack (Bouncy Castle, Conscrypt,
  a native OpenSSL), or a mobile/desktop runtime may pin TLS versions or groups
  explicitly — and a pin is exactly what blocks a default-driven PQ upgrade.
- **A product may generate keys** (device identity, license, update signing,
  at-rest encryption) where `common` only consumes them. Any `KeyPairGenerator`,
  update signature, or at-rest `Cipher` in a product is net-new asymmetric
  surface absent from this inventory.
- **A product may embed a different, older crypto library** or an OS-provided
  one (platform keystore, Keychain, DPAPI) whose PQ timeline differs from the
  JDK's.
- **Client runtimes lag.** A desktop/mobile product ships its own OpenSSL/JDK;
  its PQ posture is frozen at build time, not inherited from an operator upgrade
  the way the server fleet's is.

Each downstream repository therefore needs the §1–§5 sweep re-run against *its*
code before its risk is assumed equal to this one. That re-run is itself a
candidate follow-up job (one per repository).

---

## Ranked risk table

Ranked by urgency = (HNDL confidentiality > forgery) × (live path > dormant) ×
(classical weakness compounds).

| # | Item | Primitive | Risk class | Urgency | Standard fix exists? |
|---|---|---|---|---|---|
| 1 | `Encryptor` keypair (if live) | Was RSA-1024, **now RSA-3072** | HNDL (classical weakness fixed on this branch) | Medium (dormant-likely) | Classical fix done (`KMSEngine.MIN_RSA_KEY_SIZE`); remove if dormant, else ML-KEM/hybrid |
| 2 | WireGuard/Tailscale tailnet + Funnel (carries secrets) | Curve25519 ECDH | HNDL | High | External — track upstream PQ, upgrade clients |
| 3a | Plain-HTTP default hops (controller 7780, `ar-memory` 8020, tracker 8030, `NodeProxy` 7766) carrying bearer tokens, secrets and job traffic | **None** | Present-day confidentiality, worse than HNDL wherever the hop is not loopback/private | **Highest, if any such hop crosses an untrusted network** | Deployment: verify each ingress boundary; bind to loopback/tailnet or front with TLS. Not a PQ algorithm change |
| 3 | Outbound TLS clients (GitHub, Slack, LLM, any `https://` tracker/controller URL) | JDK/OpenSSL default KEX | HNDL | High | Gated on a JDK with the `X25519MLKEM768` TLS group (JEP 527; possibly later than 25), an OpenSSL ≥ 3.5 for Python, and peer support |
| 4 | SSH key exchange (agents ↔ GitHub & hosts) | OpenSSH default KEX, unpinned; agent image is OpenSSH 8.9 (classical `curve25519-sha256` preferred) | HNDL | High | Newer base image for `mlkem768x25519-sha256` (OpenSSH ≥ 9.9); interim `sntrup761x25519-sha512`; needs GitHub to accept |
| 5 | `KMSEngine` keypair (if live) | Was RSA-2048 (size ignored), **now ≥ RSA-3072 enforced** | HNDL | Medium (dormant-likely) | ML-KEM/hybrid; confirm reachability first |
| 6 | JSch in `graphpersist` (`ScpDownloader`, legacy `ImageResource` only) | Unmaintained SSH lib; any host key accepted; transfer stubbed out | HNDL + stale | Medium (dormant-likely) | Remove with the legacy path if dormant; else maintained fork; coordinate with Java-25 plan |
| 7 | `NodeProxy` optional PBE mode (only if `group.proxy.password` is set) | `PBEWithMD5AndDES` (56-bit DES + MD5 KDF) | Symmetric — not a PQ break, but classically weak | Low–Medium (classical, if configured) | Confirm whether any deployment sets a password; remove the mode if not, else replace DES/MD5 with a modern KDF + AES. The `NodeProxy` class itself stays — it is the live transport |
| 8 | `SystemUtils` MD5 asset-download checksum | MD5 | Integrity, not quantum | Low | **Code fixed on this branch:** a mismatching download is deleted and refused, and `AssetInfo`/`Asset` carry a preferred `sha256`. Remaining: publish SHA-256 values in asset metadata |
| 9 | SSH host keys / host-key auth | OpenSSH host keys | Forgery (not HNDL) | Low | No SSH host-key PQ standard yet — wait |
| 10 | All HMAC-SHA-256 / SHA-256 signing & integrity (§4) | Symmetric/hash | **Not a quantum risk** | None | N/A — listed for completeness |
| 11 | AES/symmetric at rest, CSPRNGs | Symmetric | **Not a quantum risk** | None | N/A |

---

## Proposed target standard for the whole system

A single, legible target the follow-up jobs can all aim at:

- **Key exchange / confidentiality (the HNDL fix): hybrid, everywhere a peer
  supports it.** TLS: `X25519MLKEM768`. SSH: `mlkem768x25519-sha256`. Hybrid
  rather than pure-PQ so a flaw in ML-KEM still leaves the classical half, which
  is the conservative consensus choice during transition.
- **Signatures, when any are introduced: ML-DSA (FIPS 204)**, or SLH-DSA
  (FIPS 205) where a stateless hash-based signature's conservatism is worth its
  size. Today the system has none to migrate; this is the rule for new ones.
- **Symmetric & hash floor: AES-256, SHA-256 or larger, HMAC-SHA-256** — with
  SHA-384 or larger for any future use that relies on collision resistance as a
  security boundary (Summary, fact 2). Met except the MD5 asset checksums still
  published without a SHA-256 value (item 8) and `NodeProxy`'s optional
  `PBEWithMD5AndDES` mode (item 7).
- **Crypto provider: the platform's.** Keep using the JDK and OpenSSL defaults
  rather than bundling a library, so the PQ upgrade is a *platform version
  bump*, not a code migration — which is why the JDK version (Java 25 and
  possibly the release after it, §2) and the images' base OS release (§1, §2)
  are on the critical path for TLS and SSH.
- **Secrets stay transport-protected**, inheriting §2/§6; adopt envelope
  encryption at rest only if the owner wants defence against disk/backup theft
  (a separate decision, not strictly PQ).

## Phased migration plan

Each phase is scoped to become one follow-up job on this workstream.

- **Phase 0 — Decide the fate of the legacy crypto (owner + one investigation
  job).** Determine whether `io.flowtree.aws`, `NodeProxy`'s optional password
  (PBE) mode (`group.proxy.password`/`group.proxy.crypt` — **not** the
  `NodeProxy` class, which is the live 7766 transport), and the `ImageResource`
  `scp://` loader (`ScpDownloader`, item 6) are used in production. If dormant,
  remove them (closes items 1, 5, 7 outright, and item 6 once nothing else uses
  JSch). The immediate classical fix for item 1 (RSA-1024 → RSA-3072) has
  already landed on this branch, because it was safe either way. In the same
  job, verify the ingress boundary of every plain-HTTP default hop (item 3a).
- **Phase 1 — Platform upgrade as the TLS and SSH enabler.** Sequence with
  [PLAN-20261121-java-25-upgrade.md](PLAN-20261121-java-25-upgrade.md). Java 25
  brings ML-KEM but, unless JEP 527 lands in it, not the `X25519MLKEM768` TLS
  group that item 3 needs; first establish which JDK release ships that group,
  and treat that release (not 25) as the TLS prerequisite. Separately, move the
  agent, controller and CI images off the Ubuntu 22.04 (`jammy`) base to a
  release with OpenSSH ≥ 9.9 and OpenSSL ≥ 3.5 — the Java-25 plan keeps
  `jammy`, so this is additional work, and it is what makes item 4 and the
  Python half of item 3 possible. No crypto code changes — this phase just
  makes the defaults capable. Done when `ssh -Q kex` in each image lists
  `mlkem768x25519-sha256`, the images' Python reports an OpenSSL ≥ 3.5, and
  the JDK in use lists `X25519MLKEM768` among its supported named groups.
- **Phase 2 — Turn on hybrid TLS and SSH where peers allow (item 3, 4).** With
  the platform capable, verify negotiation end-to-end: outbound TLS to each
  provider, and SSH KEX to GitHub and between hosts. The images got their
  OpenSSH in Phase 1; this phase upgrades OpenSSH on the macOS and Linux hosts
  themselves, which no image change reaches. Record which peers actually
  negotiate PQ and which fall back — the external items (§6) will fall back
  until the peer ships. Secrets that already crossed a classical KEX (for
  example the fleet store URL copied by `--store-from`, §1/§3) remain
  harvestable; whether to rotate them once the hybrid KEX is in place is
  owner decision 9.
- **Phase 3 — Retire stale SSH tooling (item 6).** Only if Phase 0 finds the
  `scp://` loader live: move `graphpersist` off unmaintained JSch to a
  maintained fork/replacement with modern KEX, add host-key verification, and
  restore the missing transfer, coordinated with the Java upgrade. If Phase 0
  removes the loader, this phase reduces to dropping the JSch dependency.
- **Phase 4 — Hash hygiene (item 8). Code half done on this branch.**
  `SystemUtils.download(url, dest, algorithm, expectedDigest)` now deletes a
  file whose digest does not match and returns `null` (the legacy MD5 overload
  delegates to it and fails closed too), and `AssetInfo`/`Asset` carry an
  optional `sha256` that is verified in preference to `md5`, both on download and
  when checking a local copy (`AssetIntegrityTest`). The content-addressing
  `Signature.md5`/`SystemUtils.md5(File)` identity uses are left alone (§5).
  **Remaining (data):** the published asset metadata lives outside this
  repository and must gain SHA-256 values; done when no asset metadata carries
  only an MD5.
- **Phase 5 — Per-repository re-sweep.** Re-run §1–§5 against each downstream
  product repository, because the cross-repo assumption breaks exactly where a
  product owns its own keys, TLS pins, or crypto library. One job per repository.
- **Phase 6 — Track the external dependencies (§6) continuously.** Not a
  one-shot job: watch Tailscale/WireGuard, GitHub, and the LLM providers for PQ
  support and upgrade clients as it ships. Fits a recurring task rather than a
  branch.

## Decisions the owner must make

1. **Is the legacy `io.flowtree.aws` path, `NodeProxy`'s password (PBE) mode,
   or the `ImageResource` `scp://` loader live?** Removal vs. migration for
   items 1, 5, 6, 7 hinges on this. (`NodeProxy` itself is live and stays.)
2. **RSA-1024 in `Encryptor` (item 1)** — resolved on this branch: the keypair
   is now RSA-3072 and `KMSEngine.genKeyPair` refuses smaller RSA keys. What
   remains is decision 1 (remove the path or migrate it to ML-KEM).
3. **Envelope encryption of secrets at rest** — in scope for this workstream, or
   a separate security hardening track? (It is only incidentally a PQ topic.)
4. **How aggressively to pursue hybrid before peers are ready** — enable-and-
   fall-back now (gets us PQ the moment each peer flips), or wait until a given
   peer supports it? Affects Phase 2 ordering.
5. **Scope of the per-repository re-sweep (Phase 5)** — which downstream
   repositories, and in what order.
6. **MD5 (item 8) asset metadata** — the code fix landed here; who publishes
   SHA-256 values in the asset metadata, and when?
7. **Interim non-NIST SSH hybrid** — should the fleet prefer
   `sntrup761x25519-sha512` now (an explicit `KexAlgorithms` ordering, or a
   base image with OpenSSH 9.x) as an HNDL mitigation while waiting for
   ML-KEM, or wait for `mlkem768x25519-sha256` only? §1.
8. **Base-image move** — the `jammy` base pins OpenSSH 8.9 and OpenSSL 3.0
   in the agent, controller and CI images. Move it as part of this workstream,
   or fold it into the Java-upgrade plan, which currently keeps `jammy`?
9. **Rotation after the KEX fix** — HNDL means a secret sent before the
   hybrid KEX was enabled is already exposed to a future decryptor. Rotate the
   long-lived secrets that crossed classical SSH or TLS (the fleet store's
   Postgres password, provider API keys, GitHub tokens) once Phase 2 lands, or
   accept the exposure?

## Not verified

- **Whether `io.flowtree.aws`, `NodeProxy`'s password mode, or the `scp://`
  loader execute in production.** Reachability from `io.flowtree.Server` (and
  of `ScpDownloader` from `ImageResource`) is confirmed from source; live use is
  not. Whether any deployment sets `group.proxy.password` was not checked.
- **The ingress boundary of each plain-HTTP server** (7780, 7766, 8020, 8030) —
  whether a deployment exposes it beyond loopback, a private Docker network or
  the tailnet.
- **The exact OpenSSH version on each host.** The agent image's version follows
  from its Ubuntu 22.04 base (8.9 series, no ML-KEM KEX) and was read from the
  Dockerfile, not from a built image; the macOS and Linux hosts were not
  inspected.
- **The OpenSSL version behind the `python:3.11-slim` images** (tracker, MCP
  manager, MCP memory), hence whether they can negotiate `X25519MLKEM768`. The
  tag does not pin a Debian release.
- **Which JDK release ships the `X25519MLKEM768` TLS group (JEP 527).** The
  web could not be consulted during this review; the claim that it is not in
  JDK 25 should be confirmed before Phase 1 is scheduled.
- **GitHub's current SSH and TLS PQ posture** — whether its endpoints negotiate
  any hybrid group today. It was recalled, but not confirmed, that GitHub
  announced `sntrup761x25519-sha512` support on its SSH endpoint in 2025. If
  that is right, the interim hybrid of owner decision 7 would take effect
  against GitHub as soon as the agent prefers it, which makes that decision
  more pressing.
- **Tailscale/WireGuard PQ status** in the deployed version.
- **The proxy/Funnel TLS configuration** terminating public inbound traffic —
  its cipher/group policy was not inspected.
- **The downstream product repositories** were not examined at all; the
  cross-repo section is reasoning about where the assumption breaks, not a sweep
  of those repos.
- **Dependency versions** (JSch, HttpClient, Netty, Slack SDK) were read as
  "old/unmaintained" from the poms; the poms are the source of truth for the
  exact versions and are not restated here.
