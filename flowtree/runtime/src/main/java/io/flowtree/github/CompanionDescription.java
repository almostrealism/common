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

package io.flowtree.github;

import io.flowtree.PrivateReferenceDetector;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The title and body of a companion pull request: the pull request a job
 * opens in a dependent repository for the commits it pushed there.
 *
 * <h2>What the title and body describe</h2>
 * <p>A companion pull request is reused by every later job that pushes to the
 * same dependent branch — review passes, fix passes, merges from the base. Its
 * title therefore describes the branch's <em>original</em> change (the
 * {@linkplain BranchHistory#originalChange oldest non-merge commit} on its
 * first-parent chain), is set when the pull request is created, and is never
 * replaced by a later pass's subject. The body opens with that change's
 * explanation and ends with a running record of the passes, one line per
 * commit on the first-parent chain, kept between two HTML comment markers so
 * that only the record is rewritten on a refresh.</p>
 *
 * <h2>Human edits</h2>
 * <p>A {@link #refresh} never changes the title of a pull request that
 * already carries a pass record, and changes nothing in its body outside the
 * record. A pull request opened before the record existed is recognised as
 * harness-written only when its title and its body are, together, what the
 * harness would have derived from one commit (that commit's subject and
 * explanation, either possibly the fallback, with the old primary-link line
 * removed); only then is it rebuilt from the branch. Anything else is a human's text and is
 * kept, with the record appended.</p>
 *
 * <h2>Links point one way</h2>
 * <p>A primary pull request may mention the companions it needs; a companion
 * never links to the primary repository or its pull request, nor names its
 * {@code owner/repo} slug, whether or not the primary repository is private.
 * The repository name alone is left in place: it is often an ordinary word,
 * and rewriting every occurrence would alter a human's prose.
 * {@link #withoutReferencesTo} removes any such reference — including the line older companions carried —
 * so an open companion is cleaned on its next refresh.</p>
 *
 * @param title the pull request title
 * @param body  the pull request body (Markdown)
 * @author Michael Murray
 */
public record CompanionDescription(String title, String body) {

    /** Opens the pass record in the body. */
    static final String RECORD_START = "<!-- companion-passes:start -->";

    /** Closes the pass record in the body. */
    static final String RECORD_END = "<!-- companion-passes:end -->";

    /** The visible heading of the pass record. */
    static final String RECORD_HEADING = "**Passes on this branch** (oldest first, updated automatically):";

    /** The start of the line older companions carried, linking the primary pull request. */
    static final String LEGACY_PRIMARY_LINE = "Companion to the primary pull request";

    /** The text a mention of the primary repository is replaced with. */
    static final String REFERENCE_REPLACEMENT = "another repository";

    /** The title used when neither the title nor the fallback has anything left once cleaned. */
    static final String NEUTRAL_TITLE = "Companion change";

    /**
     * Creates a description, reading a {@code null} title or body as empty.
     *
     * @param title the pull request title
     * @param body  the pull request body
     */
    public CompanionDescription {
        title = title == null ? "" : title;
        body = body == null ? "" : body;
    }

    /**
     * Derives the description of a newly opened companion pull request from
     * its branch.
     *
     * @param history  the branch's commits beyond its base
     * @param headSha  the branch head
     * @param fallback the title and body used when no commit yields one
     * @return the description
     */
    public static CompanionDescription create(BranchHistory history, String headSha, String fallback) {
        BranchCommit original = history.originalChange(headSha);
        String title = original == null ? fallback : original.subject();
        String explanation = original == null ? fallback : original.explanation(fallback);
        return new CompanionDescription(title,
                withRecord(explanation, passRecord(history.firstParentChain(headSha))));
    }

    /**
     * Returns this description brought up to date with the branch: the pass
     * record rewritten, the title kept. See the class documentation for how a
     * human's edits and an older companion are told apart.
     *
     * @param history  the branch's commits, or {@code null} when they could not
     *                 be read (the description is then returned unchanged)
     * @param headSha  the branch head; when the history does not hold it, the
     *                 history is incomplete and the description is returned unchanged
     * @param fallback the fallback title and body
     * @return the refreshed description
     */
    public CompanionDescription refresh(BranchHistory history, String headSha, String fallback) {
        if (history == null || history.isEmpty() || (headSha != null && !history.contains(headSha))) {
            return this;
        }
        if (!hasPassRecord() && isLegacyGenerated(history, fallback)) {
            return create(history, headSha, fallback);
        }
        return new CompanionDescription(title,
                withRecord(body, passRecord(history.firstParentChain(headSha))));
    }

    /**
     * Returns this description with every reference to the primary repository
     * removed: the old primary-link line, any line linking the primary
     * repository or one of its pull requests (by a web, API or SSH URL, in the
     * forms of {@link PrivateReferenceDetector#GITHUB_URL_PREFIX}, or as
     * {@code owner/repo#n}), and every remaining mention of
     * its {@code owner/repo} slug. The bare repository name is kept (see the
     * class documentation).
     *
     * @param primaryOwnerRepo the primary repository's {@code owner/repo}, or
     *                         {@code null} when unknown (only the old line is removed)
     * @param fallback         the title used when nothing of it remains, cleaned the
     *                         same way; {@link #NEUTRAL_TITLE} when nothing of that remains either
     * @return the cleaned description
     */
    public CompanionDescription withoutReferencesTo(String primaryOwnerRepo, String fallback) {
        List<Pattern> links = new ArrayList<>();
        List<Pattern> mentions = new ArrayList<>();
        if (primaryOwnerRepo != null && primaryOwnerRepo.contains("/")) {
            String slug = Pattern.quote(primaryOwnerRepo);
            links.add(Pattern.compile(PrivateReferenceDetector.GITHUB_URL_PREFIX + "(?i)" + slug
                    + "(?:\\.git)?(?![A-Za-z0-9_.-])\\S*"));
            links.add(Pattern.compile("(?i)(?<![A-Za-z0-9_.-])" + slug + "#\\d+"));
            mentions.add(Pattern.compile("(?i)(?<![A-Za-z0-9_.-])" + slug + "(?![A-Za-z0-9_-])"));
        }

        StringBuilder cleaned = new StringBuilder();
        for (String line : body.split("\n", -1)) {
            if (line.strip().startsWith(LEGACY_PRIMARY_LINE) || matchesAny(links, line)) {
                continue;
            }
            if (cleaned.length() > 0) {
                cleaned.append('\n');
            }
            cleaned.append(replaceAll(mentions, line, REFERENCE_REPLACEMENT));
        }

        String cleanedTitle = cleanTitle(links, mentions, title);
        if (cleanedTitle.isEmpty()) {
            cleanedTitle = cleanTitle(links, mentions, fallback);
        }
        return new CompanionDescription(cleanedTitle.isEmpty() ? NEUTRAL_TITLE : cleanedTitle,
                cleaned.toString().strip());
    }

    /**
     * Returns a title with every primary link removed and every slug mention
     * replaced by {@link #REFERENCE_REPLACEMENT}, its whitespace collapsed.
     *
     * @param links    the patterns of links to the primary repository
     * @param mentions the patterns of mentions of its slug
     * @param text     the title, possibly {@code null}
     * @return the cleaned title; {@code ""} when nothing of it remains
     */
    private static String cleanTitle(List<Pattern> links, List<Pattern> mentions, String text) {
        if (text == null) {
            return "";
        }
        return replaceAll(mentions, replaceAll(links, text, ""), REFERENCE_REPLACEMENT)
                .replaceAll("\\s{2,}", " ").strip();
    }

    /**
     * Returns this description as it may be written to {@code targetRepository}:
     * every private repository link and private product name replaced, unless
     * the target is itself a private repository.
     *
     * @param targetRepository  the {@code owner/repo} the companion is written to
     * @param privateReferences the configured private repositories and products
     * @return the description fit for the target
     */
    public CompanionDescription redactFor(String targetRepository, PrivateReferenceDetector privateReferences) {
        return new CompanionDescription(privateReferences.redactFor(targetRepository, title),
                privateReferences.redactFor(targetRepository, body));
    }

    /**
     * Returns whether the body carries a pass record.
     *
     * @return {@code true} when both record markers are present, in order
     */
    public boolean hasPassRecord() {
        int start = body.indexOf(RECORD_START);
        return start >= 0 && body.indexOf(RECORD_END, start) > start;
    }

    /**
     * Returns whether this description is what the harness derived for an
     * older companion, before the pass record existed: a title and body (old
     * primary-link line removed) that are the subject and explanation of one
     * commit, or both the fallback, or equal to each other.
     *
     * @param history  the branch's commits
     * @param fallback the fallback title and body
     * @return {@code true} when neither title nor body shows a human's edit
     */
    private boolean isLegacyGenerated(BranchHistory history, String fallback) {
        StringBuilder kept = new StringBuilder();
        for (String line : body.split("\n", -1)) {
            if (!line.strip().startsWith(LEGACY_PRIMARY_LINE)) {
                kept.append(line).append('\n');
            }
        }
        String stripped = kept.toString().strip();
        return title.equals(stripped) || (title.equals(fallback) && stripped.equals(fallback))
                || history.hasDescription(title, stripped, fallback);
    }

    /**
     * Renders the pass record for a branch's first-parent chain: one line per
     * commit that has a subject, merges included.
     *
     * @param chain the chain, oldest first
     * @return the record, markers included; {@code ""} when no commit has a subject
     */
    static String passRecord(List<BranchCommit> chain) {
        StringBuilder entries = new StringBuilder();
        for (BranchCommit commit : chain) {
            if (!commit.subject().isEmpty()) {
                entries.append("- `").append(commit.shortSha()).append("` ")
                        .append(commit.subject()).append('\n');
            }
        }
        if (entries.length() == 0) {
            return "";
        }
        return RECORD_START + "\n" + RECORD_HEADING + "\n\n" + entries + RECORD_END;
    }

    /**
     * Returns {@code text} carrying {@code record}: replacing the record it
     * already holds, or appended after it.
     *
     * @param text   the body text
     * @param record the rendered record; {@code ""} leaves {@code text} unchanged
     * @return the text with the record
     */
    private static String withRecord(String text, String record) {
        if (record.isEmpty()) {
            return text;
        }
        int start = text.indexOf(RECORD_START);
        int end = start < 0 ? -1 : text.indexOf(RECORD_END, start);
        if (end > start) {
            return text.substring(0, start) + record + text.substring(end + RECORD_END.length());
        }
        String kept = text.strip();
        return kept.isEmpty() ? record : kept + "\n\n" + record;
    }

    /**
     * Returns whether any of {@code patterns} occurs in {@code text}.
     *
     * @param patterns the patterns
     * @param text     the text
     * @return {@code true} on the first match
     */
    private static boolean matchesAny(List<Pattern> patterns, String text) {
        return patterns.stream().anyMatch(pattern -> pattern.matcher(text).find());
    }

    /**
     * Replaces every match of every pattern in {@code text}.
     *
     * @param patterns    the patterns, applied in order
     * @param text        the text
     * @param replacement the literal replacement
     * @return the text with every match replaced
     */
    private static String replaceAll(List<Pattern> patterns, String text, String replacement) {
        String result = text;
        for (Pattern pattern : patterns) {
            result = pattern.matcher(result).replaceAll(Matcher.quoteReplacement(replacement));
        }
        return result;
    }
}
