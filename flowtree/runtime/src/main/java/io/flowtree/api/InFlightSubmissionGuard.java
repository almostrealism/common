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

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.ActiveJob;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.slack.NotifierRegistry;

import java.util.List;
import java.util.concurrent.locks.Lock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * The submit-time guards that skip a job because other work on its workstream
 * already makes it redundant: the stale-submission guard ({@code startedAfter})
 * and the in-flight refusal ({@value #REFUSE_IF_IN_FLIGHT}).
 *
 * <p><b>In-flight refusal.</b> A submission whose body sets
 * {@code "refuseIfInFlight": true} is skipped when its workstream already has a
 * job the controller accepted and has not finished — a {@code SUBMITTED} row
 * (pending, including one past the lost threshold) or a {@code STARTED} row
 * (running) in the {@link JobStatsStore}. It is meant for a standing workstream
 * whose job must never run twice at once, such as the goal-decomposition round:
 * two decomposition agents reading the same plan file the same tasks twice.</p>
 *
 * <p>The check and the job's own {@code SUBMITTED} row must be atomic, or two
 * submissions arriving together would both read "nothing in flight" and both
 * be accepted. {@link #submit} therefore runs every in-flight-refusing
 * submission, from workstream resolution through recording its row, under one
 * lock — the {@link BranchQueue}'s own reentrant lock, so a refusing submission
 * the queue replays while holding it cannot deadlock against one arriving over
 * HTTP — so the second of two such submissions always sees the first one's row.
 * Submissions that do not ask for the refusal never take the lock and are not
 * refused by it: the guarantee is between refusing submissions, which is what a
 * caller relying on it sends every time.</p>
 *
 * <p>The refusal fails closed: with no stats store the controller cannot see
 * what is in flight, so such a submission is rejected with an error rather than
 * accepted unchecked. There is no field that bypasses the refusal once asked
 * for.</p>
 */
final class InFlightSubmissionGuard {

    /** Request field that asks the controller to refuse the job while one is in flight. */
    static final String REFUSE_IF_IN_FLIGHT = "refuseIfInFlight";

    /** Skip reason reported when a job is already in flight on the workstream. */
    static final String IN_FLIGHT_REASON = "A job is already in flight on this workstream";

    /** Serialises every in-flight-refusing submission from its check to its recorded row. */
    private final Lock refusingSubmissions;

    /**
     * Creates the guard over the lock that serialises refusing submissions.
     *
     * @param refusingSubmissions a reentrant lock, shared with {@link BranchQueue#submissionLock()}
     */
    InFlightSubmissionGuard(Lock refusingSubmissions) {
        this.refusingSubmissions = refusingSubmissions;
    }

    /**
     * Runs a submission, holding the refusing-submission lock for its whole
     * length when the body asks for the in-flight refusal.
     *
     * @param body       the request body, or {@code null} when it could not be read
     * @param submission the submission path, given the body
     * @return the submission's response
     */
    Response submit(String body, Function<String, Response> submission) {
        if (!refusesIfInFlight(body)) return submission.apply(body);
        refusingSubmissions.lock();
        try {
            return submission.apply(body);
        } finally {
            refusingSubmissions.unlock();
        }
    }

    /**
     * Returns the response that ends a submission early because of other work
     * on its workstream, or {@code null} when the submission may proceed.
     *
     * @param body          the request body
     * @param startedAfter  the body's stale-submission timestamp, or {@code null} when absent;
     *                      read by the caller so the submit endpoint is where the key is consumed
     * @param workstreamId  the resolved workstream
     * @param store         the job stats store, or {@code null} when none is configured
     * @param notifiers     the notifiers, for the stale-submission guard
     * @param log           receives a line for each skip
     * @param errorResponse builds an error response from a message
     * @return a skip or error response, or {@code null} to continue
     */
    Response check(String body, String startedAfter, String workstreamId, JobStatsStore store,
                   NotifierRegistry notifiers, Consumer<String> log, Function<String, Response> errorResponse) {
        if (startedAfter != null && !startedAfter.isEmpty()) {
            try {
                long startedAfterMillis = Long.parseLong(startedAfter);
                if (notifiers.notifierFor(workstreamId).hasJobStartedAfter(workstreamId, startedAfterMillis)) {
                    log.accept("Skipping job submission — newer job exists on workstream "
                            + workstreamId + " (startedAfter=" + startedAfterMillis + ")");
                    return skipped("Newer job exists on this workstream", null);
                }
            } catch (NumberFormatException e) {
                log.accept("Invalid startedAfter value: " + startedAfter);
            }
        }
        if (!refusesIfInFlight(body)) return null;
        if (store == null) {
            return errorResponse.apply(REFUSE_IF_IN_FLIGHT + " needs the job stats store, and none is"
                    + " configured, so the jobs in flight on workstream " + workstreamId + " cannot be read");
        }
        String inFlight = inFlightJobId(store, workstreamId);
        if (inFlight == null) return null;
        log.accept("Skipping job submission — job " + inFlight + " is in flight on workstream " + workstreamId);
        return skipped(IN_FLIGHT_REASON + " (" + inFlight + ")", inFlight);
    }

    /**
     * Returns whether the body asks for the in-flight refusal.
     *
     * @param body the request body, or {@code null}
     * @return {@code true} when {@value #REFUSE_IF_IN_FLIGHT} is {@code true}
     */
    static boolean refusesIfInFlight(String body) {
        return JsonFieldExtractor.extractBoolean(body, REFUSE_IF_IN_FLIGHT);
    }

    /**
     * Returns a job on the workstream that is running or waiting to start.
     *
     * @param store        the job stats store
     * @param workstreamId the workstream to read
     * @return the id of a running job, else of a pending one, else {@code null}
     */
    private static String inFlightJobId(JobStatsStore store, String workstreamId) {
        List<ActiveJob> active = store.getActiveJobs(workstreamId);
        if (!active.isEmpty()) return active.get(0).jobId();
        List<PendingJob> pending = store.getPendingJobs(workstreamId);
        return pending.isEmpty() ? null : pending.get(0).jobId();
    }

    /**
     * Builds a skip response.
     *
     * @param reason       the skip reason
     * @param inFlightJob  the job in flight, or {@code null} when not applicable
     * @return a {@code 200} response with {@code skipped: true}
     */
    private static Response skipped(String reason, String inFlightJob) {
        String json = "{\"ok\":true,\"skipped\":true,\"reason\":\"" + JsonFieldExtractor.escapeJson(reason) + "\""
                + (inFlightJob == null ? "" : ",\"inFlightJobId\":\"" + JsonFieldExtractor.escapeJson(inFlightJob) + "\"")
                + "}";
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json", json);
    }
}
