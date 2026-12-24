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

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import org.almostrealism.io.JsonString;

/**
 * A submission the controller accepted but did not dispatch, and the record of
 * it returned to the submitter: {@code ok: true} and {@code skipped: true} with
 * the {@code reason}, followed by whatever further members describe the skip
 * (the jobs in flight on the branch, the workstream that owns it, whether the
 * branch settled).
 *
 * <p>This is the one rendering of the submit endpoint's skip answer, the
 * counterpart of {@link AcceptedSubmission}: every path that ends a submission
 * without a job builds one rather than concatenating its own.</p>
 *
 * @param reason  why nothing was dispatched
 * @param members further JSON members, each led by a comma, or {@code ""}
 */
public record SkippedSubmission(String reason, String members) {

    /**
     * Creates a skip with no members beyond the reason.
     *
     * @param reason why nothing was dispatched
     */
    public SkippedSubmission(String reason) {
        this(reason, "");
    }

    /**
     * Returns this skip with one more member.
     *
     * @param name      the member name
     * @param jsonValue the member's value, already rendered as JSON
     * @return the extended skip
     */
    public SkippedSubmission with(String name, String jsonValue) {
        return new SkippedSubmission(reason, members + "," + new JsonString(name) + ":" + jsonValue);
    }

    /**
     * Renders the record returned for the submission.
     *
     * @return a JSON object with {@code ok}, {@code skipped}, {@code reason} and the further members
     */
    public String toJson() {
        return "{\"ok\":true,\"skipped\":true,\"reason\":" + new JsonString(reason) + members + "}";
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
