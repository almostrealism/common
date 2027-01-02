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

import io.almostrealism.error.Try;

import java.time.Instant;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The one execution of a {@link GitManagedJob}: when it started and finished,
 * what it was doing at each moment, and how it ended.
 *
 * <p>It records the execution's true start and finish, which the job's
 * completion event carries, and keeps the job's stage — the step it is in,
 * down to the agent session that is running — so a job that ends without
 * delivering its work can say where it ended ({@link #describeEnding()}), and
 * so a failure the job thread did not expect becomes a failure that names
 * itself ({@link #failure(Throwable)}) instead of one with no reason at all.</p>
 *
 * <p>An execution can fail more than once: the work fails, and then a step that
 * finalises the job does. {@link #fail(Throwable)} takes each of them, so the
 * first is what the job is reported to have failed with and none is lost.</p>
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

    /** The first failure of the execution, as it is reported, or {@code null} while there is none. */
    private Exception failure;

    /** The first {@link Error} of the execution, unchanged, or {@code null} while there is none. */
    private Error fatal;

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
     * Records that {@code thrown} ended the execution's work or a step that
     * finalises it. The first one recorded is the execution's failure
     * ({@link #failure()}); a later one is attached to it as suppressed. The
     * first {@link Error} is kept as well, for the job to rethrow
     * ({@link #fatal()}), including one that {@code thrown} carries as
     * suppressed, at any depth: {@link Try#runAll(Iterable)}, which runs the
     * steps that finalise the job, attaches an error there when an earlier step
     * failed with an exception, and a step may itself have failed that way. An
     * error that is the cause of an exception was translated by whoever threw
     * the exception, and is reported through it.
     *
     * @param thrown what was thrown
     */
    void fail(Throwable thrown) {
        if (failure == null) {
            failure = failure(thrown);
        } else if (thrown != failure) {
            failure.addSuppressed(thrown);
        }
        if (fatal == null) {
            fatal = error(thrown, Collections.newSetFromMap(new IdentityHashMap<>()));
        }
    }

    /**
     * Returns the first {@link Error} among {@code thrown} and everything it
     * carries as suppressed.
     *
     * @param thrown what to search
     * @param seen   what has been searched already; {@code thrown} is added to it
     * @return the error, or {@code null} when there is none
     */
    private static Error error(Throwable thrown, Set<Throwable> seen) {
        if (thrown instanceof Error) return (Error) thrown;
        if (!seen.add(thrown)) return null;
        return Stream.of(thrown.getSuppressed()).map(suppressed -> error(suppressed, seen))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * Returns the failure the job is reported to have ended with.
     *
     * @return the first failure recorded, or {@code null} when there is none
     */
    Exception failure() {
        return failure;
    }

    /**
     * Returns the error to rethrow once the job is finalised.
     *
     * @return the first {@link Error} recorded, or {@code null} when there is none
     */
    Error fatal() {
        return fatal;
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
