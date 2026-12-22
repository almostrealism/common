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

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.stream.Collectors;

/**
 * Enforcement rule that runs a single object-oriented design review session over the production
 * Java classes a branch changed and a cheap, deterministic {@link ObjectOrientedRiskGate} judges
 * worth reviewing.
 *
 * <p>Agents reliably write procedural code in an object-oriented codebase: classes that are not the
 * thing their name says they are, methods that accept a collaborator the receiver already owns,
 * objects built only to read one of their fields, static helpers beside the type whose state they
 * read. A general review pass sees the whole diff at once and, by design ({@link ReviewPromptBuilder}),
 * defers design problems rather than fixing them, so these survive to the pull request. This rule
 * gives the classes that show those shapes a session whose only question is their design. Its
 * mandate is to fix what it finds in the code the branch wrote, and to file a follow-up task for a
 * violation whose fix would reach into surrounding code, so the review stays proportionate to the
 * change it reviews.</p>
 *
 * <h3>What gets reviewed</h3>
 * <p>On its first evaluation in a job, the rule takes the branch's changed production classes (as
 * {@link CodingAgentJob#extractChangedFilePaths()} reports them) and keeps only those that are both
 * <em>unsettled</em> and <em>flagged</em>. That selection is a snapshot, frozen for the rest of the
 * job: a class the review session creates or edits is never gated again in the same job, so the
 * review cannot keep re-reviewing its own output.</p>
 * <ul>
 *   <li><b>Unsettled</b> — the class's current content, identified by its git blob id, does not
 *       already carry a {@code CLEAN} or {@code FIXED} verdict in the branch's
 *       {@link ObjectOrientedReviewLedger}. Because the blob id changes with any edit, a class is
 *       reviewed again exactly when its content changed since it was last judged, and a class an
 *       earlier job already cleared is skipped — the repetition that made the old per-class review
 *       expensive.</li>
 *   <li><b>Flagged</b> — {@link ObjectOrientedRiskGate} saw at least one design signal in the
 *       class's name or the lines the branch added. A class the gate does not flag is left alone,
 *       so a session is spent only where a reviewer plausibly has something to fix.</li>
 * </ul>
 *
 * <p>All flagged classes are reviewed together in one session, up to {@link #MAX_CLASSES}, rather
 * than one session per class. The session records a verdict line per class in {@link #VERDICT_PATH}
 * (a {@linkplain #getProgressPaths() progress path}, scratch space never committed), and the rule
 * writes each settled verdict into the ledger — keyed by both the reviewed content and the content
 * the session left behind — so later jobs skip the unchanged class. With the selection frozen, one
 * session covers the job in the common case; a class that received no verdict is offered again, but
 * the set never grows, and {@link #MAX_SESSIONS_PER_JOB} is a hard ceiling on how many sessions a
 * single job dispatches so a session whose verdict cannot be recorded cannot be reviewed without
 * bound. The commit
 * message describes the job's work, not the review: the primary session's {@code commit.txt} is
 * captured before the review session and restored after it, whatever the review wrote.</p>
 *
 * <h3>Visibility</h3>
 * <p>Each session announces the classes it covers as a job status notice, and after each session
 * the rule reports the cumulative wall-clock time and USD cost of the review so far (marked as a
 * lower bound when a session's cost was lost). When a session's added lines exceed
 * {@link #MAX_GROWTH_RATIO} times the added lines of the classes it reviewed, the rule posts a
 * warning: a signal that the review outgrew the change, not a hard stop.</p>
 *
 * <p>Active by default when review is enabled ({@link CodingAgentJob#isReviewEnabled()}); a job may
 * switch it off ({@link CodingAgentJob#isObjectOrientedReviewEnabled()}). It runs after the
 * content-protection rules and before the staging and commit-message checks, so its session cannot
 * exhaust the job's enforcement budget before those rules run.</p>
 *
 * <p>The class selection, ledger, verdict-file handling and metering it shares with the other
 * changed-class reviews live in {@link ChangedClassReviewRule}.</p>
 *
 * @see ObjectOrientedRiskGate
 * @see ObjectOrientedReviewLedger
 * @see ChangedClassReviewRule
 * @see ReviewRule
 * @see EnforcementRunner
 */
class ObjectOrientedDesignRule extends ChangedClassReviewRule {

    /** Repository-relative file each review session appends its verdict to; scratch space, never committed. */
    static final String VERDICT_PATH = ".flowtree/oop-review.md";

    /** Maximum number of classes reviewed per job, bounding the cost of the review session. */
    static final int MAX_CLASSES = 12;

    /**
     * Hard cap on the number of review sessions this rule dispatches in a single job, independent of
     * how many classes remain unsettled. It is a backstop against a session that reports its verdict
     * in a form the rule cannot record (so the class never leaves {@link #unreviewed}): without it the
     * rule re-enters every outer enforcement pass until the job-wide attempt ceiling stops it, which is
     * how one job once ran two dozen identical clean reviews of the same classes. With a reliable
     * verdict record one session settles the whole job; the second is slack for a session that genuinely
     * settled only part of its set. When the cap is reached with classes still unsettled the rule stops
     * and logs it, leaving the remainder for a later job (or a human) rather than spinning.
     */
    static final int MAX_SESSIONS_PER_JOB = 2;

    /**
     * How many times the reviewed classes' own added lines a review session may add before the rule
     * warns that the review has outgrown the change it was reviewing.
     */
    static final int MAX_GROWTH_RATIO = 3;

    /** The deterministic pre-filter that decides which changed classes are worth a session. */
    private final ObjectOrientedRiskGate gate = new ObjectOrientedRiskGate();

    /** Classes given a review session this job, by repository-relative path. */
    private final Set<String> reviewed = new LinkedHashSet<>();

    /** Review sessions dispatched this job, capped at {@link #MAX_SESSIONS_PER_JOB}. */
    private int sessionsRun;

    /** The classes named in the review prompt most recently built, whose session has not yet completed. */
    private List<Candidate> pending;

    /** The primary session's commit message, captured before a review session so the review cannot replace it. */
    private String savedCommitMessage;

    /** The selection computed on the rule's first evaluation this job; never recomputed. */
    private List<Candidate> selection;

    /** The working tree's changed-line count when the current review session's prompt was built. */
    private int sessionStartLines;

    @Override
    public String getName() { return "object-oriented-design"; }

    @Override
    protected String reviewTitle() { return "Object-oriented design review"; }

    @Override
    protected String verdictPath() { return VERDICT_PATH; }

    @Override
    protected String ledgerSuffix() { return ".tsv"; }

    /**
     * Allows as many sessions per enforcement pass as the runner's per-pass ceiling, so that the
     * rule continues in a later pass, rather than being retired, when more classes remain.
     *
     * @return {@link CodingAgentJob#DEFAULT_MAX_RULE_ENTRIES}
     */
    @Override
    public int getMaxRetries() { return CodingAgentJob.DEFAULT_MAX_RULE_ENTRIES; }

    @Override
    public Set<String> getProgressPaths() { return Set.of(VERDICT_PATH); }

    /**
     * Returns {@code true} while a flagged, unsettled production class remains unreviewed this job,
     * fewer than {@link #MAX_CLASSES} classes have been reviewed, and the per-job session cap
     * {@link #MAX_SESSIONS_PER_JOB} has not been reached. The session cap is what bounds the rule when
     * a session reports a verdict the rule cannot record: without it the rule would re-enter every
     * outer enforcement pass until the job-wide attempt ceiling stopped it.
     *
     * @param job the job whose working tree is inspected
     * @return whether another review session is due
     */
    @Override
    public boolean isViolated(CodingAgentJob job) {
        if (job.getWorkingDirectory() == null) return false;
        return sessionsRun < MAX_SESSIONS_PER_JOB
                && reviewed.size() < MAX_CLASSES
                && !unreviewed(job).isEmpty();
    }

    /**
     * Captures the primary commit message, clears any stale verdict scratch left on the working
     * tree before this session writes its own, announces the classes the session covers, records the
     * session's starting time, cost and changed-line count, and returns a review prompt covering
     * every flagged class not yet reviewed, up to {@link #MAX_CLASSES}.
     *
     * <p>Clearing the verdict files here, before dispatch, is what guarantees the session is settled
     * only by the lines it writes: {@link #VERDICT_PATH} is git-ignored scratch that survives
     * {@code git clean -fd}, so a verdict left by an earlier job whose session was killed before it
     * reached {@link #onCorrectionAttempted(CodingAgentJob)} would otherwise still be on the tree and
     * read back as if this session had written it.</p>
     *
     * @param job the job whose working tree is inspected
     * @return the review prompt for the pending classes
     */
    @Override
    public String buildCorrectionPrompt(CodingAgentJob job) {
        savedCommitMessage = CommitMessageBuilder.captureCommitTxt(job);
        List<Candidate> remaining = unreviewed(job);
        int room = Math.max(0, MAX_CLASSES - reviewed.size());
        pending = remaining.subList(0, Math.min(room, remaining.size()));
        discardFiles(job, verdictFiles(pending));
        StringJoiner classes = new StringJoiner(", ");
        for (Candidate candidate : pending) {
            job.log("Object-oriented design review selected " + candidate.path()
                    + "; signals=" + candidate.signalNames());
            classes.add(candidate.simpleName());
        }
        job.harnessStatus().notice("Object-oriented design review session covering "
                + pending.size() + " class(es): " + classes);
        beginSession(job);
        sessionStartLines = changedLineCount(job);
        return buildReviewPrompt(pending, baseBranch(job));
    }

    /**
     * After a review session, restores the primary commit message the review may have overwritten,
     * records each pending class that received a verdict (as reviewed, and in the ledger keyed by
     * both the content it was reviewed at and the content the session left), and reports the
     * review's cumulative time and cost and whether the session outgrew the change. The selection
     * is deliberately kept: it is the snapshot taken on first evaluation, so nothing the session
     * created or edited becomes a new candidate.
     *
     * <p>The verdict files, cleared before the session in {@link #buildCorrectionPrompt(CodingAgentJob)},
     * carry only this session's lines; they are deleted again once read so the git-ignored scratch does
     * not outlive the session on the working tree. A class this session edited but wrote no verdict for
     * is therefore left unsettled rather than settled by a verdict some earlier session wrote.</p>
     *
     * @param job the job after the review session
     */
    @Override
    public void onCorrectionAttempted(CodingAgentJob job) {
        CommitMessageBuilder.restoreCommitTxt(job, savedCommitMessage);
        savedCommitMessage = null;
        if (pending == null) return;

        sessionsRun++;
        Set<String> files = verdictFiles(pending);
        recordVerdicts(job, pending, readLines(job, files));
        discardFiles(job, files);
        reportSession(job, pending);
        pending = null;
        if (sessionsRun >= MAX_SESSIONS_PER_JOB && !unreviewed(job).isEmpty()) {
            String message = "Object-oriented design review reached its per-job cap of "
                    + MAX_SESSIONS_PER_JOB + " session(s) with " + unreviewed(job).size()
                    + " class(es) still unsettled; leaving the rest for a later job";
            job.warn(message);
            job.harnessStatus().unusual(message);
        }
    }

    /**
     * Settles each pending class a verdict line identifies, recording it in {@link #reviewed} and the
     * ledger (keyed by both the content it was reviewed at and the content the session left behind).
     *
     * <p>A line that names a class by its full repository-relative path settles that class, which is
     * unambiguous because paths are unique. A line that uses a looser form — a bare simple name, a
     * {@code .java} file name, a path suffix, or a fully-qualified name — settles a class only when it
     * identifies exactly one pending candidate ({@link #resolve(Collection, String)}), so a verdict
     * for one {@code Window} never silently settles another {@code Window} in a different package
     * that the session did not review. A looser identifier that matches more than one pending candidate settles none of them,
     * leaving each to be offered again rather than recorded as reviewed without having been.</p>
     *
     * @param job          the job after the review session
     * @param pending      the classes the session was asked to review
     * @param verdictLines the trimmed verdict lines the session wrote
     */
    private void recordVerdicts(CodingAgentJob job, List<Candidate> pending, List<String> verdictLines) {
        for (String line : verdictLines) {
            String stripped = stripDecoration(line);
            int colon = stripped.indexOf(':');
            if (colon < 0) continue;
            String word = leadingWord(stripped.substring(colon + 1));
            if (!ObjectOrientedReviewLedger.REVIEW_VERDICTS.contains(word)) continue;
            Candidate target = resolve(pending, stripDecoration(stripped.substring(0, colon)));
            if (target == null) continue;
            reviewed.add(target.path());
            settle(job, target, word);
        }
    }

    /**
     * Accumulates the session that just ended into the review's running time and cost, posts the
     * cumulative figure as a job status notice, and warns when the lines the session added exceed
     * {@link #MAX_GROWTH_RATIO} times the added lines of the classes it reviewed.
     *
     * @param job             the job after the review session
     * @param reviewedClasses the classes the session covered
     */
    private void reportSession(CodingAgentJob job, List<Candidate> reviewedClasses) {
        job.harnessStatus().notice("Object-oriented design review so far: " + reviewed.size()
                + " class(es) reviewed, " + endSession(job));

        int primaryLines = reviewedClasses.stream().mapToInt(Candidate::addedLineCount).sum();
        int sessionLines = Math.max(0, changedLineCount(job) - sessionStartLines);
        if (sessionLines > MAX_GROWTH_RATIO * Math.max(1, primaryLines)) {
            String warning = "Object-oriented design review added " + sessionLines
                    + " lines while reviewing " + reviewedClasses.size() + " class(es) with "
                    + primaryLines + " added lines; the review outgrew the change it reviewed";
            job.warn(warning);
            job.harnessStatus().unusual(warning);
        }
    }

    /**
     * Returns the flagged, unsettled classes not yet reviewed this job.
     *
     * @param job the job whose working tree is inspected
     * @return candidates in review order
     */
    private List<Candidate> unreviewed(CodingAgentJob job) {
        return selection(job).stream()
                .filter(candidate -> !reviewed.contains(candidate.path()))
                .collect(Collectors.toList());
    }

    /**
     * Returns the changed production classes that are both unsettled in the ledger and flagged by the
     * risk gate, computed on the rule's first evaluation and frozen for the rest of the job. Freezing
     * is what keeps a review session's own edits from being gated and reviewed in turn.
     *
     * @param job the job whose working tree is inspected
     * @return the flagged, unsettled candidates in review order
     */
    private List<Candidate> selection(CodingAgentJob job) {
        if (selection != null) return selection;
        String base = baseBranch(job);
        selection = new ArrayList<>();
        for (String path : getChangedClasses(job)) {
            Candidate candidate = inspect(job, path, base);
            if (candidate == null) continue;
            if (ledger(job).isReviewed(candidate.path(), candidate.blobId())) continue;
            if (candidate.signals.isEmpty()) continue;
            selection.add(candidate);
        }
        return selection;
    }

    /**
     * Inspects one changed class: computes its git blob id, asks {@link ObjectOrientedRiskGate}
     * which design signals its name and added lines fire, and returns the result. Package-private
     * and non-{@code static} so a test can supply canned inspections without a git working tree.
     *
     * @param job  the job whose working tree holds the class
     * @param path the repository-relative path of the class
     * @param base the base branch the job's changes are measured against
     * @return the candidate, or {@code null} when the blob id cannot be computed
     */
    Candidate inspect(CodingAgentJob job, String path, String base) {
        String blobId = blobId(job, path);
        if (blobId == null) return null;
        boolean newClass = !existsAtBase(job, path, base);
        List<String> addedLines = addedLines(diff(job, path, base));
        String content = readContent(job, path);
        EnumSet<ObjectOrientedRiskGate.Signal> signals =
                gate.evaluate(ChangedClass.simpleName(path), newClass, addedLines, content);
        return new Candidate(path, blobId, signals, addedLines.size());
    }

    /**
     * Returns the classes already given a review session this job.
     *
     * @return repository-relative paths, in review order
     */
    Set<String> getReviewed() { return Collections.unmodifiableSet(reviewed); }

    /**
     * Builds the prompt of the review session covering every pending class.
     *
     * @param candidates the classes to review, with the signals that flagged each
     * @param base       the base branch the job's changes are measured against
     * @return the prompt
     */
    String buildReviewPrompt(List<Candidate> candidates, String base) {
        StringBuilder sb = new StringBuilder();
        sb.append("OBJECT-ORIENTED DESIGN REVIEW\n\n");
        sb.append("This session reviews the design of the classes listed below, which this branch ");
        sb.append("changed and a risk check flagged. It exists because agents in this project keep ");
        sb.append("writing procedural code in an object-oriented codebase, and the owner has rejected ");
        sb.append("that work in review again and again. Your first instinct for a design is reliably ");
        sb.append("procedural; treat the existing shape of each class as suspect, not as a given.\n\n");
        sb.append("CLASSES TO REVIEW (each with the design signals that flagged it):\n");
        for (Candidate candidate : candidates) {
            sb.append("  ").append(candidate.path()).append("  [").append(candidate.signalDescriptions()).append("]\n");
        }
        sb.append("\nReview each class in turn. For each one:\n\n");
        sb.append("STEP 1 - Read. Read the whole class, every supertype and interface it extends or ");
        sb.append("implements, and every caller of its public and protected members (Grep for them). ");
        sb.append("Run `git diff origin/").append(base).append(" -- <class>` to see what this branch did to it. ");
        sb.append("The flagged signals are only a hint about where to look; judge the whole class.\n\n");
        sb.append("STEP 2 - Check every one of these. Each is a violation the owner has rejected:\n\n");
        sb.append("1. IDENTITY. A class IS what its name says. A class named ...Model must extend the ");
        sb.append("framework's Model (or AutoregressiveModel, or whichever model type it names); ...Block ");
        sb.append("must implement Block; ...Cell must implement Cell; ...Config must be a configuration. ");
        sb.append("A class that builds and returns some other type is either that type (extend it) or a ");
        sb.append("factory and named ...Factory. A class that is neither the thing nor its factory is wrong.\n");
        sb.append("2. OWN YOUR COLLABORATORS. A method must not accept, as a parameter, an object the ");
        sb.append("receiver should derive from its own state (for example taking 'any CompiledModel' ");
        sb.append("instead of compiling the model it is). If the argument must correspond to `this`, ");
        sb.append("`this` produces it.\n");
        sb.append("3. NO REACHING INTO OBJECTS. Never read another object's field directly ");
        sb.append("(`new Window(...).generator`, `other.buffer`); never build an object only to pull one ");
        sb.append("field out of it. Ask the object, or make the object be the thing you wanted.\n");
        sb.append("4. SUBCLASS, DON'T WIRE LAMBDAS. When a class configures a framework type by passing ");
        sb.append("lambdas that close over a helper object (often an inner class holding the state those ");
        sb.append("lambdas need), the helper is a subclass of that type in disguise. Extend the type and ");
        sb.append("override its steps; add protected template-method hooks to the supertype if it has none.\n");
        sb.append("5. BEHAVIOUR LIVES ON THE TYPE WHOSE STATE IT READS. A method that reads only another ");
        sb.append("type's state belongs on that type. A static method whose signature never mentions its ");
        sb.append("own class is on the wrong class. Validation of a configuration belongs to the ");
        sb.append("configuration type, not to a static helper on its consumer. Look for an existing type ");
        sb.append("that already models the concept (a Config base class, a Features mixin) before adding one.\n");
        sb.append("6. NO UTILITY, HELPER, CONVERTER OR EXPORTER CLASSES, and no general-purpose private ");
        sb.append("helpers on a subclass that the next consumer could not find.\n");
        sb.append("7. HONOR THE INTERFACE. No instanceof or casts to a particular implementation, no member ");
        sb.append("that only works for one implementation, no members re-exposing the concrete class a ");
        sb.append("constructor merely adapts.\n");
        sb.append("8. HONOR THE SUPERCLASS CONTRACT. A subclass must keep every inherited guarantee; read the ");
        sb.append("supertype's javadoc (for example, a Model is compiled once) and design around it.\n");
        sb.append("9. MEMORY IS OWNED BY AN OBJECT. Off-heap memory (a MemoryData, a PackedCollection, a ");
        sb.append("native buffer) is held in a field of the object that owns it, and that object's destroy() ");
        sb.append("destroys it. Nothing else. Reject every 'release' or 'cleanup' callback: a Runnable, ");
        sb.append("Consumer or method reference such as buffer::destroy that is stored, passed or offered so ");
        sb.append("that someone else frees the memory later (addXRelease(Runnable), adopt(Runnable), ");
        sb.append("onRelease(...)), a java.lang.ref.Cleaner, a PhantomReference or finalize(), and a flag or ");
        sb.append("system property that switches such a release on or off. Each of these is a finalizer that ");
        sb.append("hides an object that should own the memory but does not. The fix is to give the memory an ");
        sb.append("owner (a field plus destroy()) and to make whatever owns that owner destroy it.\n\n");
        sb.append("STEP 3 - Fix what this branch wrote; file a follow-up for the rest.\n");
        sb.append("a. A violation in code this branch added or changed (what `git diff origin/").append(base);
        sb.append("` shows for the listed classes): fix it now. Do not defer it to a memory or a TODO. ");
        sb.append("Update the callers, tests and docs the fix touches. Existing tests may be updated for the ");
        sb.append("new API but never weakened.\n");
        sb.append("b. A violation in surrounding code this branch did not write (a superclass, its other ");
        sb.append("subclasses, callers, sibling classes), or one whose fix would require changing such code: ");
        sb.append("do NOT edit that code in this job. File a follow-up task with tracker_create_task (the ");
        sb.append("project of this job's task, a title, and a description naming the class and the ");
        sb.append("violation) and mention its id in the verdict line.\n");
        sb.append("c. Keep the review proportionate to the change it reviews. If a fix would grow the diff ");
        sb.append("well beyond what this branch already changed in the listed classes, stop and file a ");
        sb.append("follow-up task instead. Do not create new classes or rewrite other classes to fix a ");
        sb.append("listed one.\n");
        sb.append("Compile the affected modules with `mvn install -DskipTests -pl <module> -am` and run the ");
        sb.append("tests that cover the class.\n\n");
        sb.append("STEP 4 - Record. Append one line PER CLASS to the repository-root ").append(VERDICT_PATH);
        sb.append(" (create it if needed; write it at the working-directory root, NOT inside any module ");
        sb.append("directory): `<class>: CLEAN` if nothing needed fixing, or `<class>: FIXED - <what you ");
        sb.append("changed>`. The verdict word is always CLEAN or FIXED; when you filed a follow-up under ");
        sb.append("STEP 3b, add it to that same line after the class's own verdict, e.g. `<class>: CLEAN - ");
        sb.append("follow-up <task id> filed for <surrounding class>`. Then store a memory describing any ");
        sb.append("violation you fixed.\n\n");
        sb.append("Do NOT write or edit commit.txt; the commit message describes the job's work, not this ");
        sb.append("review.\n");
        return sb.toString();
    }

    /**
     * One changed production class considered for review, with the git blob id of its current
     * content and the design signals the gate fired on it.
     */
    static final class Candidate extends ChangedClass {

        /** The design signals the gate fired on the class. */
        private final EnumSet<ObjectOrientedRiskGate.Signal> signals;

        /** How many lines the branch added to the class when it was selected. */
        private final int addedLineCount;

        /**
         * @param path           the repository-relative path
         * @param blobId         the git blob id of the current content
         * @param signals        the signals that flagged the class
         * @param addedLineCount how many lines the branch added to the class
         */
        Candidate(String path, String blobId, EnumSet<ObjectOrientedRiskGate.Signal> signals,
                  int addedLineCount) {
            super(path, blobId);
            this.signals = signals;
            this.addedLineCount = addedLineCount;
        }

        /**
         * Returns how many lines the branch added to the class when it was selected, the measure of
         * the change a review session's own additions are compared against.
         *
         * @return the added-line count
         */
        int addedLineCount() { return addedLineCount; }

        /**
         * Returns the signals that flagged the class.
         *
         * @return the signals that flagged the class
         */
        EnumSet<ObjectOrientedRiskGate.Signal> signals() { return signals; }

        /**
         * Joins the fired signals' enum names for logging.
         *
         * @return the fired signals' enum names, comma-separated, for logging
         */
        String signalNames() {
            StringJoiner joiner = new StringJoiner(", ");
            for (ObjectOrientedRiskGate.Signal signal : signals) joiner.add(signal.name());
            return joiner.toString();
        }

        /**
         * Joins the fired signals' human-readable descriptions for the prompt.
         *
         * @return the fired signals' human-readable descriptions, comma-separated, for the prompt
         */
        String signalDescriptions() {
            StringJoiner joiner = new StringJoiner("; ");
            for (ObjectOrientedRiskGate.Signal signal : signals) joiner.add(signal.description());
            return joiner.toString();
        }
    }
}
