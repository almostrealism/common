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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that a {@link SkippedSubmission} renders every member as a JSON value
 * of its own type, escapes what callers give it, and never loses its reason.
 */
public class SkippedSubmissionTest extends TestSuiteBase {

    /** JSON parser for the rendered answers. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Members keep their types, text needing escapes survives, and extending a
     * skip leaves the original as it was.
     *
     * @throws IOException if the answer is not valid JSON
     */
    @Test(timeout = 10000)
    public void membersAreTypedAndEscaped() throws IOException {
        SkippedSubmission plain = new SkippedSubmission("quoted \"reason\"");
        JsonNode json = MAPPER.readTree(plain.with("inFlight", true)
                .with("workstreamId", "ws\"1").with("inFlightJobIds", List.of("a", "b\\c")).toJson());

        assertTrue(json.get("ok").isBoolean() && json.get("ok").asBoolean());
        assertTrue(json.get("skipped").asBoolean());
        assertEquals("quoted \"reason\"", json.get("reason").asText());
        assertTrue(json.get("inFlight").isBoolean());
        assertEquals("ws\"1", json.get("workstreamId").asText());
        assertEquals("b\\c", json.get("inFlightJobIds").get(1).asText());
        assertFalse(plain.toJson(), plain.toJson().contains("inFlight"));
    }

    /**
     * A record merged into a skip adds its members without replacing the
     * skip's own reason, which a queue entry's empty one would otherwise do.
     *
     * @throws IOException if the answer is not valid JSON
     */
    @Test(timeout = 10000)
    public void mergedRecordKeepsTheSkipsReason() throws IOException {
        SkippedSubmission merged = new SkippedSubmission("queued behind other work")
                .withAll(MAPPER.createObjectNode().put("queueId", "q").putNull("reason"));
        JsonNode json = MAPPER.readTree(merged.toJson());

        assertEquals("queued behind other work", json.get("reason").asText());
        assertEquals("queued behind other work", merged.reason());
        assertEquals("q", json.get("queueId").asText());
        assertTrue(json.get("skipped").asBoolean());
    }

    /**
     * A single member is added by the same rule as a record: one the skip
     * already has is kept, so no caller can turn a skip into something else.
     *
     * @throws IOException if the answer is not valid JSON
     */
    @Test(timeout = 10000)
    public void aMemberTheSkipHasIsNotReplaced() throws IOException {
        SkippedSubmission skip = new SkippedSubmission("covered").with("reason", "other")
                .with("skipped", false).with("ok", List.of());
        JsonNode json = MAPPER.readTree(skip.toJson());

        assertEquals("covered", skip.reason());
        assertTrue(json.get("skipped").asBoolean());
        assertTrue(json.get("ok").asBoolean());
    }
}
