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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.flowtree.workstream.Workstream;
import org.junit.Test;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * HTTP-level tests for the checks that refuse required labels, and a
 * deduplication mode, that could not be written unencoded in the job wire
 * format: in {@link FlowTreeApiEndpoint#handleSubmit}, and when a workstream's
 * default labels are registered or updated through
 * {@link WorkstreamRegistrationHandler}. The request's own labels are checked
 * before workstream resolution, so those tests need no registered workstream;
 * the labels a submission will apply, which may be workstream defaults, are
 * checked again once the workstream is resolved. No test needs a connected node.
 */
public class UnencodedFieldValidationTest extends FlowTreeApiSubmitTestBase {

    /** JSON parser for response bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A required-label value containing the entry separator is a 400 naming the label. */
    @Test(timeout = 10000)
    public void labelValueContainingEntrySeparatorIsRejected() throws IOException {
        assertRejected("{\"prompt\":\"Fix the bug.\",\"requiredLabels\":{\"platform\":\"macos::x\"}}",
                "req.platform");
    }

    /** A required-label value ending in a colon or a backslash is a 400 naming the label. */
    @Test(timeout = 10000)
    public void labelValueEndingInSeparatorCharacterIsRejected() throws IOException {
        assertRejected("{\"prompt\":\"Fix the bug.\",\"requiredLabels\":{\"platform\":\"macos:\"}}",
                "req.platform");
        assertRejected("{\"prompt\":\"Fix the bug.\",\"requiredLabels\":{\"platform\":\"macos\\\\\"}}",
                "req.platform");
    }

    /** A required-label key containing the key/value separator is a 400 naming the key. */
    @Test(timeout = 10000)
    public void labelKeyContainingKeyValueSeparatorIsRejected() throws IOException {
        assertRejected("{\"prompt\":\"Fix the bug.\",\"requiredLabels\":{\"plat:=form\":\"macos\"}}",
                "req.plat:=form");
    }

    /** A deduplication mode containing the entry separator is a 400 naming the field. */
    @Test(timeout = 10000)
    public void deduplicationModeContainingEntrySeparatorIsRejected() throws IOException {
        assertRejected("{\"prompt\":\"Fix the bug.\",\"deduplicationMode\":\"local::x\"}",
                "deduplicationMode");
    }

    /** A shell-command submission's labels are checked in the same way. */
    @Test(timeout = 10000)
    public void shellCommandLabelContainingEntrySeparatorIsRejected() throws IOException {
        assertRejected("{\"command\":\"ls\",\"requiredLabels\":{\"platform\":\"macos::x\"}}",
                "req.platform");
    }

    /**
     * Ordinary labels and a known deduplication mode pass the check. No
     * workstream is registered, so the submission still fails, but with a
     * different error, which shows the check itself did not fire.
     */
    @Test(timeout = 10000)
    public void ordinaryLabelsAndModeAreNotRejected() throws IOException {
        String body = "{\"prompt\":\"Fix the bug.\",\"requiredLabels\":{\"platform\":\"macos\"},"
                + "\"deduplicationMode\":\"local\"}";
        HttpURLConnection conn = openPost("/api/submit", body);
        assertEquals(400, conn.getResponseCode());
        JsonNode response = MAPPER.readTree(readErrorBody(conn));
        assertFalse(response.get("error").asText().contains("unencoded"));
    }

    /**
     * A registration whose default label could not be written unencoded is
     * refused without registering anything, and the same registration with an
     * ordinary label succeeds and keeps it.
     */
    @Test(timeout = 10000)
    public void registrationRefusesUnencodableLabel() throws IOException {
        assertRejected("/api/workstreams",
                "{\"defaultBranch\":\"feature/labels\",\"requiredLabels\":{\"platform\":\"macos::x\"}}",
                "req.platform");
        assertTrue(notifier.getWorkstreams().isEmpty());

        HttpURLConnection conn = openPost("/api/workstreams",
                "{\"defaultBranch\":\"feature/labels\",\"requiredLabels\":{\"platform\":\"macos\"}}");
        assertEquals(200, conn.getResponseCode());
        Workstream registered = notifier.getWorkstreams().values().iterator().next();
        assertEquals(Map.of("platform", "macos"), registered.getRequiredLabels());
    }

    /**
     * An update whose default label could not be written unencoded is refused
     * before any field changes, and an ordinary label is then applied.
     */
    @Test(timeout = 10000)
    public void updateRefusesUnencodableLabelBeforeChangingAnything() throws IOException {
        Workstream workstream = new Workstream(null, "labels");
        workstream.setDefaultBranch("feature/labels");
        workstream.setPlanningDocument("docs/original.md");
        notifier.registerWorkstream(workstream);
        String path = "/api/workstreams/" + workstream.getWorkstreamId() + "/update";

        assertRejected(path, "{\"planningDocument\":\"docs/changed.md\","
                + "\"requiredLabels\":{\"platform\":\"macos:\"}}", "req.platform");
        assertEquals("docs/original.md", workstream.getPlanningDocument());
        assertNull(workstream.getRequiredLabels());

        assertEquals(200, openPost(path, "{\"requiredLabels\":{\"platform\":\"macos\"}}").getResponseCode());
        assertEquals(Map.of("platform", "macos"), workstream.getRequiredLabels());
    }

    /**
     * A workstream default label that never passed the registration check, such
     * as one loaded from configuration, is refused with a 400 when a submission
     * without its own labels would apply it, for coding and shell-command jobs
     * alike, instead of failing when the label reaches the job factory.
     */
    @Test(timeout = 10000)
    public void unencodableWorkstreamDefaultLabelIsRejected() throws IOException {
        Workstream workstream = new Workstream(null, "labels");
        workstream.setDefaultBranch("feature/labels");
        workstream.setRequiredLabels(Map.of("platform", "macos::x"));
        notifier.registerWorkstream(workstream);
        String id = workstream.getWorkstreamId();

        assertRejected("{\"workstreamId\":\"" + id + "\",\"prompt\":\"Fix the bug.\"}", "req.platform");
        assertRejected("{\"workstreamId\":\"" + id + "\",\"command\":\"ls\"}", "req.platform");
    }

    /**
     * A submission's own ordinary labels take precedence over an unencodable
     * workstream default, so that default is never applied and does not cause
     * a refusal; the submission fails later for an unrelated reason.
     */
    @Test(timeout = 10000)
    public void submissionLabelsOverrideUnencodableWorkstreamDefault() throws IOException {
        Workstream workstream = new Workstream(null, "labels");
        workstream.setDefaultBranch("feature/labels");
        workstream.setRequiredLabels(Map.of("platform", "macos::x"));
        notifier.registerWorkstream(workstream);

        HttpURLConnection conn = openPost("/api/submit", "{\"workstreamId\":\"" + workstream.getWorkstreamId()
                + "\",\"prompt\":\"Fix the bug.\",\"requiredLabels\":{\"platform\":\"macos\"}}");
        assertEquals(400, conn.getResponseCode());
        String error = MAPPER.readTree(readErrorBody(conn)).get("error").asText();
        assertFalse(error, error.contains("unencoded"));
    }

    /**
     * Posts {@code body} to the submit endpoint and asserts a 400 whose error
     * names {@code name} and explains that it cannot be written unencoded.
     *
     * @param body the submission JSON
     * @param name the label or field the error must name
     * @throws IOException if the request fails
     */
    private void assertRejected(String body, String name) throws IOException {
        assertRejected("/api/submit", body, name);
    }

    /**
     * Posts {@code body} to {@code path} and asserts a 400 whose error names
     * {@code name} and explains that it cannot be written unencoded.
     *
     * @param path the endpoint path
     * @param body the request JSON
     * @param name the label or field the error must name
     * @throws IOException if the request fails
     */
    private void assertRejected(String path, String body, String name) throws IOException {
        HttpURLConnection conn = openPost(path, body);
        assertEquals(400, conn.getResponseCode());
        JsonNode response = MAPPER.readTree(readErrorBody(conn));
        assertFalse(response.get("ok").asBoolean());
        String error = response.get("error").asText();
        assertTrue("error must name '" + name + "': " + error, error.contains("'" + name + "'"));
        assertTrue("error must explain the refusal: " + error, error.contains("unencoded"));
    }
}
