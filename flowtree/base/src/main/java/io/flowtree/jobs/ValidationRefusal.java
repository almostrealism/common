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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Why change validation refused a job's work: the rule that refused it, the
 * paths it refused, and the rule's own message.
 *
 * <p>A refused job ends {@code FAILED} with nothing committed, and its work is
 * kept only on a rescue branch. Without this record the reason exists only in
 * the session output on the agent host, so the next job on the branch cannot
 * know its change was already refused, and nobody can later say why. The
 * refusal therefore travels with the job: on its completion event and job
 * record, in its rescue commit's message, and to the next job dispatched on
 * the same branch.</p>
 *
 * <p>A refusal is a diagnosis, never a permission. Nothing that reads one
 * overrides the validation that produced it.</p>
 *
 * @param rule    the name of the rule that refused the work, e.g.
 *                {@code test-hiding audit (detect-test-hiding.sh)}
 * @param paths   the repository-relative paths the rule refused; empty when
 *                the rule refused the change as a whole (an infrastructure
 *                failure of the check, for instance)
 * @param message the rule's own explanation, as it reported it
 * @author Michael Murray
 */
public record ValidationRefusal(String rule, List<String> paths, String message) {

    /** The field under which a refusal travels on a completion-event body. */
    public static final String JSON_FIELD = "validationRefusal";

    /** Shared mapper for {@link #toJson()} and {@link #fromJson(String)}. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Creates a refusal, copying {@code paths} and treating {@code null} as empty.
     *
     * @param rule    the refusing rule
     * @param paths   the refused paths
     * @param message the rule's explanation
     */
    public ValidationRefusal {
        paths = paths == null ? List.of() : List.copyOf(paths);
        message = message == null ? "" : message;
    }

    /**
     * Describes the refusal in a few lines a person or an agent can act on:
     * the rule, then the refused paths, then the rule's message.
     *
     * @return the description
     */
    public String describe() {
        StringBuilder text = new StringBuilder("Refused by ").append(rule);
        if (paths.isEmpty()) {
            text.append(" (the change as a whole)");
        } else {
            text.append(" — refused paths: ").append(String.join(", ", paths));
        }
        String trimmed = message.strip();
        if (!trimmed.isEmpty()) {
            text.append("\n").append(trimmed);
        }
        return text.toString();
    }

    /**
     * Adds this refusal to {@code parent} under {@link #JSON_FIELD}.
     *
     * @param parent the object node, typically a completion event's
     */
    public void toJson(ObjectNode parent) {
        ObjectNode node = parent.putObject(JSON_FIELD);
        node.put("rule", rule);
        ArrayNode array = node.putArray("paths");
        paths.forEach(array::add);
        node.put("message", message);
    }

    /**
     * Returns this refusal as a standalone JSON object, the form stored in a
     * job record.
     *
     * @return the JSON object text
     */
    public String toJson() {
        ObjectNode root = MAPPER.createObjectNode();
        toJson(root);
        return root.get(JSON_FIELD).toString();
    }

    /**
     * Reads a refusal from JSON: either a standalone refusal object (as
     * {@link #toJson()} writes it) or an object carrying one under
     * {@link #JSON_FIELD} (a completion-event body).
     *
     * @param json the JSON text; {@code null} or blank yields {@code null}
     * @return the refusal, or {@code null} when there is none or it does not parse
     */
    public static ValidationRefusal fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode node = root.has(JSON_FIELD) ? root.get(JSON_FIELD) : root;
            if (node == null || !node.isObject() || !node.hasNonNull("rule")) return null;
            List<String> paths = new ArrayList<>();
            node.path("paths").forEach(path -> paths.add(path.asText()));
            return new ValidationRefusal(node.get("rule").asText(), paths,
                    node.path("message").asText(""));
        } catch (IOException e) {
            return null;
        }
    }
}
