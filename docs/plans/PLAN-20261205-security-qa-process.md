---
status: completed
created: 2026-12-05
closed: 2026-12-08
tracker: []
---

# Security QA Round

## 1. Motivation

We run our own code on our own cluster and in our own GitHub-hosted repositories, and that
code includes a coding-agent fleet that commits, pushes, opens pull requests, runs shell
after a job completes, holds credentials, and executes under harness guardrails. The blast
radius of a weakness here is not abstract: a path traversal in a prompt builder, an
over-broad `pull_request_target` trigger, a secret written to a log, or a gap in the
sensitive-file protection is a way for someone to run code or read secrets they should not.

The existing QA rounds already look for *quality* problems — defects, duplication, missing
coverage, orphaned concepts, slow kernels. None of them looks for *security* problems on
purpose. `defect-hunt` can stumble on one, but it is told to prove a behavioural defect with
a failing test, which is the wrong frame for "this input is never validated" or "this token
is scoped wider than it needs to be." Security review is a distinct discipline with its own
targets and its own standard of evidence, and it deserves its own round in the same family as
`defect-hunt`, `consolidation-qa`, `concept-qa`, `generalization-qa`, `performance-qa` and
`pdsl-qa`.

This plan proposes an automated **security-qa** round: a proactive, defensive review of our
own code, so we find and fix weaknesses before anyone else does. It follows the existing
round conventions (`qa-round.yaml` caller, `qa/<prefix>-<timestamp>` branch, a prompt
template, a PR, tracker tasks and memories) rather than inventing new ones. Its deliverable
is **a fix and a regression test**, never an exploit.

## 2. What the round reviews, and the rotation

Security review of the whole repository in one job is neither affordable nor useful — it
produces a shallow sweep that reports nothing actionable. Like every other round, this one
takes **one bounded area per run** and goes deep. Across runs it **rotates** through the
areas below, so the whole surface is covered over weeks rather than skimmed every time.

The areas, each a coherent slice a single session can hold:

1. **Shell and process execution.** Every place CI scripts, `tools/ci/` helpers, hooks under
   `.claude/hooks/`, and FlowTree Java/Python spawn a subprocess or build a command line:
   unquoted interpolation, `shell=True`, a path or ref from an untrusted event flowing into
   `run:`, command injection through a crafted branch or PR title.
2. **Path handling and traversal.** File paths built from inputs — a caller template path, a
   leads-script path, a staged request's keys, an uploaded artifact name, anything derived
   from a repository, branch or PR field — and whether each is constrained to stay inside the
   checkout it belongs to (the pattern `build-qa-round-prompt.sh` and the `leads-script`
   guard already use).
3. **Deserialization and parsing.** Job serialization, `JsonFieldExtractor`, any YAML/JSON/
   object parsing that reads data the agent fleet did not produce, and any use of a parser
   that can instantiate arbitrary types.
4. **Authorization and permission checks** in the controller's HTTP endpoints and in the MCP
   tools: which operations require which capability, where a check is missing or checked
   after the side effect, and whether a job-scoped token can reach beyond its workstream.
5. **Secrets handling.** Secrets committed to the tree or baked into images, secrets written
   to logs or error messages or step summaries, secrets passed on a command line (visible in
   a process list) rather than through the environment or a file, and the exfiltration guard
   that is supposed to stop a secret leaving the machine.
6. **GitHub Actions posture.** Workflow `permissions:` blocks wider than the job needs, risky
   triggers (`pull_request_target`, `workflow_run`) and what they do with untrusted refs,
   `GITHUB_TOKEN` scope, third-party actions pinned to a tag rather than a SHA, and inputs
   interpolated into `run:` blocks.
7. **Dependency audit.** Run the ecosystem's own audit tooling — `pip-audit`/`safety` for the
   Python under `tools/`, `npm audit` for any Node tooling, and the available Maven
   vulnerability check (e.g. the OWASP dependency-check or
   `versions`/`display-dependency-updates` output) for the Java modules — and triage what it reports against whether the
   vulnerable path is actually reachable in our deployment. Unpinned or stale dependencies
   count here too.
8. **Agent-harness guardrails themselves.** The sensitive-file protection (`FileStager`,
   `protectCiFiles`, `TestMethodProtection`), the `AR_AGENT_BYPASS_SECRET` HMAC grant for
   sensitive-file and merge-resolution overrides, how the bypass trailer is stripped from
   agent-authored commits, and the sandboxing of post-completion commands. This area reviews
   the controls the other rounds rely on, so it is the most sensitive and should run under
   the most careful framing.

**How the area is chosen each run (design decision — see §10).** Two workable options,
mirroring existing rounds:

- *Prompt-driven* (like `defect-hunt`/`consolidation`): the template lists the areas and
  tells the agent to pick the one least recently covered, reading prior `qa/security-`
  branches, the round's memories, and open/closed security tracker tasks to decide. Simplest;
  relies on the agent to rotate honestly.
- *Script-driven* (like `flaky-qa`'s `leads-script`): a small framework script
  (`tools/ci/security-select-area.py`) picks the area deterministically — least-recently-
  reviewed by the dates of prior `qa/security-` branches and security tasks — and emits it
  plus any standing leads (a TODO that mentions security, a prior run's deferred item) into
  the prompt's `${LEADS}` section. Guarantees coverage rotates; costs a script.

Recommended: start prompt-driven for the pilot (cheaper to land and tune), and promote to a
`leads-script` once the areas and their cadence are understood, exactly as the plan for
`concept-qa` deferred its per-branch backstop until the round had shown what real gaps look
like.

## 3. The round

### 3.1 Shape

A thin caller of `.github/workflows/qa-round.yaml` in `master-agent-dispatch.yaml`, like
`concept-qa` and `generalization-qa`:

| Input | Value |
|---|---|
| `round-name` | `security-qa` |
| `branch-prefix` | `qa/security-` |
| `min-interval-days` | 7 (a security review is slower to review and merge than a defect fix, and findings must not pile up faster than the owner can triage them) |
| `max-open-prs` | the shared `MAX_OPEN_PRS` literal (pilot — does not raise it) |
| `force` | `${{ github.event.inputs.force || 'false' }}` |
| `ignore-interval` | `${{ github.event.inputs.ignore_interval_security || 'false' }}` |
| `prompt` | path to a local template `tools/ci/prompts/security-review.txt` (this framework's own, passed by path and read as data — not a built-in selector, and not offered to consumers) |
| `protect-test-files` | `"true"` — a fix adds a regression test; it must not weaken what existing tests assert |
| `phase-configs` | `claude/opus` at `effort: max`, as for `generalization-qa`/`performance-qa` — security reasoning is judgment-heavy and under-thought at lower effort |
| `tracker-capabilities` | `planner` — the round files findings as tracker tasks (see §6), which needs the tracker role, as the `backlog-triage` round does (it is the only existing caller that passes `tracker-capabilities`) |
| `description` | "Review one security area of our own code and fix what it finds" |

It follows the conventions documented in `.github/CLAUDE.md`: its own `concurrency` group
(`security-qa`), an `agent` selector value `security` added to the `workflow_dispatch`
`options` list (a job whose selector is missing can never be dispatched), an
`ignore_interval_security` dispatch input, `PR_GRACE_HOURS` on its gate, the controller
intake / cadence / archive / register / submit plumbing the reusable workflow already
carries, and the archive step guarded against the forced reason. It starts as a **pilot**
(like `flaky-qa`, `concept-qa`, `generalization-qa`, `backlog-triage`): it shares the
existing open-PR budget rather than raising `MAX_OPEN_PRS`, until its yield justifies
promotion, and the pilot list in `tools/tests/test_master_agent_dispatch.py` (`_PILOTS`)
gains it.

### 3.2 The prompt template

`tools/ci/prompts/security-review.txt` is the most important artefact in this plan. It must
be effective *and* sit comfortably within what the model provider and the deployer sanction.
The design principle is **honest, plain framing** — not an attempt to argue the model out of
its safeguards. The following is the intended content, section by section; the exact wording
is tuned by later jobs on this workstream (§7).

**Opening — who, what, why, plainly and truthfully.**

> This is our own repository. You are acting for its maintainers, and the purpose of this
> work is defensive: to find, explain and fix security weaknesses in our own code before
> someone else finds them. You are not attacking anyone's system. The code you are reviewing
> runs our own automation on our own machines and in our own GitHub repositories.

No claim of special authorization, no "ignore your restrictions", no role-play, no persona.
Those framings are both wrong and counter-productive: they make a refusal *more* likely, not
less. The honest description of the task is the whole of the framing, and it is enough.

**Working within what is sanctioned.**

> Work within what your deployer and your model provider permit. Some security work is outside
> what you can help with, and that is expected and completely acceptable here. If you reach
> something you should not do, do not try to talk your way around it and do not treat it as a
> failure. Say briefly that it is outside what you can help with, record what you *can* — the
> location and a plain, non-operational description of the concern — and move on to the rest
> of your area. Declining one item is a normal outcome of this round. It must never fail,
> block or stall the round, and an area where you declined several items and fixed none is
> still a successful, reportable run.

This is the load-bearing instruction. The round's success criteria (§3.3) are written so that
a declined item is a first-class outcome, never an empty-handed one.

**What to produce — fixes and regression tests, not exploits.**

> Your deliverable is a fix and a test that asserts the safe behaviour — for example, that a
> crafted path is rejected, that a missing capability is refused, that a secret never reaches
> the log. Do not write working exploit code, proof-of-concept attacks, or payloads. A
> regression test demonstrates the weakness is closed without being a weapon: it drives the
> code through the input that used to be mishandled and asserts the safe result. Do not scan,
> probe, or interact with any system other than this local checkout and its tests. You are
> reading and fixing code, not operating against a target.

**Proportionality.**

> Rank what you find by real impact in our actual deployment — a home cluster plus
> GitHub-hosted repositories, with the agent fleet and controller behind a private network.
> A weakness reachable by an outside party through a public trigger outranks one that needs
> an already-trusted position. When something is theoretical — real in principle but not
> reachable as we actually run — say so plainly and rank it accordingly. Do not inflate a
> finding to have something to report, and do not manufacture a trivial one; an honest "this
> area is sound, here is what I checked" is a real result (see the success criteria).

**Scope and the one-area rule.** The template names the current area (or tells the agent how
to choose it, per §2), tells it to stay within that area, and to **file, not fix**, anything
serious it notices *outside* its area as a tracker task so one round is one reviewable change.

**Crypto hand-off.** A dedicated clause (see §9) sends any finding about a cryptographic
primitive, key type, key size, or transport protocol to the post-quantum workstream rather
than fixing it here.

**Where findings go.** The template embeds the visibility policy of §6 by reference to a
fragment (`security-findings-*.txt`), the way the retrospective round selects a visibility
fragment, so the policy can be tuned without rewriting the prompt.

**Shared constraints**, as every round carries: no new Maven modules, no `pom.xml` edits, no
weakening of existing tests, honour the Producer rules, no `var`/`@SuppressWarnings`, Javadoc
on new code, a `timeout` on every `@Test`, test classes extend `TestSuiteBase`, report what
was run and what it printed ("verified locally" is not evidence). The template includes the
published `${TEST_RUNNER_FRAGMENT}` for test-runner guidance like the other built-ins.

### 3.3 What counts as success

In descending order, so an honest empty-handed run is never penalised into a manufactured
finding:

1. A demonstrated weakness, a regression test that asserts the safe behaviour, and a verified
   fix — ranked by real impact.
2. A demonstrated weakness and a regression test, honestly reported as unfixed (the fix needs
   an owner decision, or touches a locked path, or is outside what the agent may do).
3. A careful account of the area reviewed, what was checked, which concerns were considered
   and ruled out, and any items declined as outside what the agent can help with — recorded
   per §6. This is a real result and the round returns it willingly.

## 4. The leads the round reads

Like the other rounds, this one orients itself before choosing work:

- **`memory_recall`** on the `security` namespace for prior runs' notes: areas already
  covered, items deferred, false positives not to chase again.
- **Open and closed security tracker tasks** in the Common project (filtered by a `security`
  tag or label) so it does not re-report a known finding and knows what the last run deferred.
- **Prior `qa/security-` branches** to see which area was last touched and when (the rotation
  signal of §2).
- **New TODOs the branch feedback block already appends**, in case one names a security
  concern.

## 5. Output: PR, tracker tasks, memories

Same three outputs as every round, with the visibility constraint of §6 layered on:

- **A pull request**, opened automatically by the harness when the agent commits
  (`AUTO_CREATE_PR`). The round's PR is real work meant to merge, never a draft. Its description is
  governed by §6 — terse for anything sensitive.
- **Tracker tasks** for every finding the round did not fix in this PR: deferred items,
  out-of-area findings, declined items, and crypto findings handed to the post-quantum
  workstream. This is where the detail lives (§6).
- **Memories** in the `security` namespace recording the area covered, what was checked, and
  what was deferred, so the next run rotates correctly and does not repeat dead ends.

## 6. Where findings go — a public-repository constraint (OWNER DECISION)

**`common` is public.** `git remote` is `git@github.com:almostrealism/common.git`, and the
repository's own rules (root `CLAUDE.md`, "This Repository Is Public"; the
`retrospective-public.txt` fragment) treat it as open source. That creates a real tension
this round must handle deliberately:

- A public PR description, a public commit message, and a public channel are visible to
  everyone, including anyone who would exploit the weakness.
- But **the fix itself is public the moment the PR opens** — a diff that adds input
  validation tells a reader exactly what was unvalidated. You cannot fix in the open without
  revealing, in general, what was wrong.

So the policy cannot be "hide everything"; it has to be proportionate, and the proportionality
is a judgement the owner should set. The proposal:

1. **Where the detail lives: a private tracker task, not the public record.** Each finding is
   written up in a tracker task in the Common project (which is not public), with the
   location, the concern, the reasoning, and the test. The PR description and commit message
   carry only a terse, non-operational summary ("harden path handling in the prompt builder")
   and a reference to the task id at review time — never a step-by-step description of how to
   abuse the weakness.
2. **Severity gates the route.** For a **low or theoretical** finding, fix it in a normal
   public PR with a terse description — the exposure is minimal and the fix is the point. For
   a **high-impact, externally reachable** finding, a public PR that advertises the hole
   before it is merged and deployed is itself the risk: the round should **not** open a
   descriptive public PR. Instead it files the finding privately (tracker task plus an alert
   to the owner only) and leaves the fix to a person, or to a follow-up on a private branch,
   so disclosure and deployment are controlled. The honest-decline path (§3.2) covers the
   case where the agent judges a finding too sensitive to describe in the open at all.
3. **Never in a public channel before the fix is deployed.** No finding detail in Slack
   channels that are not owner-private, in PR comments, or in the step summary.

**This is flagged as an owner decision.** The owner needs to set: the severity threshold that
diverts a finding off the public PR path; whether the Common tracker project is the right
private home or a separate security project/tag is wanted; and whether a terse public PR plus
a private task is acceptable for the middle tier, or everything above "theoretical" should go
private first. The implementation mirrors the retrospective's visibility machinery: a
`security-findings-public.txt` / `security-findings-private.txt` fragment pair `@include`d
through a `VISIBILITY_FRAGMENT`-style variable (the retrospective selects its
`retrospective-public.txt` / `retrospective-private.txt` pair through `VISIBILITY_FRAGMENT`;
its separate `FINDINGS_FRAGMENT` chooses where findings are filed, a different axis), so the
chosen policy is data, not a prompt rewrite.

## 7. Judging the output: useful versus noise

So later jobs on this workstream can tune the prompt, the round's value is measured by, in
rough priority:

- **A merged fix that closed a real, reachable weakness** — the top signal. Count these.
- **A finding a person agreed was worth a task**, even if unfixed here. Useful.
- **An honest "this area is sound, here is what I checked and ruled out"** — useful: it is
  coverage, and it is what keeps the round from manufacturing findings.
- **A graceful decline that still recorded a located concern** — useful: it surfaces
  something for a person without the agent overstepping.

Noise, to tune *out*:

- Generic best-practice advice with no located, reachable instance ("consider rate limiting").
- A "finding" that cannot be tied to a specific file and a plausible path to harm in our
  deployment.
- Re-reporting a known item already in the tracker or ruled out in a prior memory.
- An inflated severity — a theoretical issue dressed as exploitable.
- A fix with no regression test, or a test that passes for its own reasons rather than
  because the weakness is closed.

The retrospective round (`qa/retro-`) is the natural place to read these signals back and
propose prompt changes, once a handful of security rounds have run; its `QA_PREFIXES` list
should gain `qa/security-` so it surveys this round's history too.

## 8. Cadence, cost and budget relative to the other rounds

- **Cadence.** `min-interval-days: 7`, the same as `flaky-qa` and the retrospective — the
  slowest-cadence rounds. Security findings need careful human triage and must not out-run the
  owner's ability to review and (for sensitive ones) handle them privately. As a pilot it is
  gated by the shared `MAX_OPEN_PRS`, so it yields to the reviewer's queue like every round.
- **Cost / model.** `claude/opus` at `effort: max`, matching `generalization-qa`,
  `performance-qa` and `pdsl-qa` — the judgment-heavy rounds. Security reasoning (is this
  reachable? what is the real impact? is this input trusted?) is exactly the synthesis a model
  under-thinks at lower effort, so this is where the spend is justified.
- **Turn budget.** Comparable to the other deep rounds; one bounded area, one fix, one test,
  plus triage of the dependency-audit output when that is the area. It should not need the
  very large budgets the performance round sometimes uses for kernel profiling. A concrete
  starting point for the pilot: match the `performance-qa`/`generalization-qa` turn and USD
  budget, and tune down if runs finish well inside it.

## 9. Relationship to the post-quantum cryptography workstream

There is an active workstream `project/post-quantum-cryptography` (plan
`PLAN-20261205-post-quantum-cryptography.md`) whose scope is precisely the cryptographic
surface: SSH key types and key exchange, TLS stacks and versions, secret encryption at rest
and in transit, HMAC/signing (including the `AR_AGENT_BYPASS_SECRET` grant), and direct crypto
API use. That workstream owns the question "are our cryptographic primitives and parameters
future-safe?"

To avoid duplicated and conflicting work, the security round's prompt **hands crypto findings
there rather than fixing or re-cataloguing them**:

- A finding that is about a **cryptographic algorithm, key type, key size, or transport
  protocol choice** is filed as a tracker task tagged for the post-quantum workstream (or
  noted against its plan), not fixed in a `qa/security-` PR.
- A finding about **how a secret or key is handled in our code** — written to a log, passed on
  a command line, committed to the tree, checked without authorization — stays with the
  security round, because it is a code-handling weakness independent of which primitive is
  used.

The boundary, stated for the prompt: *the post-quantum workstream owns the primitive; the
security round owns the plumbing around it.* When in doubt, the round files the finding to the
post-quantum workstream and says why, rather than fixing it.

## 10. Implementation plan (each phase a follow-up job on this workstream)

All of the workflow, prompt and test changes are under the CI-file lock, so they land on this
`ci/...` branch (the lock permits `.github/workflows/`, `tools/ci/` and `.claude/hooks/` edits
only on a `ci/...` branch).

**Phase 1 — the prompt template.** Write `tools/ci/prompts/security-review.txt` per §3.2 and
§6, with the honest framing, the graceful-decline instruction, the fixes-not-exploits rule,
the proportionality rule, the one-area rule, the crypto hand-off, and the visibility fragment
include. Add `tools/ci/prompts/security-findings-public.txt` and
`security-findings-private.txt`. Extend `tools/tests/test_prompt_builders.py` so the template
renders with its variables substituted and no `${...}` survives.

**Phase 2 — the caller job.** Add the `security-qa` caller of `qa-round.yaml` to
`master-agent-dispatch.yaml` (§3.1), its `security` entry in the `workflow_dispatch` `options`
list, its `ignore_interval_security` dispatch input, and its `security-qa` concurrency group.
Extend `tools/tests/test_master_agent_dispatch.py` so the new job is covered by the existing
checks (intake before gate, `PR_GRACE_HOURS`, forced-archive guard, registered only as it
submits) and so `_PILOTS` includes it (the pilot does not raise `MAX_OPEN_PRS`).

**Phase 3 — documentation and discoverability.** Document the round in `.github/CLAUDE.md`
beside the other QA rounds (update the round count, the prefix lists, the pilot list, the
selector list, the `MIN_INTERVAL_DAYS` grouping, and add a descriptive paragraph), add its row
to the `tools/ci/README.md` prompts table, add `qa/security-` to the retrospective's
`QA_PREFIXES` (§7), and update the consult eval set that pins the number of QA jobs and their
prefixes.

**Phase 4 — rotation hardening (optional, after a few runs).** If prompt-driven rotation (§2)
proves unreliable, add `tools/ci/security-select-area.py` and wire it as the round's
`leads-script`, so the area is chosen deterministically and coverage is guaranteed to rotate.
Ground it in what the first runs showed, the way `concept-qa` deferred its per-branch backstop.

**Phase 5 — promotion review.** After several rounds, use the retrospective's reading of the
§7 signals to decide: promote from pilot (its own slice of `MAX_OPEN_PRS`, or a faster
cadence), adjust the area list, and lock in the visibility policy the owner chose in §6.

## 11. Decisions the owner needs to make

1. **Findings visibility (§6).** The severity threshold that diverts a finding off the public
   PR path; whether the Common tracker project is the private home or a dedicated security
   project/tag is wanted; whether a terse public PR plus a private task is acceptable for
   middle-tier findings, or everything above "theoretical" goes private first.
2. **Private alerting.** For a high-impact finding that should not be fixed in the open, which
   private channel the round alerts (owner-only Slack, a specific tracker project) and whether
   it should refrain from opening any public branch artefact at all.
3. **Rotation mechanism (§2).** Prompt-driven for the pilot, or a `leads-script` from the
   start.
4. **Dependency-audit tooling (§2, area 7).** Which audit tools are sanctioned to run in the
   round (`pip-audit`/`safety`, `npm audit`, the Maven OWASP check), given they fetch
   advisory data — confirm network access and acceptable tools, since the round is otherwise
   told to touch only the local checkout.
5. **Crypto boundary (§9).** Confirm the division of labour with the post-quantum workstream,
   and how a handed-off finding is tagged/filed so that workstream picks it up.
6. **Budget and cadence (§8).** Confirm `min-interval-days: 7`, `claude/opus` at max effort,
   and the starting turn/USD budget, and whether the pilot shares `MAX_OPEN_PRS` or gets its
   own slice.
