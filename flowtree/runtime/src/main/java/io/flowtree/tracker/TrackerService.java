/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.tracker;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.github.PullRequest;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The task tracker, as the controller reaches it over its REST API.
 *
 * <p>The tracker runs on the controller's own network and is not reachable
 * from CI, so the controller both answers questions about it on CI's behalf
 * and acts on it itself. The rules that decide which tasks a request concerns
 * (what is claimable, what is awaiting close-out) live in the tracker; this
 * type only carries requests and replies.</p>
 */
public class TrackerService {

    /** JSON parser and builder for request and reply bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Connect timeout, in milliseconds, of every request. */
    private static final int CONNECT_TIMEOUT_MILLIS = 5000;

    /**
     * Deadline, in milliseconds, for a whole request with no deadline of its
     * own: connecting, sending, and reading every byte of the reply.
     */
    private static final int REQUEST_DEADLINE_MILLIS = 15000;

    /**
     * Deadline, in milliseconds, for the whole of {@link #openBacklogTasks}.
     * It is answered inside a GitHub webhook delivery, which GitHub abandons
     * after ten seconds, so the lookup gives up well before that, however
     * slowly the tracker trickles its reply.
     */
    static final int BACKLOG_TIMEOUT_MILLIS = 2000;

    /** The tracker's page limit for task listings. */
    static final int PAGE_LIMIT = 200;

    /** The tracker's base URL without a trailing slash, e.g. {@code http://ar-tracker:8030}. */
    private final String baseUrl;

    /** The tracker's bearer token, or {@code null} when it runs without one. */
    private final String authToken;

    /** Sends the requests, over HTTP/1.1 so no protocol upgrade is attempted. */
    private final HttpClient client;

    /**
     * Creates a client for the tracker at {@code baseUrl}.
     *
     * @param baseUrl   the tracker's base URL
     * @param authToken the tracker's bearer token, or {@code null}/empty when it has none
     */
    public TrackerService(String baseUrl, String authToken) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.authToken = authToken == null || authToken.isEmpty() ? null : authToken;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofMillis(CONNECT_TIMEOUT_MILLIS))
                .build();
    }

    /**
     * An HTTP reply from the tracker.
     *
     * @param status the HTTP status code
     * @param body   the response body, empty when there was none
     */
    public record Reply(int status, String body) {

        /**
         * Reads a JSON array of strings from the body, requiring a successful status.
         *
         * @param field the body member holding the array; a missing member reads as empty
         * @return the array's elements
         * @throws IOException when the status is an error or the body is not JSON
         */
        List<String> strings(String field) throws IOException {
            List<String> values = new ArrayList<>();
            json().path(field).forEach(v -> values.add(v.asText()));
            return values;
        }

        /**
         * Parses the body as JSON, requiring a successful status.
         *
         * @return the parsed body
         * @throws IOException when the status is an error or the body is not JSON
         */
        JsonNode json() throws IOException {
            if (status >= 400) {
                throw new IOException("tracker returned HTTP " + status + ": " + body);
            }
            return MAPPER.readTree(body);
        }
    }

    /**
     * A tracker task as a headline: enough to name it in a message.
     *
     * @param id    the task id
     * @param title the task title
     */
    public record TaskHeadline(String id, String title) { }

    /**
     * One page of task headlines, with how many tasks matched in all.
     *
     * @param tasks the tasks on the page
     * @param total how many tasks matched, at least {@code tasks.size()}
     */
    public record TaskHeadlines(List<TaskHeadline> tasks, int total) {

        /**
         * Returns how many matching tasks the page leaves out.
         *
         * @return the number of tasks not on the page, never negative
         */
        public int omitted() {
            return Math.max(0, total - tasks.size());
        }
    }

    /**
     * What became of the branch a claimed task was linked to, as the tracker
     * names it in a close-out.
     */
    public enum CloseOutOutcome {
        /** The branch's pull request merged: the task is finished. */
        MERGED("merged"),
        /** The branch's pull request was closed without merging: the task is declined. */
        CLOSED("closed");

        /** The outcome's name in the tracker API. */
        private final String wireName;

        /**
         * Creates an outcome with its name in the tracker API.
         *
         * @param wireName the outcome's name in the tracker API
         */
        CloseOutOutcome(String wireName) {
            this.wireName = wireName;
        }

        /**
         * Returns what a branch's pull requests mean for the tasks linked to it.
         *
         * <p>A merge anywhere on the branch finishes the work, even when another
         * pull request was closed along the way. A branch is only declined when
         * nothing on it is still open: a closed pull request beside an open one
         * usually means the work moved to the new one.</p>
         *
         * @param prs the branch's pull requests, or {@code null} when they could not be listed
         * @return the outcome, or {@code null} when none is known yet
         */
        public static CloseOutOutcome of(List<PullRequest> prs) {
            if (prs == null) return null;
            if (prs.stream().anyMatch(PullRequest::isMerged)) return MERGED;
            if (prs.stream().anyMatch(PullRequest::isOpen)) return null;
            if (prs.stream().anyMatch(PullRequest::isClosedUnmerged)) return CLOSED;
            return null;
        }

        /**
         * Returns the outcome's name in the tracker API.
         *
         * @return {@code "merged"} or {@code "closed"}
         */
        public String wireName() {
            return wireName;
        }
    }

    /**
     * What became of a branch, as a close-out reports it: the outcome and, for
     * a merge, when the work merged. The merge time lets the tracker leave open
     * a task someone reopened after that merge.
     *
     * @param outcome  what became of the branch's pull requests
     * @param mergedAt the latest merge time among them, or {@code null} when
     *                 none merged or no merge time could be read
     */
    public record BranchOutcome(CloseOutOutcome outcome, Instant mergedAt) {

        /**
         * Returns what a branch's pull requests mean for the tasks linked to it,
         * as {@link CloseOutOutcome#of} decides, with the latest merge time on
         * the branch.
         *
         * @param prs the branch's pull requests, or {@code null} when they could not be listed
         * @return the branch's outcome, or {@code null} when none is known yet
         */
        public static BranchOutcome of(List<PullRequest> prs) {
            CloseOutOutcome outcome = CloseOutOutcome.of(prs);
            if (outcome == null) return null;
            return new BranchOutcome(outcome, prs.stream().map(PullRequest::mergedAt)
                    .filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null));
        }

        /**
         * Reports whether the branch's work merged.
         *
         * @return {@code true} for a {@link CloseOutOutcome#MERGED} outcome
         */
        public boolean isMerged() {
            return outcome == CloseOutOutcome.MERGED;
        }
    }

    /**
     * Sends {@code GET} for a path, with its query string already encoded.
     *
     * @param pathAndQuery the path below the base URL, e.g. {@code /v1/claimable?project=...}
     * @return the tracker's reply
     * @throws IOException when the tracker cannot be reached
     */
    public Reply get(String pathAndQuery) throws IOException {
        return send("GET", pathAndQuery, null, REQUEST_DEADLINE_MILLIS);
    }

    /**
     * Sends {@code POST} with a JSON body.
     *
     * @param path the path below the base URL
     * @param body the JSON body
     * @return the tracker's reply
     * @throws IOException when the tracker cannot be reached
     */
    public Reply post(String path, JsonNode body) throws IOException {
        return send("POST", path, MAPPER.writeValueAsString(body), REQUEST_DEADLINE_MILLIS);
    }

    /**
     * Claims the next ready task of a release for a workstream, through the
     * tracker's {@code POST /v1/claim}. Which task is next, and whether any is
     * claimable at all, is decided by the tracker; the reply is returned as the
     * tracker sent it, {@code {"ok":true,"task":{...}|null}} on success.
     *
     * @param project      the project name
     * @param release      the release name within the project
     * @param workstreamId the workstream the claimed task is linked to
     * @return the tracker's reply
     * @throws IOException when the tracker cannot be reached
     */
    public Reply claim(String project, String release, String workstreamId) throws IOException {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("project", project);
        body.put("release", release);
        body.put("workstream_id", workstreamId);
        return post("/v1/claim", body);
    }

    /**
     * Lists the workstreams linked to a claimed task that is still open and
     * ready, i.e. the branches whose outcome has yet to be applied.
     *
     * @return the workstream ids
     * @throws IOException when the tracker cannot be reached or refuses
     */
    public List<String> workstreamsAwaitingCloseOut() throws IOException {
        return get("/v1/close-out").strings("workstream_ids");
    }

    /**
     * Applies a branch's outcome to the claimed tasks linked to a workstream.
     * The tracker changes only tasks still open and ready, so repeating a
     * close-out changes nothing. With the merge time, a merge leaves open a
     * task that was closed before and changed after that merge: someone
     * reopened it knowing the branch had merged.
     *
     * @param workstreamId the workstream whose branch reached the outcome
     * @param branch       what became of the branch, with its merge time when known
     * @return the ids of the tasks changed
     * @throws IOException when the tracker cannot be reached or refuses
     */
    public List<String> closeOut(String workstreamId, BranchOutcome branch) throws IOException {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("workstream_id", workstreamId);
        body.put("outcome", branch.outcome().wireName());
        if (branch.mergedAt() != null) body.put("merged_at", branch.mergedAt().toString());
        return post("/v1/close-out", body).strings("task_ids");
    }

    /**
     * Lists the open tasks in the {@code backlog} stage that are still linked
     * to a workstream. Close-out only touches ready tasks, so these are the
     * linked tasks a finished branch leaves behind: each has to be closed, or
     * unlinked so it can be picked up afresh.
     *
     * <p>The lookup is answered within a webhook delivery, so it is one
     * request bounded by {@link #BACKLOG_TIMEOUT_MILLIS}, not a walk through
     * every page: past the first {@link #PAGE_LIMIT} tasks the result reports
     * how many it left out.</p>
     *
     * @param workstreamId the workstream the tasks are linked to
     * @return the first page of tasks, with the number that matched in all
     * @throws IOException when the tracker cannot be reached in time, refuses,
     *                     or answers without a {@code tasks} array (an empty
     *                     body must not read as "no linked tasks")
     */
    public TaskHeadlines openBacklogTasks(String workstreamId) throws IOException {
        return openLinkedTasks(workstreamId, "&stage=backlog");
    }

    /**
     * Lists the open tasks linked to a workstream, in any stage: the work the
     * tracker says that workstream is the home of. Bounded the same way as
     * {@link #openBacklogTasks}.
     *
     * @param workstreamId the workstream the tasks are linked to
     * @return the first page of tasks, with the number that matched in all
     * @throws IOException when the tracker cannot be reached in time, refuses,
     *                     or answers without a {@code tasks} array
     */
    public TaskHeadlines openLinkedTasks(String workstreamId) throws IOException {
        return openLinkedTasks(workstreamId, "");
    }

    /**
     * Lists the open tasks linked to a workstream, narrowed by an extra query.
     *
     * @param workstreamId the workstream the tasks are linked to
     * @param extraQuery   further query parameters, each starting with {@code &}
     * @return the first page of tasks, with the number that matched in all
     * @throws IOException when the tracker cannot be reached in time, refuses,
     *                     or answers without a {@code tasks} array
     */
    private TaskHeadlines openLinkedTasks(String workstreamId, String extraQuery) throws IOException {
        JsonNode reply = send("GET", "/v1/tasks?workstream_id="
                + URLEncoder.encode(workstreamId, StandardCharsets.UTF_8)
                + extraQuery + "&status=open&fields=headlines&limit=" + PAGE_LIMIT,
                null, BACKLOG_TIMEOUT_MILLIS).json();
        if (!reply.path("tasks").isArray()) {
            throw new IOException("tracker reply to the linked-task listing has no tasks array");
        }
        List<TaskHeadline> tasks = new ArrayList<>();
        for (JsonNode task : reply.path("tasks")) {
            tasks.add(new TaskHeadline(task.path("id").asText(), task.path("title").asText("")));
        }
        return new TaskHeadlines(List.copyOf(tasks), Math.max(tasks.size(), reply.path("total").asInt(0)));
    }

    /**
     * Sends one request and reads the whole reply, all within one deadline.
     * The deadline is absolute, not a per-read inactivity timeout: a tracker
     * that sends its reply a few bytes at a time still cannot hold the caller
     * past it, and the abandoned exchange is cancelled.
     *
     * @param method         HTTP method
     * @param path           path below the base URL
     * @param body           JSON body, or {@code null} for none
     * @param deadlineMillis how long the whole exchange may take
     * @return the reply
     * @throws IOException when the tracker cannot be reached, or does not
     *                     answer in full before the deadline
     */
    private Reply send(String method, String path, String body, int deadlineMillis) throws IOException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofMillis(deadlineMillis))
                .header("Accept", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (body != null) request.header("Content-Type", "application/json");
        if (authToken != null) request.header("Authorization", "Bearer " + authToken);
        CompletableFuture<HttpResponse<String>> exchange = client.sendAsync(request.build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            HttpResponse<String> response = exchange.get(deadlineMillis, TimeUnit.MILLISECONDS);
            return new Reply(response.statusCode(), response.body() == null ? "" : response.body());
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new HttpTimeoutException("tracker did not answer " + method + " " + path
                    + " within " + deadlineMillis + " ms");
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("interrupted waiting for the tracker");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException("tracker request failed: " + cause, cause);
        }
    }
}
