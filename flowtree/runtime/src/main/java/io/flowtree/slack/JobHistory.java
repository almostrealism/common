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

import io.flowtree.jobs.JobCompletionEvent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The latest event of each recent job a {@link SlackNotifier} has seen, kept
 * in memory per workstream and bounded to a fixed number of jobs for each.
 *
 * <p>Job events arrive on the threads that report them, while readers (the
 * {@code /flowtree jobs} command, the job API, a GitHub webhook deciding a
 * merge's archive offer) run on others. Every method is therefore
 * synchronized, and every reader receives a copy, never a view that a later
 * event could change while it is being read.</p>
 *
 * @author Michael Murray
 */
public final class JobHistory {

    /** How many jobs are kept per workstream; the oldest is dropped past it. */
    private final int capacity;

    /** Each workstream's jobs, oldest first, keyed by workstream ID then job ID. */
    private final Map<String, Map<String, JobCompletionEvent>> byWorkstream = new HashMap<>();

    /** The latest event of every job ever recorded, keyed by job ID. */
    private final Map<String, JobCompletionEvent> byJob = new HashMap<>();

    /**
     * Creates an empty history.
     *
     * @param capacity how many jobs to keep per workstream
     */
    public JobHistory(int capacity) {
        this.capacity = capacity;
    }

    /**
     * Records the latest event of a job, replacing any earlier event of the
     * same job. An event with no job ID is ignored.
     *
     * @param workstreamId the workstream the job belongs to
     * @param event        the event
     */
    public synchronized void record(String workstreamId, JobCompletionEvent event) {
        if (event.getJobId() == null) return;
        byWorkstream.computeIfAbsent(workstreamId, k -> new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, JobCompletionEvent> eldest) {
                return size() > capacity;
            }
        }).put(event.getJobId(), event);
        byJob.put(event.getJobId(), event);
    }

    /**
     * Returns a workstream's recorded events, oldest first.
     *
     * @param workstreamId the workstream identifier
     * @return a copy of the events; empty when none are recorded
     */
    public synchronized List<JobCompletionEvent> events(String workstreamId) {
        Map<String, JobCompletionEvent> jobs = byWorkstream.get(workstreamId);
        return jobs == null ? new ArrayList<>() : new ArrayList<>(jobs.values());
    }

    /**
     * Returns a workstream's recorded events keyed by job ID, oldest first.
     *
     * @param workstreamId the workstream identifier
     * @return an unmodifiable copy; empty when none are recorded
     */
    public synchronized Map<String, JobCompletionEvent> eventsByJob(String workstreamId) {
        Map<String, JobCompletionEvent> jobs = byWorkstream.get(workstreamId);
        return jobs == null ? Collections.emptyMap() : Collections.unmodifiableMap(new LinkedHashMap<>(jobs));
    }

    /**
     * Returns the workstream whose recent jobs include the given job.
     *
     * @param jobId the job identifier
     * @return the workstream ID, or {@code null} when no workstream's recent
     *         jobs include it
     */
    public synchronized String workstreamOf(String jobId) {
        for (Map.Entry<String, Map<String, JobCompletionEvent>> entry : byWorkstream.entrySet()) {
            if (entry.getValue().containsKey(jobId)) return entry.getKey();
        }
        return null;
    }

    /**
     * Returns the latest recorded event of a job, even one no longer among
     * its workstream's recent jobs.
     *
     * @param jobId the job identifier
     * @return the event, or {@code null} when the job was never recorded
     */
    public synchronized JobCompletionEvent latest(String jobId) {
        return byJob.get(jobId);
    }
}
