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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Slack thread of each open job a {@link SlackNotifier} has announced,
 * keyed by job ID, from the moment its submission is being posted until its
 * completion takes the thread.
 *
 * <p>Submissions and completions of jobs are reported on different request
 * threads, and posting a submission is a network call during which the same
 * job may already complete. Every operation is therefore a single atomic
 * update of the job's entry, and no lock is held across a post:</p>
 * <ul>
 *   <li>{@link #begin} marks the job as being announced, before its post;</li>
 *   <li>{@link #record} stores the thread the post created, unless the job
 *       completed meanwhile, in which case the job is forgotten;</li>
 *   <li>{@link #take} removes the thread of a completing job, or, when the
 *       post is still in flight, notes the completion for {@link #record}.</li>
 * </ul>
 *
 * <p>Without that hand-over, a completion arriving during the submission's
 * post would find nothing to remove, and the thread recorded after it would
 * stay forever.</p>
 */
final class JobThreads {

    /** Each open job's entry, keyed by job ID. */
    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    /**
     * The state of one job's thread.
     *
     * @param threadTs  the thread timestamp, or {@code null} while the
     *                  submission is still being posted
     * @param completed whether the job completed before its thread was recorded
     */
    private record Entry(String threadTs, boolean completed) {
        /** The entry of a job whose submission is being posted. */
        static final Entry ANNOUNCING = new Entry(null, false);

        /** The entry of a job that completed while its submission was being posted. */
        static final Entry COMPLETED = new Entry(null, true);
    }

    /**
     * Marks a job as being announced, before its submission message is
     * posted. Every call must be followed by {@link #record} for the same job,
     * whether or not the post succeeded. A {@code null} job ID is ignored.
     *
     * <p>A job resubmitted under an ID that still has an entry starts a new
     * announcement: the earlier thread is replaced, because the new submission
     * message opens the thread its later events belong to. Keeping the old
     * entry instead would let a completion racing the new post take the old
     * thread and remove the entry, after which {@link #record} would keep the
     * new thread for a finished job.</p>
     *
     * @param jobId the job ID
     */
    void begin(String jobId) {
        if (jobId != null) entries.put(jobId, Entry.ANNOUNCING);
    }

    /**
     * Records the thread a job's submission message created. When the job
     * completed while the message was being posted, or the post created no
     * thread, the job is forgotten instead.
     *
     * @param jobId    the job ID, or {@code null}
     * @param threadTs the thread timestamp, or {@code null} when the post failed
     * @return {@code true} when the thread was recorded for the open job
     */
    boolean record(String jobId, String threadTs) {
        if (jobId == null) return false;
        Entry recorded = entries.compute(jobId, (id, current) ->
                threadTs == null || (current != null && current.completed())
                        ? null : new Entry(threadTs, false));
        return recorded != null;
    }

    /**
     * Removes the thread of a completing job. When the job's submission is
     * still being posted, the completion is noted so that {@link #record}
     * forgets the job rather than keeping its thread.
     *
     * @param jobId the job ID, or {@code null}
     * @return the job's thread timestamp, or {@code null} when none is recorded
     */
    String take(String jobId) {
        if (jobId == null) return null;
        String[] taken = new String[1];
        entries.computeIfPresent(jobId, (id, current) -> {
            taken[0] = current.threadTs();
            return current.threadTs() == null ? Entry.COMPLETED : null;
        });
        return taken[0];
    }

    /**
     * Returns the recorded thread of an open job.
     *
     * @param jobId the job ID, or {@code null}
     * @return the thread timestamp, or {@code null} when none is recorded
     */
    String get(String jobId) {
        if (jobId == null) return null;
        Entry entry = entries.get(jobId);
        return entry == null ? null : entry.threadTs();
    }
}
