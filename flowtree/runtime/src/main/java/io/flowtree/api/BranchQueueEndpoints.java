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
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Method;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;

import java.util.List;

/**
 * The HTTP surface of the {@link BranchQueue}: what is queued on each branch,
 * and the owner's and orchestrators' withdrawal and release of an entry.
 *
 * <ul>
 *   <li>{@code GET /api/queue} — every live entry, with its position and what it waits on.</li>
 *   <li>{@code GET /api/queue/{queueId}} — one entry, in whatever state it is.</li>
 *   <li>{@code GET /api/workstreams/{id}/jobs/queued} — the live entries of one workstream,
 *       beside {@code .../jobs/active} and {@code .../jobs/pending}.</li>
 *   <li>{@code GET /api/jobs/{queueId}} — a queue entry asked for as a job, so a job lookup
 *       with the id a queued submission returned reports it as queued, then as started with
 *       the id of the job it became.</li>
 *   <li>{@code POST /api/queue/{queueId}/withdraw} and {@code .../release}, with
 *       {@code requestedBy} and {@code reason} — see {@link BranchQueue#withdraw} and
 *       {@link BranchQueue#release}.</li>
 * </ul>
 *
 * <p>Like every controller route, these trust the network; the caller identity is
 * enforced at the token boundary in front of it, where ar-manager offers withdrawal and
 * release only to the owner and to dispatch-capable orchestrators, never to a coding
 * agent, and records each call in its action log. The controller records who asked and
 * why on the entry itself.</p>
 */
final class BranchQueueEndpoints {

    /** The path prefix of the queue routes. */
    private static final String QUEUE_PATH = "/api/queue";

    /** The route suffix, under a workstream, listing its queued entries. */
    private static final String QUEUED_SUFFIX = "/jobs/queued";

    /** The queue served. */
    private final BranchQueue queue;

    /** Reads a request body. */
    private final RequestBodyReader bodyReader;

    /**
     * Creates the routes over a queue.
     *
     * @param queue      the queue
     * @param bodyReader reads a request body
     */
    BranchQueueEndpoints(BranchQueue queue, RequestBodyReader bodyReader) {
        this.queue = queue;
        this.bodyReader = bodyReader;
    }

    /**
     * Answers a request when it is one of the queue routes.
     *
     * @param method  the request method
     * @param uri     the request path
     * @param session the request
     * @return the response, or {@code null} when the request is not a queue route
     */
    Response handleIfMatches(Method method, String uri, IHTTPSession session) {
        if (Method.GET.equals(method)) {
            if (QUEUE_PATH.equals(uri)) {
                return ok("{\"ok\":true,\"entries\":" + array(queue.render(e -> true)) + "}");
            }
            if (uri.startsWith("/api/workstreams/") && uri.endsWith(QUEUED_SUFFIX)) {
                String workstreamId = uri.substring("/api/workstreams/".length(),
                        uri.length() - QUEUED_SUFFIX.length());
                return ok(array(queue.render(e -> workstreamId.equals(e.workstreamId()))));
            }
            if (uri.startsWith(QUEUE_PATH + "/")) {
                String json = queue.entryJson(uri.substring(QUEUE_PATH.length() + 1));
                return json == null ? status(Response.Status.NOT_FOUND, error("No such queue entry")) : ok(json);
            }
            if (uri.startsWith("/api/jobs/") && uri.indexOf('/', "/api/jobs/".length()) < 0) {
                String json = queue.entryJson(uri.substring("/api/jobs/".length()));
                return json == null ? null : ok(json);
            }
            return null;
        }
        if (!Method.POST.equals(method) || !uri.startsWith(QUEUE_PATH + "/")) return null;
        String rest = uri.substring(QUEUE_PATH.length() + 1);
        int slash = rest.indexOf('/');
        if (slash < 0) return null;
        String queueId = rest.substring(0, slash);
        String action = rest.substring(slash + 1);
        if (!"withdraw".equals(action) && !"release".equals(action)) return null;
        String body = bodyReader.read(session);
        String requestedBy = body == null ? null : JsonFieldExtractor.extractString(body, "requestedBy");
        String reason = body == null ? null : JsonFieldExtractor.extractString(body, "reason");
        BranchQueue.Outcome outcome = "withdraw".equals(action)
                ? queue.withdraw(queueId, requestedBy, reason)
                : queue.release(queueId, requestedBy, reason);
        String entry = outcome.entry() == null ? "null" : outcome.entry().toJson(0, null).toString();
        String json = outcome.error() == null
                ? "{\"ok\":true,\"entry\":" + entry + "}"
                : "{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(outcome.error()) + "\",\"entry\":"
                        + entry + "}";
        return status(Response.Status.lookup(outcome.status()), json);
    }

    /** Joins rendered JSON objects into an array. */
    private static String array(List<String> objects) {
        return "[" + String.join(",", objects) + "]";
    }

    /** An error body. */
    private static String error(String message) {
        return "{\"ok\":false,\"error\":\"" + JsonFieldExtractor.escapeJson(message) + "\"}";
    }

    /** A {@code 200} JSON response. */
    private static Response ok(String json) {
        return status(Response.Status.OK, json);
    }

    /** A JSON response with the given status. */
    private static Response status(Response.Status status, String json) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json", json);
    }
}
