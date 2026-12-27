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

import io.flowtree.jobs.JobCompletionEvent;

/**
 * Listener interface for receiving job completion events.
 *
 * <p>Implementations can be registered with job systems to receive notifications
 * when jobs complete, fail, or are cancelled. This is particularly useful for
 * integrations that need to post status updates.</p>
 *
 * <p>The {@code workstreamId} parameter identifies the workstream that owns
 * the job. When events arrive via HTTP, the workstream ID is extracted from
 * the URL path rather than from the event payload.</p>
 *
 * @author Michael Murray
 * @see JobCompletionEvent
 */
public interface JobCompletionListener {

    /**
     * Called when a job completes (successfully or with failure).
     *
     * @param workstreamId the workstream that owns this job
     * @param event        the completion event containing job details and results
     */
    void onJobCompleted(String workstreamId, JobCompletionEvent event);

    /**
     * Called when a job has been submitted and dispatched to an agent,
     * but has not yet begun executing.
     * Default implementation does nothing.
     *
     * @param workstreamId the workstream that owns this job
     * @param event        the event containing job details
     */
    default void onJobSubmitted(String workstreamId, JobCompletionEvent event) {
        // Default: no-op
    }

    /**
     * Called when a job actually begins executing on an agent.
     * This is triggered by the agent reporting a {@code STARTED} status event.
     * Default implementation does nothing.
     *
     * @param workstreamId the workstream that owns this job
     * @param event        the event containing job details
     */
    default void onJobStarted(String workstreamId, JobCompletionEvent event) {
        // Default: no-op
    }
}
