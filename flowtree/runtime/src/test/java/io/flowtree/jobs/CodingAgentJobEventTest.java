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

import io.flowtree.JsonFieldExtractor;
import io.flowtree.git.TransientGitException;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link CodingAgentJobEvent} covering inheritance,
 * Claude Code-specific builder methods, and default values.
 */
public class CodingAgentJobEventTest extends TestSuiteBase {

	/** Verifies that {@link CodingAgentJobEvent} is an instance of {@link JobCompletionEvent}. */
	@Test(timeout = 30000)
	public void extendsBaseEvent() {
		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-1", "Claude job");
		assertTrue(event instanceof JobCompletionEvent);
	}

	/**
	 * {@link JobCompletionEvent#fromStatusBody} must reconstruct a coding-agent
	 * event from a {@link JobCompletionEvent#toJson()} body as the inverse of
	 * that serialization — choosing the {@link CodingAgentJobEvent} type and
	 * restoring the git, timing, and session fields. The commit hash in
	 * particular is what the controller's auto-pull-request gate reads to decide
	 * whether a DEGRADED job still delivered something to open a PR for.
	 */
	@Test(timeout = 30000)
	public void fromStatusBodyRoundTripsCodingAgentEvent() {
		CodingAgentJobEvent original =
				new CodingAgentJobEvent("cc-rt", JobCompletionEvent.Status.DEGRADED, "round trip")
						.withClaudeCodeInfo("the prompt", "sess-9", 143)
						.withTimingInfo(90_000L, 1_000L, 0.0, 2)
						.withSessionDetails("error", true, 0, List.of());
		original.withGitInfo("feature/x", "mainline-ref", List.of("A.java"), List.of(), true);

		String json = original.toJson();
		JobCompletionEvent rebuilt = JobCompletionEvent.fromStatusBody(
				"cc-rt", JobCompletionEvent.Status.DEGRADED, "round trip", json);

		assertTrue("prompt/sessionId in the body must yield a CodingAgentJobEvent",
				rebuilt instanceof CodingAgentJobEvent);
		assertEquals(JobCompletionEvent.Status.DEGRADED, rebuilt.getStatus());
		assertEquals("the prompt", rebuilt.getPrompt());
		assertEquals("sess-9", rebuilt.getSessionId());
		assertEquals(143, rebuilt.getExitCode());
		assertEquals(90_000L, rebuilt.getDurationMs());
		assertEquals("feature/x", rebuilt.getTargetBranch());
		assertEquals("mainline-ref", rebuilt.getCommitHash());
	}

	/**
	 * A blocked event's structured owner-action verdict (gate and paths) travels
	 * from the worker to the controller beside the free-text detail, and a block
	 * without one carries none.
	 */
	@Test(timeout = 30000)
	public void fromStatusBodyRoundTripsTheOwnerActionVerdict() {
		CodingAgentJobEvent original = CodingAgentJobEvent.blocked("cc-own", "Resolve quality gate failures",
				new BlockReport(BlockReport.GUARDRAIL, "needs an owner override", false,
						true, "test-integrity", List.of("a/FooTest.java", "b/BarTest.java")))
				.withClaudeCodeInfo("the prompt", "sess-1", 0);
		JobCompletionEvent rebuilt = JobCompletionEvent.fromStatusBody("cc-own",
				JobCompletionEvent.Status.BLOCKED, "Resolve quality gate failures", original.toJson());
		assertTrue(rebuilt.isBlockedOwnerAction());
		assertEquals("test-integrity", rebuilt.getBlockedGate());
		assertEquals(List.of("a/FooTest.java", "b/BarTest.java"), rebuilt.getBlockedPaths());
		assertEquals("needs an owner override", rebuilt.getBlockedDetail());

		CodingAgentJobEvent plain = CodingAgentJobEvent.blocked("cc-plain", "Review",
				new BlockReport(BlockReport.OUT_OF_SCOPE, "not mine", false))
				.withClaudeCodeInfo("the prompt", "sess-2", 0);
		JobCompletionEvent rebuiltPlain = JobCompletionEvent.fromStatusBody("cc-plain",
				JobCompletionEvent.Status.BLOCKED, "Review", plain.toJson());
		assertFalse(rebuiltPlain.isBlockedOwnerAction());
		assertTrue(rebuiltPlain.getBlockedPaths().isEmpty());
	}

	/**
	 * A body carrying neither prompt nor sessionId reconstructs as the base
	 * {@link JobCompletionEvent} type, not a coding-agent one.
	 */
	@Test(timeout = 30000)
	public void fromStatusBodyWithoutClaudeFieldsYieldsBaseEvent() {
		JobCompletionEvent original =
				new JobCompletionEvent("gen-rt", JobCompletionEvent.Status.SUCCESS, "generic");
		original.withGitInfo("feature/y", "mainline-ref", List.of(), List.of(), true);

		JobCompletionEvent rebuilt = JobCompletionEvent.fromStatusBody(
				"gen-rt", JobCompletionEvent.Status.SUCCESS, "generic", original.toJson());

		assertFalse("no prompt/sessionId must stay the base type",
				rebuilt instanceof CodingAgentJobEvent);
		assertEquals("mainline-ref", rebuilt.getCommitHash());
	}

	/** Verifies that {@code withClaudeCodeInfo} sets the prompt, session ID, and exit code fields. */
	@Test(timeout = 30000)
	public void withClaudeCodeInfoSetsFields() {
		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-2", "Claude job")
				.withClaudeCodeInfo("prompt", "session-1", 0);

		assertEquals("prompt", event.getPrompt());
		assertEquals("session-1", event.getSessionId());
		assertEquals(0, event.getExitCode());
	}

	/** Verifies that {@code withSessionDetails} sets subtype, error flag, denial count, and denied tool names. */
	@Test(timeout = 30000)
	public void withSessionDetailsSetsFields() {
		List<String> denied = Arrays.asList("Edit", "Bash");

		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-3", "Claude job")
				.withSessionDetails("success", false, 2, denied);

		assertEquals("success", event.getSubtype());
		assertFalse(event.isSessionError());
		assertEquals(2, event.getPermissionDenials());
		assertEquals(denied, event.getDeniedToolNames());
	}

	/** Verifies that {@code getDeniedToolNames} returns a non-null empty list when not explicitly set. */
	@Test(timeout = 30000)
	public void deniedToolNamesDefaultsToEmpty() {
		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-4", "Claude job");

		assertNotNull(event.getDeniedToolNames());
		assertTrue(event.getDeniedToolNames().isEmpty());
	}

	/** Verifies that {@code getCostByRunner} returns a non-null empty map when not explicitly set. */
	@Test(timeout = 30000)
	public void costByRunnerDefaultsToEmpty() {
		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-5", "Claude job");

		assertNotNull(event.getCostByRunner());
		assertTrue(event.getCostByRunner().isEmpty());
	}

	/** Verifies that the cost-by-runner map is correctly serialized and deserialized through a JSON round trip. */
	@Test(timeout = 30000)
	public void costByRunnerSurvivesJsonRoundTrip() {
		Map<String, Double> costs = new LinkedHashMap<>();
		costs.put("claude", 0.42);
		costs.put("opencode", 0.03);

		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-6", "Claude job")
				.withCostByRunner(costs);

		String json = event.toJson();
		Map<String, Double> parsed = JsonFieldExtractor.extractDoubleObject(json, "costByRunner");

		assertEquals(0.42, parsed.get("claude"), 1e-9);
		assertEquals(0.03, parsed.get("opencode"), 1e-9);
	}

	/** Verifies that the cost-incomplete flag defaults to false on a fresh event. */
	@Test(timeout = 30000)
	public void costIncompleteDefaultsToFalse() {
		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-7", "Claude job");

		assertFalse(event.isCostIncomplete());
	}

	/** Verifies that the cost-incomplete flag survives a JSON round trip. */
	@Test(timeout = 30000)
	public void costIncompleteSurvivesJsonRoundTrip() {
		CodingAgentJobEvent event = CodingAgentJobEvent.success("cc-8", "Killed job")
				.withCostIncomplete(true);

		String json = event.toJson();

		assertTrue("toJson must emit the costIncomplete flag",
				JsonFieldExtractor.extractBoolean(json, "costIncomplete"));
	}

	/**
	 * A coding-agent job that terminated with a {@link TransientGitException} —
	 * a sync race or a commit that could not be written despite staged changes,
	 * after its bounded retries were spent — is classified
	 * {@link JobCompletionEvent.Status#DEGRADED} with an infrastructure-labelled
	 * message, not FAILED, so a harness git hiccup is not conflated with an
	 * agent failure. Covers the transient branch of
	 * {@code CodingAgentJobEvent.statusFor}, which is distinct from the base
	 * {@code GitManagedJob.createEvent} override exercised by
	 * {@code GitManagedJobDegradedStatusTest}.
	 */
	@Test(timeout = 30000)
	public void transientGitFailureIsDegradedForCodingAgentJob() {
		CodingAgentJob job = new CodingAgentJob("cc-transient", "write the report");

		CodingAgentJobEvent event = job.createEvent(
				new TransientGitException("both pull and reset failed"));

		assertEquals(JobCompletionEvent.Status.DEGRADED, event.getStatus());
		assertTrue("message must name the underlying failure: " + event.getErrorMessage(),
				event.getErrorMessage().contains("both pull and reset failed"));
		assertTrue("message must label it as infrastructure: " + event.getErrorMessage(),
				event.getErrorMessage().startsWith("Transient git infrastructure failure:"));
	}

	/**
	 * A transient failure wrapped by a higher-level exception is still
	 * recognised through the cause chain by the coding-agent classifier.
	 */
	@Test(timeout = 30000)
	public void wrappedTransientGitFailureIsDegradedForCodingAgentJob() {
		CodingAgentJob job = new CodingAgentJob("cc-transient-wrapped", "write the report");

		CodingAgentJobEvent event = job.createEvent(
				new RuntimeException("sync phase failed",
						new TransientGitException("commit race")));

		assertEquals(JobCompletionEvent.Status.DEGRADED, event.getStatus());
		assertTrue("message must name the underlying failure: " + event.getErrorMessage(),
				event.getErrorMessage().contains("commit race"));
	}

	/**
	 * An ordinary (non-transient) failure is still classified FAILED by the
	 * coding-agent classifier — the transient branch must not swallow a genuine
	 * agent failure.
	 */
	@Test(timeout = 30000)
	public void ordinaryFailureStaysFailedForCodingAgentJob() {
		CodingAgentJob job = new CodingAgentJob("cc-ordinary", "write the report");

		CodingAgentJobEvent event = job.createEvent(
				new IllegalStateException("change validation rejected this job's work"));

		assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
	}
}
