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

package io.flowtree.workstream;

import io.flowtree.workstream.RegistrationLedger.Entry;
import io.flowtree.workstream.RegistrationLedger.Kind;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests that the registration record survives a restart, keeps every entry,
 * and derives the history the registration gate quotes from appended entries.
 */
public class RegistrationLedgerTest extends TestSuiteBase {

    /** Every entry written is read back, in order, by a ledger opened on the same file. */
    @Test(timeout = 10000)
    public void entriesSurviveARestart() throws IOException {
        File file = File.createTempFile("registrations", ".jsonl");
        file.delete();
        file.deleteOnExit();
        RegistrationLedger ledger = new RegistrationLedger(file);
        Entry attempt = ledger.append(Entry.of(Kind.ATTEMPT).withCaller("ar-manager:orch")
                .withTarget("ws", "git@github.com:org/app.git", "ci/x")
                .withText("a justification, verbatim", null).withToken("tok")
                .withOverlaps(List.of("ws-1", "ws-2")));
        ledger.append(Entry.of(Kind.CREATED).withCaller("ar-manager:orch").withWorkstream("ws-new"));

        RegistrationLedger reopened = new RegistrationLedger(file);
        assertEquals(2, reopened.entries().size());
        assertEquals(attempt, reopened.entries().get(0));
        assertEquals(1, reopened.registrationCount());
        assertNotNull(reopened.pendingAttempt("tok"));
    }

    /** A damaged line is skipped without hiding the entries around it. */
    @Test(timeout = 10000)
    public void aDamagedLineDoesNotHideTheRest() throws IOException {
        File file = File.createTempFile("registrations", ".jsonl");
        file.deleteOnExit();
        Files.writeString(file.toPath(), "", StandardCharsets.UTF_8);
        RegistrationLedger ledger = new RegistrationLedger(file);
        ledger.append(Entry.of(Kind.REFUSED).withRefusal("workstream-cap", "cap"));
        Files.writeString(file.toPath(), "{not json\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        ledger.append(Entry.of(Kind.REFUSED).withRefusal("duplicate-work", "dup"));
        assertEquals(2, new RegistrationLedger(file).entries().size());
    }

    /** A token is consumed by the confirmation that used it, and only then. */
    @Test(timeout = 10000)
    public void aTokenIsUsableOnce() {
        RegistrationLedger ledger = new RegistrationLedger();
        ledger.append(Entry.of(Kind.ATTEMPT).withToken("tok"));
        ledger.append(Entry.of(Kind.REFUSED).withToken("tok"));
        assertNotNull(ledger.pendingAttempt("tok"));
        ledger.append(Entry.of(Kind.CONFIRMED).withToken("tok"));
        assertNull(ledger.pendingAttempt("tok"));
    }

    /**
     * Consuming a token appends the consuming entry, carrying the token's
     * hash, only while an attempt holds the token unconsumed.
     */
    @Test(timeout = 10000)
    public void consumeAppendsOnlyWhileTheTokenIsPending() {
        RegistrationLedger ledger = new RegistrationLedger();
        assertNull(ledger.consume("tok", Entry.of(Kind.CONFIRMED)));
        assertTrue(ledger.entries().isEmpty());

        Entry attempt = ledger.append(Entry.of(Kind.ATTEMPT).withToken("tok"));
        Entry cleared = ledger.consume("tok", Entry.of(Kind.CLEARED).withCaller("ar-manager:orch"));
        assertNotNull(cleared);
        assertEquals(attempt.tokenHash(), cleared.tokenHash());
        assertNull(ledger.pendingAttempt("tok"));
        assertNull(ledger.consume("tok", Entry.of(Kind.CONFIRMED)));
        assertEquals(2, ledger.entries().size());
    }

    /**
     * An owner override applies to any URL form of its repository (SSH,
     * HTTPS, with or without {@code .git}, any case) but never to another
     * repository or another branch, and stops applying once a registration
     * has used it.
     */
    @Test(timeout = 10000)
    public void anOverrideMatchesEveryFormOfItsRepository() {
        RegistrationLedger ledger = new RegistrationLedger();
        Entry override = ledger.append(Entry.of(Kind.OVERRIDE)
                .withTarget("ws", "https://github.com/org/app", "feature/x"));

        assertEquals(override, ledger.unusedOverride("git@github.com:org/app.git", "feature/x"));
        assertEquals(override, ledger.unusedOverride("https://github.com/Org/App.git", "feature/x"));
        assertEquals(override, ledger.unusedOverride("https://github.com/org/app", "feature/x"));
        assertNull(ledger.unusedOverride("git@github.com:org/other.git", "feature/x"));
        assertNull(ledger.unusedOverride("git@github.com:other/app.git", "feature/x"));
        assertNull(ledger.unusedOverride("git@github.com:org/app.git", "feature/y"));
        assertNull(ledger.unusedOverride(null, "feature/x"));

        ledger.append(Entry.of(Kind.CREATED).withTarget("ws", "git@github.com:org/app.git", "feature/x")
                .withOverride(override.id()));
        assertNull(ledger.unusedOverride("https://github.com/org/app", "feature/x"));
    }

    /** An override recorded with no repository applies only to a registration naming none. */
    @Test(timeout = 10000)
    public void anOverrideWithoutARepositoryMatchesOnlyAnAbsentOne() {
        RegistrationLedger ledger = new RegistrationLedger();
        Entry override = ledger.append(Entry.of(Kind.OVERRIDE).withTarget("ws", null, "feature/x"));

        assertEquals(override, ledger.unusedOverride(null, "feature/x"));
        assertEquals(override, ledger.unusedOverride("", "feature/x"));
        assertNull(ledger.unusedOverride("git@github.com:org/app.git", "feature/x"));
    }

    /** Only a confirmed or cleared entry consumes a token. */
    @Test(timeout = 10000)
    public void consumeRejectsANonConsumingKind() {
        RegistrationLedger ledger = new RegistrationLedger();
        ledger.append(Entry.of(Kind.ATTEMPT).withToken("tok"));
        try {
            ledger.consume("tok", Entry.of(Kind.CREATED));
            fail("A created entry must not consume a token");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("confirmed or cleared"));
        }
        assertNotNull(ledger.pendingAttempt("tok"));
        assertEquals(1, ledger.entries().size());
    }

    /** Of many concurrent calls presenting one token, exactly one consumes it. */
    @Test(timeout = 30000)
    public void concurrentConsumersOfOneTokenHaveOneWinner() throws InterruptedException {
        RegistrationLedger ledger = new RegistrationLedger();
        ledger.append(Entry.of(Kind.ATTEMPT).withToken("tok"));
        int callers = 16;
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            Thread t = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (ledger.consume("tok", Entry.of(Kind.CONFIRMED)) != null) winners.incrementAndGet();
            });
            t.start();
            threads.add(t);
        }
        start.countDown();
        for (Thread t : threads) t.join();
        assertEquals(1, winners.get());
        assertEquals(1, ledger.entries(Kind.CONFIRMED).size());
    }

    /** Callers match on the verified label; the client-sent session after {@code #} is ignored. */
    @Test(timeout = 10000)
    public void sameCallerComparesTheVerifiedLabelOnly() {
        Entry entry = Entry.of(Kind.ATTEMPT).withCaller("ar-manager:orch#s1");
        assertTrue(entry.sameCaller("ar-manager:orch#s2"));
        assertTrue(entry.sameCaller("ar-manager:orch"));
        assertFalse(entry.sameCaller("ar-manager:other#s1"));
        assertFalse(entry.sameCaller("ar-manager:orchestrator"));
        assertFalse(entry.sameCaller(null));
        assertTrue(Entry.of(Kind.ATTEMPT).sameCaller(RegistrationLedger.UNATTRIBUTED));
    }

    /** The owner's latest verdict on each workstream decides the violation count. */
    @Test(timeout = 10000)
    public void violationsCountTheLatestVerdicts() {
        RegistrationLedger ledger = new RegistrationLedger();
        ledger.append(Entry.of(Kind.VERDICT).withWorkstream("a").withVerdict(RegistrationLedger.VIOLATION, null));
        ledger.append(Entry.of(Kind.VERDICT).withWorkstream("b").withVerdict(RegistrationLedger.VIOLATION, null));
        ledger.append(Entry.of(Kind.VERDICT).withWorkstream("b").withVerdict(RegistrationLedger.LEGITIMATE, "ok"));
        assertEquals(1, ledger.violationCount());
        assertEquals(RegistrationLedger.LEGITIMATE, ledger.verdicts().get("b"));
    }
}
