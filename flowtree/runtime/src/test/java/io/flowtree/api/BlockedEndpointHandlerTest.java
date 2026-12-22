/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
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
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.BlockReportRegistry;
import io.flowtree.jobs.CodingAgentJobEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Tests for {@link BlockedEndpointHandler}: a POST records a well-formed block
 * for a job and rejects a malformed one, and a GET returns the recorded block
 * exactly once, consuming it as it is read.
 */
public class BlockedEndpointHandlerTest extends TestSuiteBase {

	/** Builds a 400 response whose body carries the message, mirroring the parent endpoint. */
	private static final Function<String, Response> ERROR = message ->
			NanoHTTPD.newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json",
					"{\"error\":\"" + message + "\"}");

	/**
	 * Builds a handler over the given registry whose body reader returns a fixed
	 * string, so a test drives {@code handlePost} without a live HTTP session.
	 *
	 * @param registry the registry the handler records into and reads from
	 * @param body     the request body the handler will read, or {@code null}
	 * @return a handler bound to the registry
	 */
	private BlockedEndpointHandler handler(BlockReportRegistry registry, String body) {
		Function<IHTTPSession, String> readBody = session -> body;
		return new BlockedEndpointHandler(registry, readBody, ERROR, message -> { });
	}

	/**
	 * Reads a response body fully as UTF-8.
	 *
	 * @param response the response to read
	 * @return the body text
	 * @throws Exception if the body cannot be read
	 */
	private String body(Response response) throws Exception {
		try (InputStream in = response.getData()) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	/** A well-formed POST records the block for its job and answers {@code ok}. */
	@Test(timeout = 30000)
	public void postRecordsAWellFormedBlock() throws Exception {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry, "{\"category\":\"missing_resource\",\"detail\":\"model absent\"}")
				.handlePost(null, "job-1");

		Assert.assertEquals(Response.Status.OK, response.getStatus());
		Assert.assertEquals("{\"ok\":true}", body(response));
		BlockReport recorded = registry.consume("job-1").orElse(null);
		Assert.assertNotNull("the block is recorded for the job", recorded);
		Assert.assertEquals("missing_resource", recorded.getCategory());
		Assert.assertEquals("model absent", recorded.getDetail());
		Assert.assertFalse("the controller stores the claim unverified", recorded.isVerified());
	}

	/** A POST with no job id is rejected and records nothing. */
	@Test(timeout = 30000)
	public void postWithoutJobIdIsRejected() {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry, "{\"category\":\"guardrail\"}")
				.handlePost(null, "");

		Assert.assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
		Assert.assertTrue("an unknown job records nothing", registry.consume("").isEmpty());
	}

	/** A POST naming a category outside the fixed set is rejected and records nothing. */
	@Test(timeout = 30000)
	public void postWithUnknownCategoryIsRejected() {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry, "{\"category\":\"made_up\",\"detail\":\"x\"}")
				.handlePost(null, "job-2");

		Assert.assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
		Assert.assertTrue("a rejected claim is not stored", registry.consume("job-2").isEmpty());
	}

	/**
	 * A POST with a structured owner-action verdict records the gate and paths
	 * beside the detail, and the GET that hands the report to the worker echoes
	 * them.
	 *
	 * @throws Exception if a response body cannot be read
	 */
	@Test(timeout = 30000)
	public void postRecordsTheOwnerActionVerdict() throws Exception {
		BlockReportRegistry registry = new BlockReportRegistry();
		BlockedEndpointHandler handler = handler(registry, "{\"category\":\"guardrail\",\"detail\":\"override needed\","
				+ "\"ownerAction\":true,\"gate\":\"test-integrity\",\"paths\":[\"a/FooTest.java\"]}");
		Assert.assertEquals(Response.Status.OK, handler.handlePost(null, "job-11").getStatus());
		String json = body(handler.handleGet("job-11"));
		Assert.assertTrue(json, json.contains("\"ownerAction\":true"));
		Assert.assertTrue(json, json.contains("\"gate\":\"test-integrity\""));
		Assert.assertTrue(json, json.contains("\"paths\":[\"a/FooTest.java\"]"));
		Assert.assertTrue(json, json.contains("override needed"));
	}

	/** A verdict missing its gate or paths, or given without the flag, is rejected and records nothing. */
	@Test(timeout = 30000)
	public void anIncompleteOwnerActionVerdictIsRejected() {
		for (String verdict : List.of("\"ownerAction\":true,\"paths\":[\"a.java\"]",
				"\"ownerAction\":true,\"gate\":\"g\"",
				"\"gate\":\"g\",\"paths\":[\"a.java\"]")) {
			BlockReportRegistry registry = new BlockReportRegistry();
			Response response = handler(registry, "{\"category\":\"guardrail\",\"detail\":\"x\"," + verdict + "}")
					.handlePost(null, "job-12");
			Assert.assertEquals(verdict, Response.Status.BAD_REQUEST, response.getStatus());
			Assert.assertTrue(verdict, registry.consume("job-12").isEmpty());
		}
	}

	/** A GET with no recorded block answers {@code blocked:false}. */
	@Test(timeout = 30000)
	public void getWithoutAReportAnswersNotBlocked() throws Exception {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry, null).handleGet("job-3");

		Assert.assertEquals(Response.Status.OK, response.getStatus());
		Assert.assertEquals("{\"blocked\":false}", body(response));
	}

	/**
	 * A GET returns the recorded block once and consumes it: the category and
	 * detail are rendered and escaped, and a second GET sees nothing.
	 *
	 * @throws Exception if a response body cannot be read
	 */
	@Test(timeout = 30000)
	public void getReturnsThenConsumesTheReport() throws Exception {
		BlockReportRegistry registry = new BlockReportRegistry();
		registry.record("job-4", new BlockReport(BlockReport.AMBIGUOUS_TASK,
				"needs a \"decision\"", true));
		BlockedEndpointHandler handler = handler(registry, null);

		String first = body(handler.handleGet("job-4"));
		Assert.assertTrue("the block is reported", first.contains("\"blocked\":true"));
		Assert.assertTrue("the category is rendered", first.contains("\"category\":\"ambiguous_task\""));
		Assert.assertTrue("the detail's quotes are JSON-escaped",
				first.contains("needs a \\\"decision\\\""));

		Assert.assertEquals("a second read finds nothing — the report was consumed",
				"{\"blocked\":false}", body(handler.handleGet("job-4")));
	}

	/**
	 * Builds a re-run collaborator that holds {@code submission} for every job,
	 * accepts automated jobs, and adds each body it submits to {@code submitted}.
	 *
	 * @param submission the submission every job was accepted with, or {@code null} for none
	 * @param submitted  receives each body the collaborator submits
	 * @return the collaborator
	 */
	private BlockedJobRerun rerun(String submission, List<String> submitted) {
		return new BlockedJobRerun(jobId -> submission,
				request -> {
					submitted.add(request);
					return "{\"ok\":true,\"jobId\":\"job-rerun\"}";
				},
				() -> true, (jobId, reason) -> { }, (workstreamId, text) -> { });
	}

	/**
	 * Builds a handler over the given registry and re-run collaborator whose
	 * body reader returns a fixed string.
	 *
	 * @param registry the registry the handler records into and reads from
	 * @param rerun    the re-run collaborator
	 * @param body     the request body the handler will read
	 * @return a handler bound to the registry and collaborator
	 */
	private BlockedEndpointHandler handler(BlockReportRegistry registry, BlockedJobRerun rerun, String body) {
		Function<IHTTPSession, String> readBody = session -> body;
		return new BlockedEndpointHandler(registry, rerun, readBody, ERROR, message -> { });
	}

	/**
	 * A missing-resource report naming {@code rerunRequiredLabels} records the
	 * block, answers with the labels, and leaves a request the re-run acts on
	 * when the job ends blocked.
	 *
	 * @throws Exception if a response body cannot be read
	 */
	@Test(timeout = 30000)
	public void postWithRerunLabelsRecordsTheBlockAndTheRequest() throws Exception {
		BlockReportRegistry registry = new BlockReportRegistry();
		List<String> submitted = new ArrayList<>();
		BlockedJobRerun rerun = rerun("{\"prompt\":\"needs a Mac\"}", submitted);
		Response response = handler(registry, rerun, "{\"category\":\"missing_resource\","
				+ "\"detail\":\"no Metal device\",\"rerunRequiredLabels\":{\"platform\":\"macos\"}}")
				.handlePost(null, "job-5");

		Assert.assertEquals(Response.Status.OK, response.getStatus());
		String reply = body(response);
		Assert.assertTrue(reply, reply.contains("\"rerunRequested\":true"));
		Assert.assertTrue(reply, reply.contains("\"rerunRequiredLabels\":{\"platform\":\"macos\"}"));
		Assert.assertTrue("the block is recorded", registry.consume("job-5").isPresent());

		rerun.onJobCompleted("ws-5", CodingAgentJobEvent.blocked("job-5", "needs a Mac",
				new BlockReport(BlockReport.MISSING_RESOURCE, "no Metal device", true)));
		Assert.assertEquals("the recorded request is acted on", 1, submitted.size());
	}

	/** {@code rerunRequiredLabels} on a category other than missing_resource is refused, and records nothing. */
	@Test(timeout = 30000)
	public void postWithRerunLabelsOnAnotherCategoryIsRejected() {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry, rerun("{\"prompt\":\"x\"}", new ArrayList<>()),
				"{\"category\":\"guardrail\",\"rerunRequiredLabels\":{\"platform\":\"macos\"}}")
				.handlePost(null, "job-6");

		Assert.assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
		Assert.assertTrue("a refused report is not stored", registry.consume("job-6").isEmpty());
	}

	/** {@code rerunRequiredLabels} that is not an object of labels is refused rather than ignored. */
	@Test(timeout = 30000)
	public void postWithRerunLabelsThatAreNotAnObjectIsRejected() {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry, rerun("{\"prompt\":\"x\"}", new ArrayList<>()),
				"{\"category\":\"missing_resource\",\"rerunRequiredLabels\":\"platform:macos\"}")
				.handlePost(null, "job-7");

		Assert.assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
		Assert.assertTrue(registry.consume("job-7").isEmpty());
	}

	/**
	 * A re-run the controller cannot promise (here, no submission is held for
	 * the job) refuses the whole report, so the agent can report the block
	 * again without asking for one.
	 */
	@Test(timeout = 30000)
	public void refusedRerunRecordsNoBlock() {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry, rerun(null, new ArrayList<>()),
				"{\"category\":\"missing_resource\",\"rerunRequiredLabels\":{\"platform\":\"macos\"}}")
				.handlePost(null, "job-8");

		Assert.assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
		Assert.assertTrue(registry.consume("job-8").isEmpty());
	}

	/** A handler built without re-run support refuses a report that asks for one. */
	@Test(timeout = 30000)
	public void postWithRerunLabelsIsRejectedWithoutRerunSupport() {
		BlockReportRegistry registry = new BlockReportRegistry();
		Response response = handler(registry,
				"{\"category\":\"missing_resource\",\"rerunRequiredLabels\":{\"platform\":\"macos\"}}")
				.handlePost(null, "job-9");

		Assert.assertEquals(Response.Status.BAD_REQUEST, response.getStatus());
		Assert.assertTrue(registry.consume("job-9").isEmpty());
	}

	/** A later report from the same job that names no labels withdraws its earlier request. */
	@Test(timeout = 30000)
	public void laterReportWithoutLabelsWithdrawsTheRequest() {
		BlockReportRegistry registry = new BlockReportRegistry();
		List<String> submitted = new ArrayList<>();
		BlockedJobRerun rerun = rerun("{\"prompt\":\"x\"}", submitted);
		handler(registry, rerun,
				"{\"category\":\"missing_resource\",\"rerunRequiredLabels\":{\"platform\":\"macos\"}}")
				.handlePost(null, "job-10");
		handler(registry, rerun, "{\"category\":\"missing_resource\",\"detail\":\"no fallback\"}")
				.handlePost(null, "job-10");

		rerun.onJobCompleted("ws-10", CodingAgentJobEvent.blocked("job-10", "x",
				new BlockReport(BlockReport.MISSING_RESOURCE, "no fallback", true)));
		Assert.assertTrue("the withdrawn request is not acted on", submitted.isEmpty());
	}
}
