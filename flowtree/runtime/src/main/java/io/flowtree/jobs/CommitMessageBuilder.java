/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.jobs;

import io.flowtree.PrivateLinkDetector;
import io.flowtree.PrivateLinkIncident;
import io.flowtree.PrivateReferenceDetector;
import io.flowtree.git.GitOperations;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Resolves the commit message for a finished {@link CodingAgentJob}.
 *
 * <p>The orchestrator first asks the agent to write {@code commit.txt} in the
 * working directory; that file is the source of truth when present and
 * non-empty. When the agent produced no message — or the message is empty —
 * this builder constructs a deterministic fallback whose subject names the
 * files the job actually changed (never the task prompt, which describes what
 * was asked for rather than what was done), carrying the session id and exit
 * code so a degraded commit still has useful provenance.</p>
 *
 * <p>Both fallbacks the harness relies on when an agent forgets
 * {@code commit.txt} live here: the one {@link #resolve(CodingAgentJob)}
 * applies at commit time, and the shorter one {@link EnforcementRunner} writes
 * when {@link CommitMessageRule} exhausts its correction attempts. Each job
 * owns one instance ({@link CodingAgentJob#commitMessageBuilder()}), so the
 * whole of "an agent that wrote no message still gets its work committed" is
 * one collaborator, replaceable as a unit.</p>
 *
 * <p>A message is public the moment it is pushed, so it is checked for private
 * content before it is used: a private Claude session link
 * ({@link PrivateLinkDetector}) anywhere, and — in a repository that is not
 * itself private — a link to a private repository or the name of a private
 * product ({@link PrivateReferenceDetector}). The agent's own message is
 * refused; the harness's fallback has the content redacted.</p>
 *
 * <p>The {@code commit_rule_recovered} source tag is reserved for
 * {@link CommitMessageRule}, which may recover an empty {@code commit.txt}
 * via a focused correction session.</p>
 */
class CommitMessageBuilder {

    /** Source tag for an agent-authored commit.txt. */
    static final String SOURCE_AGENT = "agent";

    /** Source tag for the prompt-fallback message constructed when no commit.txt was produced. */
    static final String SOURCE_PROMPT_FALLBACK = "prompt_fallback";

    /** Maximum length of a generated commit subject, matching git's conventional 72-column subject. */
    private static final int SUBJECT_LIMIT = 72;

    /** How the job's commit message was produced: one of the source tags, or {@code null} before it was. */
    private String source;

    /** The private repositories and products a message must not reference. */
    private final PrivateReferenceDetector privateReferences;

    /**
     * Creates a builder checking against the private repositories and products
     * configured in the environment; each {@link CodingAgentJob} holds its own.
     */
    CommitMessageBuilder() {
        this(PrivateReferenceDetector.fromEnvironment());
    }

    /**
     * Creates a builder checking against explicit private-repository configuration.
     *
     * @param privateReferences the private repositories and products a message must not reference
     */
    CommitMessageBuilder(PrivateReferenceDetector privateReferences) {
        this.privateReferences = privateReferences;
    }

    /**
     * Returns how the job's commit message was produced ({@link #SOURCE_AGENT},
     * {@link #SOURCE_PROMPT_FALLBACK}, or {@link CommitMessageRule#SOURCE_RECOVERED}).
     *
     * @return the source tag, or {@code null} when no message has been resolved or recovered yet
     */
    String getSource() {
        return source;
    }

    /**
     * Records how the job's commit message was produced; called by
     * {@link CommitMessageRule} when a correction session recovers it.
     *
     * @param source the source tag
     */
    void setSource(String source) {
        this.source = source;
    }

    /**
     * Resolves the commit message for {@code job}.
     *
     * <p>When {@code commit.txt} exists and is non-empty its trimmed content
     * is returned and {@link #getSource()} is
     * tagged with {@link #SOURCE_AGENT} (unless an earlier source — e.g.
     * {@code commit_rule_recovered} — is already set). When the file is
     * missing, empty, or unreadable, {@link #buildFallbackMessage(CodingAgentJob)}
     * is returned and the source is tagged {@link #SOURCE_PROMPT_FALLBACK}.</p>
     *
     * <p>Author attribution the agent added — {@code Co-Authored-By:} trailers,
     * {@code Generated with ...} tool credits — is removed on the way through
     * (see {@link AuthorAttribution}). Attribution that cannot be removed
     * without rewriting the agent's own prose fails the job here rather than
     * landing in the repository: this is the last point at which the message
     * can still be rejected, and {@link CommitMessageRule} has already given
     * the agent correction attempts to fix it.</p>
     *
     * @param job the orchestrator holding the working directory, prompt, and
     *            session metadata
     * @throws IllegalStateException if {@code commit.txt} carries author
     *         attribution that cannot be safely removed, or private content
     * @return the commit message text; never {@code null}
     */
    String resolve(CodingAgentJob job) {
        return resolveFrom(job, job.resolveWorkingPath("commit.txt"));
    }

    /**
     * Resolves the commit message for the repository rooted at {@code repoRoot}
     * — the primary working directory or a dependent checkout placed beside it.
     *
     * <p>Each repository the job changed carries its own {@code commit.txt} at
     * its root, so a dependent repository commits with the message the agent
     * wrote for it rather than the primary repository's message. The primary
     * repository (identified by {@link CodingAgentJob#getWorkingDirectory()})
     * resolves through {@link #resolve(CodingAgentJob)} so it alone tags
     * {@link #getSource()}; a dependent repository's resolution never touches
     * that source, which describes how the <em>job's</em> message was produced.</p>
     *
     * <p>When a dependent repository's {@code commit.txt} is missing or empty,
     * the fallback names that repository (see
     * {@link #buildDependentFallbackMessage(String)}) so a prompt-fallback
     * message can never be mistaken for the primary one.</p>
     *
     * @param job      the orchestrator holding the working directory and prompt
     * @param repoRoot the repository root whose {@code commit.txt} is resolved
     * @throws IllegalStateException if {@code commit.txt} carries author
     *         attribution that cannot be safely removed
     * @return the commit message text; never {@code null}
     */
    String resolveForRepo(CodingAgentJob job, String repoRoot) {
        if (repoRoot == null || repoRoot.equals(job.getWorkingDirectory())) {
            return resolve(job);
        }
        Path commitFile = Path.of(repoRoot, "commit.txt");
        if (Files.exists(commitFile)) {
            try {
                String agentMessage = Files.readString(commitFile, StandardCharsets.UTF_8).trim();
                if (!agentMessage.isEmpty()) {
                    job.log("Using commit message from commit.txt in dependent repo: " + repoRoot);
                    return sanitizeAttribution(job, repoRoot, agentMessage);
                }
            } catch (IOException e) {
                job.warn("Failed to read commit.txt in dependent repo " + repoRoot
                        + ": " + e.getMessage());
            }
        }
        job.warn("No commit.txt found in dependent repo " + repoRoot
                + " — falling back to a repository-named message");
        return redactFallback(job, repoRoot,
                AuthorAttribution.stripLines(buildDependentFallbackMessage(repoRoot)));
    }

    /**
     * Resolves the commit message from the given {@code commit.txt} path,
     * tagging {@link #getSource()} the way the primary repository requires.
     *
     * @param job        the orchestrator, used for logging and source tagging
     * @param commitFile the {@code commit.txt} to read, or {@code null}
     * @throws IllegalStateException if the message carries un-removable attribution
     * @return the resolved message; never {@code null}
     */
    private String resolveFrom(CodingAgentJob job, Path commitFile) {
        if (commitFile != null && Files.exists(commitFile)) {
            try {
                String agentMessage = Files.readString(commitFile, StandardCharsets.UTF_8).trim();
                if (!agentMessage.isEmpty()) {
                    job.log("Using commit message from commit.txt");
                    if (source == null) {
                        source = SOURCE_AGENT;
                    }
                    return sanitizeAttribution(job, job.getWorkingDirectory(), agentMessage);
                }
            } catch (IOException e) {
                job.warn("Failed to read commit.txt: " + e.getMessage());
            }
        }

        job.warn("No commit.txt found or it was empty — generating a commit message from the"
                + " files the job changed");
        source = SOURCE_PROMPT_FALLBACK;
        return redactFallback(job, job.getWorkingDirectory(),
                AuthorAttribution.stripLines(buildFallbackMessage(job)));
    }

    /**
     * Returns a harness-generated fallback message with any private Claude
     * session link, and any private reference the repository at
     * {@code repoRoot} must not carry, redacted.
     *
     * <p>Unlike {@link #rejectPrivateLink}, which fails the job over the agent's
     * own {@code commit.txt}, the fallback is the harness's own text: a stray
     * link in it (a session id embedded in a change-named subject, or a
     * dependent repository named after a private product, say) is redacted
     * rather than made fatal, so the harness can still commit the work while
     * never publishing it. A clean message is returned unchanged.</p>
     *
     * @param job      the orchestrator, used for logging
     * @param repoRoot the repository the message is committed to
     * @param message  the harness fallback message
     * @return the message with private content redacted; never {@code null}
     */
    private String redactFallback(CodingAgentJob job, String repoRoot, String message) {
        String result = message;
        if (PrivateLinkDetector.containsPrivateLink(result)) {
            job.warn("Redacted a private Claude session link from the harness fallback commit message");
            result = PrivateLinkDetector.redact(result);
        }
        if (!privateReferencesFor(repoRoot, result).isEmpty()) {
            job.warn("Redacted a private repository or product reference from the harness"
                    + " fallback commit message");
            result = privateReferences.redact(result);
        }
        return result;
    }

    /**
     * Returns the private references {@code message} carries that the
     * repository at {@code repoRoot} must not: none when that repository is
     * itself private (its {@code origin} remote names a private repository).
     *
     * @param repoRoot the repository the message is committed to
     * @param message  the message
     * @return the matched reference kinds; empty when clean
     */
    private List<String> privateReferencesFor(String repoRoot, String message) {
        if (!privateReferences.isConfigured()) {
            return new ArrayList<>();
        }
        return privateReferences.scanFor(originUrl(repoRoot), message);
    }

    /**
     * Returns the URL of the {@code origin} remote of the repository at
     * {@code repoRoot}.
     *
     * @param repoRoot the repository root
     * @return the origin URL, or {@code null} when there is none or git fails
     */
    private static String originUrl(String repoRoot) {
        GitOperations git = new GitOperations(repoRoot, null);
        try {
            return git.hasOriginRemote() ? git.executeWithOutput("remote", "get-url", "origin").trim() : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Returns {@code message} with agent-added author attribution removed.
     *
     * <p>Removal succeeds only when the attribution sits in the message's
     * trailing block on lines of its own, which is the shape agents produce
     * and the only shape that can be deleted without editing the agent's
     * description of its work. Attribution welded into that description —
     * inline in a line of prose, or above further body content — is refused:
     * the harness has no way to rewrite it faithfully, and committing it is
     * not an option, so the job fails with the offending lines named.</p>
     *
     * @param job      the orchestrator, used for logging and to name the failure
     * @param repoRoot the repository the message is committed to
     * @param message  the trimmed {@code commit.txt} content
     * @throws IllegalStateException if the attribution is not safely removable,
     *         or the message carries private content
     * @return the message with attribution removed; never {@code null}
     */
    private String sanitizeAttribution(CodingAgentJob job, String repoRoot, String message) {
        rejectPrivateLink(job, message);
        rejectPrivateReference(job, repoRoot, message);
        String sanitized = AuthorAttribution.sanitize(message);
        if (sanitized == null) {
            throw new IllegalStateException(
                    "Job failed: commit.txt contains author attribution that cannot be"
                            + " safely removed: "
                            + String.join(" / ", AuthorAttribution.attributionLines(message))
                            + ". Commit messages must not attribute authorship to the agent"
                            + " or credit the tool that produced them.");
        }
        if (!sanitized.equals(message)) {
            job.warn("Removed author attribution from commit.txt: "
                    + String.join(" / ", AuthorAttribution.attributionLines(message)));
        }
        return sanitized;
    }

    /**
     * Refuses an agent-authored commit message that carries a private Claude
     * session link or id.
     *
     * <p>A commit message is public the moment it is pushed, and it cannot be
     * retracted from forks and notification e-mails, so a session link here is
     * never committed: the incident is recorded (with the link redacted) and the
     * job fails with the owner's block message, the same way un-removable author
     * attribution does. It checks only the hard link/id patterns
     * ({@link PrivateLinkDetector#scanLinks}); ordinary attribution trailers are
     * left to {@link AuthorAttribution}, which removes them. This runs only on
     * the agent's own {@code commit.txt}; the harness fallbacks carry no agent
     * text.</p>
     *
     * @param job     the orchestrator, used for logging and to name the failure
     * @param message the trimmed {@code commit.txt} content
     * @throws IllegalStateException if the message carries a private link
     */
    private static void rejectPrivateLink(CodingAgentJob job, String message) {
        List<String> matched = PrivateLinkDetector.scanLinks(message);
        if (matched.isEmpty()) {
            return;
        }
        new PrivateLinkIncident("harness_commit_message", "commit.txt", matched).record();
        job.warn("Refusing commit.txt: it carries a private Claude session link ("
                + String.join(",", matched) + "); the link was redacted");
        throw new IllegalStateException(PrivateLinkDetector.blockMessage());
    }

    /**
     * Refuses an agent-authored commit message that names a private product or
     * links a private repository, when the repository it is committed to is
     * not itself private. The incident is recorded and the job fails with the
     * block message, as for a private session link.
     *
     * @param job      the orchestrator, used for logging and to name the failure
     * @param repoRoot the repository the message is committed to
     * @param message  the trimmed {@code commit.txt} content
     * @throws IllegalStateException if the message carries a private reference
     */
    private void rejectPrivateReference(CodingAgentJob job, String repoRoot, String message) {
        List<String> matched = privateReferencesFor(repoRoot, message);
        if (matched.isEmpty()) {
            return;
        }
        new PrivateLinkIncident("harness_commit_message", "commit.txt", matched).record();
        job.warn("Refusing commit.txt: it references a private repository or product ("
                + String.join(",", matched) + ")");
        throw new IllegalStateException(PrivateReferenceDetector.blockMessage());
    }

    /**
     * Builds a deterministic fallback commit message for a job whose
     * {@code commit.txt} was missing, empty, or unreadable. The subject is
     * {@link #buildChangeSubject(CodingAgentJob)}
     * — the files the job actually changed, never the task prompt — so the
     * commit (and any pull request that takes its title from this subject)
     * describes what was done. The body records that the harness generated the
     * message plus the session id and exit code for later forensic review; it
     * never echoes the prompt.
     *
     * @param job the orchestrator whose changed files and exit fields are read
     * @return the formatted message; never {@code null}
     */
    String buildFallbackMessage(CodingAgentJob job) {
        StringBuilder msg = new StringBuilder();
        msg.append(buildChangeSubject(job));
        msg.append("\n\nThe harness generated this message because the agent did not provide a"
                + " usable commit.txt.");

        if (job.getSessionId() != null) {
            msg.append("\nSession: ").append(job.getSessionId());
        }

        msg.append("\nExit code: ").append(job.getExitCode());

        return msg.toString();
    }

    /**
     * Builds the last-resort commit message for a dependent repository whose
     * {@code commit.txt} the agent never wrote. Names the repository so the
     * message cannot be mistaken for the primary repository's, and so a reader
     * of the dependent repository's history can tell it was generated rather
     * than authored.
     *
     * @param repoRoot the dependent repository's root path
     * @return the formatted message; never {@code null}
     */
    String buildDependentFallbackMessage(String repoRoot) {
        String name = finalSegment(repoRoot);
        return "Changes in dependent repository " + name
                + "\n\nThis message was generated by the harness because no commit.txt was"
                + " written at the root of this dependent repository."
                + " It describes a change the primary repository's work required.";
    }

    /**
     * Builds the commit message {@link EnforcementRunner} writes to
     * {@code commit.txt} when {@link CommitMessageRule} exhausts its retries
     * without the agent producing one, so the job can still commit. The message
     * is a single change-named subject — never the task prompt, which describes
     * what was asked for rather than what was done, and which produced
     * pull-request titles like the agent's own instructions.
     *
     * <p>This runs at the end of {@link CodingAgentJob}'s work, <em>before</em>
     * {@link GitCommitHandler} resets whatever the agent staged and re-stages
     * through the guardrails, so the index at this point holds the agent's own
     * arbitrary, unfiltered staging rather than the committable set. The subject
     * is therefore read from the working tree's {@code git status} — the full
     * change set — rather than that staged index, so it is not skewed by a
     * partially-staged or soon-to-be-reset index. The commit-time subject
     * ({@link #buildChangeSubject}) reads the index, because by then it is the
     * guardrail-approved committable set.</p>
     *
     * @param job the orchestrator whose changed files and task id are read
     * @return the message to write; never {@code null}
     */
    String buildExhaustionFallback(CodingAgentJob job) {
        return subjectOrJobName(job,
                withoutExcludedPaths(GitOperations.getChangedFiles(job.getWorkingDirectory())));
    }

    /**
     * Builds a commit subject from the files the job is committing. This is the
     * commit boundary, so the subject is read from the files in the index, which
     * {@link GitCommitHandler} has filled with only what the staging guardrails
     * approved — a protected, oversized or otherwise skipped file the job also
     * touched is never named. When nothing committable is staged the subject
     * falls back to the working tree's {@code git status}. Harness scratch paths
     * are dropped from either list.
     *
     * <p>The pre-staging path ({@link #buildExhaustionFallback}) deliberately
     * does <em>not</em> go through here: before staging the index is the agent's
     * own unfiltered staging, which this method would trust.</p>
     *
     * <p>Names up to two changed files ({@code "Update Foo and FooTest"}), or the
     * first file and a count of the rest when there are more
     * ({@code "Update Foo and 3 other files"}), keeping the subject within git's
     * conventional 72-column limit. When no changed files can be determined — a
     * clean tree, or a {@code git status} that could not be run — the subject
     * names the job instead ({@code "Job {taskId} commit"}) and never the prompt.
     *
     * @param job the orchestrator whose working tree and task id are read
     * @return the subject line; never {@code null}
     */
    String buildChangeSubject(CodingAgentJob job) {
        List<String> changed = withoutExcludedPaths(job.asGitOperations().stagedPaths());
        if (changed.isEmpty()) {
            changed = withoutExcludedPaths(GitOperations.getChangedFiles(job.getWorkingDirectory()));
        }
        return subjectOrJobName(job, changed);
    }

    /**
     * Returns the {@code "Update ..."} subject for {@code changed}, or the
     * neutral {@code "Job {taskId} commit"} when the list names no files — the
     * one place both subject paths turn a (possibly empty) change list into a
     * subject, so neither can accidentally fall back to the prompt.
     *
     * @param job     the orchestrator whose task id names the neutral fallback
     * @param changed the scratch-filtered changed paths
     * @return the subject line; never {@code null}
     */
    private static String subjectOrJobName(CodingAgentJob job, List<String> changed) {
        String subject = summarizeChangedFiles(changed);
        return subject != null ? subject : "Job " + job.getTaskId() + " commit";
    }

    /**
     * Returns {@code paths} without the harness scratch paths
     * {@link GitOperations#isExcludedPath(String)} names, in their original order.
     *
     * @param paths the paths to filter, or {@code null} when git could not list them
     * @return the remaining paths; empty, never {@code null}, when none remain
     */
    private static List<String> withoutExcludedPaths(Collection<String> paths) {
        List<String> kept = new ArrayList<>();
        if (paths != null) {
            for (String path : paths) {
                if (!GitOperations.isExcludedPath(path)) {
                    kept.add(path);
                }
            }
        }
        return kept;
    }

    /**
     * Summarizes the changed file paths into a commit subject, or returns
     * {@code null} when the list names no files. Base names are deduplicated in
     * order for display (so {@code .../Foo.java} and {@code .../Foo.java} read
     * once) and stripped of directory and extension, so the subject reads as
     * class or file names rather than full repository paths. The
     * {@code "N other files"} tally counts distinct changed paths rather than
     * base names, so paths that share a base name ({@code a/Foo.java} and
     * {@code b/Foo.java}) are counted as two files, not one.
     *
     * @param changedPaths the repository-relative changed paths, or {@code null}
     * @return the {@code "Update ..."} subject, or {@code null} when empty
     */
    static String summarizeChangedFiles(List<String> changedPaths) {
        List<String> names = new ArrayList<>();
        Set<String> paths = new LinkedHashSet<>();
        if (changedPaths != null) {
            for (String path : changedPaths) {
                String base = baseName(path);
                if (!base.isEmpty()) {
                    paths.add(path);
                    if (!names.contains(base)) {
                        names.add(base);
                    }
                }
            }
        }
        if (names.isEmpty()) {
            return null;
        }

        int fileCount = paths.size();
        String summary;
        if (fileCount == 1) {
            summary = "Update " + names.get(0);
        } else if (fileCount == 2 && names.size() == 2) {
            summary = "Update " + names.get(0) + " and " + names.get(1);
            if (summary.length() > SUBJECT_LIMIT) {
                summary = "Update " + names.get(0) + " and 1 other file";
            }
        } else {
            int others = fileCount - 1;
            summary = "Update " + names.get(0) + " and " + others
                    + (others == 1 ? " other file" : " other files");
        }
        return summary.length() <= SUBJECT_LIMIT
                ? summary
                : summary.substring(0, SUBJECT_LIMIT - 3) + "...";
    }

    /**
     * Returns the base name of {@code path} — its final segment with any file
     * extension removed — so {@code .../jobs/IndexSequence.java} becomes
     * {@code IndexSequence}. Control characters, which {@code git status -z}
     * reports verbatim in file names, are replaced by spaces so a crafted name
     * cannot inject extra lines (a body or trailers) into the commit message
     * or the pull request title derived from it.
     *
     * @param path a repository-relative file path
     * @return the extension-free final segment, trimmed, free of control characters
     */
    private static String baseName(String path) {
        String name = finalSegment(path).replaceAll("\\p{Cntrl}", " ");
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name.trim();
    }

    /**
     * Returns the final path segment of {@code path} — the text after its last
     * {@code /} or {@code \} separator — or the whole string when it names no
     * directory. Keeps any file extension; {@link #baseName(String)} strips that.
     *
     * @param path a file or directory path
     * @return the final segment, never {@code null}
     */
    private static String finalSegment(String path) {
        int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        if (slash >= 0 && slash < path.length() - 1) {
            return path.substring(slash + 1);
        }
        return path;
    }

    /**
     * Returns whether the agent wrote a commit message to {@code commit.txt}.
     * That file is its declaration that it produced changes worth describing,
     * which is what lets {@link JobWorkOutcome#describeUnpublishedWork()} tell a job that
     * deliberately changed nothing from one whose changes went missing.
     *
     * <p>A file that exists but cannot be read counts as authored. The
     * alternative reads an unreadable message as an absent one, and since
     * {@code commit.txt} is excluded from the working-tree query as a harness
     * artifact, nothing else would notice it either.</p>
     *
     * @param job the orchestrator whose working directory holds {@code commit.txt}
     * @return {@code true} when {@code commit.txt} holds a message, or exists
     *         and could not be read
     */
    boolean isAuthored(CodingAgentJob job) {
        String message = captureCommitTxt(job);
        if (message != null) return !message.trim().isEmpty();
        Path commitFile = job.resolveWorkingPath("commit.txt");
        return commitFile != null && Files.exists(commitFile);
    }

    /**
     * Captures the current {@code commit.txt} content so a correction session
     * that leaves the file untouched does not lose the primary session's
     * message. {@link CodingAgentJob#executeSingleRun()} deletes a stale
     * {@code commit.txt} at startup, so a correction session would otherwise
     * discard the primary message.
     *
     * @param job the orchestrator whose working directory holds {@code commit.txt}
     * @return the saved commit message, or {@code null} when none was present or it could not be read
     */
    static String captureCommitTxt(CodingAgentJob job) {
        Path commitFile = job.resolveWorkingPath("commit.txt");
        if (commitFile != null && Files.exists(commitFile)) {
            try {
                return Files.readString(commitFile, StandardCharsets.UTF_8);
            } catch (IOException e) {
                job.warn("Could not read commit.txt: " + e.getMessage());
            }
        }
        return null;
    }

    /**
     * Deletes a {@code commit.txt} left from an earlier session, so the message a
     * session leaves is one it wrote itself. Callers that must keep an earlier
     * message capture it first with {@link #captureCommitTxt(CodingAgentJob)}.
     *
     * @param job the orchestrator whose working directory holds {@code commit.txt}
     */
    static void deleteStaleCommitTxt(CodingAgentJob job) {
        Path commitFile = job.resolveWorkingPath("commit.txt");
        if (commitFile == null || !Files.exists(commitFile)) return;
        try {
            Files.delete(commitFile);
            job.log("Removed stale commit.txt");
        } catch (IOException e) {
            job.warn("Failed to remove stale commit.txt: " + e.getMessage());
        }
    }

    /**
     * Restores a captured {@code commit.txt} unconditionally, overwriting whatever a session wrote
     * in between. Used when a session must never own the commit message — the object-oriented
     * design review fixes code and records a verdict, but the message describes the job's work, not
     * the review. When nothing was captured (the session ran with no pending message), any message
     * the session wrote is deleted so it cannot become the commit message by default.
     *
     * @param job          the orchestrator whose working directory holds {@code commit.txt}
     * @param savedMessage the message captured by {@link #captureCommitTxt(CodingAgentJob)}, or
     *                     {@code null} to delete whatever the session left
     */
    static void restoreCommitTxt(CodingAgentJob job, String savedMessage) {
        Path commitFile = job.resolveWorkingPath("commit.txt");
        if (commitFile == null) {
            return;
        }
        try {
            if (savedMessage != null) {
                Files.writeString(commitFile, savedMessage, StandardCharsets.UTF_8);
            } else {
                Files.deleteIfExists(commitFile);
            }
        } catch (IOException e) {
            job.warn("Could not restore commit.txt: " + e.getMessage());
        }
    }

    /**
     * Restores a captured {@code commit.txt} only when the correction session
     * did not write its own. A correction that wrote a fresh {@code commit.txt}
     * describes the actual changes it made and must win; restoring the captured
     * message in that case would resurrect a stale primary message.
     *
     * @param job          the orchestrator whose working directory holds {@code commit.txt}
     * @param savedMessage the message captured by {@link #captureCommitTxt(CodingAgentJob)}; {@code null} restores nothing
     */
    static void restoreCommitTxtIfUnwritten(CodingAgentJob job, String savedMessage) {
        if (savedMessage == null) {
            return;
        }
        Path commitFile = job.resolveWorkingPath("commit.txt");
        if (commitFile == null || Files.exists(commitFile)) {
            return;
        }
        try {
            Files.writeString(commitFile, savedMessage, StandardCharsets.UTF_8);
            job.log("Restored primary commit message from commit.txt");
        } catch (IOException e) {
            job.warn("Could not restore commit.txt: " + e.getMessage());
        }
    }
}
