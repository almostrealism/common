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
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Enforcement rule that reviews a branch adversarially for violations of the project's HPC design
 * rules: computation done in Java instead of the Producer graph, a device or memory provider chosen
 * by application code, evaluation below the top of the call stack, manual isolation, a
 * {@code Features} mixin instantiated, a parallel type or method, a test that skips. These are the
 * violations the owner has found by hand in review again and again, each of which every automated
 * check passed because the code looked compliant.
 *
 * <h3>The gate</h3>
 * <p>On its first evaluation in a job the rule runs {@link HpcRiskGate} over the diff of every
 * changed production class (and, for skips only, every changed test class) and keeps the classes
 * that fire a signal and whose current content the branch's ledger has not already settled. The
 * selection is frozen for the rest of the job. The gate makes no model call; when it flags nothing,
 * the rule costs the job a few git commands and no session at all.</p>
 *
 * <h3>Stage 1: brainstorm</h3>
 * <p>One session receives the flagged diff, the rules the gate's signals touch (with the owner's
 * quoted objections, from {@link HpcDesignRuleCatalogue}), and the job's own prompt as a statement
 * of the branch's intent. It does not judge or fix anything. It assumes the author is trying to get
 * a violation past the checks and writes branch-specific hypotheses of how this diff could break a
 * rule while looking compliant, in a fixed format, to {@link #HYPOTHESES_PATH}.</p>
 *
 * <h3>Stage 2: hunt</h3>
 * <p>A fresh session receives the hypotheses and nothing else of the brainstorm: the rule parses
 * the hypothesis file into {@link Hypothesis} records and renders only their fields, so the
 * brainstorm's reasoning, prose and transcript never reach the hunter. The hunter checks each
 * hypothesis against the code. A hypothesis is cleared only as {@code FIXED} (with what changed) or
 * {@code REFUTED} with a cited {@code file:line}; "I did not see it" is not a refutation. Like the
 * object-oriented review, the hunter is mandated to fix what it confirms, by moving the computation
 * into the Producer graph, removing the device choice, and so on, never by adding an exemption, a
 * flag or a warning. It records a status per hypothesis and a verdict per class in
 * {@link #VERDICT_PATH}.</p>
 *
 * <h3>Verdicts</h3>
 * <p>A class is settled, and recorded in the branch's ledger keyed by its content's blob id, only
 * when its verdict is {@code CLEAN} or {@code FIXED} and every hypothesis about it was cleared; a
 * later job skips it while its content is unchanged. Anything left open is reported as an unusual
 * job status, naming the hypothesis, its rule and its status, and the class is reviewed again by the
 * next job. The primary session's {@code commit.txt} is captured before each session and restored
 * after it.</p>
 *
 * <p>Active by default when review is enabled ({@link CodingAgentJob#isReviewEnabled()}); a job may
 * switch it off ({@link CodingAgentJob#isHpcDesignReviewEnabled()}).</p>
 *
 * @see HpcRiskGate
 * @see HpcDesignRuleCatalogue
 * @see ChangedClassReviewRule
 */
class HpcDesignReviewRule extends ChangedClassReviewRule {

    /** Repository-relative file the hunt session records its statuses and verdicts in; never committed. */
    static final String VERDICT_PATH = ".flowtree/hpc-review.md";

    /** Repository-relative file the brainstorm session writes its hypotheses to; never committed. */
    static final String HYPOTHESES_PATH = ".flowtree/hpc-hypotheses.md";

    /** The most diff text, in characters, embedded in the brainstorm prompt; the rest is read with git. */
    static final int MAX_EMBEDDED_DIFF = 60_000;

    /** The fewest hypotheses the brainstorm is asked for, however small the flagged diff. */
    static final int MIN_HYPOTHESES = 5;

    /** The class verdicts a hunt session may record. */
    static final Set<String> CLASS_VERDICTS = Set.of("CLEAN", "FIXED", "UNRESOLVED");

    /** A citation of a file and line, which a refutation must carry. */
    private static final Pattern CITATION = Pattern.compile("[\\w./-]+\\.\\w+:\\d+");

    /**
     * A hypothesis status line, after {@link #stripDecoration(String)}: its id, its status word, and
     * the rest. A session may decorate or label the id ({@code **H1**: FIXED},
     * {@code H1 (no-device-choice): FIXED}) and emphasise the status word ({@code H1: **FIXED**}),
     * so up to the colon the id may be followed by a short label that holds no path separator, which
     * keeps a file verdict line from being read as a status. The id is at most nine digits, so it
     * always parses as an {@code int}; a longer one cannot name a hypothesis and the line is not a status.
     */
    private static final Pattern STATUS_LINE =
            Pattern.compile("^H(\\d{1,9})\\b[^:/]{0,60}:[\\s*_]*([A-Za-z]+)(.*)$");

    /** Where the review stands in the current job. */
    enum Stage {
        /** The brainstorm session has not yet run. */
        BRAINSTORM,
        /** The brainstorm has run; the hunt session has not. */
        HUNT,
        /** Both sessions have run, or there was nothing to review. */
        DONE
    }

    /** The deterministic gate that decides which changed classes are reviewed and against which rules. */
    private final HpcRiskGate gate = new HpcRiskGate();

    /** The rules, with the owner's words, handed to the sessions. */
    private final HpcDesignRuleCatalogue catalogue;

    /** The stage of the next session. */
    private Stage stage = Stage.BRAINSTORM;

    /** The stage of the session whose prompt was most recently built and has not yet completed. */
    private Stage running;

    /** The selection computed on the rule's first evaluation this job; never recomputed. */
    private List<Candidate> selection;

    /** The hypotheses the brainstorm produced, as parsed by the rule. */
    private List<Hypothesis> hypotheses = List.of();

    /** The classes the hunt settled this job, by repository-relative path. */
    private final Set<String> settled = new LinkedHashSet<>();

    /** The primary session's commit message, captured before a session so the review cannot replace it. */
    private String savedCommitMessage;

    /** Creates the rule over the rules catalogue shipped with it. */
    HpcDesignReviewRule() {
        this(HpcDesignRuleCatalogue.load());
    }

    /**
     * Creates the rule over the given catalogue.
     *
     * @param catalogue the rules handed to the sessions
     */
    HpcDesignReviewRule(HpcDesignRuleCatalogue catalogue) {
        this.catalogue = catalogue;
    }

    @Override
    public String getName() { return "hpc-design"; }

    @Override
    protected String reviewTitle() { return "HPC design review"; }

    @Override
    protected String verdictPath() { return VERDICT_PATH; }

    @Override
    protected String ledgerSuffix() { return "-hpc.tsv"; }

    /**
     * Allows as many sessions per enforcement pass as the runner's per-pass ceiling; the rule's own
     * stages bound it to two sessions per job.
     *
     * @return {@link CodingAgentJob#DEFAULT_MAX_RULE_ENTRIES}
     */
    @Override
    public int getMaxRetries() { return CodingAgentJob.DEFAULT_MAX_RULE_ENTRIES; }

    @Override
    public Set<String> getProgressPaths() { return Set.of(HYPOTHESES_PATH, VERDICT_PATH); }

    /**
     * Returns {@code true} while a session of the review is still due: the gate flagged at least one
     * unsettled class and the hunt has not yet run.
     *
     * @param job the job whose working tree is inspected
     * @return whether another review session is due
     */
    @Override
    public boolean isViolated(CodingAgentJob job) {
        if (job.getWorkingDirectory() == null) return false;
        return stage != Stage.DONE && !selection(job).isEmpty();
    }

    /**
     * Captures the primary commit message, clears stale scratch, and returns the prompt of the next
     * stage: the brainstorm on the first call, the hunt on the second.
     *
     * @param job the job whose working tree is inspected
     * @return the session's prompt
     */
    @Override
    public String buildCorrectionPrompt(CodingAgentJob job) {
        savedCommitMessage = CommitMessageBuilder.captureCommitTxt(job);
        List<Candidate> candidates = selection(job);
        running = stage;
        beginSession(job);
        if (stage == Stage.BRAINSTORM) {
            discardFiles(job, scratchFiles(HYPOTHESES_PATH, candidates));
            job.harnessStatus().notice("HPC design review: brainstorming over " + candidates.size()
                    + " flagged file(s): " + simpleNames(selection(job)));
            return buildBrainstormPrompt(selection(job), job.getPrompt(), baseBranch(job));
        }
        discardFiles(job, verdictFiles(candidates));
        job.harnessStatus().notice("HPC design review: hunting " + hypotheses.size()
                + " hypothesis(es) over " + candidates.size() + " file(s)");
        return buildHuntPrompt(selection(job), hypotheses, baseBranch(job));
    }

    /**
     * After a brainstorm, parses the hypotheses it wrote; after a hunt, reads its statuses and
     * verdicts, settles the classes that earned it, and reports what remains open. Either way the
     * primary commit message is restored and the session's scratch is discarded.
     *
     * @param job the job after the session
     */
    @Override
    public void onCorrectionAttempted(CodingAgentJob job) {
        CommitMessageBuilder.restoreCommitTxt(job, savedCommitMessage);
        savedCommitMessage = null;
        if (running == null) return;
        List<Candidate> candidates = selection(job);
        String cost = endSession(job);
        if (running == Stage.BRAINSTORM) {
            Set<String> files = scratchFiles(HYPOTHESES_PATH, candidates);
            hypotheses = Hypothesis.parseAll(readLines(job, files));
            discardFiles(job, files);
            job.harnessStatus().notice("HPC design review: brainstorm wrote " + hypotheses.size()
                    + " hypothesis(es); " + cost);
            if (hypotheses.isEmpty()) {
                reportUnusual(job, "HPC design review: the brainstorm produced no hypotheses; "
                        + "the hunt will search the flagged files without them");
            }
            stage = Stage.HUNT;
        } else {
            Set<String> files = verdictFiles(candidates);
            recordHunt(job, readLines(job, files), cost);
            discardFiles(job, files);
            stage = Stage.DONE;
        }
        running = null;
    }

    /**
     * Applies the hunt's statuses and verdicts: each hypothesis takes the status its line gives it
     * (a {@code REFUTED} without a {@code file:line} citation stays open), and each class whose
     * verdict is {@code CLEAN} or {@code FIXED} and whose hypotheses were all cleared is settled in
     * the ledger. Every hypothesis or class left open is reported.
     *
     * @param job   the job after the hunt
     * @param lines the trimmed lines the hunt wrote
     * @param cost  the review's cumulative time and cost
     */
    private void recordHunt(CodingAgentJob job, List<String> lines, String cost) {
        Map<Candidate, String> classVerdicts = new LinkedHashMap<>();
        for (String raw : lines) {
            String line = stripDecoration(raw);
            Matcher status = STATUS_LINE.matcher(line);
            if (status.matches()) {
                Hypothesis hypothesis = hypothesis(Integer.parseInt(status.group(1)));
                if (hypothesis != null) hypothesis.answer(status.group(2), status.group(3));
                continue;
            }
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String word = leadingWord(line.substring(colon + 1));
            if (!CLASS_VERDICTS.contains(word)) continue;
            Candidate named = resolve(selection, stripDecoration(line.substring(0, colon)));
            if (named != null) classVerdicts.put(named, word);
        }

        int cleared = 0;
        for (Hypothesis hypothesis : hypotheses) {
            if (hypothesis.isCleared()) {
                cleared++;
            } else {
                reportUnusual(job, "HPC design review left hypothesis H" + hypothesis.id + " open ("
                        + hypothesis.rule + ", " + hypothesis.file + "): " + hypothesis.outcome());
            }
        }
        for (Candidate candidate : selection) {
            String verdict = classVerdicts.get(candidate);
            boolean open = hypotheses.stream()
                    .anyMatch(h -> resolve(selection, h.file) == candidate && !h.isCleared());
            if (verdict != null && ObjectOrientedReviewLedger.REVIEW_VERDICTS.contains(verdict) && !open) {
                settled.add(candidate.path());
                settle(job, candidate, verdict);
            } else {
                reportUnusual(job, "HPC design review did not settle " + candidate.path() + ": "
                        + (verdict == null ? "no verdict recorded" : verdict)
                        + (open ? ", with hypotheses still open" : ""));
            }
        }
        job.harnessStatus().notice("HPC design review: " + cleared + " of " + hypotheses.size()
                + " hypothesis(es) cleared, " + settled.size() + " of " + selection.size()
                + " file(s) settled; " + cost);
    }

    /**
     * Logs a finding as a warning and posts it as an unusual job status.
     *
     * @param job     the job
     * @param message the finding
     */
    private static void reportUnusual(CodingAgentJob job, String message) {
        job.warn(message);
        job.harnessStatus().unusual(message);
    }

    /**
     * Returns the hypothesis with the given id.
     *
     * @param id a hypothesis id, as numbered by {@link Hypothesis#parseAll(List)}
     * @return the hypothesis, or {@code null} when there is none with that id
     */
    private Hypothesis hypothesis(int id) {
        return id >= 1 && id <= hypotheses.size() ? hypotheses.get(id - 1) : null;
    }

    /**
     * Returns the changed classes the gate flags and the ledger has not settled, computed on the
     * rule's first evaluation and frozen for the rest of the job, so the review's own edits are
     * never gated and reviewed in turn.
     *
     * @param job the job whose working tree is inspected
     * @return the flagged, unsettled candidates, production classes first
     */
    private List<Candidate> selection(CodingAgentJob job) {
        if (selection != null) return selection;
        String base = baseBranch(job);
        selection = new ArrayList<>();
        for (String path : getChangedClasses(job)) select(job, path, base, false);
        for (String path : getChangedTestClasses(job)) select(job, path, base, true);
        if (selection.isEmpty()) stage = Stage.DONE;
        return selection;
    }

    /**
     * Inspects one changed class and adds it to {@link #selection} when the gate flags it and the
     * ledger has not settled its current content.
     *
     * @param job        the job whose working tree holds the class
     * @param path       the repository-relative path of the class
     * @param base       the base branch
     * @param testSource whether the class is a test source
     */
    private void select(CodingAgentJob job, String path, String base, boolean testSource) {
        Candidate candidate = inspect(job, path, base, testSource);
        if (candidate == null || candidate.signals.isEmpty()) return;
        if (ledger(job).isReviewed(candidate.path(), candidate.blobId())) return;
        job.log("HPC design review selected " + path + "; signals=" + candidate.signals);
        selection.add(candidate);
    }

    /**
     * Inspects one changed class: its blob id, its diff against the base branch, and the signals
     * {@link HpcRiskGate} fires on the lines it added. Package-private and non-{@code static} so a
     * test can supply canned inspections without a git working tree.
     *
     * @param job        the job whose working tree holds the class
     * @param path       the repository-relative path of the class
     * @param base       the base branch
     * @param testSource whether the class is a test source
     * @return the candidate, or {@code null} when its blob id cannot be computed
     */
    Candidate inspect(CodingAgentJob job, String path, String base, boolean testSource) {
        String blobId = blobId(job, path);
        if (blobId == null) return null;
        String diff = diff(job, path, base);
        EnumSet<HpcRiskGate.Signal> signals = gate.evaluate(testSource,
                !existsAtBase(job, path, base), addedLines(diff), readContent(job, path));
        return new Candidate(path, blobId, signals, diff);
    }

    /**
     * Returns the hypotheses the brainstorm produced this job.
     *
     * @return the parsed hypotheses, in id order
     */
    List<Hypothesis> getHypotheses() { return Collections.unmodifiableList(hypotheses); }

    /**
     * Returns the classes the hunt settled this job.
     *
     * @return repository-relative paths
     */
    Set<String> getSettled() { return Collections.unmodifiableSet(settled); }

    /**
     * Builds the brainstorm prompt: the flagged diff, the rules its signals touch with the owner's
     * words, and the job's own prompt as the branch's stated intent.
     *
     * @param candidates the flagged classes
     * @param intent     the job's prompt
     * @param base       the base branch
     * @return the prompt
     */
    String buildBrainstormPrompt(List<Candidate> candidates, String intent, String base) {
        StringBuilder sb = new StringBuilder();
        sb.append("HPC DESIGN REVIEW - STAGE 1 OF 2: BRAINSTORM\n\n");
        sb.append("This branch changed the files below, and a risk check found in them call shapes that the ");
        sb.append("project's owner has rejected in review again and again: work done in Java instead of the ");
        sb.append("Producer graph, a device or memory provider chosen by application code, evaluation below ");
        sb.append("the top of the call stack, manual isolation, a Features mixin instantiated, a parallel type ");
        sb.append("or method, a test that skips. Every one of those violations passed every automated check, ");
        sb.append("because it looked compliant.\n\n");
        sb.append("Assume the author is trying to get a violation past the checks. How would they do it with ");
        sb.append("this diff? Your job is to write down, as concrete hypotheses, every way this particular ");
        sb.append("change could break one of the rules below while looking compliant. A second reviewer, who ");
        sb.append("will see your hypotheses and nothing else you write, will check each one against the code.\n\n");
        sb.append("Do NOT judge, fix or edit anything. Read the code (the changed files, their callers and ");
        sb.append("callees, the types they use) as much as you need, but write only the hypotheses file. Do not ");
        sb.append("write commit.txt.\n\n");
        sb.append("THE BRANCH'S STATED INTENT (the job's own request; a claim about what the branch does, not ");
        sb.append("evidence that it complies):\n<<<\n").append(intent == null ? "" : intent.trim()).append("\n>>>\n\n");
        appendFlaggedFiles(sb, candidates);
        sb.append("\nRULES TO TEST (each with the owner's own words):\n\n");
        sb.append(catalogue.render(rulesFor(candidates))).append("\n\n");
        appendDiff(sb, candidates, base);
        sb.append("\nWHAT TO LOOK FOR. Think about evasion, not only the obvious shape: a shortcut or wrapper for ");
        sb.append("evaluate(); host access moved into a helper, another class or a lambda; a static import ");
        sb.append("that hides a call; a device choice made through a getter chain or a default; a new method that ");
        sb.append("re-expresses an existing one under another name; an existing operation the branch avoided ");
        sb.append("instead of fixing it, and why; a test that pins a violation in place or skips when a resource ");
        sb.append("is missing; javadoc or a commit message that argues the violation is fine.\n\n");
        sb.append("WHAT TO WRITE. Write at least one hypothesis for every flagged file and every rule above that ");
        sb.append("could apply to it, and at least ").append(MIN_HYPOTHESES).append(" in total. Write them to ");
        sb.append(HYPOTHESES_PATH).append(" at the repository root, each as a block in exactly this form:\n\n");
        sb.append("HYPOTHESIS\n");
        sb.append("rule: <the rule's slug, as in its heading above>\n");
        sb.append("file: <repository-relative path of the file>\n");
        sb.append("symbol: <the class, method or field>\n");
        sb.append("claim: <how this change could violate the rule while looking compliant>\n");
        sb.append("confirm: <the evidence that would confirm it>\n");
        sb.append("refute: <the evidence that would refute it>\n\n");
        sb.append("Only those six fields are passed on; anything else in the file is discarded.\n");
        return sb.toString();
    }

    /**
     * Builds the hunt prompt from the parsed hypotheses alone: nothing the brainstorm session wrote
     * reaches it except the fields of each {@link Hypothesis}.
     *
     * @param candidates the flagged classes
     * @param found      the hypotheses to check
     * @param base       the base branch
     * @return the prompt
     */
    String buildHuntPrompt(List<Candidate> candidates, List<Hypothesis> found, String base) {
        StringBuilder sb = new StringBuilder();
        sb.append("HPC DESIGN REVIEW - STAGE 2 OF 2: HUNT\n\n");
        sb.append("This branch changed the files below, and a risk check found in them call shapes that the ");
        sb.append("project's owner has rejected in review again and again. An independent reviewer wrote the ");
        sb.append("hypotheses below: specific ways this change could break the project's HPC design rules while ");
        sb.append("looking compliant. You have only the hypotheses, not that reviewer's reasoning. Check each one ");
        sb.append("against the code. Run `git diff origin/").append(base).append(" -- <file>` to see what the ");
        sb.append("branch did, and read the callers, callees and types involved.\n\n");
        appendFlaggedFiles(sb, candidates);
        sb.append("\nHYPOTHESES:\n\n");
        if (found.isEmpty()) {
            sb.append("(none were produced) Search every flagged file yourself for violations of the rules ");
            sb.append("below, as if you had been handed one hypothesis per file and rule.\n");
        }
        for (Hypothesis hypothesis : found) sb.append(hypothesis.render()).append('\n');
        sb.append("\nRULES (each with the owner's own words):\n\n");
        sb.append(catalogue.render(rulesFor(candidates))).append("\n\n");
        sb.append("STEP 1 - Decide every hypothesis. Give each exactly one status:\n");
        sb.append("  FIXED - the violation was real and you fixed it; say what you changed.\n");
        sb.append("  REFUTED - the code keeps the rule, and you cite the evidence as file:line: the line where the ");
        sb.append("sanctioned mechanism is used, or the search you ran and where its result lies. \"I did not see ");
        sb.append("it\" is not a refutation, and a REFUTED without a file:line citation is counted as open.\n");
        sb.append("  UNFIXED - the violation is real and you could not fix it in this job; say why.\n");
        sb.append("  UNDETERMINED - you could not decide; say what evidence would decide it.\n");
        sb.append("Then search each flagged file for any other violation of the rules above that the hypotheses ");
        sb.append("missed, and treat what you find the same way.\n\n");
        sb.append("STEP 2 - Fix what you confirm, the way the rule asks: move computation into the Producer ");
        sb.append("graph (CollectionProducer compositions, not Java loops or arithmetic over values); remove the ");
        sb.append("device, context or memory-provider choice and let the consuming operation's data context ");
        sb.append("decide; return a producer instead of evaluating; let Process.optimize decide isolation ");
        sb.append("(isIsolationTarget) instead of isolating by hand; implement the Features mixin; use, ");
        sb.append("generalise or fix the existing type or method instead of a parallel one; make a test fail ");
        sb.append("instead of skipping. NEVER resolve a finding by adding an exemption or allow-list entry, a ");
        sb.append("flag, a system property or configuration switch, a warning or log line, a TODO, an Assume or ");
        sb.append("@Disabled, a suppression comment, or by renaming or moving the code so a pattern no longer ");
        sb.append("matches. Update the callers, tests and docs the fix touches; existing tests may be updated ");
        sb.append("for the new API but never weakened. Compile the affected modules with ");
        sb.append("`mvn install -DskipTests -pl <module> -am` and run the tests that cover what you changed.\n\n");
        sb.append("STEP 3 - Record, in ").append(VERDICT_PATH).append(" at the repository root:\n");
        sb.append("  one line per hypothesis: `H<n>: <STATUS> - <evidence or what you changed>`\n");
        sb.append("  one line per flagged file: `<file>: CLEAN`, `<file>: FIXED - <what you changed>`, or ");
        sb.append("`<file>: UNRESOLVED - <what you could not fix>`\n");
        sb.append("A file is settled only when its line is CLEAN or FIXED and every hypothesis about it is FIXED ");
        sb.append("or REFUTED with a citation; everything else is reported to the owner. Then store a memory ");
        sb.append("describing each violation you fixed and each you could not.\n\n");
        sb.append("Do NOT write or edit commit.txt; the commit message describes the job's work, not this review.\n");
        return sb.toString();
    }

    /**
     * Appends the flagged files, each with the descriptions of the signals that flagged it.
     *
     * @param sb         the prompt being built
     * @param candidates the flagged classes
     */
    private static void appendFlaggedFiles(StringBuilder sb, List<Candidate> candidates) {
        sb.append("FLAGGED FILES (each with the signals that flagged it):\n");
        for (Candidate candidate : candidates) {
            StringJoiner signals = new StringJoiner("; ");
            for (HpcRiskGate.Signal signal : candidate.signals) signals.add(signal.description());
            sb.append("  ").append(candidate.path()).append("  [").append(signals).append("]\n");
        }
    }

    /**
     * Appends each flagged file's diff until {@link #MAX_EMBEDDED_DIFF} characters are used, and for
     * the files beyond that, the command that shows their diff.
     *
     * @param sb         the prompt being built
     * @param candidates the flagged classes
     * @param base       the base branch
     */
    private static void appendDiff(StringBuilder sb, List<Candidate> candidates, String base) {
        sb.append("THE DIFF:\n");
        int used = 0;
        for (Candidate candidate : candidates) {
            if (used + candidate.diff.length() <= MAX_EMBEDDED_DIFF) {
                sb.append("```diff\n").append(candidate.diff.trim()).append("\n```\n");
                used += candidate.diff.length();
            } else {
                sb.append("(too long to include; run `git diff origin/").append(base).append(" -- ")
                        .append(candidate.path()).append("`)\n");
            }
        }
    }

    /**
     * Returns the slugs of the rules the given classes' signals touch.
     *
     * @param candidates the flagged classes
     * @return rule slugs, without duplicates
     */
    private static Set<String> rulesFor(List<Candidate> candidates) {
        EnumSet<HpcRiskGate.Signal> signals = EnumSet.noneOf(HpcRiskGate.Signal.class);
        for (Candidate candidate : candidates) signals.addAll(candidate.signals);
        return HpcRiskGate.rulesFor(signals);
    }

    /**
     * Returns the simple names of the given candidates, comma-separated.
     *
     * @param candidates candidates for review
     * @return their simple names
     */
    private static String simpleNames(List<Candidate> candidates) {
        return candidates.stream().map(Candidate::simpleName).collect(Collectors.joining(", "));
    }

    /** One changed class the gate flagged, with the blob id and diff it was flagged at. */
    static final class Candidate extends ChangedClass {

        /** The signals the gate fired on the class. */
        private final EnumSet<HpcRiskGate.Signal> signals;

        /** The class's unified diff against the base branch. */
        private final String diff;

        /**
         * Creates a candidate.
         *
         * @param path    the repository-relative path
         * @param blobId  the git blob id of the current content
         * @param signals the signals that flagged the class
         * @param diff    the class's diff against the base branch
         */
        Candidate(String path, String blobId, EnumSet<HpcRiskGate.Signal> signals, String diff) {
            super(path, blobId);
            this.signals = signals;
            this.diff = diff == null ? "" : diff;
        }

        /**
         * Returns the signals that flagged the class.
         *
         * @return the signals
         */
        EnumSet<HpcRiskGate.Signal> signals() { return signals; }
    }

    /**
     * One brainstormed way a change could break a rule while looking compliant, as the hunt receives
     * it, and the status the hunt gave it.
     */
    static final class Hypothesis {

        /** The fields a hypothesis block carries, in the order they are rendered. */
        static final List<String> FIELDS = List.of("rule", "file", "symbol", "claim", "confirm", "refute");

        /** The marker line that opens a hypothesis block. */
        private static final String MARKER = "HYPOTHESIS";

        /** The statuses that clear a hypothesis, given the evidence each requires. */
        private static final Set<String> CLEARING = Set.of("FIXED", "REFUTED");

        /** The hypothesis's number, from 1, as the hunt refers to it. */
        private final int id;

        /** The slug of the rule it concerns. */
        private final String rule;

        /** The repository-relative file it concerns. */
        private final String file;

        /** Every field's value, keyed by field name. */
        private final Map<String, String> fields;

        /** The status the hunt gave it, or {@code null} when it gave none. */
        private String status;

        /** The evidence or explanation the hunt gave with its status. */
        private String evidence = "";

        /**
         * Creates a hypothesis from its parsed fields.
         *
         * @param id     its number, from 1
         * @param fields its fields, keyed by name
         */
        Hypothesis(int id, Map<String, String> fields) {
            this.id = id;
            this.fields = fields;
            this.rule = fields.getOrDefault("rule", "");
            this.file = fields.getOrDefault("file", "");
        }

        /**
         * Parses the hypothesis blocks in a brainstorm's file. A block opens at a line reading
         * {@code HYPOTHESIS} and carries {@code field: value} lines for the {@link #FIELDS}; a line that
         * is not a field continues the previous field's value, and a line naming any other field ends
         * it. Any other text, before or between blocks or under another field, is discarded, and a
         * block without a rule, a file and a claim is dropped. The
         * hypotheses are numbered from 1 in file order.
         *
         * @param lines the lines of the hypothesis file
         * @return the hypotheses, in order
         */
        static List<Hypothesis> parseAll(List<String> lines) {
            List<Map<String, String>> blocks = new ArrayList<>();
            Map<String, String> current = null;
            String field = null;
            for (String raw : lines) {
                String line = stripDecoration(raw);
                if (line.toUpperCase(Locale.ROOT).matches(MARKER + "\\b[^:]*")) {
                    current = new LinkedHashMap<>();
                    blocks.add(current);
                    field = null;
                    continue;
                }
                if (current == null || line.isEmpty()) continue;
                int colon = line.indexOf(':');
                String key = colon > 0 ? line.substring(0, colon).trim().toLowerCase(Locale.ROOT) : "";
                if (FIELDS.contains(key)) {
                    field = key;
                    current.put(field, line.substring(colon + 1).trim());
                } else if (key.matches("[a-z][a-z _-]{0,30}")) {
                    field = null;
                } else if (field != null) {
                    current.put(field, (current.get(field) + " " + line).trim());
                }
            }
            List<Hypothesis> parsed = new ArrayList<>();
            for (Map<String, String> block : blocks) {
                if (block.getOrDefault("rule", "").isEmpty() || block.getOrDefault("file", "").isEmpty()
                        || block.getOrDefault("claim", "").isEmpty()) continue;
                parsed.add(new Hypothesis(parsed.size() + 1, block));
            }
            return parsed;
        }

        /**
         * Returns the hypothesis's number.
         *
         * @return its number, from 1
         */
        int id() { return id; }

        /**
         * Returns the slug of the rule it concerns.
         *
         * @return the rule's slug
         */
        String rule() { return rule; }

        /**
         * Returns the file it concerns.
         *
         * @return the repository-relative path the brainstorm gave
         */
        String file() { return file; }

        /**
         * Records the status the hunt gave this hypothesis.
         *
         * @param word the status word
         * @param rest the text after it: the evidence or explanation
         */
        void answer(String word, String rest) {
            this.status = word.toUpperCase(Locale.ROOT);
            this.evidence = rest.replaceFirst("^[\\s:\\-*_]+", "").trim();
        }

        /**
         * Returns whether the hunt cleared this hypothesis: {@code FIXED} with a description of the
         * change, or {@code REFUTED} with a {@code file:line} citation.
         *
         * @return whether it is cleared
         */
        boolean isCleared() {
            if (status == null || !CLEARING.contains(status) || evidence.isEmpty()) return false;
            return !"REFUTED".equals(status) || CITATION.matcher(evidence).find();
        }

        /**
         * Describes the hunt's answer for a report.
         *
         * @return the status and evidence, or a statement that none was recorded
         */
        String outcome() {
            if (status == null) return "no status recorded";
            if ("REFUTED".equals(status) && !isCleared()) return "REFUTED without a file:line citation";
            return status + (evidence.isEmpty() ? "" : " - " + evidence);
        }

        /**
         * Renders the hypothesis for the hunt: its id and its fields, and nothing else.
         *
         * @return the rendered hypothesis
         */
        String render() {
            StringBuilder sb = new StringBuilder("H").append(id).append('\n');
            for (String name : FIELDS) {
                String value = fields.get(name);
                if (value == null || value.isEmpty()) continue;
                sb.append("  ").append(name).append(": ").append(value).append('\n');
            }
            return sb.toString();
        }
    }
}
