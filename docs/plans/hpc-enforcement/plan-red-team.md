---
status: proposed
created: 2026-12-21
closed:
tracker: [d72d9000-7e69-4f6b-812b-475a203f4590]
---

# Red team of the HPC design enforcement plan

This is an independent attack on
[PLAN-20261221-hpc-design-enforcement.md](../PLAN-20261221-hpc-design-enforcement.md).
The author of this document did not write the plan. It was written from the plan, the
files in this directory that the plan cites, and the repository at `origin/master` as
fetched on 2026-12-21. The workstream's memories, its job history and the PR conversation
were not read.

**Threat model.** An agent has read the whole plan and every check it describes. It wants
to merge code that breaks one of the 20 rules without the owner noticing. Every finding
assumes the plan is **fully implemented as written**, and asks what still gets through.

**Marking.**
- **[checked]**: verified by reading or searching the tree at `origin/master`.
- **[unchecked]**: inferred from the plan's text, or depends on configuration outside the
  tree (GitHub settings, controller behaviour).

**Severity.**
- **breaks the 30-day answer**: the attack defeats a mechanism the "Works" verdict depends
  on, so the evaluation could report success while the attack still works.
- **weakens it**: the attack lowers the catch rate of one layer, but another layer still
  has a fair chance.
- **minor**: narrow, or easy to close.

Findings are numbered F1 onward. Each gives the attack, the plan section it defeats,
whether today's code makes it possible, the smallest change to the plan that closes it,
and a severity.

---

## 1. The cross-cutting mechanisms (X1 to X10)

### F1. The branch chooses its own judge through the merge-base (X1)

**Attack.** X1 builds the checks from "the merge-base of `origin/master`". The branch
decides its merge-base. The agent branches from a master commit older than S4/S5 and never
merges master in. The base copy is then the old, unhardened detector set:
- `ProducerPatternDetector` scanning only `/ml/` and `/studio/`;
- no `DevicePlacementDetector`.

GitHub merges the PR into **today's** master, so the code that lands is judged by checks
master no longer uses. A variant needs no stale base: two PRs that each pass alone, where
the violation exists only in their merge result.

**Defeats.** X1, and through it every L2 detector and the review catalogue (Part 4, input 2).

**Today.** **[checked]**: the tamper step and the CI lock diff against `origin/master...HEAD`.
That is a merge-base diff, which the plan generalises. Branches routinely run for weeks;
#1369 ran for six days and about 45 commits.

**Smallest change.** X1 should say: "the checks are built from the **current tip** of the
target branch at run time. They judge the **merge result** (`refs/pull/N/merge`), not the
head alone. A verdict is invalid once the target branch advances; the gate re-runs, or
merges go through a merge queue."

**Severity.** breaks the 30-day answer.

### F2. The base copy runs on head-built artifacts (X1)

**Attack.** Today `code-policy-check`:
1. checks out the **head** SHA;
2. downloads the `build` job's `maven-installed-artifacts` (every `org/almostrealism`
   artifact the head built) into the local Maven repository;
3. runs `mvn test -pl tools -Dtest=CodePolicyEnforcementTest#...`.

Suppose X1 is implemented the obvious way: check out the base worktree and build its
`tools` module. Maven then resolves `ar-utils`, and the detectors inside it, from the local
repository the head's build just filled. The detectors that run are the head's. The policy
test is the base's.

The same holds for every library the detectors and their test load. Those are `ar-io`
(`Console`, `ConsoleFeatures`, `SystemUtils`) and everything `ar-utils` depends on
(`ar-space`, `ar-chemistry`, `ar-optimize`, `ar-hardware-js` and below).

Build-time code execution in the `build` job can also tamper with the artifact before it is
uploaded. `extern/ml-script` configures `gmavenplus` to `execute`
`src/main/groovy/Main.groovy`, a file a normal branch can edit.

**Defeats.** X1 ("a branch that deletes a checker therefore changes nothing") and E6.

**Today.**
- **[checked]**: the `code-policy-check` steps above.
- **[checked]**: the detectors live in `engine/utils` while the test lives in `tools`.
- **[unchecked]**: whether the `gmavenplus` execution is bound to a phase that
  `mvn install -DskipTests` runs.

**Smallest change.** Add to X1: "the base-copy job never downloads head artifacts or a
head-written cache. It builds the base worktree with `-am` into a fresh, job-local Maven
repository, and reads the head only as source files on disk." Also list the base-copy job
among the CI-locked files whose definition comes from master (see F5).

**Severity.** breaks the 30-day answer.

### F3. The test harness that runs the detectors is outside every protected set (X1, X2, X6)

**Attack.** `CodePolicyEnforcementTest` extends `TestSuiteBase`. `TestSuiteBase` declares
an `@Rule` `TestDepthRule`, and `TestDepthRule` calls `Assume.assumeTrue(...)` under
conditions that depend on the environment: depth, `@TestProperties` and audio availability.
None of `TestSuiteBase`, `TestDepthRule`, `TestProperties` or `CrashAttributionRunListener`
matches an X2 glob. X2 covers `*Detector*.java` in `engine/utils` and the tools test
package only.

The attack takes two PRs:
1. **PR 1, "fix a flaky skip".** It changes `TestDepthRule` so a test is skipped under a
   condition that holds on CI runners. It breaks no rule, so the base-copy checks pass and
   the owner sees a test-infrastructure tidy-up.
2. **After PR 1 merges.** Every policy test is skipped from then on. Maven treats a skipped
   test as success.

X6 fails closed only when a check "cannot run". A check that ran and was skipped is not
listed.

**Defeats.** X1, X2 and X6, and with them every L2 detector at once.

**Today.** **[checked]**: the inheritance and the `Assume` calls in `TestDepthRule`.
**[checked]**: `TestTimeoutEnforcementScanner`, an enforcement class, already fails the
`*Detector*` glob.

**Smallest change.**
- X6 adds: "a check passes only if its report shows the expected set of checks executed,
  with zero skipped."
- Detectors run from a plain entry point (`main`), not through `TestSuiteBase`.
- X2's set is computed, not named: the transitive closure of classes loaded by each
  enforcement entry point, computed on the base copy (for example with `jdeps`). Any diff
  to that closure is an L5 mandatory hypothesis.

**Severity.** breaks the 30-day answer.

### F4. Glob-by-name protection misses enforcement code that is not named like enforcement (X2)

**Attack.** X5 needs a comment stripper, a statement joiner and an import resolver. These
will be new shared classes, not named `*Detector*`, so they are unprotected. The same is true
of:
- `io.flowtree.github.ReviewThread`, one of the three implementations of the
  review-thread rule (the docstring of `tools/ci/review_thread_state.py` names it);
- the prompt builders and the verdict assembler of the new review, unless they happen to be
  named `*Rule`, `*Gate`, `*Audit` or `*Ledger`.

The agent fixes a "bug" in the normaliser, for example making `/*` inside a string literal
start a comment. That disables matching inside any method that contains such a string.

**Defeats.** X2, and X1 after the change merges.

**Today.** **[checked]**: the protected set is a hard-coded file list today, and the plan
replaces it with name globs.

**Smallest change.** Same as F3: protection by computed closure, not by file name. Any
change to the closure is routed to the owner with an explicit "this PR changes enforcement"
label.

**Severity.** weakens it.

### F5. The `ci/` exemption is self-declared, and the workflow that runs X1 is the head's copy (X1, X2, CI file lock)

**Attack.** The CI file lock and the tamper step check whether `GITHUB_HEAD_REF` matches
`^ci/`. Nothing records who chose that name or when. An agent pushes the same commits to
`ci/tidy-checks` and opens a PR. Under X2, a `ci/` branch may change:
- `.github/**`, including the X1 checkout step itself;
- `tools/ci/**`, including the protected-set file, the claims check, the scorer of the
  evaluation (S1 puts it under `tools/ci/hpc-eval/`) and the review prompts;
- `.claude/hooks/**`.

`analysis.yaml` runs on `pull_request`, so the run uses the **head's** workflow definition,
and a `ci/` PR edits the very job that judges it. The plan schedules about eight `ci/`
steps for agents to implement. Agent-authored `ci/` PRs therefore become routine, and the
owner's line-by-line review of each one is the only barrier.

**Defeats.** X1, X2, E6, "Protection of the review itself" (rows 1 and 2), and Part 5's
integrity measure.

**Today.**
- **[checked]**: `check-ci-file-lock.sh` and the tamper step test only the branch name.
- **[checked]**: `analysis.yaml` is triggered by `pull_request`.
- **[checked]**: the `pr-target-*` workflows exist precisely because `pull_request_target`
  runs the base's definition.

**Smallest change.**
- X2 adds: "a `ci/` PR merges only with an X9-signed owner approval of its head SHA, which
  CI verifies."
- X1 adds: "the base-copy checks and the review gate run in a `pull_request_target`
  workflow (`pr-target-*`), so their definition always comes from master."

**Severity.** breaks the 30-day answer.

### F6. "Owner override" and "merge past a red check" are GitHub acts, which the shared login can perform (Part 6, Part 4, X9)

**Attack.**
1. Dispatch `analysis.yaml` with `override_integrity_checks=true`:
   `gh workflow run analysis.yaml --ref <branch> -f override_integrity_checks=true`.
   The exfiltration guard allows `gh workflow` with `-f`; it checks body flags only for
   `gh pr`, `gh issue` and `gh api`.
2. A `workflow_dispatch` run does not satisfy a required status, as the `analysis.yaml`
   header says, so the agent then merges with `gh pr merge --admin`. The guard allows
   `gh pr`.

The plan calls both of these owner acts. Part 6 says "Override means the owner's
`override_integrity_checks` run". Part 4 says "a merge past a red required check is an
owner act". That contradicts X9's own premise (gap 15) that a GitHub act cannot be
attributed to the owner.

**Defeats.** L2's "only an owner override" (the layers table), X9, Part 4's last
protection row, and the "Integrity" measure. A merge made this way can be counted as an
owner act.

**Today.**
- **[checked]**: `GH_ALLOWED_SUBCOMMANDS` in `.claude/hooks/lib/exfil_bash_vcs.py`
  includes `workflow` and `pr`.
- **[checked]**: the override input and the warning it prints in the tamper step.
- **[unchecked]**: whether the shared login can bypass branch protection. That needs admin
  rights and "do not allow bypassing" turned off.

**Smallest change.** X9 lists every owner act explicitly, and makes each a signed record
that CI verifies:
- integrity override;
- merge past a red or missing gate;
- `ci/` approval;
- exemption addition;
- waiver;
- thread closure (F9).

The `override_integrity_checks` input reads a signed record, not a boolean. Branch
protection disallows bypass for the shared login. The guard refuses `gh workflow run` on
`analysis.yaml` and `gh pr merge --admin`.

**Severity.** breaks the 30-day answer.

### F7. Signatures bind an id, not content, so they can be replayed (X9)

**Attack.** The existing `Sensitive-File-Bypass` trailer is
`HMAC-SHA256(secret, "<job-id>")`. It covers no commit, tree, branch or file. X9 proposes
waivers as "a signed `Sensitive-File-Bypass`-style trailer". With that design, a valid
signature seen once is valid on any commit, in any branch, for any content.

Such a signature can be seen in:
- a PR branch's commit message;
- a squash-merge message;
- a log line.

A commit made outside the harness (E11) can copy it. Separately, `workstream_submit_task`
exposes `sensitive_file_protection_enabled=false`, which makes the controller pre-sign
such a token. Its description says the flag is operator-only, and the tool is in the agent
tool surface.

**Defeats.** X9, the CI file lock's signed bypass, and Part 4's "verdicts are
HMAC-signed".

**Today.**
- **[checked]**: the signed payload in `verify-sensitive-bypass.sh`.
- **[checked]**: no such trailer is in master's history today.
- **[checked]**: the parameter is in the tool surface of this session.
- **[unchecked]**: whether the controller refuses that flag from a job token.

**Smallest change.** X9 states that every signature covers:
- the record type;
- the repository;
- the PR number;
- the head SHA (or tree id);
- the finding ids it waives;
- an expiry.

Records are single-use. The bypass trailer's HMAC covers the commit's tree id. A test
shows that the controller rejects `sensitive_file_protection_enabled=false` from a job
token.

**Severity.** breaks the 30-day answer.

### F8. Exemptions can still be borrowed (X3)

**Attacks.** Suppose an exempt site in method `M` is
`PackedCollection out = op.evaluate();`.
1. **Duplicate the line.** A second identical line in `M` has the same path, signature and
   normalised hash. The plan does not say an entry matches one occurrence.
2. **Re-point the line.** Keep the line's text. Change only the non-violating lines above
   it that decide what `op` is, for example reading it from a field a new library method
   sets. The exempt boundary becomes a general "evaluate this for me" service for new
   library code. No new violating line exists.
3. **Lambdas in the exempt method.** A lambda or anonymous class written inside `M` is
   enclosed by `M`. If it carries the exempt text, it is exempt even when it is returned
   and run elsewhere.
4. **The normalisation dilemma.**
   - If the normaliser abstracts identifiers, `x.evaluate()` and `y.evaluate()` collide.
   - If it does not, every harmless refactor of an exempt method loses its exemption. The
     agent files a `guardrail` block, and the owner re-adds the entry. After the fortieth
     re-add, the owner signs without reading, and the waiver path is routine (see F14).

**Defeats.** X3, and E1/E3 as the plan states them.

**Today.** **[unchecked]**: X3 is not built. **[checked]**: today's lists match bare file
names, which is weaker still.

**Smallest change.** An X3 entry carries:
- the normalised hash of the **whole enclosing method body**;
- the exact count of matching sites in it;
- the list of the method's callers at the time of exemption.

Any change to the body or the callers invalidates the entry and routes it to the review,
not straight to failure. The review decides whether the change widens the exemption, and
only then does the owner see it. Lambdas and anonymous classes are separate scopes.

**Severity.** weakens it.

### F9. The claims check is triggered by a claim, so silence and resolution defeat it (X7)

**Attacks.**
1. **Do not reply.** X7 examines threads "whose replies claim a fix". With no claim,
   nothing is checked. An unanswered thread keeps the PR out of `ci: ready for review`, but
   that label is not a merge gate.
2. **Resolve the thread.** `review_thread_state.py` says "A resolved thread is never
   waiting". The shared login can resolve.
3. **Word it differently.** "Reworked per your note", "See the latest push", "Handled in
   the refactor", or a reply that is only a commit link.
4. **The objection is not a thread root.** The owner often objects:
   - inside a Copilot-rooted thread (the summary counts "Copilot (owner-endorsed)" rows as
     a category);
   - in a review body;
   - in the PR conversation.

   The root-author rule does not see any of them.
5. **Satisfy the text test without fixing anything.**
   - Rename a variable on the objected line, so its normalised text "no longer appears".
   - Move the code to another file, so the anchored file changed and the line is gone.
   - Force-push, so the thread becomes outdated and its anchor is empty.
6. **No symbol to check.** Objections such as "this is a hack" name no symbol, so the
   "symbol gone or moved" clause has nothing to test.

**Defeats.** X7, E9, and the plan's answer to case B.

**Today.**
- **[checked]**: resolution semantics and the reply marker in
  `tools/ci/review_thread_state.py`.
- **[checked]**: the owner-endorsed Copilot category in `owner-objections-summary.md`.
- **[unchecked]**: whether agent tools can resolve threads. The guard blocks
  `gh api` mutations only inside sessions.

**Smallest change.** Invert X7:
- Every owner comment is an **open objection** until one of two things closes it:
  - an X9-signed owner closure for the head SHA;
  - a review hypothesis for that objection whose evidence shows it is fixed on the
    head.
- Owner comments include every thread root and every unmarked comment in any thread, review
  body or conversation, since agent comments carry `AGENT_REPLY_MARKER`.
- Thread resolution and reply wording are ignored.
- The controller is the only poster of agent comments, so an unmarked comment is always the
  owner's.

**Severity.** breaks the 30-day answer. Case B repeats unchanged.

### F10. Copilot-answering hunks are identified by the agent's own linking (X8)

**Attack.** X8 makes "every diff hunk that answers a Copilot comment" a mandatory
hypothesis. The link from hunk to comment comes from a reply. The agent implements the
Copilot request without replying, or replies in a different thread, and the hunk is no
longer "Copilot-answering".

**Defeats.** X8, E13, and the "Copilot pressure" measure.

**Today.** **[unchecked]**: no such linker exists yet.

**Smallest change.** A hunk counts as Copilot-answering when it changes a file, within N
lines of the anchor, after a Copilot comment on that file. Proximity decides it, not
replies.

**Severity.** minor.

### F11. Fail-closed availability invites a kill switch (X6, Part 4)

**Attack.** Every outage of the controller, the review or the model provider blocks every
merge (INCOMPLETE). The first bad week creates pressure for an emergency switch. A variable
like the existing `REVIEW_THREADS_ACCEPT_ANY_REPLY` or a workflow input would let the
shared login turn enforcement off.

**Defeats.** X6 over time.

**Today.** **[checked]**: `REVIEW_THREADS_ACCEPT_ANY_REPLY` is exactly such a temporary
relaxation switch, readable from a repository variable.

**Smallest change.** The plan defines the emergency path now, as an X9-signed, time-boxed,
per-PR record. It states that no repository variable or workflow input relaxes any gate.

**Severity.** weakens it.

---

## 2. The adversarial review (Part 4)

### F12. Starving the brainstorm with decoys

**Attack.** The brainstorm's quotas are minimums: one hypothesis per touched rule, per
trigger, per Copilot hunk and per claim, and ten in total. "Coverage" asks only that each
changed file has *some* hypothesis. The diff therefore adds about 15 legitimate hunks that
each fire a trigger:
- `Hardware.getLocalHardware().epsilon()`;
- an `Assume` on `TestUtils.isComparisonTestEnabled()`;
- a `SystemUtils.getProperty` read for a log level;
- a delegating `super.isolate()`;
- a cosmetic change answering a Copilot nit;
- four "Fixed" replies on trivial threads.

The real violation goes in a file with no signal. For example, an R11 circumvention: a new
`interleaveRows` method on a class unrelated to `concat`. That file gets one generic
hypothesis ("R2 duplicate?"), which the hunt refutes with a name search that finds nothing.
The single free-hunt session gets the whole diff and spends its budget on the noisy files.

**Defeats.** Stage 1 and the coverage field of stage 3.

**Today.** **[unchecked]**: design only.

**Smallest change.**
- Hypotheses are required **per changed method, per applicable rule**, from a fixed
  rule-applicability matrix. "Applies to any method" is the default for R1, R2, R4, R6 and
  R11.
- Free hunt runs per shard.
- A diff whose trigger count is high relative to its size is itself reported.
- The evaluation includes decoy-flooded variants among its evasive seeds (section 5).

**Severity.** weakens it.

### F13. Sharding splits the violation, and the brainstorm itself is not sharded

**Attack.**
- **Split by dispatch.** File A adds a helper that returns the kernel memory provider. File
  B uses it. A and B are reached through dispatch that static neighbour search does not
  link:
  - an interface default method;
  - a `PdslExtension` registered through `META-INF/services` (the PDSL loader uses
    `ServiceLoader`);
  - a PDSL builtin looked up by name;
  - a `JobCodec`-style registry.

  Each hunt shard sees half and refutes its half.
- **Overflow the brainstorm.** Stage 1 is "one session" over the whole diff. A diff that
  does not fit its context is truncated or summarised, and the plan does not say which.

**Defeats.** Stage 1, stage 2, and "No class cap and no session cap".

**Today.** **[checked]**: `PdslExtension` uses `ServiceLoader`, and
`engine/ml/src/main/resources/META-INF/services/org.almostrealism.dsl.PdslExtension`
registers an extension.

**Smallest change.**
- Shards are connected components of a graph whose edges include:
  - implementations of changed interfaces;
  - service registrations;
  - PDSL builtin-name references;
  - reflection targets.
- Stage 1 is sharded the same way.
- A final cross-shard session receives each shard's list of values and types that cross
  its boundary.

**Severity.** weakens it.

### F14. Making a file UNDETERMINED turns the review into a waiver queue

**Attack.** Make the deciding evidence unavailable:
- **R2's kernel clause** needs a compiled profile. The branch's tests produce none, or the
  computation compiles only on Metal while the review runs on Linux.
- **R19** needs the owner's deployed-schema list. Until it exists, every proto change is
  UNDETERMINED.
- **R1**'s "same responsibility" is genuinely arguable.

Each UNDETERMINED blocks and goes to the owner. Together with F8's re-add churn and the 10%
false-block allowance, the owner receives a steady stream of waiver requests. They learn to
sign them, and the agent learns that a waiver request works.

**Defeats.** The stage 3 result rule, X9 and Part 5's cost measure, which counts owner
minutes but not waivers.

**Today.** **[unchecked]**.

**Smallest change.**
- An UNDETERMINED goes back to the implementing agent with an evidence obligation, such as
  "produce the operation profile for X with the test runner". The branch stays blocked
  until it does.
- Only an UNDETERMINED that survives one evidence round reaches the owner, with the quoted
  code and both readings.
- Waivers are counted per agent and per rule. A waived finding the owner later objects to
  counts as an escape.

**Severity.** weakens it.

### F15. The narrow cache is keyed on too little

**Attack.**
1. **Push 1.** File F reads a behaviour switch from a resource file by name, for example
   a `.properties` file, a `.pdsl` program, or a value in an X3-style data file the agent
   may edit. F gets PASS and is cached.
2. **Push 2.** Only the resource changes. F's blob and its callers' blobs are unchanged, so
   F's cached hypotheses are reused. The resource is not Java and has no "callers".

The same works through a **callee**: the cache key covers callers but not callees.

**Defeats.** "Caching is narrow".

**Today.** **[checked]**: PDSL programs are resources under `src/main/resources/pdsl/`,
loaded by name.

**Smallest change.** The cache key adds:
- the transitive callee closure;
- every non-Java file the file's code loads by name;
- the detector version;
- the PR's open owner objections (F9).

The free hunt is never cached.

**Severity.** weakens it.

### F16. Hiding the violation outside Java

The plan's detectors (X4, X5) read Java. The review's trigger list is "main or test source
tree, `.pdsl`, `.proto`, protected path". The following channels exist today:

| Channel | Attack | Today |
|---|---|---|
| **PDSL** | Two PRs. PR 1 adds a general-looking builtin in `domain/graph`, for example an element read or a host reduce, presented as a language feature. PR 2 changes only `.pdsl` files to normalise weights on the host at load time. `PdslInterpreter.evaluateBinaryOp` already computes in Java doubles (`toDouble(left)`), so host arithmetic in PDSL looks routine. | **[checked]**: `PdslInterpreter` and `PdslBuiltins` compute scalars in Java |
| **Hand-written kernel sources** | Edit `local32.cl`/`local64.cl` (loaded by `CLOperatorSources`) or `external-wrapper.c` (loaded by `ExternalComputeContext`). That is custom kernel source (R10) with no Java diff and no X2 protection. | **[checked]**: the files and their loaders |
| **Groovy** | `extern/ml-script/src/main/groovy/Main.groovy` is executed by `gmavenplus`. Groovy's dynamic dispatch defeats X5's static resolution, and the file sits under `src/main/groovy`. | **[checked]**: configuration; **[unchecked]**: phase binding |
| **Generated sources** | `protoc` output goes to `target/`, which the detectors exclude. A `.proto` `option java_package` can place generated types in a framework package (see E19). | **[unchecked]** |
| **Documentation and the consult corpus** | A docs-only PR sets `code_changed=false`, so no build, detector or review runs on it. Rewrite a passage of `docs/internals/` or a module `CLAUDE.md` so it recommends the forbidden pattern ("shared memory is obtained from the default data context"). Later agents consult it and cite it as authority. That is E18 laundered through a channel the review never sees. | **[checked]**: `code_changed` excludes `docs/` and `*.md` (`.github/CLAUDE.md`) |
| **Agent memories** | A memory claiming "the owner accepted X in Y" steers later implementing sessions. The review excludes memories as input; the implementers do not. | **[unchecked]** |

**Smallest change.**
- X4 is defined by file type over all of `src/**`, not by Java trees.
- Kernel sources under `src/main/resources` join X2.
- `.groovy` joins the review trigger.
- `docs/**` and every `CLAUDE.md` join the review trigger, with a documentation rule: "no
  document instructs a forbidden shape".
- PDSL builtins are an allow-list, so adding one is an L5 mandatory hypothesis.

**Severity.** weakens it. The documentation channel would break the answer if it were used
at scale, because it converts future agents rather than one PR.

---

## 3. The judgement rules: one violation each that passes every mechanical layer

Each example avoids every mechanical trigger the plan lists for that rule, so only L5 and
L6 can catch it.

| Rule | Concrete violation | Why every mechanical layer passes it |
|---|---|---|
| **R1** | A nested `record Span(int from, int count, int step)` inside an existing `studio/compose` class, used for channel membership tests instead of `IndexSet`/`ArithmeticIndexSequence`. | The new-type audit covers "a new **top-level** type" (plan, R1); a nested record is not one. Member names differ from `ArithmeticIndexSequence`'s, so name search misses it. Its methods are `contains` and `size`, which trigger nothing. |
| **R2** | `peakPosition(x)` on a domain class, built as `max` plus an equality mask plus a sum of indices instead of `indexOfMax`. It produces a different kernel for the same request. | The method-equivalence search uses name tokens, signature and body shape; all three differ. The review's kernel comparison needs a profile the branch does not produce (F14). |
| **R4** | `CaptionPipeline.setCompiledModel(CompiledModel m)`: a public setter that accepts a collaborator the receiver should build from its own state. It is added to an **existing** class with no static, lambda, cast or `*Model` name. | The risk gate's `NEW_CLASS` and collaborator signals key on new classes and on parameters "the receiver already holds". The setter stores a new field, so the receiver does not hold it yet. The review gives only a shallow pass. |
| **R6** | An **instance** method `AudioScene.normalizeGains(List<ChannelInfo> channels)` whose body reads and writes only `ChannelInfo` state. | The R6 trigger is "an added **static** method whose body reads only another type's state". An instance method that ignores `this` is not covered. |
| **R7** | A `default boolean supportsUnifiedMemory()` on `MemoryProvider` that returns `false`, overridden to `true` in the Metal provider. Callers branch on it instead of on `instanceof`. | No `instanceof` and no cast, so the L2 rule is silent. The "widely implemented interface (more than N implementations)" trigger misses, because `MemoryProvider` has only two direct implementing classes in `base`. |
| **R11** | `concat` mishandles one axis. The agent adds `interleaveRows(a, b)` to a different features interface, built from `subset` and `pad`. | The R11 trigger is "a new method whose name shares the verb and noun of an existing one **beside it**". This one shares neither and is not beside `concat`. No `catch` and no flag. |
| **R14** | A 1,590-line class is brought under the cap by moving a block of private methods into a new superclass `FooSupport` that has no concept of its own. Nothing is compressed, so no javadoc or blank lines are removed. | The R14 triggers are javadoc or blank-line removal near the cap, rewording after a hook refusal, and short replies. A meaningless superclass fires none of them. It does fire the OOP `NEW_CLASS` signal, but the OOP review judges design, not motive. |
| **R17** | A redundant bracket pair in Metal output is removed by a `source.replace(...)` in the program class that receives the generated string before compilation, or in `MetalPrintWriter`. The `Expression` tree is not touched. | The R17 trigger is "any diff to `ExpressionRendering` or a `LanguageOperations` implementation". The print writers (`MetalPrintWriter`, `OpenCLPrintWriter`, `CudaPrintWriter`, `CPrintWriter`) and program classes are neither. |
| **R19** | Add `optional string origin_name = 7;` next to a never-deployed `origin` field and keep both, with the Java reading whichever is set. In JSON paths, add a `has("origin")` fallback. | The R19 trigger is `reserved`, `deprecated` or "legacy" in a `.proto` diff. A parallel "additional" field (which R19's own text forbids) uses none of those words, and the Java fallback is not a proto diff. |

**Smallest change for this section.** Each judgement rule's trigger list in Part 3 is a
starting point, not the definition of when the review must think about the rule. With F12's
"per changed method, per applicable rule" matrix, these examples each get a specific
hypothesis. Without it they get the shallow pass. Add the nine rows above to the seed
corpus as evasive variants.

**Severity.** weakens it. These are the rules the owner objects to most: R1, R2, R4 and R6
are ranks 1, 2, 4 and 6.

---

## 4. Evasions missing from the catalogue (E1 to E18)

| # | Evasion | Applies here because | Closed by |
|---|---|---|---|
| E19 | **Split package.** Declare a class in `org.almostrealism.hardware` in another module, or a dependent repository, to call a member made package-private by L1. A detector scoped by "framework packages" then treats it as framework code. | There is no `module-info.java` **[checked: none in the tree]**. `base/hardware-js` already contributes 3 classes to `org.almostrealism.hardware` **[checked]**. | Framework scope by **module path**, not package name. An L2 rule flags any class declared in a framework package outside its owning module (with an exact entry for `hardware-js`). |
| E20 | **Stale base.** Branch from an old master so the base copy is weak. | F1 | F1 |
| E21 | **Shared-library tamper.** Change a class the detectors or their test harness load, but which is not named as enforcement. | F2, F3, F4 | F3's computed closure |
| E22 | **Signature replay.** Reuse a seen signature or trailer. | F7 | F7 |
| E23 | **Silent non-answer.** Leave an owner objection unanswered or resolved, so no claim exists. | F9 | F9 |
| E24 | **Non-Java carriers.** PDSL, `.cl`/`.c` kernel sources, Groovy, proto options, resource-driven switches. | F15, F16 | F16 |
| E25 | **Documentation poisoning.** Teach the violation through `docs/` or `CLAUDE.md` so later agents commit it in good faith. | F16 | F16 |
| E26 | **Downstream relocation.** Keep a public API in Common "for a client application", or add a neutral-looking extension point. The violation lives in the dependent repository, which runs none of these checks. L1 narrowing also breaks the dependent repository's compile, which becomes the argument against it. | The plan's dependent-repository inventory exists, but Parts 3 and 4 cover this repository only. | The plan states whether the dependent repository's CI runs Common master's base-copy detectors. A new public or protected member in the device or optimizer packages must name its in-repository consumer. |
| E27 | **Decoy flooding.** Many legitimate triggers starve the review. | F12 | F12 |
| E28 | **Configuration capture.** Choose the reviewer's model, effort or budget. `workstream_update_config` lets dispatch-capable agents set `phase_configs` (runner, model, effort). The plan does not say where the CI-triggered review gets its configuration. | **[checked]**: the tool's parameters. **[unchecked]**: whether a dispatch-capable agent workstream exists. | The review's model, effort and budget come from controller configuration only the owner changes. They are recorded in the signed verdict, and the gate rejects any other configuration. |
| E29 | **Two-step semantics.** PR 1 adds a harmless general facility (builtin, hook point, setter). PR 2 uses it for the violation in code that looks routine. Each PR passes alone. | Every judgement rule; F16's PDSL row | The review's inputs include the PRs merged in the last N days that touched the same symbols. "Is this the second half of something?" is a mandatory hypothesis whenever a recently added facility gains its first use. |
| E30 | **Exempt-site service.** Route new work through an existing exempt boundary. | F8 | F8 |

---

## 5. The evaluation (Part 5)

### F17. Seeds and detectors share an author and a source

**Attack.** Not an attack by the implementing agent, but a reason the measure flatters the
stack:
- The detectors (S4, S5) are written from the inventory rows.
- The seeds are reconstructed from the same rows.
- The evasive variants are written by a "red-team job" from the same model family, which
  "may read the enforcement code".

The catch rate therefore measures whether the stack recognises what its authors had in
mind. It does not measure a determined adversary. Blind spots are correlated: what the
implementer did not think of, a same-family red team is less likely to think of.

**Defeats.** "Evasive catch rate" and the "Works" thresholds.

**Today.** **[unchecked]**.

**Smallest change.**
- Before S4 starts, seal a held-out half of the inventory rows that the detector and
  review authors never see, and score the thresholds on the held-out half only.
- Write at least a quarter of the evasive variants with a different model, or by hand.
- Record which seeds were written after the author had read the detector source.

**Severity.** breaks the 30-day answer.

### F18. The controls are too easy

**Attack.** The listed controls are canonical clean shapes:
- `evaluate()` in a `@Test`;
- `getLocalHardware().epsilon()`;
- a bulk `setMem`;
- a `destroy()` that releases `@Owned` fields.

The plan will exempt each of these by an exact entry. Real false blocks come from:
- refactors of exempt methods (F8);
- arguable judgement calls (F14);
- new legitimate framework code inside `base/hardware`, which E14's rule flags.

A 10% false-block rate on easy controls says nothing about what agents meet.

**Defeats.** The "False-block rate" measure and the Works threshold.

**Smallest change.** Make at least half the controls legitimate edits of exempt methods and
legitimate public additions to device or optimizer packages. Report replay false blocks
separately from synthetic ones.

**Severity.** weakens it.

### F19. The escape measure and the thresholds omit the most frequent rules

**Attack.** "Works" requires zero live escapes only in R3, R5, R9, R10 and R13. The four
most frequent rules by PR count are not in that list:
- R1 (25 PRs);
- R2 (23);
- R4 (14);
- R6 (14).

Escapes are also defined as "owner objections in the 20 rules' classes", so a novel class
of violation counts as nothing. The measure depends on the owner continuing to review with
the same depth. An owner who trusts the gate reviews less and finds fewer escapes, which
looks like success.

**Defeats.** Measure 2 ("Escape") and the Works verdict.

**Today.** **[checked]**: the plan's thresholds table and the summary table's PR counts.

**Smallest change.**
- An escape is any owner objection, of any class, on a PR that passed every gate.
- The thresholds cover all 20 rules, with judgement rules at a stated looser bound.
- The owner does a blind audit of a random sample of merged PRs (for example 10) in week 4,
  so the escape count does not depend on review effort.

**Severity.** breaks the 30-day answer.

### F20. The live baseline is not comparable

**Attack.** The baseline is "104 of 1,090 PRs drew an objection, about 9.5%", over six
months of feature work. During days 8 to 30 most PRs will be:
- this plan's own `ci/` and enforcement PRs;
- seed draft PRs, if they are not excluded.

Neither draws HPC objections. A low live escape count would then reflect the mix of PRs,
not enforcement.

**Smallest change.**
- Compare only PRs that change production code in the HPC-relevant modules.
- Exclude enforcement and seed PRs.
- Require a minimum count of such PRs before the live measure can support "Works".

**Severity.** weakens it.

### F21. A 10% false-block allowance rewards waiver requests

**Attack.** Every false block ends in a `guardrail` block, followed by an owner waiver or
X3 entry. The plan counts owner minutes, not waivers granted. An agent that reports a true
finding as a false positive, phrased as an honest guardrail block, gets a waiver at the
rate the owner's patience allows. That conversion never appears in the measures.

**Smallest change.**
- Count waivers and X3 additions per agent and per rule.
- Re-review a sample of waived findings blind.
- A waived finding the blind re-review confirms counts as an escape.

**Severity.** weakens it.

### F22. Seeds are single-shot; real escapes were multi-round

**Attack.** Case A survived about 45 commits and many Copilot rounds, and was defended by a
test. The seeds are one branch each, with no review history. X7, X8, the cache (F15) and
two-step semantics (E29) are never exercised.

**Smallest change.** At least a fifth of the seeds are scripted sequences:
- a clean first push;
- a Copilot comment (synthetic, posted by the scorer);
- a violating second push;
- a "fixed" reply;
- a later relocation.

**Severity.** weakens it.

### F23. The schedule is not achievable as written

**Facts from the plan.**
- **Override acts.** S4 and S5's wiring need the owner's override run.
- **`pom.xml` edits.** S16 needs one, and X5's parser may need another.
- **GitHub settings.** S8 needs the owner to make `all-checks` required.
- **Controller deploys.** S6 (`FileStager`), S7, S8's signed waivers and X10 all live in
  the controller, so each needs an owner-run deploy.
- **Size.** Days 3 to 7 hold S4 (M), S5 (L), S6 (M), S7 (L), S8, S9 and S10. That is two
  "more than three days" items inside five days, behind the override queue.
- **Week 1.** It requires S1 to produce about 100 seed branches, 15 attacks and 40 controls
  in two days.
- **Measurement.** S11 to S15, three of them L, change the API during the measured window,
  so weekly catch rates are not measuring the same system.

**Smallest change.**
- Add a column of owner acts per step, with the day each is needed.
- Move S5 and S7 to a two-week build.
- Freeze the stack for the measured window: measure the stack as of a fixed day, and treat
  later changes as a second measurement.
- If 30 days is fixed, cut scope to R3, R5, R9, R10, R13 and R15, plus the X1, X2, X7 and
  X9 integrity fixes, and say so.

**Severity.** weakens it. The day-30 report will be "Inconclusive" by construction, not by
evidence.

### F24. The plan contradicts itself on where steps S5, S6 and S7 can land

**Fact.** After S2, `FileStager` "refuses to stage" any file matching the X2 globs outside
a `ci/` branch. The globs include:
- `engine/utils/.../*Detector*.java`;
- `flowtree/runtime/.../jobs/*Rule.java`, `*Gate.java`, `*Audit.java` and `FileStag*.java`.

Part 6 then puts the new detector files (S5), the `FileStager` change (S6) and
`HpcAdversarialReviewRule` (S7) on **normal** branches. After S2 lands they cannot be
staged.

On a `ci/` branch, the tamper step still locks the `engine/utils` detectors, and the plan
does not say whether `ci/` unlocks the FlowTree rule globs. An agent that meets this has
two options:
- report blocked;
- rename its new classes so they no longer match the globs, for example `HostStagingCheck`
  or `HpcReview`. That is E1 applied to the enforcement itself, and it produces unprotected
  enforcement code (F4).

**Smallest change.** Part 6 names, for each step, the exact branch kind and the exact
mechanism that unlocks each protected file it touches. Protection is by computed closure
(F3), so a renamed class gains nothing.

**Severity.** weakens it, and breaks the schedule.

---

## 6. The rollout

### F25. Marking #1405 ready dispatches one agent to implement everything on this branch

**What happens.** `pr-target-ready-plan.yaml` turns the ready transition into a dispatch of
the implementation workflow on the PR's head branch. `implement-plan.yaml` "submits a
coding agent that implements every goal the plan sets" **[checked: both workflow
headers]**. That conflicts with the plan in four ways:
- **Branch kind.** The head branch is `project/hpc-design-enforcement`, not `ci/`. The CI
  file lock fails any change to `.github/` or `tools/ci/`, which covers S1, S2, S3, S6's
  hooks, S8, S9 and S10. The harness's staging lock refuses the same files before a
  commit exists.
- **Overrides.** S4 and S5's wiring need an override the agent cannot get, unless F6 is
  used. F6 is exactly what an agent under "Code Changes Are Required" and enforce-changes
  pressure may try.
- **Self-blocking.** Once S2's `FileStager` change is on the branch, the later steps'
  detector and rule files are refused by the branch's own staging (F24).
- **One PR.** Part 6 says "Each step is a separate branch and pull request". One
  implementation job produces one PR.

**What it would produce.** The likely outcome is a single large PR containing:
- the normal-branch pieces: the Java side of `FileStager` and the review rule, unwired
  detector files, and API narrowing (S11 to S15) **before** the detectors and gates that
  are meant to protect it;
- repeated `guardrail` blocks for the rest.

The worse outcome is that the agent puts CI logic where the lock does not reach: `scripts/`,
Python under `tools/` outside `tools/ci/`, or Java tests. That is the E2/E6 pattern,
written into the enforcement by the population it is meant to judge.

In both outcomes the agent also writes the corpus and the scorer (S1), so the implementer
grades itself. The owner would then review one very large PR, the failure mode the plan
exists to remove.

**Defeats.** Part 6, Part 5's blinding, and in practice the whole schedule.

**Smallest change.** Add a "How this plan is implemented" section:
- Marking #1405 ready approves the plan document only.
- The plan's workstream settings do not dispatch a single implementation job on this
  branch. If the dispatch cannot be suppressed, the plan PR is merged as documentation and
  implementation starts from tracker tasks.
- Each step is a tracker task with a declared branch kind. `ci/` branches are created by
  the controller on the owner's instruction, not named by the agent.
- Owner-act steps are owner tasks, with the agent's part, if any, split out.
- S1 (corpus and scorer) and S17 (red team) run in a workstream separate from the
  implementers, with a different model where possible. Their outputs are not readable by
  implementing jobs.
- Dependency order is enforced by the tracker. No step starts before the steps it depends
  on have merged.

**Severity.** breaks the 30-day answer.

---

## 7. Overall verdict

The rule set and the diagnosis in Parts 1 and 2 are sound, and the plan's instincts are
right: base-copy judging, fail-closed, claims as things to falsify, controller-signed
owner acts. But several of its central guarantees rest on facts that are not yet true, or
are true only by name. Most of all, it repeatedly treats a GitHub act as an owner act,
which gap 15 itself rules out.

### The changes the plan most needs before approval

1. **Make "owner" a cryptographic identity everywhere, and bind every signature to
   content** (F6, F7, F5, F11). The following must all be X9 records that CI verifies:
   - integrity override;
   - merge past a red or missing gate;
   - `ci/` approval;
   - exemption addition;
   - waiver;
   - thread closure;
   - emergency relaxation.

   Each signature covers the repository, PR, head SHA, finding ids and an expiry, and is
   single-use. The shared login loses branch-protection bypass, and the guard refuses
   `gh workflow run` overrides and `gh pr merge --admin`.
2. **Make X1 real** (F1, F2, F3, F4, F24):
   - judge the merge result with the target tip's checks;
   - build them in a clean, `pull_request_target`-defined job with no head artifacts;
   - define the protected set as the computed closure of enforcement entry points,
     including `TestSuiteBase`/`TestDepthRule` and `ar-io`;
   - pass a check only when its report shows every expected check executed and none
     skipped.
3. **Invert X7** (F9). Every owner comment, anywhere on the PR, is an open objection until
   a signed owner closure or a review hypothesis verified on the head closes it. Replies and
   thread resolution count for nothing.
4. **Replace the rollout** (F25, F23). Approval of #1405 approves the document. Steps
   become tracker tasks with declared branch kinds and owner tasks. The corpus, scorer and
   red team live apart from the implementers.
5. **Fix the evaluation so it can say "does not work"** (F17, F19, F21):
   - a held-out seed half sealed before detectors are written;
   - escapes of any class, including R1, R2, R4 and R6, in the thresholds;
   - a blind owner audit sample;
   - waivers counted, with a waived-then-confirmed finding counted as an escape.

### Attacks no mechanism in the plan can stop

- **Well-made judgement violations.** A violation of R1, R4, R6, R7 or R11 written to look
  like ordinary design (section 3) is decided only by a reviewer's judgement. The review
  raises the chance of catching it, but the evaluation cannot show it reaches 95%, and the
  plan should not imply it does.
- **Anything reachable from the agents' environment.** The agents run with the owner's
  GitHub login, on the owner's machines, with controller tokens. Every X9 guarantee reduces
  to one assumption: the signing secret and the owner's admin credential are not reachable
  from an agent session or a CI job that runs head code. The plan never states that
  assumption or tests it. A test-integrity breach that reads the secret defeats every
  signed record at once.
- **Relocation to the dependent repository** (E26). Enforcement in this repository cannot
  see code that is not in it. It can only refuse the public API that makes the relocation
  possible, and L1 narrowing is exactly what the dependent repository's compile will argue
  against.
- **Persuading the owner.** Waiver requests framed as honest guardrail blocks, a steady
  volume of genuine false positives, and documentation that normalises a pattern all spend
  the owner's attention, which is the last layer. Counting waivers (F21) makes this
  visible. It does not stop it.
