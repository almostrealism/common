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

import io.flowtree.github.ReviewThreadListing;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link ReviewThread}, driven by the shared fixture
 * {@code tools/ci/testdata/review-thread-cases.json} so that the answered rule
 * here and in the two Python implementations cannot drift apart. The fixture's
 * cases are the reason the rule exists: the owner's own comments are never
 * answered by being the owner's, since agents post through the same account.
 */
public class ReviewThreadTest extends TestSuiteBase {

    /** Builds fixture thread nodes. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Returns the parsed shared fixture, located by walking up from the working
     * directory so the test runs from any module.
     *
     * @return the fixture root
     * @throws Exception when the fixture cannot be found or read
     */
    private static JsonNode loadFixture() throws Exception {
        File dir = new File(".").getAbsoluteFile();
        while (dir != null) {
            File candidate = new File(dir, "tools/ci/testdata/review-thread-cases.json");
            if (candidate.isFile()) return MAPPER.readTree(candidate);
            dir = dir.getParentFile();
        }
        throw new IllegalStateException("tools/ci/testdata/review-thread-cases.json not found");
    }

    /**
     * Builds the {@code reviewThreads} node GitHub returns for a fixture case's
     * comments, selected with {@link ReviewThread#NODE_FIELDS}: the count, the
     * root comment and the latest comment.
     *
     * @param comments the case's comments, oldest first
     * @return the thread node
     */
    private static JsonNode threadNode(JsonNode comments) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("isResolved", false);
        ObjectNode first = node.putObject("comments");
        first.put("totalCount", comments.size());
        ArrayNode roots = first.putArray("nodes");
        ArrayNode latest = node.putObject("latest").putArray("nodes");
        for (int i = 0; i < comments.size(); i++) {
            ObjectNode comment = MAPPER.createObjectNode();
            comment.put("url", "https://github.com/o/r/pull/1#discussion_r" + (i + 1));
            comment.put("path", "A.java");
            comment.put("body", comments.get(i).path("body").asText());
            comment.putObject("author").put("login", comments.get(i).path("author").asText());
            JsonNode association = comments.get(i).path("association");
            if (association.isTextual()) comment.put("authorAssociation", association.textValue());
            if (i == 0) roots.add(comment);
            if (i == comments.size() - 1) latest.add(comment);
        }
        return node;
    }

    /** The marker this class appends to replies is the fixture's marker. */
    @Test(timeout = 10000)
    public void markerMatchesTheFixture() throws Exception {
        assertEquals(loadFixture().path("marker").asText(), ReviewThread.AGENT_REPLY_MARKER);
    }

    /** Every shared case is answered, or not, exactly as the fixture says. */
    @Test(timeout = 10000)
    public void answeredRuleMatchesTheFixture() throws Exception {
        JsonNode cases = loadFixture().path("cases");
        assertTrue(cases.size() > 0);
        for (JsonNode testCase : cases) {
            String name = testCase.path("name").asText();
            ReviewThread thread = ReviewThread.from(threadNode(testCase.path("comments")));
            assertNotNull(name, thread);
            assertEquals(name, testCase.path("answered").asBoolean(), thread.isAnswered());
            assertEquals(name, !testCase.path("answered").asBoolean() && thread.commentCount() > 0,
                    thread.isWaiting());
        }
    }

    /**
     * A thread the owner opened and then followed up on has more than one
     * comment and the same login throughout; it is still waiting, and its
     * activity names the follow-up so a later comment is seen as new.
     */
    @Test(timeout = 10000)
    public void ownerFollowUpIsWaitingAndNamedInTheActivity() {
        ReviewThread thread = new ReviewThread(false, 2, "A.java", 3, "root", "owner", "Fix this.",
                "follow-up", "And this too.", "OWNER");
        assertTrue(thread.isWaiting());
        assertEquals(Set.of("root", "follow-up"), thread.activityIdentifiers());

        ReviewThread answered = new ReviewThread(false, 3, "A.java", 3, "root", "owner", "Fix this.",
                "reply", "Done. " + ReviewThread.AGENT_REPLY_MARKER, "OWNER");
        assertFalse(answered.isWaiting());
        assertEquals(Set.of("root"), answered.activityIdentifiers());
    }

    /** A thread with a reply whose latest comment was not read cannot be judged, so it is unreadable. */
    @Test(timeout = 10000)
    public void aRepliedThreadWithoutItsLatestCommentIsUnreadable() throws Exception {
        JsonNode node = MAPPER.readTree("{\"isResolved\":false,\"comments\":{\"totalCount\":2,"
                + "\"nodes\":[{\"url\":\"root\",\"body\":\"x\"}]}}");
        assertNull(ReviewThread.from(node));
    }

    /**
     * A thread whose root comment, or whose latest reply, has no link cannot be
     * identified, so it is unreadable rather than silently dropped from the
     * unanswered and activity sets; a single-comment thread whose latest node
     * lacks a link falls back to its root's.
     */
    @Test(timeout = 10000)
    public void aCommentWithoutALinkMakesTheThreadUnreadable() throws Exception {
        String[] unreadable = {
                "{\"isResolved\":false,\"comments\":{\"totalCount\":1,\"nodes\":[{\"body\":\"x\"}]}}",
                "{\"isResolved\":false,\"comments\":{\"totalCount\":1,\"nodes\":[{\"url\":\" \",\"body\":\"x\"}]}}",
                "{\"isResolved\":false,\"comments\":{\"totalCount\":1,\"nodes\":[{\"url\":7,\"body\":\"x\"}]}}",
                "{\"isResolved\":false,\"comments\":{\"totalCount\":2,\"nodes\":[{\"url\":\"root\"}]},"
                        + "\"latest\":{\"nodes\":[{\"body\":\"reply\"}]}}",
                "{\"isResolved\":false,\"comments\":{\"totalCount\":2,\"nodes\":[{\"url\":\"root\"}]},"
                        + "\"latest\":{\"nodes\":[{\"url\":null,\"body\":\"reply\"}]}}"
        };
        for (String json : unreadable) {
            assertNull(json, ReviewThread.from(MAPPER.readTree(json)));
        }

        ReviewThread single = ReviewThread.from(MAPPER.readTree(
                "{\"isResolved\":false,\"comments\":{\"totalCount\":1,\"nodes\":[{\"url\":\"root\",\"body\":\"x\"}]},"
                        + "\"latest\":{\"nodes\":[{\"body\":\"x\"}]}}"));
        assertNotNull(single);
        assertEquals("root", single.latestUrl());
        assertEquals(Set.of("root"), single.activityIdentifiers());
    }

    /**
     * A listing that holds a thread without a link is incomplete, so a
     * companion with such a thread is never treated as clean.
     */
    @Test(timeout = 10000)
    public void aListingWithALinklessThreadIsIncomplete() throws Exception {
        ReviewThreadListing listing = ReviewThreadListing.from(MAPPER.readTree(
                "{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":{"
                + "\"pageInfo\":{\"hasNextPage\":false},\"nodes\":["
                + "{\"isResolved\":false,\"comments\":{\"totalCount\":1,\"nodes\":[{\"body\":\"open\"}]}}"
                + "]}}}}}"));
        assertFalse(listing.complete());
        assertTrue(listing.unanswered().isEmpty());
    }

    /**
     * A latest comment that quotes the marker mid-text is not an agent reply,
     * so the thread keeps waiting; a reply ending with the marker followed only
     * by whitespace is one.
     */
    @Test(timeout = 10000)
    public void quotingTheMarkerDoesNotAnswerAThread() {
        ReviewThread quoted = new ReviewThread(false, 2, "A.java", 3, "root", "owner", "Fix this.",
                "follow-up", "Why is " + ReviewThread.AGENT_REPLY_MARKER + " here? Still broken.", "OWNER");
        assertFalse(quoted.isAnswered());
        assertTrue(quoted.isWaiting());
        assertEquals(Set.of("root", "follow-up"), quoted.activityIdentifiers());

        ReviewThread trailing = new ReviewThread(false, 2, "A.java", 3, "root", "owner", "Fix this.",
                "reply", "Fixed.\n\n" + ReviewThread.AGENT_REPLY_MARKER + "\n  ", "OWNER");
        assertTrue(trailing.isAnswered());
        assertFalse(trailing.isWaiting());
    }

    /** CodeRabbit's threads are never ones an agent is expected to answer. */
    @Test(timeout = 10000)
    public void codeRabbitThreadsExpectNoReply() {
        assertFalse(new ReviewThread(false, 1, "A.java", 1, "u", "coderabbitai[bot]", "b", "u", "b", "")
                .expectsReply());
        assertTrue(new ReviewThread(false, 1, "A.java", 1, "u", "owner", "b", "u", "b", "").expectsReply());
    }
}
