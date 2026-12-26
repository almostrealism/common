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

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;

/**
 * Thrown when the controller's job record cannot say which jobs are in flight,
 * or what one of them was recorded to do: the {@link JobStatsStore} is not
 * open, its query failed, or no notifier holds the workstream's jobs.
 *
 * <p>This is distinct from an empty answer. "No job is running" is a fact a
 * caller may act on — submit the next job, offer to archive the workstream —
 * while "the store could not be asked" is not, and a caller that decides on
 * in-flight jobs must fail closed when it receives this exception.</p>
 *
 * @see JobStatsStore#getActiveJobs(String)
 * @see JobStatsStore#getPendingJobs(String)
 * @see JobStatsStore#getJobRecord(String)
 */
public class JobStateUnavailableException extends IllegalStateException {

    /**
     * Creates the exception for a query that could not be answered.
     *
     * @param message what could not be read, and why
     * @param cause   the underlying failure, or {@code null} when the store was not open
     */
    public JobStateUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    /**
     * Returns the answer an HTTP endpoint gives when it cannot read the job
     * state it was asked about: 503 carrying {@code {"ok":false,"error":...}}
     * with this exception's message, so a failed query is never read as an
     * empty answer.
     *
     * @return the 503 response
     */
    public Response toResponse() {
        return NanoHTTPD.newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "application/json",
                "{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(getMessage()) + "\"}");
    }
}
