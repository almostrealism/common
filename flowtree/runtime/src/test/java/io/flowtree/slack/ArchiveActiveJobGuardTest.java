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

package io.flowtree.slack;

import io.flowtree.controller.JobStateUnavailableException;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies that the question "is any job of this workstream still running",
 * which guards archiving and deleting a workstream, is answered from the
 * persistent job record when one is configured, and that a record that cannot
 * be read is reported as unknown rather than as "no jobs".
 */
public class ArchiveActiveJobGuardTest extends TestSuiteBase {

    /** The Slack channel of the workstream under test. */
    private static final String CHANNEL = "C_GUARD";

    /** The notifier whose job record is consulted. */
    private SlackNotifier notifier;

    /** The listener that handles the archive slash command. */
    private SlackListener listener;

    /** The workstream that is archived. */
    private Workstream workstream;

    /** The persistent job record. */
    private JobStatsStore store;

    /** The temporary directory holding the job record's files. */
    private Path storeDir;

    /**
     * Creates a notifier backed by a fresh job record and registers one workstream.
     *
     * @throws IOException if the store directory cannot be created
     */
    @Before
    public void setUp() throws IOException {
        storeDir = Files.createTempDirectory("archive-guard");
        store = new JobStatsStore(storeDir.resolve("stats").toAbsolutePath().toString());
        store.initialize();
        notifier = new SlackNotifier(null);
        notifier.setStatsStore(store);
        listener = new SlackListener(notifier);
        workstream = new Workstream(CHANNEL, "#guard-channel");
        listener.registerWorkstream(workstream);
    }

    /**
     * Closes the job record and deletes its directory, including the database
     * files the store wrote there.
     *
     * @throws IOException if a file of the store directory cannot be deleted
     */
    @After
    public void tearDown() throws IOException {
        if (store != null) store.close();
        if (storeDir == null) return;
        try (Stream<Path> paths = Files.walk(storeDir)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                Files.delete(path);
            }
        }
    }

    /**
     * A job the record holds as running blocks the archive even when it is
     * older than the notifier's in-memory history window and was never seen
     * by this notifier, as after a controller restart.
     */
    @Test(timeout = 30000)
    public void runningJobOlderThanRecentHistoryBlocksArchive() {
        Instant start = Instant.now().minusSeconds(3600);
        String ws = workstream.getWorkstreamId();
        store.recordJobStarted("job-old", ws, "Long running job", start);
        for (int i = 0; i < 120; i++) {
            store.recordJobSubmitted("job-later-" + i, ws, "Later work", "test", null,
                    start.plusSeconds(i + 1), null, null);
        }

        assertEquals(List.of("job-old"), notifier.getActiveJobIds(ws));

        String reply = archive();
        assertFalse("a running job must block the archive", workstream.isArchived());
        assertTrue(reply, reply.contains("Cannot archive while 1 job(s)"));
        assertTrue(reply, reply.contains("job-old"));
    }

    /** With no running job in the record, the archive proceeds. */
    @Test(timeout = 30000)
    public void noRunningJobAllowsArchive() {
        String ws = workstream.getWorkstreamId();
        store.recordJobSubmitted("job-waiting", ws, "Waiting work", "test", null,
                Instant.now(), null, null);

        assertTrue(notifier.getActiveJobIds(ws).isEmpty());
        archive();
        assertTrue("nothing is running, so the archive proceeds", workstream.isArchived());
    }

    /**
     * A job record that cannot be read refuses the archive with a warning
     * instead of treating the unread record as "no running jobs".
     */
    @Test(timeout = 30000)
    public void unreadableJobRecordRefusesArchive() {
        store.close();

        try {
            notifier.getActiveJobIds(workstream.getWorkstreamId());
            fail("an unreadable record must not be reported as no running jobs");
        } catch (JobStateUnavailableException expected) {
            assertNotNull(expected.getMessage());
        }

        String reply = archive();
        assertFalse("an unknown job state must block the archive", workstream.isArchived());
        assertTrue(reply, reply.contains("Cannot archive: whether a job is still running cannot be read"));
    }

    /**
     * The registry reports a workstream no notifier holds as unknown, for both
     * the active and the in-flight question, rather than answering "no jobs".
     */
    @Test(timeout = 30000)
    public void registryRefusesToAnswerForAnUnownedWorkstream() {
        NotifierRegistry registry = new NotifierRegistry(null, Map.of("T1", notifier));
        assertEquals(List.of(), registry.getActiveJobIds(workstream.getWorkstreamId()));

        for (boolean active : new boolean[] {true, false}) {
            try {
                if (active) {
                    registry.getActiveJobIds("ws-nobody-holds");
                } else {
                    registry.getInFlightJobIds("ws-nobody-holds");
                }
                fail("an unowned workstream must not be reported as having no jobs");
            } catch (JobStateUnavailableException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("ws-nobody-holds"));
            }
        }
    }

    /**
     * Runs the archive slash command in the workstream's channel.
     *
     * @return the reply the command posted
     */
    private String archive() {
        AtomicReference<String> response = new AtomicReference<>();
        listener.handleSlashCommand("archive", CHANNEL, "#guard-channel", response::set);
        assertNotNull("the archive command must reply", response.get());
        return response.get();
    }
}
