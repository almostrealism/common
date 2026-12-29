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

import java.time.Instant;

/**
 * The one execution of a {@link GitManagedJob}: when it started and finished,
 * what it was doing at each moment, and how it ended.
 *
 * <p>It records the execution's true start and finish, which the job's
 * completion event carries, and keeps the job's stage — the step it is in,
 * down to the agent session that is running — so a job that ends without delivering its work
 * can say where it ended ({@link #describeEnding()}), and so a failure the job
 * thread did not expect becomes a failure that names itself
 * ({@link #failure(Throwable)}) instead of one with no reason at all.</p>
 *
 * @author Michael Murray
 */
final class JobRun {

    /** What the execution is doing now. */
    private volatile String stage = "waiting to start";

    /** When the execution began, or {@code null} before it did. */
    private Instant startedAt;

    /** When the execution finished, or {@code null} before it did. */
    private Instant finishedAt;

    /**
     * Records that the execution has begun.
     */
    void begin() {
        startedAt = Instant.now();
        enter("starting");
    }

    /**
     * Records that the execution has entered {@code stage}.
     *
     * @param stage what the execution is now doing, as a phrase that completes
     *              "the job ended while ..."
     * @return the stage it was in before, so a caller can return to it
     */
    String enter(String stage) {
        String previous = this.stage;
        this.stage = stage;
        return previous;
    }

    /**
     * Returns what the execution is doing now.
     *
     * @return the current stage
     */
    String stage() {
        return stage;
    }

    /**
     * Records that the execution's work is over — its outcome captured and its
     * workspace released — just before the completion is reported, so the
     * reported finish is when the job actually finished.
     */
    void finish() {
        finishedAt = Instant.now();
        enter("reporting its completion");
    }

    /**
     * Returns when the execution began.
     *
     * @return the start, or {@code null} before {@link #begin()}
     */
    Instant startedAt() {
        return startedAt;
    }

    /**
     * Returns when the execution finished.
     *
     * @return the finish, or {@code null} before {@link #finish()}
     */
    Instant finishedAt() {
        return finishedAt;
    }

    /**
     * Describes where the execution ended, for a failure that would otherwise
     * not say: the stage it was in, and whether its thread had been
     * interrupted. Read on the job's own thread.
     *
     * @return a sentence beginning "The job ended while"
     */
    String describeEnding() {
        String text = "The job ended while " + stage;
        if (Thread.currentThread().isInterrupted()) {
            text += ", with its thread interrupted";
        }
        return text + ".";
    }

    /**
     * Returns the failure to record for {@code thrown}, which ended the
     * execution. An exception that says what went wrong is recorded as it is,
     * so its type and message reach the job's record unchanged. Anything else —
     * an {@link Error} such as a class that could not be loaded or memory that
     * ran out, or an exception with no message — is wrapped in a failure that
     * names the throwable, its message and the stage it ended, so no job is
     * recorded as having failed for no stated reason.
     *
     * @param thrown what ended the execution
     * @return the failure to record; never one without a message
     */
    Exception failure(Throwable thrown) {
        String message = thrown.getMessage();
        if (thrown instanceof Exception && message != null && !message.isBlank()) {
            return (Exception) thrown;
        }
        return new IllegalStateException(thrown.getClass().getName()
                + (message == null || message.isBlank() ? "" : ": " + message)
                + " ended the job while " + stage, thrown);
    }
}
