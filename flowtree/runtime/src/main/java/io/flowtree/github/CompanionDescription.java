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
 * harness-written only when both its title and its body are what the harness
 * would have derived (a commit subject or the fallback, and a commit
 * explanation or the fallback, with the old primary-link line removed); only
 * then is it rebuilt from the branch. Anything else is a human's text and is
 * kept, with the record appended.</p>
 *
 * <h2>Links point one way</h2>
 * <p>A primary pull request may mention the companions it needs; a companion
 * never links to, or names, the primary repository or its pull request,
 * whether or not the primary repository is private. {@link #withoutReferencesTo}
 * removes any such reference — including the line older companions carried —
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
     * @param headSha  the branch head
     * @param fallback the fallback title and body
     * @return the refreshed description
     */
    public CompanionDescription refresh(BranchHistory history, String headSha, String fallback) {
        if (history == null || history.isEmpty()) {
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
     * repository or one of its pull requests, and every remaining mention of
     * its {@code owner/repo} slug or repository name.
     *
     * @param primaryOwnerRepo the primary repository's {@code owner/repo}, or
     *                         {@code null} when unknown (only the old line is removed)
     * @param fallback         the title used when nothing of it remains
     * @return the cleaned description
     */
    public CompanionDescription withoutReferencesTo(String primaryOwnerRepo, String fallback) {
        List<Pattern> links = new ArrayList<>();
        List<Pattern> mentions = new ArrayList<>();
        if (primaryOwnerRepo != null && primaryOwnerRepo.contains("/")) {
            String slug = Pattern.quote(primaryOwnerRepo);
            String name = Pattern.quote(primaryOwnerRepo.substring(primaryOwnerRepo.indexOf('/') + 1));
            links.add(Pattern.compile("(?i)(?:https?://)?(?:www\\.)?github\\.com/" + slug
                    + "(?![A-Za-z0-9_.-])\\S*"));
            links.add(Pattern.compile("(?i)(?<![A-Za-z0-9_.-])" + slug + "#\\d+"));
            mentions.add(Pattern.compile("(?i)(?<![A-Za-z0-9_.-])" + slug + "(?![A-Za-z0-9_-])"));
            // TODO(review): bare repo-name match rewrites ordinary words (primary "org/common" turns "common helper" into "another repository helper").
            mentions.add(Pattern.compile("(?i)(?<![A-Za-z0-9_])" + name + "(?![A-Za-z0-9_])"));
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

        String cleanedTitle = replaceAll(mentions, replaceAll(links, title, ""), REFERENCE_REPLACEMENT)
                .replaceAll("\\s{2,}", " ").strip();
        return new CompanionDescription(cleanedTitle.isEmpty() ? fallback : cleanedTitle,
                cleaned.toString().strip());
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
     * older companion, before the pass record existed: a title that is a commit
     * subject, the fallback, or the body itself, and a body (old primary-link
     * line removed) that is a commit explanation, the fallback, or the title.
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
        boolean generatedTitle = title.equals(fallback) || title.equals(stripped) || history.hasSubject(title);
        boolean generatedBody = stripped.equals(fallback) || stripped.equals(title)
                || history.hasExplanation(stripped, fallback);
        return generatedTitle && generatedBody;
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
