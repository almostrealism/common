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
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.time.Instant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Unit tests for {@link JobRun}: its stage transitions, the start and finish
 * it records, the ending it describes, and the failure it records for each
 * kind of throwable that can end a job.
 */
public class JobRunTest extends TestSuiteBase {

    /** Before it begins, a run has no start or finish and is waiting to start. */
    @Test(timeout = 30000)
    public void freshRunIsWaitingWithNoTimes() {
        JobRun run = new JobRun();
        assertNull(run.startedAt());
        assertNull(run.finishedAt());
        assertEquals("The job ended while waiting to start.", run.describeEnding());
    }

    /** Begin and finish record ordered instants and move the stage accordingly. */
    @Test(timeout = 30000)
    public void beginAndFinishRecordOrderedTimes() throws InterruptedException {
        JobRun run = new JobRun();
        Instant before = Instant.now();
        run.begin();
        assertEquals("The job ended while starting.", run.describeEnding());
        Thread.sleep(5L);
        run.finish();
        assertEquals("The job ended while reporting its completion.", run.describeEnding());
        assertFalse(run.startedAt().isBefore(before));
        assertTrue(run.startedAt().isBefore(run.finishedAt()));
    }

    /** {@link JobRun#enter(String)} returns the previous stage so a caller can restore it. */
    @Test(timeout = 30000)
    public void enterReturnsThePreviousStage() {
        JobRun run = new JobRun();
        run.begin();
        assertEquals("starting", run.enter("running the job's work"));
        String previous = run.enter("running the review session");
        assertEquals("running the job's work", previous);
        assertEquals("running the review session", run.enter(previous));
        assertEquals("The job ended while running the job's work.", run.describeEnding());
    }

    /** The ending names the stage and, when the thread was interrupted, says so. */
    @Test(timeout = 30000)
    public void describeEndingNotesAnInterrupt() {
        JobRun run = new JobRun();
        run.enter("committing and pushing the work");
        assertEquals("The job ended while committing and pushing the work.", run.describeEnding());
        Thread.currentThread().interrupt();
        try {
            assertEquals("The job ended while committing and pushing the work, with its thread interrupted.",
                    run.describeEnding());
        } finally {
            Thread.interrupted();
        }
    }

    /** An exception that states its cause is recorded unchanged. */
    @Test(timeout = 30000)
    public void exceptionWithMessageIsRecordedAsItIs() {
        JobRun run = new JobRun();
        IOException thrown = new IOException("push rejected");
        assertSame(thrown, run.failure(thrown));
    }

    /** An exception with no message, or a blank one, is wrapped with its type and the stage. */
    @Test(timeout = 30000)
    public void exceptionWithoutMessageIsNamed() {
        JobRun run = new JobRun();
        run.enter("validating the changes");
        NullPointerException bare = new NullPointerException();
        Exception recorded = run.failure(bare);
        assertEquals("java.lang.NullPointerException ended the job while validating the changes",
                recorded.getMessage());
        assertSame(bare, recorded.getCause());

        Exception blank = run.failure(new IllegalStateException("  "));
        assertEquals("java.lang.IllegalStateException ended the job while validating the changes",
                blank.getMessage());
    }

    /** An error is always wrapped, with its message and the stage it ended. */
    @Test(timeout = 30000)
    public void errorIsWrappedWithItsMessage() {
        JobRun run = new JobRun();
        run.enter("running the review session");
        OutOfMemoryError error = new OutOfMemoryError("Java heap space");
        Exception recorded = run.failure(error);
        assertEquals("java.lang.OutOfMemoryError: Java heap space ended the job while running the review session",
                recorded.getMessage());
        assertSame(error, recorded.getCause());
    }

    /**
     * The first failure is the execution's failure and a later one is attached
     * to it, while the first {@link Error} is kept unchanged to be rethrown.
     */
    @Test(timeout = 10000)
    public void laterFailuresAreAttachedToTheFirst() {
        JobRun run = new JobRun();
        assertNull(run.failure());
        assertNull(run.fatal());

        IllegalStateException first = new IllegalStateException("the work failed");
        Error later = new NoClassDefFoundError("io/flowtree/jobs/Missing");
        run.fail(first);
        run.fail(first);
        run.fail(later);

        assertSame(first, run.failure());
        assertSame(later, run.fatal());
        Assert.assertArrayEquals(new Throwable[] {later}, first.getSuppressed());
    }

    /** An {@link Error} that a recorded exception carries as suppressed is still rethrown. */
    @Test(timeout = 10000)
    public void suppressedErrorIsFatal() {
        JobRun run = new JobRun();
        IllegalStateException thrown = new IllegalStateException("the capture failed");
        Error suppressed = new NoClassDefFoundError("io/flowtree/jobs/Missing");
        thrown.addSuppressed(suppressed);
        run.fail(thrown);

        assertSame(thrown, run.failure());
        assertSame(suppressed, run.fatal());
    }

    /**
     * An {@link Error} suppressed by an exception that was itself suppressed is
     * rethrown too, and exceptions that suppress each other do not trap the search.
     */
    @Test(timeout = 10000)
    public void deeplySuppressedErrorIsFatal() {
        IllegalStateException outer = new IllegalStateException("the capture failed");
        IllegalStateException inner = new IllegalStateException("the release failed");
        outer.addSuppressed(inner);
        inner.addSuppressed(outer);
        JobRun none = new JobRun();
        none.fail(outer);
        assertNull(none.fatal());

        Error suppressed = new NoClassDefFoundError("io/flowtree/jobs/Missing");
        inner.addSuppressed(suppressed);
        JobRun run = new JobRun();
        run.fail(outer);
        assertSame(suppressed, run.fatal());
    }
}
