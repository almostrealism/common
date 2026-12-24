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

package io.flowtree.controller;

import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.sql.SQLException;
import java.time.Instant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * Tests that {@link JobStatsStore#getActiveJobs(String)},
 * {@link JobStatsStore#getPendingJobs(String)} and
 * {@link JobStatsStore#getJobRecord(String)} report a query they could not
 * answer as an error, never as an empty answer: "no job is in flight" decides
 * whether another job may start and whether a workstream may be archived, and
 * a job's recorded branch decides which branch it holds.
 */
public class JobStatsStoreFailedQueryTest extends TestSuiteBase {

    /** The database path in a fresh temporary directory. */
    private String path;

    /** The store under test, closed after each test. */
    private JobStatsStore store;

    /**
     * Creates the database directory.
     *
     * @throws IOException if the directory cannot be created
     */
    @Before
    public void createDirectory() throws IOException {
        path = new File(Files.createTempDirectory("failed-query").toFile(), "stats").getAbsolutePath();
    }

    /** Closes the store. */
    @After
    public void closeStore() {
        if (store != null) store.close();
    }

    /** A store that is not open cannot say what is in flight. */
    @Test(timeout = 30000)
    public void closedStoreReportsTheQueryAsFailed() {
        store = new JobStatsStore(path);
        store.initialize();
        store.recordJobSubmitted("job-1", "ws-1", "work", null, null, Instant.now(), null, null);
        store.close();

        assertUnavailable(() -> store.getPendingJobs("ws-1"));
        assertUnavailable(() -> store.getActiveJobs(null));
        assertUnavailable(() -> store.getJobRecord("job-1"));
    }

    /** A query that fails against an open store is an error, not "no jobs". */
    @Test(timeout = 30000)
    public void failedQueryIsAnErrorNotAnEmptyList() {
        BrokenConnectionStore broken = new BrokenConnectionStore(path);
        store = broken;
        broken.initialize();
        broken.recordJobStarted("job-1", "ws-1", "work", Instant.now());
        assertEquals(1, broken.getActiveJobs("ws-1").size());

        broken.breakConnection();

        assertUnavailable(() -> broken.getActiveJobs("ws-1"));
        assertUnavailable(() -> broken.getPendingJobs("ws-1"));
        assertUnavailable(() -> broken.getJobRecord("job-1"));
    }

    /**
     * Asserts that a query throws {@link JobStateUnavailableException}.
     *
     * @param query the query
     */
    private static void assertUnavailable(Runnable query) {
        try {
            query.run();
            fail("a query the store could not answer must not read as \"no jobs\"");
        } catch (JobStateUnavailableException expected) {
            // the failure is reported as such
        }
    }

    /** A store whose connection can be closed underneath it, so its queries fail. */
    private static final class BrokenConnectionStore extends JobStatsStore {
        /**
         * Creates the store.
         *
         * @param dbPath the database path
         */
        BrokenConnectionStore(String dbPath) {
            super(dbPath);
        }

        /** Closes the JDBC connection while the store still regards itself as open. */
        void breakConnection() {
            try {
                connection().close();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
