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
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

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
