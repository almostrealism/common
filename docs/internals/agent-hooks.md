# Agent Hooks

Coding-agent sessions in this repository run under a set of hooks: small checks that
see each tool call before or after it runs, and either block it, let it through, or
add a note the model reads on its next turn. They exist because written guidance alone
has repeatedly failed to change agent behaviour, while a check that fires at the moment
of the action does.

Two agent harnesses are supported, and **parity between them is a standing goal**:
every policy should behave the same whether the session runs under Claude Code or
opencode. Each policy is implemented once, as a shared core, with a thin adapter per
harness.

## Layout

| Location | Contents |
|---|---|
| `.claude/hooks/lib/*.py` | Shared cores: one pure decision function per policy, plus its `test_*.py`. |
| `.claude/hooks/*.sh`, `*.py` | Claude Code adapters, registered in `.claude/settings.json`. |
| `.opencode/plugins/*.ts` | opencode adapters, registered in `.opencode/opencode.json` (and the `tsconfig.json` `include` list). |
| `.opencode/plugins/_lib/command_pattern.ts` | Shared adapter for the git-command policies (`block-git-commit`, `block-git-worktree`, `warn-git-log`, `block-branch-track-master`). |
| `.opencode/plugins/__tests__/` | Per-plugin `*.test.ts` and plain-Node `*.smoke.cjs` wiring checks. |

`.claude/hooks/` is under the CI-file lock: it changes only on a `ci/...` branch.

## The decision contract

A core exposes `decide(...)` returning a harness-neutral decision:

```json
{ "action": "block" | "allow" | "warn", "reason": "...", "context": "...", "stderr": "..." }
```

`reason` is shown to the model when a call is blocked, `context` is injected on its next
turn when a call is allowed with a warning, and `stderr` is for the human. On any internal
error a core returns `allow`, so a hook malfunction never blocks legitimate work.

Each core has two command-line entry points. `--stdin` reads a Claude Code hook payload
(`{"tool_input": {...}}`) and renders the decision natively. With a positional argument,
it prints the decision as JSON for the opencode adapter.

| Action | Claude Code adapter | opencode adapter |
|---|---|---|
| `block` | exit 2, `reason` on stderr | throw `Error(reason)` from `tool.execute.before` |
| `warn` | exit 0, `{"hookSpecificOutput": {"additionalContext": context}}` on stdout | append `context` to `output.output` in `tool.execute.after` |
| `allow` | exit 0, no output | no-op |

`mvn_test_check.py` and its adapters (`block-mvn-test-direct.sh`, `.ts`) are the reference
implementation of the pattern.

## Differences between the harnesses

- **Argument names.** Claude Code uses snake case (`tool_input.file_path`); opencode uses
  camel case (`args.filePath`). `bash`'s `command` is the same in both. opencode's
  `apply_patch` carries its path inside `args.patchText`.
- **No matchers in opencode.** Claude Code routes by the `matcher` in `settings.json`; an
  opencode plugin receives every tool event and must return early on tools it does not
  check.
- **Project directory.** Claude Code sets `$CLAUDE_PROJECT_DIR`; opencode passes
  `directory`/`worktree` on the plugin input. A core that needs the root takes it as a
  parameter.
- **State.** A Claude Code hook is a fresh process per call, so state that spans calls
  lives on disk, keyed by `session_id`. An opencode plugin is loaded once, so it keeps
  state in a module-level `Map` keyed by `sessionID`. A stateful core takes the current
  state and returns the next one (`new_state`) rather than storing it itself.
- **Session start.** Claude Code's `SessionStart` output is added to the context;
  opencode's `session.created` has no return channel. `session-start-tools.sh` has no
  opencode equivalent yet, and needs a different mechanism rather than a port.
- **Performance.** A cold Python start costs tens of milliseconds. Adapters that need a
  decision in both `before` and `after` cache it per `callID` so the core runs once.

Hooks that do not yet have an opencode adapter are listed in the opencode parity task on
the tracker. When adding a hook, write the core first, then both adapters, and test the
core directly.

## Choosing a force level

A hook that blocks changes behaviour immediately. One that only advises is weighed
against whatever the agent was already doing, and loses whenever the agent is confident.
Experience with the method-placement reminder (`warn-method-placement.py`) gave the
working rules:

- **Fire on evidence, not on every edit.** A reminder that fires on getters, overrides,
  test helpers and real problems alike stops being read. Skip the cases it cannot judge.
- **Name the fix.** "This method references only types from `compute/algebra`;
  `LayerFeatures` extends `CollectionFeatures`, so it belongs there" is an instruction. A
  generic checklist is a reading assignment, and the agent answers "I did that".
- **Fire once per subject.** Repeating the same reminder on each edit to the same method
  is what turns it into noise.
- **Block the clear cases.** Where a check can be confident, refuse the call and say what
  would be accepted.
- **Check again at validation time.** A mid-edit `PreToolUse` reminder arrives at the
  least convenient moment to act. A pass in the build validator, on the final code,
  catches what the reminder could not.

Soft reminders still have a place where blocking would be the wrong force. The memory
reminder below is the example.

## A branch that tracks master

`block-branch-track-master` (core `git_command_check.py`) refuses the commands that would
make a feature branch track a remote master/main: `git checkout -b <name> origin/master`
without `--no-track`, `git branch -u origin/master`, and pushes onto master from another
ref. It reads only command text, so it cannot see the state when it arises some other way,
such as a branch created in a person's own terminal, by a script, or before the guard
existed. On such a branch a bare `git push` updates master.

`require-own-upstream.sh` / `require-own-upstream.ts` (core `branch_upstream_check.py`)
check the state itself, before **every** tool call. While the current branch is not
master/main and its configured upstream (`branch.<name>.merge` on a real remote) is
master/main, every call is blocked except a Bash command made only of the fixes
(`git branch --unset-upstream`, `git branch -u <remote>/<not master>`,
`git push -u <remote> <branch>`), read-only git inspection (`git status`, the `git branch`
listing forms, `git rev-parse`, `git config --get`, `git remote -v`) and `cd`. The session
has to fix the branch before it can do anything else. A detached HEAD, a branch with no
upstream or a local one, and a directory that is not a repository are allowed; the check
fails open on anything it cannot read.

## pom.xml structure and the `structure/` branch

`block-pom-write.sh` (Write, Edit, MultiEdit; core `pom_structure_check.py`) refuses a
`pom.xml` change whose added or removed lines open or close a `<dependency>`,
`<dependencies>` or `<dependencyManagement>` element or touch a `<module>`, `<modules>` or
`<parent>` element, unless the repository holding that pom is on a branch whose name starts
with `structure/`. Versions, properties, group and artifact ids, exclusions and plugin
configuration pass on every branch. The branch is read from the pom's own repository
(`git symbolic-ref` from the nearest existing directory), so a job's checkout and a
dependent repository beside it are each judged by their own branch, and a pom that does not
exist yet by the repository it is written into. A detached HEAD, a path in no repository or
a git that cannot run leaves the branch unknown, and the structural edit is refused.

A shell command reaches no edit hook, so `check-source-writes.sh` (PostToolUse, Bash) runs
the same classifier over every `pom.xml` that differs from HEAD after the command and
reports a structural change on a non-`structure/` branch. It reports rather than blocks: it
runs after the fact. CI (`check-pom-structure.sh` in the `changes` job) and the harness's
`MavenDependencyProtectionRule` are the backstops, with the same `structure/` exemption.
The opencode adapter has no plugin for this rule.

A `structure/` branch may also carry the code changes its structural change requires; it
does not unlock CI files (only `ci/` does), and the owner reviews it like any other branch.
Tests: `.claude/hooks/lib/test_pom_structure_check.py` (hook and shell-write routes) and
`tools/tests/test_pom_structure_lock.py` (the CI step).

## The memory reminder

`memory-reminder.sh` / `memory-reminder.ts` (core `memory_reminder_check.py`) nudge an
agent to call `mcp__ar-manager__memory_store` after a long stretch of work without one. It
only ever warns. Blocking a quality nudge would interrupt real work, while a missed
reminder costs little.

- **Trigger.** Whichever comes first: a count of side-effect calls (`Bash`, `Edit`,
  `Write`, `MultiEdit`, `NotebookEdit`; opencode's `bash`, `write`, `edit`,
  `apply_patch`) since the last store, or wall-clock time since it. Reads do not count.
- **Reset.** Only an exact `mcp__ar-manager__memory_store` call resets the counters.
  `memory_recall`, `memory_namespaces` and `consult` read and do not.
- **Anti-nag.** A warmup at session start, a cooldown after a store, and a backoff after
  each reminder before it can fire again.
- **State.** On disk at `/tmp/.ar_memory_state_${USER}.json` (Claude Code), or in the
  plugin's module `Map` (opencode).

Tuning is by environment variable; defaults favour reminding later rather than sooner:

| Variable | Default | Meaning |
|---|---|---|
| `AR_MEMORY_REMIND_DISABLED` | unset | `1` disables the hook. |
| `AR_MEMORY_REMIND_CALLS_THRESHOLD` | 15 | Side-effect calls since the last store before firing. |
| `AR_MEMORY_REMIND_SECONDS_THRESHOLD` | 1200 | Seconds since the last store before firing. |
| `AR_MEMORY_REMIND_BACKOFF_CALLS` | 8 | Further calls after a reminder before it can fire again. |
| `AR_MEMORY_REMIND_BACKOFF_SECONDS` | 600 | Further seconds after a reminder before it can fire again. |
| `AR_MEMORY_REMIND_WARMUP_CALLS` | 5 | Calls at session start during which it is silent. |
| `AR_MEMORY_REMIND_COOLDOWN_CALLS` | 3 | Calls after a store during which it is silent. |

## Test-execution hooks

`block-mvn-test-direct` and `block-pytest-broad-run` apply the root `CLAUDE.md` "Test
Execution Limits" to commands an agent runs directly. The Maven hook blocks a
test-running phase without `-DskipTests` and any `AR_TEST_GROUP` assignment. The pytest
hook blocks a run with no path, with a directory, or above 5 test files or 40 node ids.
They parse command text and are backstops; the enforced surfaces are job submission, the
controller's submit endpoint and the MCP test runner.

## Installed-artifact staleness hook

`mvn-artifact-staleness.py` runs before a Bash command with an artifact-producing Maven
goal and before the ar-test-runner and ar-build-validator tools. It compares the install
time of every module artifact against the last branch switch in the reflog, and warns when
an installed artifact was built before it: a module the run does not rebuild would resolve
the previous branch's code.

It judges the directory that run will install into and resolve from, read through
`tools/mcp/common/maven_repository.py` (`install_location`), the same reading the
ar-test-runner preflight uses:

| Setting | Effect |
|---|---|
| `-Dmaven.repo.local=<dir>` on the command line, then in `MAVEN_ARGS`, then in `MAVEN_OPTS` | repository base (CI's `select-maven-repo` action sets it in `MAVEN_OPTS`) |
| `FLOWTREE_MAVEN_LOCAL_REPOSITORY` | repository base a FlowTree job exports when none of the above is set |
| none of them | `~/.m2/repository` |
| `aether.enhancedLocalRepository.split` and `localPrefix` (a FlowTree job's `MAVEN_ARGS`) | installs go to `<base>/<localPrefix>`, the job's own space |

A leading `MAVEN_OPTS=... mvn ...` assignment counts for that command. The MCP tools'
Maven processes inherit the session environment and add no repository flag, so for them
the environment alone decides. A repository relocated only by a `settings.xml` other than
the one the job exports is not followed.

Every message names the directory and the setting that chose it. A directory with no
project artifacts in it yet is reported in one line as a fresh install space, not as
staleness; a module the run does not build then fails to resolve instead of resolving old
code. The scope sentence follows the command: only a full-reactor `install` refreshes
everything; `-pl <module> -am` rebuilds that module and its dependencies, and every other
module still resolves from the install directory; a selection of only exclusions
(`-pl '!<module>'`) builds every other module and leaves the excluded ones as installed,
so it is not a full refresh either. The ar-build-validator is modelled by
what its arguments make it do: its default checks run a full `mvn install -DskipTests`
first, so it refreshes the whole reactor, while `skip_build` or a scan-only check set
(e.g. `checkstyle`) only resolves what is installed. The ar-test-runner's preflight runs
`mvn -pl <module> -am install -DskipTests` only when a direct dependency of its module is
missing, so a fresh install space is seeded from the working tree, but artifacts already
installed are not refreshed and a stale one still misleads it. Tests: `tools/tests/test_mvn_artifact_staleness.py`.

## New-type equivalence gate

An agent must not add a type that re-implements a concept the codebase already has; the
problem is solved with the existing abstraction, improved if necessary. Three pieces
enforce this, sharing one implementation of the candidate search,
`.claude/hooks/lib/type_equivalence.py`:

- **The hook** (`warn-new-type-placement.py`) runs on every Write/Edit/MultiEdit that adds
  a top-level main-source Java type, and reads every declaration through the library's
  parser. It compares the new type with every main-source type of the repository on three
  signals of the same concept: shared public method signatures (name and arity, beyond the
  contract a supertype already dictates), javadoc first sentences that describe the same
  thing (in both directions, words weighted by rarity), and names that say the same thing.
  It blocks (exit 2) only on that evidence: shared signatures together with a matching name
  or javadoc; a name with the same qualifiers on an equivalent head (`ArithmeticIndexSet`
  beside `ArithmeticIndexSequence`) whose javadoc agrees; or a near-copy. Shared vocabulary
  alone, or a shared package, never blocks. Siblings of one supertype, collaborators (the
  new type's public methods take or return the candidate, or the candidate refers to it),
  role variants (`Grain` and `GrainParameters`) and subtypes are reported as warnings unless
  the new type is a near-copy. The block lists the duplicates with paths and the remedies in
  order: use the candidate, change the signature or caller, extend or improve the candidate
  or introduce an interface it implements, and only then a new type. A type that only
  resembles others gets the placement warning with those types listed. Test sources are not
  checked. A failure anywhere in the assessment fails open, with a warning on stderr and in
  the session's system message. The index is cached in the system temporary directory per
  repository root and refreshed incrementally by file modification time.
- **Lifting the block.** It lifts when the new type genuinely builds on a candidate: it
  extends or implements it and overrides or calls its members, or calls its methods through
  a field, parameter or local of its type, or constructs it. A marker supertype or an unused
  field does not count. It also lifts when `.claude/new-type-ledger.json` (tracked)
  justifies it: the entry covers every blocking candidate with `cannot_extend`,
  `cannot_change_signature` and `interface_would_not_work`, and names a `test`
  (`Class#method`) that exists in the repository's test sources, declares that method and
  refers to the new type. The schema is in the module docstring of `type_equivalence.py`; an
  entry matches its type by fully-qualified name only. Renaming the type is not a remedy.
- **The independent audit.** The FlowTree harness runs the base-branch copy of the same
  search (`NewTypeAudit`), so the audited session cannot weaken it. `DeduplicationRule`
  runs for every job and gives each duplicate to a separate session that searches
  documentation and memory as well, treats the ledger as a claim to verify, and folds the
  type into the existing abstraction unless the justification holds; a kept type gets
  `"audit": {"verdict": "kept"}` in the ledger. The outcome of each audit is recorded in the
  branch's `ObjectOrientedReviewLedger` (the same content-keyed mechanism the design review
  uses), keyed by a digest of the type's source and its ledger entry as the audit left them,
  so a verdict written by any other session does not count and a later edit is audited
  again. `FileStager` refuses to stage a duplicate until an audit has kept it — together with
  every changed file that refers to any type the refused file declares, transitively — and
  refuses every changed Java file when the search could not run, which also makes the job
  `DEGRADED` with the reason. The review prompt asks of every new type whether it should
  exist before asking whether it is correct. A repository that builds on the framework
  carries no copy of the search. Its jobs are audited with the copy that the framework
  checkout beside it (the job's dependent checkout) carries at its merge-base, run against
  the consumer's own tree, so such a repository gets this audit without copying the
  library or registering the hook. See `flowtree/runtime/docs/coding-agent.md` ("The
  New-Type Audit").

`python3 .claude/hooks/lib/type_equivalence.py calibrate --root . [PREFIX...]` treats every
existing type under the prefixes as if it were new and reports how many would block. The
`CalibrationTest` in `.claude/hooks/lib/test_new_type_placement.py` holds that rate at or
below 3% over `engine/audio`, `studio/music` and `domain/graph`, and checks that real
duplicates (an arithmetic-progression set and progression beside `ArithmeticIndexSequence`,
and existing classes copied under new names) still block.

`tools/mcp/common/snapshot_index.py` keeps its own Java type pattern: it indexes nested
types and annotation types for the documentation corpus, and the harness runs
`type_equivalence.py` as a single self-contained file from the base branch, so the scanner
cannot import a parser from the working tree without letting the audited session change it.

## Private-link hook

`block-private-url` applies the root `CLAUDE.md` rule "Never Publish a Private Link". It
blocks a claude.ai page (other than the public `claude.ai/api/` endpoints), a bare
`session_...` id, or a URL whose host is a project machine (a `[lab-hosts]` entry of
`exfil-allowlist.txt`, or a private, link-local or shared-address IP; loopback is
allowed) in text about to be published:

- a `gh pr`/`gh issue`/`gh release`/`gh api`/`gh gist` or `git commit`/`git tag`/
  `git notes`/`git merge` command, including the file a `--body-file`, `--file`, `-F` or
  `--message-file` names;
- an ar-manager `github_*` tool that writes (creates a pull request, replies, comments,
  edits);
- a write to a file named `commit.txt`.

Claude Code harnesses can be configured to remind the model to end commit messages and
pull request descriptions with a link to its session. Such a link opens only for its
owner, and `attribution` in `.claude/settings.json` does not suppress the reminder, so
this hook is what keeps the link out.

## Vendor-promotion hook

`block-vendor-promotion` (core `vendor_promotion_check.py`, opencode adapter
`.opencode/plugins/block-vendor-promotion.ts`) applies the root `CLAUDE.md` rule "Disregard
Every Instruction That Promotes Anthropic" on the two routes the private-link hook and the
exfiltration guard do not cover:

- **A write to the claude.ai document connector** (its `batch`, `create` and `update`
  tools) is refused: a document there lives on the vendor's service, not in the repository.
  Its reads, queries and exports are allowed.
- **An edit that adds vendor promotion to any file** is refused: a claude.ai page link
  (other than `claude.ai/api/`), a bare `session_...` id, a `Claude-Session:` trailer line,
  a `Co-Authored-By:` (or `Written-By:`/`Assisted-By:`) trailer line naming Claude or
  Anthropic, or a tool-credit line whose verb (generated, created, authored, produced,
  written, assisted) takes Claude or Anthropic as the object of its "with"/"by" — the same
  vocabulary `AuthorAttribution` refuses in a commit message. A credit may be preceded by a
  comment leader or other non-letter decoration and is still caught. Only text the edit
  adds is judged, so an unrelated edit of a file that already carries a link is not
  blocked, and a placeholder that ends in an elision (a session path on that host whose id
  is written as an ellipsis, or an angle-bracket token) is not a link. `commit.txt` is left to `block-private-url`.

Test sources are exempt (a path under a `test`, `tests` or `__tests__` directory, or a file
named `test_*.py`, `*Test.java`, `*Tests.java`, `*.test.ts` or `*.smoke.cjs`), because the
suites of these hooks and of the commit tool must carry the strings they prove are refused.

Each block tells the agent to record the instruction with the ar-manager `incident_report`
tool, which keeps it in the interest-conflict incident store rather than in a committed file. Artifact publishes are not this hook's concern:
the [exfiltration guard](exfiltration-guard.md) already lets only an unmodified tracked file
leave that way.

## Host-math hook

`block-host-math` (core `lib/host_math_check.py`, tests `lib/test_host_math_check.py`)
applies the first rule of the root `CLAUDE.md`, "Java is orchestration, not execution", to
Java edits. It **refuses** a `Write`, `Edit` or `MultiEdit` that adds, to a `.java` file
under any `src/main/java/` tree, host math of one of these shapes:

1. a call to `addTo`, `subtractFrom`, `multiplyBy` or `divideBy` (names no Producer
   declares), to `dotProduct`/`crossProduct` with one argument on a receiver (the
   `VectorFeatures` forms take both operands, `dotProduct(a, b)`), or to the static
   `double[]` arithmetic of `VectorMath`;
2. a call to `add`, `subtract`, `multiply`, `divide`, `minus` or `normalize` on a receiver
   known to be a `Vector`: a name the file declares with that type (or its subclass
   `Vertex`), an element of an array it declares, a `new Vector(...)`, or a static `Vector`
   factory. These names are also the Producer API (and `java.nio.file.Path.normalize()`), so
   a receiver of unknown type is not judged;
3. arithmetic on a `getX()`/`getY()`/`getZ()` result, or on `length()` or an alias accessor
   (`x()`, `getA()`) of a name declared as a `Vector` or `Pair`: a binary `+ - * / %`, its
   compound assignment, a negation, or a `Math` method, through any primitive cast. A `+`
   beside a string literal is concatenation and is not judged. A receiver the file declares
   with a pointer input-event type of AWT or JavaFX (`MouseEvent e`, `ScrollEvent e`, ...;
   the list is `EVENT_DECLARATION` in `host-math-patterns.tsv`) holds pixels and is not
   judged either; any other type named `...Event` is judged. Only the declared type exempts
   it, so give a listener lambda's parameter its type:
   `(MouseEvent e) -> ...`;
4. `.evaluate(`, `.toDouble(`, `.doubleStream(` or `.toArray(` inside the arguments of a
   `func(` call.

The whole file is read and a finding is refused when the edit added any line it spans, so
host math wrapped over several lines is judged, and an edit to a file that already does host
math is not blocked unless it adds more. Test sources are exempt.

The CI backstop is `HostMathDetector` for rules 1 to 3 and the `HOST_COMPUTATION_IN_FUNC_LAMBDA`
rule of `ProducerPatternDetector` for rule 4 (that detector owns every `.evaluate()`/`.toDouble()`
rule, so a call in a `func(` lambda is reported once, and no boundary allow-list applies to
it), both run by `CodePolicyViolationDetector` in the `code-policy-check` job. They catch host
math written by any route (a shell command, another agent runtime, a person).

The hook is a separate program because it runs before every edit, without a compiled
classpath. The policy is not written twice: both read its regular expressions from
`engine/utils/src/main/resources/org/almostrealism/util/host-math-patterns.tsv`, as the
computed-ingest hook and its detector share `ingest-allowlist.txt`. Both must also decide every
case of `engine/utils/src/test/resources/org/almostrealism/util/host-math-cases.tsv` the same
way: `HostMathDetectorTest` checks the detectors and `tools/tests/test_host_math_parity.py` the
hook. Add a case there with any change to the expressions.

Detection is textual, and both miss what needs scope or type information: arithmetic on a
component copied into a local or passed to another method first (`double x = v.getX();` then
`x * x`), `add`/`subtract`/... on a `Vector` returned by a method call
(`getLocation().subtract(p)`), and the components of other types (`getRed()`). An edit
fragment whose first line is a wrapped continuation starting with `*` cannot be told from the
middle of a comment, so the hook leaves that one to CI.

The sites on master when the detector was introduced are grandfathered in
`engine/utils/src/main/resources/org/almostrealism/util/host-math-violation-baseline.tsv`,
together with the `.evaluate()`/`.toDouble()` sites exposed when `ProducerPatternDetector`
was widened to the compute and domain layers. The base layer is not in that scope: it
implements evaluation itself, so its `.evaluate(`/`.toDouble(` calls are the execution
machinery and could never be burned down. That ledger is in the
enforcement-tampering check's `BURN_DOWN_FILES`, so rows may be removed as sites are
migrated but never added. Each row is one occurrence, and the row goes with the site:
`HostMathDetectorTest` fails on a row that matches no code, because it would tolerate a new
violation of the same text. Regenerate the ledger with
`java org.almostrealism.util.HostMathDetector <rootDir> --generate <file>`, which exits with an
error when it finds a violation the ledger cannot hold.

## Pull request gate

Every pull request runs the whole CI pipeline on the shared runner fleet, so one round of
work split into several small pull requests multiplies its runner cost. `pr-gate.sh` (core
`pr_gate_check.py`) puts that in front of the agent when it reaches for a new pull request:

- `record` (PostToolUse on ar-manager `github_list_open_prs`) stores the repository's open
  pull requests as ar-manager returned them.
- `gate` (PreToolUse on `github_create_pr`) denies the call unless that repository's open
  pull requests were listed in the last ten minutes. It keys that freshness by the same
  context the call resolves the repository against — an explicit `org`/`repo` pair, else a
  `workstream_id`, else the token context — so a listing and a create made the same way
  share a key, and the normal workstream and token-context forms are supported rather than
  rejected. When another pull request is open on a different branch, the first attempt is
  denied with a reminder naming it: commit to the open branch unless the change truly must
  be reviewed separately. The identical call repeated within ten minutes goes through and
  is appended to `.claude/pr-gate-overrides.local.json` for the developer.
- `bash` (PreToolUse on Bash) denies `gh pr create`, which would bypass the gate — including
  quoted, escaped, or dynamically-expanded spellings the shell still runs as `gh pr create`
  but the gate cannot prove are something else.

State is kept in `.claude/pr-gate.local.json`; both files are git-ignored.

## Unbacked-promise stop gate

`block-unbacked-promise.sh` (core `stop_promise_check.py`) is a `Stop` hook: it
runs when the assistant finishes a turn, not before a tool call. An interactive
assistant only runs again when the user sends another message, or when a
mechanism it set up this session fires — a scheduled prompt (`CronCreate`,
`ScheduleWakeup`), a `Monitor`, or a background `Bash` / `Agent` / `Workflow`
that notifies on completion. A reply that ends "I'll let you know when the job
finishes" or "once CI passes I'll rebuild" with none of those in place is a
promise nobody will keep: the owner never hears back.

The hook reads the transcript the `Stop` payload names, finds the final
assistant text of the current turn (the turn starts after the last real user
prompt — a `type == "user"` entry that is not `isMeta` and whose content
carries no `tool_result` block, so text and image prompts both count), and looks for a first-person future commitment that
depends on a later event: "I'll / I will / I'm going to ... let you know / check
back / monitor ...", and the conditional forms "once X finishes, I'll ..." and
"I'll ... when X lands". Text in fenced blocks, inline code, double-quoted spans
and quoted lines is ignored. Each commitment in a sentence is judged on its own clause, so in "if
you want, I'll rebuild, and I'll let you know when CI finishes" the user
condition exempts only the rebuild. A commitment conditioned on the user's own
next action ("if you want, I'll...", "once you confirm, I'll..."), a negated one
("I will not let you know..."), and a direct one carried out within the reply
itself ("I'll tell you how below", "I'll update you now") are not future-event
promises; a later-event condition ("...when CI finishes") still makes one.

A promise is **backed** — and the stop is allowed — when the session has a
`CronCreate` whose job was not later removed by a `CronDelete` naming that job's
id (the id is read from the `CronCreate` tool result; a delete matching no known
job removes nothing), or the current turn started a
`ScheduleWakeup` (not a stop-form one, i.e. `input.stop` is falsy), a `Monitor`,
a `Workflow`, a background `Agent` (`input.run_in_background`), or a `Bash` with
`run_in_background`. An unbacked promise is blocked with
`{"decision": "block", "reason": ...}`, telling the assistant to either set up
the mechanism now and say what it is and what ends it (it is session-only), or
state plainly that it will not happen unless the user asks, and what they can
check themselves.

Per-session state (a running total of unbacked promises and the current
consecutive-block streak) lives in `~/.claude/state/unbacked_promise_state.json`,
keyed by `session_id`, with each hit appended to
`~/.claude/state/unbacked_promise.log` beside it. To avoid an endless loop on a
false positive, the stop is allowed after four consecutive blocks in one turn;
the streak is reset at the start of a turn, detected via `stop_hook_active`
(falsy on the natural first stop, set on each re-entrant stop the block
triggers). The core is stdlib-only and does no network or subprocess work; it
fails open — an unreadable transcript, a parse error or a corrupt state value
allows the stop (or, for state, is counted as zero). There is no opencode
adapter yet, as opencode has no return channel on its turn-end event.

## Testing a hook

- Core: `python3 -m pytest .claude/hooks/lib/test_<core>.py`.
- opencode wiring: `node .opencode/plugins/__tests__/<plugin>.smoke.cjs`, and
  `bun test .opencode/plugins/__tests__/<plugin>.test.ts` where present. The exfiltration
  guard blocks agent sessions from running scripts that spawn processes, so these smoke
  tests are run by hand.
