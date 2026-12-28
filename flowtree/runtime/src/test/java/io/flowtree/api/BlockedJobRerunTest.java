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

import io.flowtree.JsonFieldExtractor;
import io.flowtree.jobs.BlockReport;
import io.flowtree.jobs.CodingAgentJobEvent;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests for {@link BlockedJobRerun}: a job that asked to continue on other Node
 * labels is submitted again on exactly those labels when it ends blocked, with
 * its per-job settings kept and its scheduling fields and operator grants
 * dropped; and the bounds hold — one re-run per job, never a re-run of a
 * re-run, nothing while automated jobs are off, and nothing for a job that
 * ends any other way.
 */
public class BlockedJobRerunTest extends TestSuiteBase {

	/** The workstream every test job belongs to. */
	private static final String WORKSTREAM = "ws-rerun";

	/** The job that reports itself blocked. */
	private static final String JOB = "job-linux";

	/** The submission the blocked job was accepted with. */
	private static final String SUBMISSION = "{\"prompt\":\"Profile the Metal kernels.\","
			+ "\"workstreamId\":\"ws-other\",\"requiredLabels\":{\"platform\":\"linux\"},"
			+ "\"protectTestFiles\":true,\"maxBudgetUsd\":12.5,\"task_id\":\"task-7\","
			+ "\"delaySeconds\":600,\"startedAfter\":\"1700000000000\","
			+ "\"sensitiveFileProtectionEnabled\":false,"
			+ "\"acceptedMergeResolutions\":[\"pom.xml\"],\"bypassAgentPermissionPrompts\":true}";

	/** Stored submissions by job id, read by the re-run when a request is made. */
	private final Map<String, String> submissions = new HashMap<>();

	/** Bodies passed to the submit path, in order. */
	private final List<String> submitted = new ArrayList<>();

	/** Trigger reasons recorded, as {@code jobId=reason}. */
	private final List<String> triggerReasons = new ArrayList<>();

	/** Notices posted, as {@code workstreamId: text}. */
	private final List<String> notices = new ArrayList<>();

	/** The response the submit path answers with. */
	private String submitResponse = "{\"ok\":true,\"jobId\":\"job-mac\",\"workstreamId\":\"" + WORKSTREAM + "\"}";

	/** Whether automated jobs are accepted. */
	private boolean accepting = true;

	/** What the submit path throws instead of answering, or {@code null} to answer. */
	private RuntimeException submitFailure;

	/**
	 * Builds the collaborator over this test's in-memory submission store,
	 * submit path, automated-jobs switch, trigger-reason record and notices.
	 *
	 * @return the re-run collaborator under test
	 */
	private BlockedJobRerun rerun() {
		submissions.put(JOB, SUBMISSION);
		return new BlockedJobRerun(submissions::get,
				body -> {
					submitted.add(body);
					if (submitFailure != null) throw submitFailure;
					return submitResponse;
				},
				() -> accepting,
				(jobId, reason) -> triggerReasons.add(jobId + "=" + reason),
				(workstreamId, text) -> notices.add(workstreamId + ": " + text));
	}

	/**
	 * Returns a terminal event in which {@code jobId} ended blocked for want of
	 * a resource.
	 *
	 * @param jobId the job that ended
	 * @return the blocked event
	 */
	private static JobCompletionEvent blocked(String jobId) {
		return CodingAgentJobEvent.blocked(jobId, "Profile the Metal kernels.",
				new BlockReport(BlockReport.MISSING_RESOURCE, "no Metal device on this host", true));
	}

	/** Returns the labels {@code platform:macos}. */
	private static Map<String, String> macos() {
		return Map.of("platform", "macos");
	}

	/**
	 * A job that ends blocked after asking to continue on {@code platform:macos}
	 * is submitted again once, on exactly those labels, keeping its prompt and
	 * per-job settings; the re-run is recorded with its trigger reason and the
	 * workstream is told which job continues the work.
	 */
	@Test(timeout = 30000)
	public void blockedJobIsSubmittedAgainOnTheNamedLabels() {
		BlockedJobRerun rerun = rerun();
		Assert.assertNull("the request is recorded", rerun.request(JOB, macos()));

		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertEquals("the job is submitted again exactly once", 1, submitted.size());
		String body = submitted.get(0);
		Assert.assertEquals("the re-run runs only where the named labels are",
				macos(), JsonFieldExtractor.extractStringObject(body, "requiredLabels"));
		Assert.assertEquals("the prompt is kept", "Profile the Metal kernels.",
				JsonFieldExtractor.extractString(body, "prompt"));
		Assert.assertTrue("the per-job test lock is kept",
				JsonFieldExtractor.extractBoolean(body, "protectTestFiles"));
		Assert.assertEquals("the per-job budget is kept", 12.5,
				JsonFieldExtractor.getNumber(body, "maxBudgetUsd"), 0.0);
		Assert.assertEquals("the tracker task is kept", "task-7",
				JsonFieldExtractor.extractString(body, "task_id"));
		Assert.assertEquals("the re-run belongs to the workstream the job ended on", WORKSTREAM,
				JsonFieldExtractor.extractString(body, "workstreamId"));
		Assert.assertTrue("the re-run passes the automated-jobs switch",
				JsonFieldExtractor.extractBoolean(body, "automated"));
		Assert.assertEquals("the re-run names the job it continues", JOB,
				JsonFieldExtractor.extractString(body, BlockedJobRerun.RERUN_OF));
		Assert.assertEquals(List.of("job-mac=" + BlockedJobRerun.TRIGGER_REASON), triggerReasons);
		Assert.assertEquals(1, notices.size());
		Assert.assertTrue("the notice names the re-run: " + notices.get(0),
				notices.get(0).startsWith(WORKSTREAM + ": ") && notices.get(0).contains("job-mac")
						&& notices.get(0).contains("platform:macos"));
	}

	/**
	 * The fields that only scheduled the original and the operator grants it
	 * carried are not part of the re-run: it runs as soon as a Node matches, and
	 * with every protection on.
	 */
	@Test(timeout = 30000)
	public void reRunDropsSchedulingFieldsAndOperatorGrants() {
		BlockedJobRerun rerun = rerun();
		rerun.request(JOB, macos());

		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		String body = submitted.get(0);
		for (String field : List.of("delaySeconds", "startedAfter", "sensitiveFileProtectionEnabled",
				"acceptedMergeResolutions", "bypassAgentPermissionPrompts")) {
			Assert.assertFalse(field + " is dropped from the re-run", JsonFieldExtractor.hasField(body, field));
		}
	}

	/** A job is re-run at most once, however many terminal events reach the controller. */
	@Test(timeout = 30000)
	public void requestIsActedOnOnce() {
		BlockedJobRerun rerun = rerun();
		rerun.request(JOB, macos());

		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));
		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertEquals("a second terminal event submits nothing", 1, submitted.size());
	}

	/**
	 * A job whose submission names the job it continues is itself a re-run, and
	 * its request is refused: a re-run that is still stuck stops and reports.
	 */
	@Test(timeout = 30000)
	public void reRunCannotAskForAnotherReRun() {
		BlockedJobRerun rerun = rerun();
		submissions.put("job-mac", "{\"prompt\":\"Profile the Metal kernels.\",\"rerunOf\":\"" + JOB + "\"}");

		String refusal = rerun.request("job-mac", Map.of("platform", "linux"));

		Assert.assertNotNull("a re-run cannot ask for another", refusal);
		Assert.assertTrue(refusal, refusal.contains(JOB));
		rerun.onJobCompleted(WORKSTREAM, blocked("job-mac"));
		Assert.assertTrue("nothing is submitted", submitted.isEmpty());
	}

	/**
	 * A submit path that throws is reported to the workstream instead of
	 * propagating, so the rest of the job's terminal handling still runs, and
	 * no re-run is recorded.
	 */
	@Test(timeout = 30000)
	public void failingSubmitIsReportedNotThrown() {
		BlockedJobRerun rerun = rerun();
		submitFailure = new IllegalStateException("No FlowTree server configured");
		Assert.assertNull(rerun.request(JOB, macos()));

		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertTrue("no re-run is recorded", triggerReasons.isEmpty());
		Assert.assertEquals(1, notices.size());
		Assert.assertTrue("the notice says why: " + notices.get(0),
				notices.get(0).contains("No FlowTree server configured"));
	}

	/**
	 * A remediation pass cannot ask to be re-run: the per-PR remediation guard,
	 * not the job, decides whether such a pass is dispatched again, so the
	 * request is refused and nothing is submitted when the pass ends blocked.
	 */
	@Test(timeout = 30000)
	public void remediationPassIsNotReRun() {
		BlockedJobRerun rerun = rerun();
		submissions.put("job-fix", "{\"prompt\":\"Fix the failing CUDA test.\",\"remediationPass\":true,"
				+ "\"triggerCommit\":\"c1\",\"description\":\"Auto-resolve\"}");

		String refusal = rerun.request("job-fix", Map.of("gpu", "cuda"));

		Assert.assertNotNull("a remediation pass cannot ask for a re-run", refusal);
		Assert.assertTrue(refusal, refusal.contains("remediation"));
		rerun.onJobCompleted(WORKSTREAM, blocked("job-fix"));
		Assert.assertTrue("nothing is submitted", submitted.isEmpty());
		Assert.assertTrue("no request was recorded, so nothing is announced", notices.isEmpty());
	}

	/**
	 * A job the controller holds no submission for (a completion-listener
	 * wake-up, or a job that already ended) cannot be re-run, and says so.
	 */
	@Test(timeout = 30000)
	public void requestWithoutAStoredSubmissionIsRefused() {
		BlockedJobRerun rerun = rerun();

		String refusal = rerun.request("job-wakeup", macos());

		Assert.assertNotNull(refusal);
		Assert.assertTrue(refusal, refusal.contains("no submission"));
	}

	/** While automated jobs are switched off a re-run is neither promised nor submitted. */
	@Test(timeout = 30000)
	public void automatedJobsSwitchedOffStopsTheReRun() {
		BlockedJobRerun rerun = rerun();
		accepting = false;
		Assert.assertNotNull("the request is refused while automated jobs are off",
				rerun.request(JOB, macos()));

		accepting = true;
		Assert.assertNull(rerun.request(JOB, macos()));
		accepting = false;
		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertTrue("nothing is submitted once the switch is off", submitted.isEmpty());
		Assert.assertEquals(1, notices.size());
		Assert.assertTrue(notices.get(0), notices.get(0).contains("switched off"));
	}

	/** A label that would not travel to a Node as written is refused before anything is recorded. */
	@Test(timeout = 30000)
	public void unencodableLabelIsRefused() {
		BlockedJobRerun rerun = rerun();

		Assert.assertNotNull(rerun.request(JOB, Map.of("platform", "mac::os")));
		Assert.assertNotNull(rerun.request(JOB, Map.of()));
		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));
		Assert.assertTrue(submitted.isEmpty());
	}

	/**
	 * A job that asked for a re-run but ended any way other than blocked is not
	 * re-run, and the workstream is told why.
	 */
	@Test(timeout = 30000)
	public void jobThatEndsOtherwiseIsNotReRun() {
		BlockedJobRerun rerun = rerun();
		rerun.request(JOB, macos());

		rerun.onJobCompleted(WORKSTREAM, JobCompletionEvent.success(JOB, "Profile the Metal kernels."));
		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertTrue("neither ending submits anything", submitted.isEmpty());
		Assert.assertEquals(1, notices.size());
		Assert.assertTrue(notices.get(0), notices.get(0).contains("SUCCESS"));
	}

	/** A report that names no labels withdraws an earlier request. */
	@Test(timeout = 30000)
	public void withdrawnRequestIsNotActedOn() {
		BlockedJobRerun rerun = rerun();
		rerun.request(JOB, macos());

		rerun.withdraw(JOB);
		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertTrue(submitted.isEmpty());
		Assert.assertTrue(notices.isEmpty());
	}

	/**
	 * A re-run refused because another job is in flight on its branch names that
	 * job in the refusal. It is reported as not submitted, with the reason, and
	 * the job in the way is neither announced as the re-run nor recorded as one.
	 */
	@Test(timeout = 30000)
	public void collisionRefusalIsNotMistakenForAReRun() {
		BlockedJobRerun rerun = rerun();
		submitResponse = "{\"ok\":true,\"skipped\":true,\"reason\":\"the branch is taken\","
				+ "\"refusal\":\"collision\",\"blockingJobs\":[{\"jobId\":\"job-other\","
				+ "\"workstreamId\":\"" + WORKSTREAM + "\"}]}";
		rerun.request(JOB, macos());

		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertTrue("the job in the way is not a re-run: " + triggerReasons, triggerReasons.isEmpty());
		Assert.assertEquals(1, notices.size());
		Assert.assertTrue(notices.get(0), notices.get(0).contains("the branch is taken"));
		Assert.assertFalse(notices.get(0), notices.get(0).contains("job-other"));
	}

	/**
	 * When the submit path refuses the re-run (no agents connected, a
	 * submit-time limit, a remediation cap) the refusal is posted to the
	 * workstream and no trigger reason is recorded.
	 */
	@Test(timeout = 30000)
	public void refusedReRunIsReported() {
		BlockedJobRerun rerun = rerun();
		submitResponse = "{\"ok\":false,\"error\":\"No agents connected\"}";
		rerun.request(JOB, macos());

		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertEquals(1, submitted.size());
		Assert.assertTrue(triggerReasons.isEmpty());
		Assert.assertEquals(1, notices.size());
		Assert.assertTrue(notices.get(0), notices.get(0).contains("No agents connected"));
	}

	/**
	 * When the branch queue answers the re-run as queued (other work is in
	 * flight on the branch), the workstream is told it was queued and under
	 * which entry, not that it was refused, and no trigger reason is recorded
	 * because no job exists yet.
	 */
	@Test(timeout = 30000)
	public void queuedReRunIsReportedAsQueued() {
		BlockedJobRerun rerun = rerun();
		submitResponse = "{\"ok\":true,\"queued\":true,\"queueId\":\"entry-9\",\"skipped\":true,"
				+ "\"reason\":\"Queued behind the work on branch b\"}";
		rerun.request(JOB, macos());

		rerun.onJobCompleted(WORKSTREAM, blocked(JOB));

		Assert.assertEquals(1, submitted.size());
		Assert.assertTrue(triggerReasons.isEmpty());
		Assert.assertEquals(1, notices.size());
		Assert.assertTrue(notices.get(0), notices.get(0).contains("queued as entry entry-9"));
		Assert.assertFalse(notices.get(0), notices.get(0).contains("not submitted"));
	}
}
