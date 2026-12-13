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

import org.almostrealism.time.Temporal;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pins how many times a {@link TemporalJob} ticks its {@link Temporal}, that
 * each tick's operation is run, and that its completion future follows the
 * tick loop.
 */
public class TemporalJobTest extends TestSuiteBase {

    /** A bounded job ticks exactly its iteration count and then completes. */
    @Test(timeout = 10000)
    public void boundedJobTicksExactlyItsIterationCount() {
        AtomicInteger ticks = new AtomicInteger();
        AtomicInteger runs = new AtomicInteger();
        Temporal temporal = () -> {
            ticks.incrementAndGet();
            return () -> runs::incrementAndGet;
        };

        TemporalJob job = new TemporalJob(temporal, 5);
        assertFalse(job.getCompletableFuture().isDone());
        job.run();

        assertEquals(5, ticks.get());
        assertEquals(5, runs.get());
        assertTrue(job.getCompletableFuture().isDone());
        assertFalse(job.getCompletableFuture().isCompletedExceptionally());
    }

    /** One iteration means one tick, not zero. */
    @Test(timeout = 10000)
    public void singleIterationTicksOnce() {
        AtomicInteger runs = new AtomicInteger();
        new TemporalJob(() -> () -> runs::incrementAndGet, 1).run();
        assertEquals(1, runs.get());
    }

    /**
     * An unbounded job keeps ticking until an operation throws; the exception
     * propagates and completes the future exceptionally with that same
     * exception, so waiters do not hang.
     */
    @Test(timeout = 10000)
    public void unboundedJobFailsFutureWhenTickThrows() {
        AtomicInteger runs = new AtomicInteger();
        TemporalJob job = new TemporalJob(() -> () -> () -> {
            if (runs.incrementAndGet() == 50) throw new IllegalStateException("stop");
        });
        assertEquals(0, job.getIterations());

        IllegalStateException thrown = null;
        try {
            job.run();
            fail("the stopping operation must propagate");
        } catch (IllegalStateException expected) {
            assertEquals("stop", expected.getMessage());
            thrown = expected;
        }
        assertEquals(50, runs.get());
        assertTrue(job.getCompletableFuture().isCompletedExceptionally());

        try {
            job.getCompletableFuture().join();
            fail("joining a failed job must not return normally");
        } catch (CompletionException e) {
            assertSame(thrown, e.getCause());
        }
    }

    /** A temporal whose tick itself throws also fails the future rather than leaving it pending. */
    @Test(timeout = 10000)
    public void failingTickCompletesFutureExceptionally() {
        TemporalJob job = new TemporalJob(() -> {
            throw new UnsupportedOperationException("no tick");
        }, 3);

        try {
            job.run();
            fail("the failing tick must propagate");
        } catch (UnsupportedOperationException expected) {
            assertEquals("no tick", expected.getMessage());
        }
        assertTrue(job.getCompletableFuture().isDone());
        assertTrue(job.getCompletableFuture().isCompletedExceptionally());
    }

    /** The job is in-process only: it has no task id, no task string and no wire form. */
    @Test(timeout = 10000)
    public void hasNoWireIdentity() {
        Temporal temporal = () -> () -> () -> { };
        TemporalJob job = new TemporalJob(temporal, 3);
        job.set("iterations", "99");

        assertEquals("", job.getTaskId());
        assertNull(job.getTaskString());
        assertNull(job.encode());
        assertSame(temporal, job.getTemporal());
        assertEquals(3, job.getIterations());
    }

    /** The no-argument constructor leaves the temporal to be set later. */
    @Test(timeout = 10000)
    public void temporalCanBeSetAfterConstruction() {
        AtomicInteger runs = new AtomicInteger();
        TemporalJob job = new TemporalJob();
        assertNull(job.getTemporal());

        job.setTemporal(() -> () -> runs::incrementAndGet);
        job.setIterations(2);
        job.run();
        assertEquals(2, runs.get());
    }
}
