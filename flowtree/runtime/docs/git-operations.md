# GitOperations Class Reference

`GitOperations` encapsulates all git and general subprocess execution for jobs
that need to interact with a git repository. It extracts the process-execution
concerns from `GitManagedJob` into a reusable, standalone class so that any
component -- not only `GitManagedJob` subclasses -- can run git commands, query
branch state, and clone repositories through a uniform interface.

**Package:** `io.flowtree.git`

**Source file:** `flowtree/base/src/main/java/io/flowtree/git/GitOperations.java`

**Implements:** `ConsoleFeatures` (provides `log()`, `warn()`, and
`formatMessage()` for structured logging)

---

## Table of Contents

1. [Design Philosophy](#design-philosophy)
2. [Construction and Identity](#construction-and-identity)
3. [Public Method Reference](#public-method-reference)
   - [`execute`](#execute)
   - [`executeWithOutput`](#executewithoutput)
   - [`getCurrentBranch`](#getcurrentbranch)
   - [`branchExists`](#branchexists)
   - [`cloneRepository`](#clonerepository)
   - [`repositorySlug`](#repositoryslug)
   - [`isSameRepository`](#issamerepository)
   - [`repositoryHost`](#repositoryhost)
   - [`executeCommand`](#executecommand)
   - [`executeCommandWithOutput`](#executecommandwithoutput)
   - [`formatMessage`](#formatmessage)
4. [Working Directory Preparation Sequence](#working-directory-preparation-sequence)
5. [Branch Management](#branch-management)
6. [Base Branch Synchronization and Merge Conflict Detection](#base-branch-synchronization-and-merge-conflict-detection)
7. [Commit Identity Management](#commit-identity-management)
8. [Push with Explicit Refspec](#push-with-explicit-refspec)
9. [SSH Configuration for Non-Interactive Environments](#ssh-configuration-for-non-interactive-environments)
10. [Error Handling and Exit Code Conventions](#error-handling-and-exit-code-conventions)
11. [Internal Process Configuration](#internal-process-configuration)
12. [Relationship to GitManagedJob](#relationship-to-gitmanagedjob)
13. [Thread Safety and Concurrency Considerations](#thread-safety-and-concurrency-considerations)
14. [Troubleshooting](#troubleshooting)

---

## Design Philosophy

`GitOperations` follows several design principles that inform its API and
implementation:

**Process isolation over configuration mutation.** All git identity and SSH
settings are applied per-process through environment variables and command-line
flags. Nothing is ever written to `.git/config`, `~/.gitconfig`, or
`~/.ssh/config`. This means multiple `GitOperations` instances with different
identities can safely operate in the same JVM, and no cleanup is required
after a process completes or fails.

**Stderr merged into stdout.** Every `ProcessBuilder` is configured with
`redirectErrorStream(true)`. This simplifies output handling because callers
only need to read a single stream. It also prevents a common class of
deadlocks where a process blocks writing to stderr while the parent process
only reads from stdout (or vice versa). The tradeoff is that callers cannot
distinguish between stdout and stderr content, but in practice this
distinction is rarely needed for git commands.

**Exit codes over exceptions for command failures.** Methods like `execute()`
return integer exit codes rather than throwing exceptions on failure. This
makes it natural to write conditional logic based on git command results
(e.g., checking if a branch exists) without try-catch boilerplate. Exceptions
are reserved for infrastructure-level failures that prevent the process from
starting at all.

**Stateless command execution with stateful configuration.** The
`GitOperations` instance holds configuration (working directory, identity) but
does not cache any git state (current branch, list of remotes, etc.). Every
method call executes a fresh git command, which guarantees the result reflects
the actual repository state at the moment of the call. This avoids stale-cache
bugs at the cost of slightly more process overhead.

**Two-tier API: git commands and general commands.** The class provides
separate methods for git commands (`execute`, `executeWithOutput`) and general
commands (`executeCommand`, `executeCommandWithOutput`). Git methods
automatically configure SSH and identity settings; general methods only set
the working directory and stderr redirect. This separation ensures that
non-git programs (like `gh` for GitHub CLI operations) are not polluted with
irrelevant git environment variables, while git commands always get the full
configuration they need.

---

## Construction and Identity

### Constructor

```java
public GitOperations(String workingDirectory, String taskId)
```

| Parameter          | Type     | Description |
|--------------------|----------|-------------|
| `workingDirectory` | `String` | The directory in which git commands will be executed. May be `null` to use the JVM's current working directory. |
| `taskId`           | `String` | An identifier used in log message formatting. May be `null`. |

The constructor stores both parameters as instance fields. Neither is validated
at construction time; `null` values are handled gracefully at the point of use.

### Identity Setters and Getters

```java
public void   setGitUserName(String gitUserName)
public void   setGitUserEmail(String gitUserEmail)
public String getGitUserName()
public String getGitUserEmail()
```

These setters configure the git identity that is injected into every git process
environment via the `GIT_AUTHOR_NAME`, `GIT_COMMITTER_NAME`,
`GIT_AUTHOR_EMAIL`, and `GIT_COMMITTER_EMAIL` environment variables. The
identity is **process-scoped** -- it never modifies the repository's local
`.git/config`.

Both name and email default to `null`, which means no identity environment
variables are injected and git falls back to whatever is configured in the
system or global gitconfig.

### Quick Usage Example

```java
GitOperations git = new GitOperations("/path/to/repo", "task-42");
git.setGitUserName("bot");
git.setGitUserEmail("bot@example.com");

int exitCode = git.execute("status", "--porcelain");
String branch = git.getCurrentBranch();
boolean exists = git.branchExists("feature/foo");
```

The above snippet demonstrates the typical lifecycle: construct an instance,
configure identity, then call methods. The instance can be reused for multiple
commands within the same task.

---

## Public Method Reference

### `execute`

```java
public int execute(String... args) throws IOException, InterruptedException
```

Executes a git command and returns the process exit code.

| Parameter | Type       | Description |
|-----------|------------|-------------|
| `args`    | `String[]` | The git sub-command and its arguments (e.g., `"status"`, `"--porcelain"`). |

**Returns:** The process exit code. `0` indicates success; any non-zero value
indicates failure.

**Behavior:** The command is constructed as `git <args>`. Standard error is
merged into standard output via `ProcessBuilder.redirectErrorStream(true)`. If
the process exits with a non-zero code, the combined output is logged as a
warning through `ConsoleFeatures.warn()`.

**Throws:**
- `IOException` if the process cannot be started (e.g., `git` not on PATH).
- `InterruptedException` if the current thread is interrupted while waiting.

**Example:**
```java
int exitCode = git.execute("status", "--porcelain");
if (exitCode == 0) {
    // Working tree is clean or changes listed successfully
}
```

---

### `executeWithOutput`

```java
public String executeWithOutput(String... args) throws IOException, InterruptedException
```

Executes a git command and returns the standard output.

| Parameter | Type       | Description |
|-----------|------------|-------------|
| `args`    | `String[]` | The git sub-command and its arguments. |

**Returns:** The combined standard output and standard error as a single
string. Output is returned **regardless of the exit code** -- the caller must
check the exit code separately if needed.

**Behavior:** Identical to `execute()` in how the `ProcessBuilder` is
configured (working directory, SSH command, git identity), but returns the
output string instead of the exit code. No warning is logged for non-zero exit
codes because the caller is expected to inspect the output directly.

**Example:**
```java
String branch = git.executeWithOutput("rev-parse", "--abbrev-ref", "HEAD").trim();
```

---

### `getCurrentBranch`

```java
public String getCurrentBranch() throws IOException, InterruptedException
```

Returns the name of the currently checked-out branch.

**Returns:** The current branch name (e.g., `"master"`, `"feature/task-42"`).
The return value is trimmed of trailing whitespace.

**Implementation:** Delegates to `executeWithOutput("rev-parse", "--abbrev-ref",
"HEAD")` and trims the result.

**Edge case:** When HEAD is in detached state, `git rev-parse --abbrev-ref
HEAD` returns the literal string `"HEAD"`.

---

### `branchExists`

```java
public boolean branchExists(String branch) throws IOException, InterruptedException
```

Checks whether a branch exists locally or on the remote `origin`.

| Parameter | Type     | Description |
|-----------|----------|-------------|
| `branch`  | `String` | The branch name to look up (e.g., `"feature/foo"`). |

**Returns:** `true` if the branch exists as a local ref at
`refs/heads/<branch>` or as a remote ref at `refs/remotes/origin/<branch>`.

**Implementation:** Performs two sequential `git show-ref --verify --quiet`
checks. The local check runs first; if it succeeds (`exit code == 0`), the
method returns `true` immediately without checking the remote. This is an
optimization: if the branch already exists locally, the remote check is
unnecessary.

**Example:**
```java
if (!git.branchExists("feature/task-42")) {
    git.execute("checkout", "-b", "feature/task-42", "--no-track", "origin/master");
}
```

---

### `cloneRepository`

```java
public void cloneRepository(String repoUrl, String targetPath)
        throws IOException, InterruptedException
```

Clones a git repository into the specified target path.

| Parameter    | Type     | Description |
|--------------|----------|-------------|
| `repoUrl`    | `String` | The remote repository URL (e.g., `"https://github.com/owner/repo.git"`). |
| `targetPath` | `String` | The local directory to clone into. |

**Behavior:**
1. Creates parent directories as needed via `File.mkdirs()`.
2. Runs `git clone <repoUrl> <targetPath>`.
3. Configures the non-interactive SSH command on the process environment but
   does **not** apply git identity variables (they are not relevant for clone
   operations).
4. If the clone exits with a non-zero code, throws a `RuntimeException` with
   the exit code and process output.

**Throws:**
- `IOException` if the process cannot be started.
- `InterruptedException` if the current thread is interrupted.
- `RuntimeException` if the clone exits with a non-zero code.

**Note:** Unlike `execute()` and `executeWithOutput()`, this method does not
set the process's working directory to the instance's `workingDirectory`
because the target directory does not exist yet.

**URL format support:** Both SSH URLs (`git@github.com:owner/repo.git`) and
HTTPS URLs (`https://github.com/owner/repo.git`) are supported. When using
SSH URLs, the `GIT_SSH_COMMAND` environment variable ensures non-interactive
host key handling. When using HTTPS URLs, git may require authentication via
credential helpers or tokens configured in the environment.

The same repository is routinely written several ways — an SSH remote, an
HTTPS clone URL, and a suffix-less URL a CI system reports. The class exposes
[`repositorySlug`](#repositoryslug) and [`isSameRepository`](#issamerepository)
for resolving that ambiguity so callers can recognise the same repository
under any of its spellings. The submission endpoint uses them to route jobs
to the workstream configured for the target repository, and the
`createWorkstreamIfMissing` flow uses them so a submission that names the
repository differently than the registration did still finds the existing
workstream instead of creating a second one.

---

### `repositorySlug`

```java
public static String repositorySlug(String repoUrl)
```

Reduces a repository URL to its canonical `owner/repo` slug so URLs that
name the same repository in different forms compare equal.

**Parameter:**

| Parameter | Type     | Description |
|-----------|----------|-------------|
| `repoUrl` | `String` | The repository URL in SSH (`git@host:owner/repo.git`), HTTP(S), or `git://` form. May be `null`. |

**Returns:** the `owner/repo` slug with its original case, or `null` when
`repoUrl` is `null`, blank, or not a recognised repository URL.

**Behavior:** The slug is derived from the URL's path component; the host
and scheme are deliberately **not** part of the slug, because the same
repository reached over SSH and HTTPS is one repository. An optional
`.git` suffix on the path is stripped before the slug is returned.

**Example:**

```java
String slug = GitOperations.repositorySlug("git@github.com:almostrealism/common.git");
// slug == "almostrealism/common"

String slug2 = GitOperations.repositorySlug("https://github.com/almostrealism/common");
// slug2 == "almostrealism/common" — same repository, different scheme
```

---

### `isSameRepository`

```java
public static boolean isSameRepository(String repoUrl, String otherRepoUrl)
```

Determines whether two repository URLs name the same repository, comparing
them by [`repositorySlug`](#repositoryslug) so SSH, HTTPS, and suffix-less
forms of one repository match each other.

**Parameters:**

| Parameter      | Type     | Description |
|----------------|----------|-------------|
| `repoUrl`      | `String` | The first repository URL. May be `null`. |
| `otherRepoUrl` | `String` | The second repository URL. May be `null`. |

**Returns:** `true` when both URLs name the same repository.

**Behavior:** Slugs are compared ignoring case, since a repository is
reachable under any capitalisation of its owner and name. URLs that cannot
be parsed into a slug fall back to an exact (case-sensitive) string
comparison rather than being reported as a match — an unrecognised URL
form matches only itself. Either URL being `null` reports `false`.

**Example:**

```java
boolean same = GitOperations.isSameRepository(
        "git@github.com:almostrealism/common.git",
        "https://github.com/almostrealism/common");
// same == true — same repository, different schemes
```

---

### `repositoryHost`

```java
public static String repositoryHost(String repoUrl)
```

Extracts the host of a repository URL, so a caller that will act on a
particular service can reject URLs pointing elsewhere. Because
[`repositorySlug`](#repositoryslug) deliberately drops the host, a caller
that will query a service (for example the GitHub API) with the slug cannot
tell from the slug alone whether the URL named that service — this method
supplies the host to check.

**Parameter:**

| Parameter | Type     | Description |
|-----------|----------|-------------|
| `repoUrl` | `String` | The repository URL in SSH (`git@host:owner/repo.git`), HTTP(S), or `git://` form. May be `null`. |

**Returns:** the host with its original case, or `null` when `repoUrl` is
`null`, blank, or not a recognised repository URL.

**Behavior:** The host is reported only for a URL that also parses as a
repository — the same SSH, HTTP(S), and `git://` forms `repositorySlug`
recognises — so an input that is not a repository URL yields `null`. A
substring check against the raw URL is **not** a host check: it accepts a
look-alike host such as `github.com.evil.example`. Comparing the returned
host for exact equality does not. An optional `:port` in the authority is
excluded from the host, so `https://github.com:443/owner/repo.git` reports
`github.com` — the same host as the port-less form, which `repositorySlug`
also accepts. A bracketed IPv6 literal host (`https://[2001:db8::1]/owner/repo.git`)
is returned whole, brackets included.

**Example:**

```java
String url = "https://github.com.evil.example/owner/repo.git";
boolean isGitHub = "github.com".equalsIgnoreCase(GitOperations.repositoryHost(url));
// isGitHub == false — the host is "github.com.evil.example", not "github.com"
```

---

### `executeCommand`

```java
public int executeCommand(String... command) throws IOException, InterruptedException
```

Executes an arbitrary (non-git) command and returns the exit code.

| Parameter | Type       | Description |
|-----------|------------|-------------|
| `command` | `String[]` | The command and its arguments (e.g., `"gh"`, `"pr"`, `"list"`). |

**Returns:** The process exit code.

**Behavior:** The working directory is set to the directory supplied at
construction time. Standard error is merged into standard output. If the
process exits with a non-zero code, the output is logged as a warning.

This method does **not** configure the SSH command or git identity environment
variables because it is intended for non-git programs.

---

### `executeCommandWithOutput`

```java
public String executeCommandWithOutput(String... command)
        throws IOException, InterruptedException
```

Executes an arbitrary (non-git) command and returns the standard output.

| Parameter | Type       | Description |
|-----------|------------|-------------|
| `command` | `String[]` | The command and its arguments. |

**Returns:** The combined standard output and standard error.

**Behavior:** Same process configuration as `executeCommand()` (working
directory, no SSH command, no git identity), but returns the output string
instead of the exit code.

---

### `formatMessage`

```java
@Override
public String formatMessage(String msg)
```

Formats a log message with the `GitOperations` prefix and optional task ID.

**Returns:**
- `"GitOperations [task-42]: <msg>"` when a task ID is present.
- `"GitOperations: <msg>"` when no task ID is configured.

---

## Working Directory Preparation Sequence

When `GitManagedJob` runs, it goes through a detailed working directory
preparation sequence before the actual work begins. `GitOperations` provides
the low-level git commands that power each step. The full sequence is:

### Step 1: Repository Resolution and Cloning

If a `repoUrl` is configured but no working directory exists, the repository
must first be cloned. This step is handled by `resolveAndCloneRepository()`,
which first resolves a workspace path and then clones into it if no `.git`
directory is present.

The workspace path is resolved in priority order by `resolveWorkspacePath()`:

1. An explicitly configured `defaultWorkspacePath` from YAML configuration.
   This is the preferred option for production deployments where the workspace
   location should be deterministic and persistent across job runs.
2. `/workspace/project` if that directory exists (typical in container
   environments where a volume is mounted at `/workspace`).
3. `/tmp/flowtree-workspaces/<repo-name>` as a fallback, where `<repo-name>`
   is extracted from the URL (e.g., `owner-repo` from
   `https://github.com/owner/repo.git`).

The repo name extraction handles both SSH URLs
(`git@github.com:owner/repo.git` produces `owner-repo`) and HTTPS URLs
(`https://github.com/owner/repo.git` produces `owner-repo`). The `.git`
suffix is stripped, and slashes are replaced with dashes to produce a flat
directory name.

If the resolved directory already contains a `.git` directory, the clone step
is skipped. Otherwise, `cloneRepository()` handles the clone.

### Step 2: Uncommitted Change Detection

Before any branch operations, the working directory is checked for
uncommitted changes using `git status --porcelain`. The `--porcelain` flag
produces machine-readable output where each line starts with a two-character
status code followed by a space and the file path. Lines shorter than 3
characters are ignored (they represent empty output lines).

Files matching excluded patterns (build outputs, agent artifacts, IDE files)
are ignored in this check, so only "real" changes are flagged. The excluded
patterns are the same patterns used for file staging guardrails (see the
file-staging documentation). This prevents false positives from files like
`claude-output/` or `.claude/` that are expected to be present in the working
directory but should never be committed.

If uncommitted changes are found, they are residue from a prior (likely failed)
job run, because agent workers never have manual edits. They are stashed, under a
label naming the job and the files, so they can still be inspected:

```
git stash push --include-untracked -m "<label>"
```

When the stash itself fails, for instance over an unresolved merge, the working
tree is wiped instead (merge aborted, `git reset --hard`, `git clean -fd`), so the
new job can proceed. A failed `git status` ends the preparation rather than being
read as a clean tree.

### Step 3: Fetch Latest Refs

```
git fetch --prune origin
```

`--prune` drops the tracking ref of a branch the host has deleted, so a finished
branch is not taken to be on the remote still. All remote refs are updated so
that subsequent branch operations see the current state of the remote. A non-zero
exit code from fetch is retried through `GitOperations.retryTransient` (3 attempts, linear backoff); when every
attempt fails, preparation fails with a `TransientGitException` (see
[Transient Git Failures](#transient-git-failures)).

### Step 4: Branch Checkout

The target branch is checked out (see [Branch Management](#branch-management)
below for the full creation/checkout logic).

### Step 5: Fast-Forward Sync with Remote

If a remote tracking branch `origin/<targetBranch>` exists:

```
git pull --ff-only origin <targetBranch>
```

If fast-forward fails (e.g., the local branch has diverged due to a
force-push or rebase on the remote), the job falls back to a hard reset:

```
git reset --hard origin/<targetBranch>
```

A local commit `origin` does not have was left by an earlier job that did not
publish it, possibly because the harness refused it. Building on it would publish
it, so the branch is reset to `origin` even when it is only ahead, and the local
tip is first recorded under `refs/flowtree/replaced/<jobId>/<branch>`. A branch
ahead of `origin` is kept in two cases: its head is a synchronization the harness
recorded (`refs/flowtree/synced/<branch>`, see
[below](#publishing-a-synchronization-the-agent-added-nothing-to)), or the job does
not push, so its commits are meant to stay in this checkout.

Both the pull and the reset are retried with bounded backoff, because each
races with a target branch that advances while the job runs. If the reset still
fails after its retries, preparation fails with a `TransientGitException`
naming the branch and the repository.

This ensures tool server files (MCP Python scripts, configuration, etc.) are
always up to date with the remote.

If no remote tracking branch exists (the branch was just created locally),
the pull step is skipped entirely.

After a successful sync, the current HEAD hash is logged at the short (7-char)
level to provide a traceable reference in the job logs:

```
Working directory is up to date with origin/feature/task-42 at a1b2c3d
```

### Step 6: Base Branch Synchronization

The final preparation step brings the working branch up to date with the latest
base branch. See [Base Branch Synchronization](#base-branch-synchronization-and-merge-conflict-detection)
for details.

### Dependent Repositories

Each dependent repository checked out beside the primary one goes through Steps 2
to 6 on the same target branch, by the same code: one `BranchSynchronization` per
repository prepares its branch and records what it did, and `GitCommitHandler`
publishes from that record. `GitRepositorySetup` only clones the repositories and
holds their synchronizations. Three things differ: a dependent
repository's target branch is always created when it is missing, whatever
`createBranchIfMissing` says; one without the job's base branch is created from,
and kept up to date with, the repository's own default branch; and commits already on a dependent branch that the
base lacks (`DependentLeftoverWork`) are listed in the agent's prompt under
"Earlier Work in Dependent Repositories" unless their pull request is open.

A dependent repository with no `origin` remote (`GitOperations.hasOriginRemote()`)
skips the fetch. The primary repository is published to `origin`, so failing to
fetch it always fails the job.

#### Publishing a synchronization the agent added nothing to

A branch brought up to date in the job's checkout is of no use to a build that
checks the branch out from `origin`. When the agent changed nothing in a
repository, `GitCommitHandler.publishesSyncAlone` pushes the synchronization by
itself, whether it was a merge, a fast-forward to the base, or a restart from it.
It does so only when:

- `HEAD` is still exactly what the synchronization left. A commit the agent made
  on the branch never passed the staging guardrails. In a dependent repository it
  fails the job and is not published, whether or not the branch needed
  synchronizing (`BranchSynchronization.isCommittedOnByAgent`). In the primary
  repository `GitTamperingDetector` detects it, as it does a prepared commit that
  was reset away, and restores the prepared state.
- `origin` has the branch and lacks that head. A branch deleted from `origin`
  after its merge is not recreated.
- in the primary repository, the job says so (`GitManagedJob.publishesBaseSync()`,
  an `already_done` block). A new head on the primary branch is what starts
  another round of CI and review, so a pass that changed nothing must leave it
  alone or the review loop would never settle. A dependent branch starts no such
  loop, and the primary repository's build consumes it.

A synchronization that an earlier job made in the same checkout and never
published, for instance because that job was stopped, is taken over by the next
job and published the same way. It is recognized only by the local ref
`refs/flowtree/synced/<branch>`, which the harness writes when it synchronizes a
branch `origin` has; a failed write fails the preparation. Any other local commit is
not published, even one that leaves the branch with exactly the base's content,
because content does not show who made the commit.

Each dependent push is reported on the completion event. One that left the branch
with exactly the base's content is marked `onlyBaseContent`: it is not the job's
work, so it opens no companion pull request and does not count as a change.

#### Conflicts in a dependent repository

A base-branch conflict is left in progress for the agent to resolve, exactly as
the primary repository's is. It is recorded as a `DependentMergeConflict`;
`GitCommitHandler` then commits the resolution as a two-parent merge commit through
`RepositoryCommitter` and pushes it. The job fails, and nothing is pushed, when the agent leaves the conflict
unresolved; abandons the recorded merge by removing `MERGE_HEAD` so the branch
would be left behind its base; replaces it with a different merge whose
`MERGE_HEAD` no longer resolves to the recorded merge parent (rejected before
any commit, since such a merge is not the synchronization the harness started
even when its other parent happens to carry the base commit); aborts the
recorded merge, commits on the branch and restarts a merge of the same base
commit, so `HEAD` is no longer the target commit the setup recorded when it
started the merge (`BranchSynchronization.getMergeTarget`); or runs `git commit` on the
recorded merge itself (`BranchSynchronization.isMergeCommittedByAgent`), producing a merge
commit that never passed the staging guardrails. A merge that fails without
starting (no `MERGE_HEAD`, as with unrelated histories) fails the setup rather
than leaving the agent a branch behind its base. The conflict state reaches the
agent's prompt as a `MergeConflictSummary` (see
`GitManagedJob.getMergeConflicts()`), not through per-method subclass hooks.

An owner's `accepted_merge_resolutions` grant applies to a dependent repository
as it does to the primary one, but a plain path names the primary repository
only: a dependent path is granted as `<repository>:<path>`, where `<repository>`
is the dependent checkout's directory name (`RepositoryCommitter.grantedPath`).
The refusal for a rejected dependent resolution prints the qualified form to
use, and the commit's `Merge-Resolution-Accepted` trailer lists the qualified
paths.

At commit time `GitCommitHandler.handleDependentRepos` commits every dependent
repository, and evaluates every refusal above, before it pushes any of them. A
later repository that fails the job therefore never follows an earlier one that
was already published; the earlier repository's merge stays a local commit.

A push that `origin` rejects because the branch moved is reconciled by
`GitPushReconciler` the same way in the primary and in every dependent
repository: `origin/<targetBranch>` is merged in, and a conflict goes to the
agent's push-conflict session. The harness, not the agent, then marks each file
the session left free of conflict markers as resolved (a file still holding
markers fails the job, naming it), and commits the merge through
`RepositoryCommitter` with the job's staging guardrails, test-file protections and
`accepted_merge_resolutions` grants, so a resolution of a protected file that
matches neither side still needs the owner's acceptance.

When a job fails after its work changed a repository, `WorkingTreeRescue`
preserves that work in every repository it changed, the primary and each
dependent one, at `rescue/<jobId>` in that repository's own `origin` (or as a
patch beside the working directory). The failure message names, per repository,
the rescue branch and how to accept it, and for each dependent repository also the
working branch's state (where `origin` has it, the local `HEAD`, how many local
commits `origin` lacks, whether a merge is in progress, and whether accepting the
rescue is a fast-forward) and the next step. No git step by a person is needed for
the workstream's next job: it starts from each dependent repository's `origin`
branch and keeps any local tip it moves past under `refs/flowtree/replaced/`. The
primary repository's state is not described in the message.

#### Dependent branches inherit the primary branch name

A dependent repository is always worked on, and pushed to, a branch with exactly
the primary repository's target branch name. That name is therefore visible in
the dependent repository: when the primary repository is private and the
dependent one is public, the branch name is public. Choose target branch names
that describe the change in platform terms and never name a private product.

#### Companion pull requests

After a dependent repository is pushed, `AutoPullRequestPublisher.publishCompanion`
opens a *companion* pull request in it, or reuses the one already open on that
branch. Its title and body are a `CompanionDescription`:

- **Title.** The subject of the branch's original change: the oldest non-merge
  commit on the first-parent chain of the branch (`BranchHistory.originalChange`).
  It is set when the pull request is created. A later review, fix or merge pass
  never replaces it, and a merge commit is never a title source.
- **Body.** The original change's explanation, followed by a running record of
  the passes: one line per commit on the first-parent chain, merges included,
  kept between `<!-- companion-passes:start -->` and `<!-- companion-passes:end -->`.
  A refresh rewrites only that record.
- **Human edits.** A refresh never changes the title of a pull request that
  carries a pass record, and keeps everything in its body outside the record. A
  companion opened before the record existed is rebuilt from its branch only
  when its title and body are still, together, what the harness derived from one
  commit. Otherwise its text is kept and the record is appended.
- **Whole history.** The branch's commits are read page by page. When the history
  cannot be read in full (a page fails, or a pull request's listing stops before
  the head, as GitHub's does past 250 commits), the companion is left as it is.
- **Links point one way.** The primary pull request receives a comment naming
  the companion. The companion never links to the primary repository or its pull
  request, nor names its `owner/repo` slug, whether or not the primary repository
  is private. Each refresh removes such a reference, including the "Companion to
  the primary pull request" line older companions carried. The bare repository
  name is left alone, since it is often an ordinary word in a human's text.

#### Private repositories and products

Every GitHub write the controller makes passes `GitHubWriteGuard` (proxied
requests, pull requests, updates and comments), which scans the request URL
together with its body. Every commit message the harness
builds passes `CommitMessageBuilder`. Both check for private Claude session links,
and, through `PrivateReferenceDetector`, for references to private repositories
and products. These are configured on each machine, never in this repository:

| Variable | Meaning |
| --- | --- |
| `AR_PRIVATE_PRODUCT_NAMES` | Comma-separated private product names. A name in lower case matches in any case; a name with capitals matches only as written. A repository with such a name is private. Its `owner/name` slug is found in any case when it carries an issue reference (`owner/name#4`) or its owner is the owner of a listed private repository; otherwise only where the name itself matches, so a relative path such as `assets/name` is not taken for a slug. |
| `AR_PRIVATE_REPOSITORIES` | Comma-separated private repositories, as `owner/repo`. |

`GitHubWriteGuard` also learns which repositories are private from GitHub
itself (`RepositoryVisibility`), so the configured list is a backstop rather
than the only source. When a write references a repository other than its
target (a GitHub URL, or an `owner/repo#N` reference), the guard reads that
repository's `private` flag from `GET /repos/{owner}/{repo}` with the token
configured for its owner. It reads the target's flag the same way. The answer
is cached for an hour. A repository no configured token can see is treated as
not private. Every referenced repository is checked, in the order it appears;
a cached answer costs no request, and at most 20 repositories are looked up
for one write. A write that would need more lookups than that is refused
(`UNCHECKED_REPOSITORY_REFERENCES`) rather than sent with references left
unchecked. The
ar-manager `github_create_pr`, `github_update_pr`, `github_pr_reply` and `github_pr_comment` tools
write through the controller's proxy, so they pass this check. No CI workflow
posts pull request or issue comments.

Every agent whose job has dependent repositories is told the one-way rule in
its prompt (`InstructionPromptBuilder.DEPENDENT_REPOSITORY_REFERENCE_RULE`,
which the commit-message correction for a dependent repository repeats).
Nothing it writes in a dependent repository may link or name the primary
repository's pull requests, branches or issues, or any other private
repository. Only the primary repository's pull request may mention the
dependent pull requests.

A write to a public repository that names a private product or links a private
repository is refused, and so is an agent's `commit.txt` that does. A write to,
or commit in, the private repository itself is not checked. The harness's own
fallback commit messages and companion descriptions are redacted instead of
refused. `AR_PRIVATE_PRODUCT_NAMES` and `AR_PRIVATE_REPOSITORIES` also configure
the in-session check in `tools/mcp/commit/commit_check.py`, which refuses a
commit message or added line that names a private product or names or links a
private repository, except in that repository itself.

Whatever produced it, the text of a public repository's pull request is checked
once more in CI: the `private-reference-check` job of `analysis.yaml`, which the
merge gate requires, runs `tools/ci/check_private_references.py` against the
pull request's title, description and commit messages as they stand. It reads
the private repositories and products from the repository or organization
variables of the same two names, and asks GitHub about every repository the text
links or cross-references; one GitHub does not show to be public fails the
check, and so does a lookup it cannot answer. It reports the place and kind of a
finding, never the text.

---

## Branch Management

### Checking the Current Branch

`getCurrentBranch()` uses `git rev-parse --abbrev-ref HEAD` to determine
which branch is currently checked out. This is called at the start of
preparation to record the `originalBranch` (for reference in completion
events) and again before the post-work git operations to verify the working
branch is correct.

### Branch Existence Check

`branchExists(branch)` performs a two-phase check:

1. **Local ref check:** `git show-ref --verify --quiet refs/heads/<branch>`
2. **Remote ref check:** `git show-ref --verify --quiet refs/remotes/origin/<branch>`

The `--quiet` flag suppresses output; only the exit code matters. The
`--verify` flag requires the full refname, preventing partial matches. Without
`--verify`, `git show-ref` would accept partial branch names and could match
unintended refs.

The two-phase approach is important because a branch might exist only on the
remote (it was created by another job and pushed, but the local repo does not
have a local tracking branch yet) or only locally (it was just created but not
yet pushed). By checking both, the method provides a complete picture.

### Branch Creation

When the target branch does not exist and `createBranchIfMissing` is `true`
(the default), a new branch is created from the base branch:

```
git checkout -b <targetBranch> --no-track origin/<baseBranch>
```

The `--no-track` flag is critical. Without it, the new branch would inherit
`origin/<baseBranch>` as its upstream, which means a plain `git push` would
push to the base branch instead of the target branch. The upstream is set
correctly later during the push step (see [Push with Explicit Refspec](#push-with-explicit-refspec)).

### Branch Checkout

When the target branch already exists (locally or remotely), a simple
checkout is performed:

```
git checkout <targetBranch>
```

If the branch exists only on the remote, git's automatic tracking behavior
creates a local branch from the remote ref.

### Handling the `createBranchIfMissing` Flag

When `createBranchIfMissing` is `false` and the target branch does not exist,
`ensureOnTargetBranch()` logs a warning and returns `false`. The caller
(`prepareWorkingDirectory()` or `handleGitOperations()`) then throws a
`RuntimeException`, aborting the job. This mode is useful when a branch is
expected to already exist (e.g., resuming work on an established feature
branch) and creating a new branch would be an error indicating
misconfiguration.

### Dry Run Mode

When `dryRun` is `true`, branch operations are logged but not executed. The
method logs what it *would* do (create or checkout) and returns `true`
without running any git commands. Dry run mode affects branch checkout, file
staging, commit, and push -- essentially all write operations. Read operations
(status, diff, branch existence checks) still execute normally because they
do not modify repository state.

---

## Base Branch Synchronization and Merge Conflict Detection

After the working directory is synced with the remote target branch, the job
attempts to incorporate any changes that have landed on the base branch
(typically `master`) since the target branch was created. This reduces merge
conflicts when the branch is eventually merged back via a pull request.

### When Synchronization is Skipped

The merge is skipped entirely when:

- `baseBranch` is `null` or empty.
- `baseBranch` equals `targetBranch` (merging a branch into itself is a no-op).
- The remote ref `origin/<baseBranch>` does not exist.
- The merge-base between HEAD and `origin/<baseBranch>` equals the head of
  `origin/<baseBranch>` (the working branch is already fully up to date).

### The Merge Operation

The branch is first compared with `origin/<baseBranch>` by content. What decides
the outcome is the content, never a pull request's state, and no branch's work is
discarded:

- When `HEAD` is an ancestor of the base, as after a pull request merged with a
  merge commit, the branch fast-forwards to the base.
- When every change on the branch is already in the base (`LeftoverBranch`: the
  branch's whole diff from its fork point applies in reverse to the base, or to a
  later base commit touching the same paths, as after a squash or rebase merge),
  the branch is **started again from the base**. The restart is a commit whose
  tree is the base's and whose parents are the old tip and the base head. The push is an
  ordinary fast-forward, never a force-push. The landed commits stay reachable
  as ancestors, but none of their content comes back.
- When `HEAD` already contains the base and has exactly its tree
  (`LeftoverBranch.continuesBase`), as after an earlier restart, the branch is
  kept as it is, so restart commits are never stacked one on another.
- Otherwise the branch has work of its own, and the base is merged into it:

```
git merge origin/<baseBranch> --no-edit -m "Merge origin/<baseBranch> into <targetBranch>"
```

The `--no-edit` flag prevents an editor from opening (important in headless
environments). A custom merge commit message is provided for clarity in the
git log.

### Merge Conflict Handling

If the merge exits with a non-zero code, the job enters conflict-handling
mode:

1. The base commit being merged and the current `HEAD` are recorded.
2. `git status --porcelain` is parsed to identify conflicted files. Status
   codes indicating conflicts are: `UU`, `AA`, `DD`, `AU`, `UA`, `DU`, `UD`.
3. The conflicted file list is stored in `conflictFiles`.
4. The merge is **left in progress**, with `MERGE_HEAD` set and the markers in the
   files, for the agent to resolve in place. `getMergeConflicts()` puts the
   conflicted files in its prompt, and the harness commits the resolution.

A merge that fails without starting (no `MERGE_HEAD`, as with unrelated histories)
fails the job instead, because the branch would silently stay behind its base.

### Merge-Base Calculation

Before attempting the merge, the job calculates the merge-base between HEAD
and `origin/<baseBranch>`:

```
git merge-base HEAD origin/<baseBranch>
```

The merge-base is the common ancestor commit. If it equals the current head
of `origin/<baseBranch>`, that means the working branch already contains all
commits from the base branch, and no merge is needed. This check prevents
unnecessary merge commits that add noise to the git log.

The merge-base and base branch HEAD are logged with their first 7 characters
for traceability:

```
Synchronizing with origin/master (merge-base: a1b2c3d, base HEAD: e4f5g6h)...
```

### Conflict Status Codes

| Code | Meaning |
|------|---------|
| `UU` | Both modified (classic merge conflict) |
| `AA` | Both added (conflicting new files) |
| `DD` | Both deleted |
| `AU` | Added by us, modified by them |
| `UA` | Modified by us, added by them |
| `DU` | Deleted by us, modified by them |
| `UD` | Modified by us, deleted by them |

---

## Commit Identity Management

Git requires a user name and email to create commits. In headless and
containerized environments, a global gitconfig may not exist. The system
provides two complementary mechanisms to ensure commits are always attributed
correctly.

### Environment Variable Injection

`GitOperations` injects identity via process environment variables on every
git command:

| Variable              | Value source      |
|-----------------------|-------------------|
| `GIT_AUTHOR_NAME`    | `gitUserName`     |
| `GIT_COMMITTER_NAME` | `gitUserName`     |
| `GIT_AUTHOR_EMAIL`   | `gitUserEmail`    |
| `GIT_COMMITTER_EMAIL`| `gitUserEmail`    |

These variables are set in the `ProcessBuilder.environment()` map by the
private `applyGitIdentity()` method. They apply only to the child process and
are never persisted to the repository's local config or the user's global
config.

The identity is applied to **all** git commands (not just `commit`), which
ensures that any git operation that might record authorship (e.g., merge
commits during base branch synchronization) uses the correct identity.

### Command-Line Config Flags

`GitManagedJob.commit()` uses an additional mechanism for the commit command
specifically: `-c` flags before the subcommand:

```
git -c user.name=<name> -c user.email=<email> commit -m "<message>"
```

The `-c` flags must appear **before** the `commit` subcommand. They override
any gitconfig value for the duration of that single command. This is the most
reliable way to set identity because it works regardless of container
environment, SSH configuration, or missing gitconfig files.

### Precedence

When both mechanisms are active (which is the normal case), git resolves
identity in this order:

1. `-c` flags on the command line (highest priority)
2. `GIT_AUTHOR_*` / `GIT_COMMITTER_*` environment variables
3. Repository-local `.git/config`
4. User global `~/.gitconfig`
5. System `/etc/gitconfig`

In practice, both mechanisms are set to the same values, so the precedence
does not matter. The dual approach exists for defense in depth: the `-c`
flags handle the commit command where identity is most critical, while the
environment variables cover merge commits and any other operations that
record authorship.

### When Identity is Not Set

If neither `gitUserName` nor `gitUserEmail` is configured, the
`applyGitIdentity()` method simply does not set any environment variables, and
the commit command omits the `-c` flags. Git falls back to whatever identity
is configured through normal gitconfig mechanisms. This is the correct
behavior for local development where a developer's global gitconfig is
already set up.

### Identity Logging

Before executing the commit, `GitManagedJob` logs the identity that will be
used:

```
Committing as: bot <bot@example.com>
```

If either field is not set, `(default)` is shown in its place:

```
Committing as: (default) <(default)>
```

This logging is valuable for auditing which identity was used for a particular
commit, especially in multi-tenant environments where different jobs may use
different identities.

### commit.txt Handling

`commit.txt` is a temporary mechanism for passing commit messages (e.g., from a
Claude Code agent's output). It is one of the paths `GitOperations.isExcludedPath`
names, so the staging guardrails never add it to a commit — the file is read for
its message but never committed. To keep a stale message from being reused, a
leftover `commit.txt` from a previous run is removed when the next run starts,
not after the commit; a warning is logged if that removal fails, but it does not
cause the job to fail.

---

## Push with Explicit Refspec

After a successful commit, `GitManagedJob` pushes to the remote using an
explicit refspec:

```
git push -u origin <targetBranch>:<targetBranch>
```

### Why an Explicit Refspec is Necessary

When a branch is created with `--no-track` (see [Branch Management](#branch-management)),
it has no upstream tracking configuration. A plain `git push origin` would
either fail (if `push.default` is `simple` and no upstream is set) or push to
an unexpected branch (if `push.default` is `matching`).

The explicit refspec `<targetBranch>:<targetBranch>` makes the push
deterministic: the local branch named `targetBranch` is pushed to the remote
branch of the same name, regardless of any upstream configuration.

### Setting the Upstream

The `-u` flag (`--set-upstream`) configures `origin/<targetBranch>` as the
upstream for the local branch after the push succeeds. This means subsequent
operations (like `git pull --ff-only` in a later job run) work correctly
without needing an explicit remote/branch argument.

### Push Conditions

The push is only attempted when all of these conditions are met:

- `pushToOrigin` is `true` (the default).
- `dryRun` is `false`.
- At least one file was staged and committed.

If the push fails (non-zero exit code), a `RuntimeException` is thrown with a
descriptive message including the target branch name.

### PR Detection After Push

After a successful push, `GitManagedJob` attempts to detect whether an open
pull request exists for the target branch. This uses the GitHub REST API
(either directly with a `GITHUB_TOKEN`/`GH_TOKEN` environment variable, or
through the controller's GitHub proxy endpoint). If a PR is found, its URL is
recorded and included in the job completion event so that status notifications
(e.g., Slack messages) can link directly to the PR.

The PR detection is purely informational -- it does not create PRs, and a
failure to detect a PR does not affect the job's success status.

---

## SSH Configuration for Non-Interactive Environments

Every `ProcessBuilder` created by `GitOperations` for git commands has the
following environment variable set:

```
GIT_SSH_COMMAND=ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes
```

This is defined as a class-level constant:

```java
private static final String SSH_COMMAND =
        "ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes";
```

### Why This is Necessary

In headless environments (CI/CD servers, Docker containers, agent workers),
there is no TTY available. Without these flags, SSH may:

- **Prompt for host key confirmation** on first connection, causing the
  process to hang indefinitely waiting for input that will never come.
- **Prompt for a passphrase** if the SSH key is encrypted, again causing a
  hang.

### Flag Breakdown

| Flag | Effect |
|------|--------|
| `StrictHostKeyChecking=accept-new` | Automatically accepts host keys for hosts not yet in `known_hosts`, but still rejects changed keys for known hosts. This is safer than `StrictHostKeyChecking=no` because it detects MITM attacks on previously-connected hosts. |
| `BatchMode=yes` | Disables all interactive prompts (password, passphrase, host key confirmation). If authentication cannot proceed non-interactively, the connection fails immediately with a clear error instead of hanging. |

### Scope

The `GIT_SSH_COMMAND` environment variable is set per-process via
`ProcessBuilder.environment()`. It does not modify the user's SSH
configuration files or any global settings.

The SSH command is applied to:
- All `execute()` and `executeWithOutput()` calls (git commands).
- `cloneRepository()` (clone operations).

It is **not** applied to `executeCommand()` and `executeCommandWithOutput()`
because those are for non-git commands that do not use SSH through git's
transport layer.

### Security Considerations

The choice of `StrictHostKeyChecking=accept-new` over
`StrictHostKeyChecking=no` is a deliberate security decision:

- `accept-new` accepts keys for hosts not yet in `known_hosts` but rejects
  changed keys for known hosts. This means the first connection to a host is
  trusted (TOFU -- Trust On First Use), but subsequent connections detect key
  changes that might indicate a man-in-the-middle attack.

- `no` would accept any key, including changed keys for known hosts, which
  provides no protection against MITM attacks.

For container environments where `known_hosts` starts empty on every run,
`accept-new` is effectively equivalent to `no` for the first connection. But
for persistent worker machines that retain their `known_hosts` file, it
provides meaningful protection.

The `BatchMode=yes` flag is the critical setting for preventing hangs. It
disables all interactive prompts -- not just host key confirmation but also
password prompts, passphrase prompts, and any other input requests. If
authentication requires user interaction, the SSH connection fails immediately
with an error message, which is far preferable to a hung process.

---

## Error Handling and Exit Code Conventions

### Exit Code Semantics

All `execute*` methods follow POSIX convention: an exit code of `0` indicates
success; any non-zero value indicates failure. The specific non-zero value
depends on the underlying command but is not interpreted by `GitOperations`
itself.

### Warning on Failure

Both `execute()` and `executeCommand()` log a warning (via
`ConsoleFeatures.warn()`) when the exit code is non-zero. The warning
includes:
- The full command string.
- The exit code.
- The trimmed process output (stdout + stderr combined).

Example warning:
```
GitOperations [task-42]: git push -u origin feature:feature failed (exit 1): error: failed to push some refs
```

### Output Methods Do Not Warn

`executeWithOutput()` and `executeCommandWithOutput()` do **not** log
warnings on non-zero exit codes. The rationale is that when callers
explicitly request the output, they are expected to handle error conditions
themselves based on the output content. Logging a warning would be redundant
and potentially confusing.

### Exception Propagation

`GitOperations` methods throw checked exceptions (`IOException`,
`InterruptedException`) only for infrastructure-level failures -- the
inability to start a process or thread interruption. Command-level failures
(non-zero exit codes) are communicated through return values, not exceptions.

The one exception is `cloneRepository()`, which throws a `RuntimeException`
on non-zero exit codes. This is because a failed clone is an unrecoverable
error: there is no repository to work with, so continuing is impossible.

### Transient Git Failures

A sync race, an `index.lock` held by a concurrent git process, or a brief
network failure usually clears on its own. `GitOperations.retryTransient(maxAttempts,
baseBackoffMillis, step)` runs a `GitStep` (a lambda returning an exit code) up
to `maxAttempts` times, sleeping `baseBackoffMillis * attempt` between tries, and
returns `0` on the first success or the last non-zero exit code. It has no opinion
about how an exhausted failure is reported.

The callers that use it — `GitRepositorySetup` for fetch, pull and reset, and
`GitCommitHandler` for the commit itself (3 attempts, 500 ms backoff unit) —
throw `TransientGitException` (in `flowtree/base`, an `IOException` subclass)
when the retries are spent. `GitManagedJob.createEvent` and
`CodingAgentJobEvent.statusFor` recognise it anywhere in the cause chain
(`TransientGitException.isTransient`) and report the job `DEGRADED` with a
message prefixed `Transient git infrastructure failure: ` rather than `FAILED`,
so a harness git hiccup is not counted as an agent failure.

### Exit Code Patterns in Calling Code

The typical usage pattern in `GitManagedJob` is:

```java
// Pattern 1: Check exit code (retrying transient failures), throw on failure
if (GitOperations.retryTransient(3, 500L, () -> git.execute("fetch", "origin")) != 0) {
    throw new TransientGitException("Failed to fetch from origin after 3 attempts");
}

// Pattern 2: Check exit code, use boolean result
boolean exists = git.execute("show-ref", "--verify", "--quiet",
        "refs/heads/" + branch) == 0;

// Pattern 3: Get output, trim, and use
String branch = git.executeWithOutput("rev-parse", "--abbrev-ref", "HEAD").trim();
```

### Output Stream Handling

All process output (stdout and stderr combined) is read through a
`BufferedReader` in the public static `GitOperations.readProcessOutput()`
method. The method reads line by line and joins with newline characters. It
uses no instance state, so it is exposed as a static helper that every command
this class runs shares instead of duplicating the read loop.

```java
public static String readProcessOutput(Process process) throws IOException {
    StringBuilder output = new StringBuilder();
    try (BufferedReader reader = new BufferedReader(
            new InputStreamReader(process.getInputStream()))) {
        String line;
        while ((line = reader.readLine()) != null) {
            output.append(line).append("\n");
        }
    }
    return output.toString();
}
```

The output is fully consumed **before** `process.waitFor()` is called. This
prevents deadlocks that can occur when the process's output buffer fills up
and the process blocks waiting for the buffer to be drained. The output
buffer on most operating systems is relatively small (typically 4 KB to 64 KB),
so even moderately verbose git commands can fill it. Reading the output first
is a standard best practice for subprocess management in Java.

### The handleGitOperations Sequence

After `doWork()` completes and `validateChanges()` returns true, the
`handleGitOperations()` method orchestrates the post-work git sequence:

1. **Ensure target branch.** Verifies the working directory is on the correct
   branch (calls `ensureOnTargetBranch()` again as a safety check).
2. **Find changed files.** Runs `git status --porcelain -z -uall` and parses the
   NUL-delimited output to build a list of modified, added, deleted, and
   untracked files. The `-z` form is used precisely because it never quotes a
   path and never uses the `->` rename separator: for a rename or copy the
   destination path is read directly as its own field.
3. **Stage files with guardrails.** Each changed file is run through the
   four guardrails (pattern exclusion, test file protection, size limit,
   binary detection). Files that pass are staged via `git add`.
4. **Commit.** The staged files are committed with the message returned by
   `getCommitMessage()`. Identity is set via `-c` flags.
5. **Push.** The commit is pushed to origin with an explicit refspec.
6. **Detect PR.** Checks for an existing open pull request on the target
   branch.
7. **Mark success.** Sets `gitOperationsSuccessful = true`.

If no files are changed (step 2) or no files pass the guardrails (step 3),
the sequence short-circuits with `gitOperationsSuccessful = true` -- an empty
diff is not an error.

---

## Internal Process Configuration

### `configureGitProcess`

```java
private void configureGitProcess(ProcessBuilder pb)
```

Applies the full git-specific configuration to a `ProcessBuilder`:

1. Calls `configureProcess()` for working directory and stderr redirect.
2. Sets `GIT_SSH_COMMAND` in the process environment.
3. Calls `applyGitIdentity()` to inject user name and email.

### `configureProcess`

```java
private void configureProcess(ProcessBuilder pb)
```

Applies the minimal process configuration:

1. Sets the working directory to `workingDirectory` if non-null.
2. Redirects stderr to stdout via `pb.redirectErrorStream(true)`.

This method is used by `executeCommand()` and `executeCommandWithOutput()`
for non-git commands.

### `applyGitIdentity`

```java
private void applyGitIdentity(ProcessBuilder pb)
```

Sets the four git identity environment variables (`GIT_AUTHOR_NAME`,
`GIT_COMMITTER_NAME`, `GIT_AUTHOR_EMAIL`, `GIT_COMMITTER_EMAIL`) on the
process environment, but only when the corresponding field is non-null and
non-empty. Missing fields are simply not set, allowing git's normal fallback
chain to apply.

---

## Relationship to GitManagedJob

`GitOperations` was extracted from `GitManagedJob` to separate concerns.
`GitManagedJob` contains the high-level orchestration logic (the
`prepareWorkingDirectory` / `handleGitOperations` lifecycle), while
`GitOperations` provides the low-level command execution.

`GitManagedJob` still has its own package-private `executeGit()`,
`executeGitWithOutput()`, and `executeCommandWithOutput()` methods, but they
are now thin delegates to a `GitOperations` instance built per call through the
package-private factory `GitManagedJob.gitOperations(String workingDirectory)`.
That factory stamps the instance with the job's task id and git identity, so
every repository the job drives — its own working directory, each dependent
repository, and each clone target — runs git under the same identity. A fresh
instance is built per call, so it always reflects the job's current
configuration (same working directory, same SSH command, same identity
injection via `GIT_AUTHOR_*`/`GIT_COMMITTER_*`).

`FileStager` defines its own `GitOperations` interface (a functional interface
with a single `execute` method) to decouple file staging from the concrete
`GitOperations` class. This allows `FileStager` to be tested with a mock
implementation.

### Class Hierarchy Summary

```
GitOperations              -- Standalone process executor (reusable); a job
                              builds one per call via GitManagedJob.gitOperations
GitManagedJob              -- Abstract job with git lifecycle
  +-- ClaudeCodeJob        -- Concrete job that runs Claude Code agent
FileStager                 -- Stateless file evaluation utility
  FileStager.GitOperations -- Functional interface for git commands
GitJobConfig               -- Immutable configuration for GitManagedJob
```

`GitOperations` and `GitManagedJob` are complementary. Use `GitOperations`
directly when you need fine-grained control over individual git commands. Use
`GitManagedJob` (via subclassing) when you want the full lifecycle:
preparation, work, staging, commit, push, and status reporting.

---

## Thread Safety and Concurrency Considerations

`GitOperations` is not thread-safe by design. Its mutable fields (`gitUserName`,
`gitUserEmail`) can be set at any time, and concurrent modification would lead
to unpredictable identity injection. In practice, this is not a problem because:

1. Each `GitManagedJob` instance creates or receives its own `GitOperations`
   instance, and jobs run sequentially within a single worker.
2. Identity is typically set once during initialization and never changed.
3. Each git command spawns its own process, so concurrent method calls would
   not interfere at the git level -- but they might produce interleaved log
   output.

If you need to run multiple git operations concurrently (e.g., operating on
different repositories), create separate `GitOperations` instances, each with
its own working directory. Because all configuration is injected per-process,
separate instances cannot interfere with each other.

The underlying `ProcessBuilder` and `Process` objects are created and consumed
within each method call. No process references are stored as instance fields,
so there are no lifecycle concerns around process cleanup.

---

## Troubleshooting

### Common Failure Modes

**`git` not found on PATH.** `execute()` throws an `IOException` with a
message indicating the command could not be started. Verify that git is
installed and on the system PATH. In container environments, ensure the base
image includes git.

**SSH authentication failures.** The process completes with a non-zero exit
code and output containing `Permission denied (publickey)`. Verify that the
SSH key is mounted or available in the environment, and that `BatchMode=yes`
is not preventing a necessary authentication step.

**Identity not set.** A `git commit` fails with `Author identity unknown`.
This means neither the `-c` flags nor the environment variables provided a
valid identity, and no gitconfig exists. Ensure `setGitUserName()` and
`setGitUserEmail()` are called before any commit operations.

**Fast-forward pull fails.** The working branch has diverged from the remote,
typically because a previous job's commit was rebased or force-pushed. The
preparation sequence handles this by falling back to `git reset --hard`, but
if the reset also fails after its retries, the job aborts with a
`TransientGitException` and is reported `DEGRADED`. Check the remote branch state and
ensure no concurrent force-pushes are occurring.

**Clone fails with non-zero exit code.** The `RuntimeException` thrown by
`cloneRepository()` includes the full process output. Common causes include
invalid repository URLs, network connectivity issues, and authentication
failures. The SSH command configuration helps with the authentication case,
but HTTPS repositories may require a `GIT_ASKPASS` helper or pre-configured
credential manager.

### Diagnostic Logging

All `GitOperations` methods log through `ConsoleFeatures`, which prefixes
every message with `"GitOperations [<taskId>]:"`. To correlate logs with a
specific job, search for the task ID in the log output. Successful operations
are logged at the `log()` level; failures are logged at the `warn()` level.

The working directory preparation sequence in `GitManagedJob` logs each step
with descriptive messages, making it straightforward to identify which step
failed:

```
GitManagedJob [task-42]: Fetching latest from origin...
GitManagedJob [task-42]: Already on target branch: feature/task-42
GitManagedJob [task-42]: Syncing with origin/feature/task-42...
GitManagedJob [task-42]: Working directory is up to date with origin/feature/task-42 at a1b2c3d
GitManagedJob [task-42]: Already up to date with origin/master
```

### Merge Conflict with Base Branch

When a base branch merge fails due to conflicts, the log output shows the
conflicted files:

```
GitManagedJob [task-42]: Merge conflict detected while synchronizing with origin/master
GitManagedJob [task-42]: Conflicted files (2): src/main/java/Foo.java, pom.xml
GitManagedJob [task-42]: Merge aborted -- agent will be instructed to resolve conflicts
```

The merge is aborted and the working directory is restored to a clean state.
Subclasses can check `hasMergeConflicts()` and `getMergeConflictFiles()` to
decide how to proceed.

### Git Command Failure

When a git command fails, the warning log includes the full command, exit
code, and output:

```
GitOperations [task-42]: git push -u origin feature/task-42:feature/task-42 failed (exit 1): error: failed to push some refs to 'github.com:owner/repo.git'
```

This level of detail is usually sufficient to diagnose the issue without
needing to reproduce it.
