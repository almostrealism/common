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

package io.flowtree.channel;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link SyndicationLedger#window} and {@link SyndicationWindow}: the
 * half-open claim-time boundary, the workstream filter, outcome counts per
 * workspace, and cost reported with coverage rather than as zero, with the
 * database-backed and the memory-only ledger agreeing.
 */
public class SyndicationWindowTest extends TestSuiteBase {

    /** Prompt version every row is claimed under. */
    private static final String VERSION = SyndicationListener.PROMPT_VERSION;

    /** Window start. */
    private static final Instant FROM = Instant.parse("2026-12-01T00:00:00Z");

    /** Window end, six hours later. */
    private static final Instant TO = FROM.plus(Duration.ofHours(6));

    /** Returns a database-backed ledger in a fresh temporary directory. */
    private SyndicationLedger databaseLedger() throws Exception {
        String dir = Files.createTempDirectory("syndication-window").toString();
        SyndicationLedger ledger = new SyndicationLedger(dir + "/" + SyndicationLedger.DATABASE_NAME);
        assertTrue(ledger.initialize());
        return ledger;
    }

    /** Claims {@code jobId} at {@code at} and records {@code outcome} with {@code cost}. */
    private void seed(SyndicationLedger ledger, String jobId, String workspace, String workstream,
                             Instant at, String outcome, Double cost) {
        assertTrue(ledger.claim(jobId, VERSION, workspace, workstream, at));
        if (!SyndicationLedger.PENDING.equals(outcome)) {
            ledger.record(jobId, VERSION, outcome, null, cost);
        }
    }

    /**
     * Seeds the shared fixture: two workspaces, every kind of outcome, and
     * claims on and just outside both window boundaries.
     */
    private void seedFixture(SyndicationLedger ledger) {
        seed(ledger, "start", "T01", "w1", FROM, "stored", 0.01);
        seed(ledger, "inside", "T01", "w1", FROM.plus(Duration.ofHours(1)), "nothing", 0.002);
        seed(ledger, "limited", "T01", "w1", FROM.plus(Duration.ofHours(2)), SyndicationLedger.SKIPPED_LIMIT, null);
        seed(ledger, "dropped", "T01", "w2", FROM.plus(Duration.ofHours(2)), SyndicationLedger.DROPPED, null);
        seed(ledger, "unpriced", "T02", "w3", FROM.plus(Duration.ofHours(3)), "stored", null);
        seed(ledger, "running", "T02", "w3", TO.minusMillis(1), SyndicationLedger.PENDING, null);
        seed(ledger, "atEnd", "T01", "w1", TO, "stored", 5.0);
        seed(ledger, "before", "T01", "w1", FROM.minusMillis(1), "stored", 7.0);
    }

    /**
     * Asserts the fixture's tally, for either kind of ledger. The limit and
     * drop rows spent nothing, so 2 of the 4 spending rows are priced.
     */
    private void assertFixture(SyndicationWindow window) {
        SyndicationWindow.Tally total = window.total();
        assertEquals("claims in [from, to) only", 6, total.total());
        assertEquals(Map.of("dropped", 1L, "nothing", 1L, "pending", 1L, "skipped-limit", 1L, "stored", 2L),
                total.outcomes());
        assertEquals(0.012, total.costUsd(), 1e-12);
        assertEquals("partial:2/4", total.costCoverage());

        SyndicationWindow.Tally t01 = window.byWorkspace().get("T01");
        assertEquals(4, t01.total());
        assertEquals(0.012, t01.costUsd(), 1e-12);
        assertEquals("full", t01.costCoverage());

        SyndicationWindow.Tally t02 = window.byWorkspace().get("T02");
        assertEquals(Map.of("pending", 1L, "stored", 1L), t02.outcomes());
        assertNull("no known cost is unknown, not zero", t02.costUsd());
        assertEquals("none", t02.costCoverage());
    }

    /** The database ledger counts by claim time over the half-open window. */
    @Test(timeout = 30000)
    public void databaseLedgerTalliesTheWindow() throws Exception {
        SyndicationLedger ledger = databaseLedger();
        try {
            seedFixture(ledger);
            assertFixture(ledger.window(FROM, TO, null));
        } finally {
            ledger.close();
        }
    }

    /** The memory-only ledger applies the same rules as the database. */
    @Test(timeout = 30000)
    public void memoryLedgerTalliesTheWindow() {
        SyndicationLedger ledger = new SyndicationLedger(null);
        seedFixture(ledger);
        assertFixture(ledger.window(FROM, TO, null));
    }

    /** A workstream filter keeps only that workstream's claims, in both ledgers. */
    @Test(timeout = 30000)
    public void workstreamFilterKeepsOneWorkstream() throws Exception {
        SyndicationLedger database = databaseLedger();
        try {
            for (SyndicationLedger ledger : List.of(database, new SyndicationLedger(null))) {
                seedFixture(ledger);
                SyndicationWindow window = ledger.window(FROM, TO, "w3");
                assertEquals(2, window.total().total());
                assertEquals(List.of("T02"), List.copyOf(window.byWorkspace().keySet()));
            }
        } finally {
            database.close();
        }
    }

    /** A window whose rows could not have spent anything costs exactly zero. */
    @Test(timeout = 30000)
    public void windowWithoutSpendingRowsCostsZero() {
        SyndicationLedger ledger = new SyndicationLedger(null);
        seed(ledger, "limited", "T01", "w1", FROM, SyndicationLedger.SKIPPED_LIMIT, null);
        SyndicationWindow window = ledger.window(FROM, TO, null);
        assertEquals(0.0, window.total().costUsd(), 0.0);
        assertEquals("full", window.total().costCoverage());
        SyndicationWindow empty = ledger.window(TO, TO.plusSeconds(60), null);
        assertEquals(0, empty.total().total());
        assertEquals(0.0, empty.total().costUsd(), 0.0);
    }

    /** The JSON carries outcomes, cost and coverage, and renders an unknown cost as null. */
    @Test(timeout = 30000)
    public void jsonReportsCostAndCoverage() {
        SyndicationLedger ledger = new SyndicationLedger(null);
        seedFixture(ledger);
        String json = ledger.window(FROM, TO, null).toJson();
        assertTrue(json, json.startsWith("{\"available\":true,\"total\":6,"));
        assertTrue(json, json.contains("\"costCoverage\":\"partial:2/4\""));
        assertTrue(json, json.contains("\"T02\":{\"total\":2,\"outcomes\":{\"pending\":1,\"stored\":1},"
                + "\"costUsd\":null,\"costCoverage\":\"none\"}"));
        assertEquals("{\"available\":false,\"reason\":\"closed\"}", SyndicationWindow.unavailable("closed").toJson());
    }
}
