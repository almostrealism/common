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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Tests {@link CompanionDescription}: how references to the primary repository
 * are removed, when an older companion is recognised as harness-written, and
 * that an incomplete history leaves the description alone.
 */
public class CompanionDescriptionTest extends TestSuiteBase {

    /** The fallback title and body. */
    private static final String FALLBACK = "Dependent-repo companion change";

    /** A two-commit branch: an original change and a later review pass. */
    private final BranchHistory history = new BranchHistory(List.of(
            new BranchCommit("c1aaaaaaaa", "Original change\n\nFirst explanation.", List.of("base0")),
            new BranchCommit("c2bbbbbbbb", "Review pass\n\nSecond explanation.", List.of("c1aaaaaaaa"))));

    /**
     * Links to the primary repository and its slug are removed, while its bare
     * repository name, which is often an ordinary word, is kept in human prose.
     */
    @Test(timeout = 10000)
    public void bareRepositoryNameIsKeptWhileLinksAndSlugsAreRemoved() {
        CompanionDescription cleaned = new CompanionDescription("Reuse the common helper",
                "Reuse the common helper.\nSee https://github.com/org/common/pull/9\n"
                        + "Tracks org/common#9.\nMirrors org/common behaviour.")
                .withoutReferencesTo("org/common", FALLBACK);

        Assert.assertEquals("Reuse the common helper", cleaned.title());
        Assert.assertEquals("Reuse the common helper.\nMirrors another repository behaviour.", cleaned.body());
        assertFalse(cleaned.body().contains("org/common"));
    }

    /**
     * A title taken from one commit and a body taken from another is a human's
     * combination, not a harness-derived description: the refresh keeps both
     * and appends the pass record.
     */
    @Test(timeout = 10000)
    public void legacyRecognitionRequiresTitleAndBodyFromOneCommit() {
        CompanionDescription mixed = new CompanionDescription("Original change", "Second explanation.")
                .refresh(history, "c2bbbbbbbb", FALLBACK);
        Assert.assertEquals("Original change", mixed.title());
        assertTrue(mixed.body(), mixed.body().startsWith("Second explanation."));
        assertFalse(mixed.body(), mixed.body().contains("First explanation."));
        assertTrue(mixed.hasPassRecord());
    }

    /**
     * API and SSH URLs of the primary repository are links too: the line is
     * removed whole rather than left behind as a URL with its slug rewritten.
     * A URL on another host, or a repository whose name merely extends the
     * primary's, is kept.
     */
    @Test(timeout = 10000)
    public void apiAndSshUrlsOfThePrimaryAreRemoved() {
        CompanionDescription cleaned = new CompanionDescription("Reuse the helper",
                "Reuse the helper.\nAPI: https://api.github.com/repos/org/common/pulls/9\n"
                        + "Clone git@github.com:org/common.git first.\n"
                        + "Or ssh://git@github.com/org/common.git\n"
                        + "Mirror: https://notgithub.example/org/common-tools\n"
                        + "Sibling: https://github.com/org/common-tools/pull/2")
                .withoutReferencesTo("org/common", FALLBACK);

        Assert.assertEquals("Reuse the helper.\nMirror: https://notgithub.example/org/common-tools\n"
                + "Sibling: https://github.com/org/common-tools/pull/2", cleaned.body());
        Assert.assertEquals(FALLBACK, new CompanionDescription(
                "https://api.github.com/repos/org/common/pulls/9", "Body.")
                .withoutReferencesTo("org/common", FALLBACK).title());
    }

    /**
     * A title and body that are one commit's subject and explanation are what
     * the old refresh wrote, so the companion is rebuilt from the original change.
     */
    @Test(timeout = 10000)
    public void legacyDescriptionFromOneCommitIsRebuilt() {
        CompanionDescription legacy = new CompanionDescription("Review pass",
                "Second explanation.\n\nCompanion to the primary pull request: https://github.com/org/app/pull/1")
                .refresh(history, "c2bbbbbbbb", FALLBACK);
        Assert.assertEquals("Original change", legacy.title());
        assertTrue(legacy.body(), legacy.body().startsWith("First explanation."));
        assertTrue(legacy.body(), legacy.body().contains("`c2bbbbb` Review pass"));

        CompanionDescription fallback = new CompanionDescription(FALLBACK, FALLBACK)
                .refresh(history, "c2bbbbbbbb", FALLBACK);
        Assert.assertEquals("the neutral fallback is harness-written too", "Original change", fallback.title());
    }

    /**
     * A title that was nothing but a primary link falls back to the fallback,
     * which is cleaned the same way: a fallback naming the primary repository
     * cannot bring the reference back, and one with nothing left becomes the
     * neutral title.
     */
    @Test(timeout = 10000)
    public void fallbackTitleIsCleanedOfPrimaryReferences() {
        CompanionDescription linkOnly = new CompanionDescription("https://github.com/org/common/pull/9", "Body.");
        Assert.assertEquals("Port another repository support",
                linkOnly.withoutReferencesTo("org/common", "Port org/common support").title());
        Assert.assertEquals(CompanionDescription.NEUTRAL_TITLE,
                linkOnly.withoutReferencesTo("org/common", "https://github.com/org/common/pull/9").title());
        Assert.assertEquals(CompanionDescription.NEUTRAL_TITLE,
                linkOnly.withoutReferencesTo("org/common", null).title());
        Assert.assertEquals(FALLBACK, new CompanionDescription("org/common#9", "Body.")
                .withoutReferencesTo("org/common", FALLBACK).title());
    }

    /** A history that does not hold the head is incomplete and changes nothing. */
    @Test(timeout = 10000)
    public void historyWithoutTheHeadLeavesTheDescriptionUnchanged() {
        CompanionDescription current = new CompanionDescription("Review pass", "Second explanation.");
        assertSame(current, current.refresh(history, "c3cccccccc", FALLBACK));
        assertSame(current, current.refresh(null, "c2bbbbbbbb", FALLBACK));
        assertSame(current, current.refresh(new BranchHistory(List.of()), "c2bbbbbbbb", FALLBACK));
    }
}
