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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Covers the JSON rendering of a {@link PendingJob}: {@link PendingJob#toJsonNode} is the one
 * rendering, shared by the pending/lost listing ({@link PendingJob#toJson}) and the controller's
 * dispatch view, so the fields it emits, the ones it omits and the escaping of free text are
 * pinned here directly rather than through substring checks.
 */
public class PendingJobTest extends TestSuiteBase {

	/** The reference instant every case renders against. */
	private static final Instant NOW = Instant.parse("2026-08-22T12:00:00Z");

	/** A fully populated job renders every field, in a stable order, with its derived state. */
	@Test(timeout = 10000)
	public void fullJobRendersEveryField() {
		PendingJob job = new PendingJob("job-1", "ws-1", NOW.minus(Duration.ofMinutes(90)),
				"submitter", "platform=macos", "fix the build");
		ObjectNode json = job.toJsonNode(NOW, Duration.ofMinutes(30));

		assertEquals(List.of("jobId", "workstreamId", "submittedAt", "ageSeconds",
				"submittedBy", "requiredLabels", "state", "description"), fieldNames(json));
		assertEquals("job-1", json.get("jobId").asText());
		assertEquals("ws-1", json.get("workstreamId").asText());
		assertEquals("2026-08-22T10:30:00Z", json.get("submittedAt").asText());
		assertEquals(5400L, json.get("ageSeconds").asLong());
		assertEquals("submitter", json.get("submittedBy").asText());
		assertEquals("platform=macos", json.get("requiredLabels").asText());
		assertEquals(PendingJob.LOST, json.get("state").asText());
		assertEquals("fix the build", json.get("description").asText());
	}

	/**
	 * Optional fields are left out rather than rendered empty: no submission time (age zero),
	 * an empty submitter or label string, no lost threshold (no state) and no description.
	 */
	@Test(timeout = 10000)
	public void absentOptionalFieldsAreOmitted() {
		PendingJob bare = new PendingJob("job-2", "ws-2", null, "", "", null);
		ObjectNode json = bare.toJsonNode(NOW, null);

		assertEquals(List.of("jobId", "workstreamId", "ageSeconds"), fieldNames(json));
		assertEquals(0L, json.get("ageSeconds").asLong());

		PendingJob nullText = new PendingJob("job-3", "ws-3", NOW, null, null, null);
		assertEquals(List.of("jobId", "workstreamId", "submittedAt", "ageSeconds", "state"),
				fieldNames(nullText.toJsonNode(NOW, Duration.ofMinutes(30))));
		assertEquals(PendingJob.SUBMITTED,
				nullText.toJsonNode(NOW, Duration.ofMinutes(30)).get("state").asText());
	}

	/**
	 * Free text with quotes, backslashes, newlines and control characters survives the
	 * serialized form exactly: {@link PendingJob#toJson} is valid JSON that parses back to the
	 * same values {@link PendingJob#toJsonNode} holds.
	 */
	@Test(timeout = 10000)
	public void toJsonEscapesFreeTextAndMatchesTheNode() throws Exception {
		String description = "say \"hi\"\\ then\nnew line\ttab \u0001 end";
		PendingJob job = new PendingJob("job-\"4\"", "ws-4", NOW.minusSeconds(7),
				"who\\me", "a=b;c=\"d\"", description);

		String rendered = job.toJson(NOW, Duration.ofMinutes(30));
		assertFalse("a raw newline must not appear in the rendered JSON", rendered.contains("\n"));

		JsonNode parsed = JsonFieldExtractor.MAPPER.readTree(rendered);
		assertEquals(job.toJsonNode(NOW, Duration.ofMinutes(30)).toString(), rendered);
		assertEquals("job-\"4\"", parsed.get("jobId").asText());
		assertEquals("who\\me", parsed.get("submittedBy").asText());
		assertEquals("a=b;c=\"d\"", parsed.get("requiredLabels").asText());
		assertEquals(description, parsed.get("description").asText());
		assertEquals(7L, parsed.get("ageSeconds").asLong());
	}

	/** Each call returns a fresh node, so a caller adding its own fields never alters another's. */
	@Test(timeout = 10000)
	public void eachNodeIsIndependent() {
		PendingJob job = new PendingJob("job-5", "ws-5", NOW, null, null, null);
		ObjectNode first = job.toJsonNode(NOW, null);
		first.put("place", "DEFERRED");

		ObjectNode second = job.toJsonNode(NOW, null);
		assertFalse(second.has("place"));
		assertTrue(first.has("place"));
		assertFalse(job.toJson(NOW, null).contains("place"));
	}

	/**
	 * Lists the field names of a JSON object in rendering order.
	 *
	 * @param node the object to read
	 * @return its field names, in order
	 */
	private static List<String> fieldNames(JsonNode node) {
		List<String> names = new ArrayList<>();
		node.fieldNames().forEachRemaining(names::add);
		return names;
	}
}
