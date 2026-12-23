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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.jobs.ValidationRefusal;

import java.time.Instant;

/**
 * A failed job whose work was rescued and is waiting for a person to
 * accept or discard it, as {@link JobOutcomeRecords#rescues(String)} reports it.
 *
 * @param jobId           the failed job
 * @param targetBranch    the branch the job worked on
 * @param rescueRef       where the work is: a {@code rescue/<jobId>} branch,
 *                        the controller's patch path, or a path on the agent host
 * @param failedAt        when the job completed
 * @param refusal         why change validation refused the work, or
 *                        {@code null} when the job failed for another reason
 * @param laterSuccess    whether a job succeeded on the branch after this one,
 *                        so the rescued work may have been redone or dropped
 * @author Michael Murray
 */
public record RescuedJob(String jobId, String targetBranch, String rescueRef, Instant failedAt,
                         ValidationRefusal refusal, boolean laterSuccess) {

    /**
     * Returns this rescue as a JSON object.
     *
     * @return the JSON object text
     */
    public String toJson() {
        ObjectNode node = JsonFieldExtractor.MAPPER.createObjectNode();
        node.put("jobId", jobId);
        node.put("targetBranch", targetBranch);
        node.put("rescueRef", rescueRef);
        node.put("failedAt", failedAt == null ? null : failedAt.toString());
        node.put("laterSuccess", laterSuccess);
        if (refusal != null) refusal.toJson(node);
        return node.toString();
    }
}
