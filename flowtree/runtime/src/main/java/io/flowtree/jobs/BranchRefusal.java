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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;

import java.util.function.Function;

/**
 * The change-validation refusal that stands on a branch: an earlier job on
 * the branch had its work refused by change validation, and no job has
 * succeeded on the branch since.
 *
 * <p>A refused job's work is not committed, so the next job on the branch
 * starts from the same tree and, given the same task, tends to make the same
 * change, which is refused again. The controller keeps each refusal with the
 * job's record and answers {@code GET /api/workstreams/{id}/refusal} with the
 * one that stands; this class reads it through the job's workstream URL and
 * renders it for {@link InstructionPromptBuilder#setBranchRefusal(String)}, so
 * the next job avoids the refused change or reports itself blocked.</p>
 *
 * <p>Reading is best-effort: an unreachable controller, an unknown workstream
 * or an unparseable answer all mean no refusal stands. Nothing here offers a
 * way to apply the refused work; the refusal is a diagnosis, not a
 * permission.</p>
 *
 * @param jobId   the job whose work was refused
 * @param refusal why it was refused
 * @author Michael Murray
 * @see ValidationRefusal
 */
public record BranchRefusal(String jobId, ValidationRefusal refusal) {

    /** The controller route, under a workstream, that answers with the standing refusal. */
    public static final String ROUTE_SUFFIX = "/refusal";

    /**
     * Reads the refusal standing on the branch of the workstream behind
     * {@code workstreamUrl}.
     *
     * @param workstreamUrl the job's resolved workstream URL, or {@code null}
     * @return the standing refusal, or {@code null} when none stands or it
     *         cannot be read
     */
    public static BranchRefusal fetch(String workstreamUrl) {
        return fetch(workstreamUrl, WorkspaceResolver::readFromController);
    }

    /**
     * Reads the standing refusal with an explicit reader.
     *
     * @param workstreamUrl the job's resolved workstream URL, or {@code null}
     * @param reader        returns the body at a URL, or {@code null}
     * @return the standing refusal, or {@code null}
     */
    static BranchRefusal fetch(String workstreamUrl, Function<String, String> reader) {
        String base = WorkspaceResolver.extractControllerBaseUrl(workstreamUrl);
        String workstreamId = WorkspaceResolver.extractWorkstreamId(workstreamUrl);
        if (base == null || workstreamId == null) return null;
        return fromJson(reader.apply(base + "/api/workstreams/" + workstreamId + ROUTE_SUFFIX));
    }

    /**
     * Parses the controller's answer: {@code {"refused":true,"jobId":...,
     * "validationRefusal":{...}}} when a refusal stands.
     *
     * @param body the response body, or {@code null}
     * @return the refusal, or {@code null} when none stands
     */
    static BranchRefusal fromJson(String body) {
        if (body == null || !JsonFieldExtractor.extractBoolean(body, "refused")) return null;
        ValidationRefusal refusal = ValidationRefusal.fromJson(body);
        return refusal == null ? null
                : new BranchRefusal(JsonFieldExtractor.extractString(body, "jobId"), refusal);
    }

    /**
     * Returns the controller's answer for this standing refusal, the form
     * {@link #fromJson(String)} reads.
     *
     * @return the JSON object text
     */
    public String toJson() {
        ObjectNode root = JsonFieldExtractor.MAPPER.createObjectNode();
        root.put("refused", true);
        root.put("jobId", jobId);
        refusal.toJson(root);
        return root.toString();
    }

    /**
     * Renders the refusal for the next job's prompt.
     *
     * @return the rendered refusal
     */
    public String render() {
        return "Change validation refused the work of an earlier job on this branch ("
                + (jobId == null ? "job id unknown" : "job " + jobId) + "), so none of it was"
                + " committed, and no job has succeeded on the branch since.\n\n"
                + refusal.describe();
    }

    /**
     * Reads and renders the refusal standing on the branch behind
     * {@code workstreamUrl}.
     *
     * @param workstreamUrl the job's resolved workstream URL, or {@code null}
     * @return the rendered refusal, or {@code null} when none stands
     */
    public static String renderStanding(String workstreamUrl) {
        BranchRefusal standing = fetch(workstreamUrl);
        return standing == null ? null : standing.render();
    }
}
