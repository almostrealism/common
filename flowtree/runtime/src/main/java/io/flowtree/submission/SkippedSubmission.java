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

package io.flowtree.submission;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;

import java.util.List;

/**
 * A submission the controller accepted but did not dispatch, and the record of
 * it returned to the submitter: {@code ok: true} and {@code skipped: true} with
 * the {@code reason}, followed by whatever further members describe the skip
 * (the jobs in flight on the branch, the workstream that owns it, whether the
 * review loop settled, the queue entry the work waits in).
 *
 * <p>This is the one rendering of the submit endpoint's skip answer, the
 * counterpart of {@link AcceptedSubmission}: every answer with
 * {@code skipped: true} is one. A refusal ({@code ok: false}) is not a skip, and
 * neither is the queueing of a submission that asked to queue, which got what it
 * asked for. Members are given as values, never as rendered
 * JSON, so no caller escapes or concatenates its own. Instances are immutable;
 * each {@code with} method returns an extended copy, and none replaces a member
 * the skip already has, so an answer never loses its {@code skipped} or its
 * {@code reason}.</p>
 */
public final class SkippedSubmission {

    /** The answer: {@code ok}, {@code skipped}, {@code reason} and the further members. */
    private final ObjectNode json;

    /**
     * Creates a skip with no members beyond the reason.
     *
     * @param reason why nothing was dispatched
     */
    public SkippedSubmission(String reason) {
        this(JsonFieldExtractor.MAPPER.createObjectNode()
                .put("ok", true).put("skipped", true).put("reason", reason));
    }

    /**
     * Creates a skip over an answer already built.
     *
     * @param json the answer, owned by the new instance
     */
    private SkippedSubmission(ObjectNode json) {
        this.json = json;
    }

    /** Returns why nothing was dispatched. */
    public String reason() {
        return json.path("reason").asText();
    }

    /**
     * Returns this skip with one more member.
     *
     * @param name  the member name
     * @param value the member's value
     * @return the extended skip
     */
    public SkippedSubmission with(String name, boolean value) {
        return withAll(JsonFieldExtractor.MAPPER.createObjectNode().put(name, value));
    }

    /**
     * Returns this skip with one more member.
     *
     * @param name  the member name
     * @param value the member's value
     * @return the extended skip
     */
    public SkippedSubmission with(String name, String value) {
        return withAll(JsonFieldExtractor.MAPPER.createObjectNode().put(name, value));
    }

    /**
     * Returns this skip with one more member, an array of strings.
     *
     * @param name   the member name
     * @param values the array's elements
     * @return the extended skip
     */
    public SkippedSubmission with(String name, List<String> values) {
        ObjectNode member = JsonFieldExtractor.MAPPER.createObjectNode();
        ArrayNode array = member.putArray(name);
        values.forEach(value -> array.add(value));
        return withAll(member);
    }

    /**
     * Returns this skip with every member of {@code members} it does not have
     * already, so a record describing what was skipped (a queue entry) cannot
     * replace the skip's own {@code reason}.
     *
     * @param members the further members
     * @return the extended skip
     */
    public SkippedSubmission withAll(ObjectNode members) {
        ObjectNode extended = members.deepCopy();
        extended.setAll(json);
        return new SkippedSubmission(extended);
    }

    /**
     * Renders the record returned for the submission.
     *
     * @return a JSON object with {@code ok}, {@code skipped}, {@code reason} and the further members
     */
    public String toJson() {
        return json.toString();
    }

    /**
     * Returns the {@code 200} response carrying {@link #toJson()}.
     *
     * @return the response
     */
    public Response toResponse() {
        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json", toJson());
    }
}
