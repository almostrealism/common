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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pins the stop condition {@link SetComparisonRule} gives its subclasses: the
 * loop continues while a correction session changes the tracked item set and
 * stops as soon as one leaves it unchanged.
 */
public class SetComparisonRuleTest extends TestSuiteBase {

    /** The job handed to the rule; the stub rule does not read it. */
    private final CodingAgentJob job = new CodingAgentJob("set-rule", "pin set comparison");

    /** An empty item set is not a violation. */
    @Test(timeout = 10000)
    public void emptyItemsAreNotAViolation() {
        StubRule rule = new StubRule();
        assertFalse(rule.isViolated(job));
        assertEquals(1, rule.extractions);
    }

    /** A correction attempt with no prior snapshot does nothing. */
    @Test(timeout = 10000)
    public void correctionWithoutSnapshotIsIgnored() {
        StubRule rule = new StubRule("a");
        rule.onCorrectionAttempted(job);
        assertEquals(0, rule.extractions);
        assertTrue(rule.isViolated(job));
    }

    /**
     * A correction that changes the set keeps the rule active; one that leaves
     * it unchanged resolves it, after which it is never violated again and no
     * longer re-reads the items.
     */
    @Test(timeout = 10000)
    public void unchangedSetAfterCorrectionResolvesTheRule() {
        StubRule rule = new StubRule("a", "b");
        assertTrue(rule.isViolated(job));

        rule.items.remove("a");
        rule.onCorrectionAttempted(job);
        assertTrue(rule.isViolated(job));

        rule.onCorrectionAttempted(job);
        int extractionsAtResolution = rule.extractions;
        assertFalse(rule.isViolated(job));

        rule.items.add("c");
        assertFalse(rule.isViolated(job));
        assertEquals(extractionsAtResolution, rule.extractions);
    }

    /** Reordering or duplicating items is not a change: the comparison is by set. */
    @Test(timeout = 10000)
    public void comparisonIgnoresOrderAndDuplicates() {
        StubRule rule = new StubRule("a", "b");
        assertTrue(rule.isViolated(job));

        rule.items.clear();
        rule.items.add("b");
        rule.items.add("a");
        rule.items.add("b");
        rule.onCorrectionAttempted(job);
        assertFalse(rule.isViolated(job));
    }

    /** A rule whose tracked items are held in a mutable list the test edits. */
    private static final class StubRule extends SetComparisonRule {

        /** The items {@link #extractItems} reports. */
        final List<String> items = new ArrayList<>();

        /** How many times {@link #extractItems} has been called. */
        int extractions;

        /**
         * Creates a rule reporting the given items.
         *
         * @param initial the initial items
         */
        StubRule(String... initial) {
            items.addAll(List.of(initial));
        }

        @Override
        protected List<String> extractItems(CodingAgentJob job) {
            extractions++;
            return new ArrayList<>(items);
        }

        @Override
        public String getName() {
            return "stub-set-rule";
        }

        @Override
        public String buildCorrectionPrompt(CodingAgentJob job) {
            return "fix " + items;
        }
    }
}
