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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link JobCompletionEvent} covering factory methods,
 * builder-pattern setters, default values, and toString output.
 */
public class JobCompletionEventTest extends TestSuiteBase {

	/** Verifies that a success event is created with the SUCCESS status. */
	@Test(timeout = 30000)
	public void successEventHasCorrectStatus() {
		JobCompletionEvent event = JobCompletionEvent.success("job-1", "Test job");
		assertEquals(JobCompletionEvent.Status.SUCCESS, event.getStatus());
	}

	/**
	 * {@link JobCompletionEvent#deliveredForPullRequest()} — the predicate the
	 * controller's auto-PR gate uses to decide whether a DEGRADED job still
	 * opens its pull request — is true exactly when a primary commit exists,
	 * and false when neither a commit nor a dependent-repo push does.
	 */
	@Test(timeout = 30000)
	public void deliveredForPullRequestFollowsCommitPresence() {
		JobCompletionEvent withCommit = new JobCompletionEvent(
				"job-d", JobCompletionEvent.Status.DEGRADED, "killed but productive");
		withCommit.withGitInfo("feature/z", "mainline-ref", List.of("A.java"), List.of(), true);
		assertTrue("a commit must count as delivered", withCommit.deliveredForPullRequest());

		JobCompletionEvent nothing = new JobCompletionEvent(
				"job-e", JobCompletionEvent.Status.DEGRADED, "nothing committed");
		nothing.withGitInfo("feature/z", null, List.of(), List.of("A.java"), false);
		assertFalse("no commit and no dependent push is not delivered",
				nothing.deliveredForPullRequest());
	}

	/**
	 * A DEGRADED event's reason travels in {@code errorMessage} exactly as a
	 * FAILED event's does, and {@link JobCompletionEvent#fromStatusBody} must
	 * restore it on the controller side. Before the fix the reconstruction read
	 * {@code errorMessage} only for FAILED, so a signal-killed-but-productive
	 * primary's degraded reason — the very thing this change reports — was lost.
	 */
	@Test(timeout = 30000)
	public void fromStatusBodyRestoresErrorMessageForDegraded() {
		JobCompletionEvent original = JobCompletionEvent.degraded(
				"job-deg", "killed but productive",
				"Primary session was killed by external SIGTERM after running 1m 30s");
		original.withGitInfo("feature/z", "mainline-ref", List.of("A.java"), List.of(), true);

		JobCompletionEvent rebuilt = JobCompletionEvent.fromStatusBody(
				"job-deg", JobCompletionEvent.Status.DEGRADED, "killed but productive",
				original.toJson());

		assertEquals(JobCompletionEvent.Status.DEGRADED, rebuilt.getStatus());
		assertEquals(original.getErrorMessage(), rebuilt.getErrorMessage());
	}

	/**
	 * The auto-publish-when-degraded marker survives a {@code toJson()} ->
	 * {@link JobCompletionEvent#fromStatusBody} round trip, so the controller's
	 * reconstructed event knows the grader opted this degraded outcome into the
	 * auto-pull-request path.
	 */
	@Test(timeout = 30000)
	public void autoPublishWhenDegradedSurvivesRoundTrip() {
		JobCompletionEvent original = JobCompletionEvent.degraded(
				"job-ap", "killed but productive", "killed after 1m")
				.withAutoPublishWhenDegraded(true);
		original.withGitInfo("feature/z", "mainline-ref", List.of("A.java"), List.of(), true);

		JobCompletionEvent rebuilt = JobCompletionEvent.fromStatusBody(
				"job-ap", JobCompletionEvent.Status.DEGRADED, "killed but productive",
				original.toJson());

		assertTrue("the auto-publish marker must survive reconstruction",
				rebuilt.isAutoPublishWhenDegraded());
	}

	/**
	 * The start and finish a job reports for its own execution survive a
	 * {@code toJson()} -> {@link JobCompletionEvent#fromStatusBody} round trip,
	 * so the receiver records when the job actually ran; an event that reports
	 * neither reconstructs with neither.
	 */
	@Test(timeout = 30000)
	public void reportedStartAndFinishSurviveRoundTrip() {
		JobCompletionEvent original = JobCompletionEvent.failed("job-t", "timed", "the review session failed", null);
		original.setStartedAt(Instant.parse("2026-08-22T12:00:00Z"));
		original.setFinishedAt(Instant.parse("2026-08-22T12:33:20Z"));

		JobCompletionEvent rebuilt = JobCompletionEvent.fromStatusBody(
				"job-t", JobCompletionEvent.Status.FAILED, "timed", original.toJson());
		assertEquals(original.getStartedAt(), rebuilt.getStartedAt());
		assertEquals(original.getFinishedAt(), rebuilt.getFinishedAt());

		JobCompletionEvent untimed = JobCompletionEvent.fromStatusBody("job-u", JobCompletionEvent.Status.SUCCESS,
				"untimed", JobCompletionEvent.success("job-u", "untimed").toJson());
		Assert.assertNull(untimed.getStartedAt());
		Assert.assertNull(untimed.getFinishedAt());
	}

	/**
	 * A status post whose start or finish is present but not an ISO-8601 instant
	 * is refused, naming the unreadable text, rather than read as reporting no
	 * time: only a job's own defect can produce one. An empty time is an absent
	 * one, and a readable field beside it is still read.
	 */
	@Test(timeout = 30000)
	public void unreadableReportedInstantsAreRefused() {
		try {
			JobCompletionEvent.fromStatusBody("job-g", JobCompletionEvent.Status.FAILED,
					"garbled", "{\"startedAt\":\"yesterday afternoon\",\"finishedAt\":\"2026-08-22T12:33:20Z\"}");
			Assert.fail("an unreadable start must be refused");
		} catch (DateTimeParseException e) {
			assertEquals("yesterday afternoon", e.getParsedString());
		}

		try {
			JobCompletionEvent.fromStatusBody("job-f", JobCompletionEvent.Status.FAILED,
					"garbled", "{\"finishedAt\":\"2026-13-45T99:00:00Z\"}");
			Assert.fail("an unreadable finish must be refused");
		} catch (DateTimeParseException e) {
			assertEquals("2026-13-45T99:00:00Z", e.getParsedString());
		}

		JobCompletionEvent empty = JobCompletionEvent.fromStatusBody("job-e", JobCompletionEvent.Status.FAILED,
				"empty", "{\"startedAt\":\"\",\"finishedAt\":\"2026-08-22T12:33:20Z\"}");
		Assert.assertNull(empty.getStartedAt());
		assertEquals(Instant.parse("2026-08-22T12:33:20Z"), empty.getFinishedAt());
	}

	/**
	 * {@link JobCompletionEvent#shouldAutoPublishDegraded()} — the gate the
	 * controller uses for a DEGRADED event — is true only when the grader marked
	 * the outcome auto-publishable AND it delivered something to open a PR for.
	 * An unmarked degraded event with a commit (an abandoned test run, an
	 * exhausted post-completion gate) is NOT published, and a marked event with
	 * no delivery is not either.
	 */
	@Test(timeout = 30000)
	public void shouldAutoPublishDegradedRequiresMarkAndDelivery() {
		JobCompletionEvent marked = new JobCompletionEvent(
				"job-k", JobCompletionEvent.Status.DEGRADED, "killed but productive")
				.withAutoPublishWhenDegraded(true);
		marked.withGitInfo("feature/z", "mainline-ref", List.of("A.java"), List.of(), true);
		assertTrue("marked and delivered must publish", marked.shouldAutoPublishDegraded());

		JobCompletionEvent unmarkedWithCommit = new JobCompletionEvent(
				"job-u", JobCompletionEvent.Status.DEGRADED, "abandoned test run");
		unmarkedWithCommit.withGitInfo("feature/z", "mainline-ref", List.of("A.java"), List.of(), true);
		assertFalse("an unmarked degraded reason must not publish even with a commit",
				unmarkedWithCommit.shouldAutoPublishDegraded());

		JobCompletionEvent markedNoDelivery = new JobCompletionEvent(
				"job-n", JobCompletionEvent.Status.DEGRADED, "killed, nothing committed")
				.withAutoPublishWhenDegraded(true);
		markedNoDelivery.withGitInfo("feature/z", null, List.of(), List.of(), false);
		assertFalse("a marked event with nothing delivered must not publish",
				markedNoDelivery.shouldAutoPublishDegraded());
	}

	/** Verifies that a failed event captures the error message and exception. */
	@Test(timeout = 30000)
	public void failedEventCapturesError() {
		RuntimeException cause = new RuntimeException("cause");
		JobCompletionEvent event = JobCompletionEvent.failed("job-2", "Failing job", "msg", cause);

		assertEquals(JobCompletionEvent.Status.FAILED, event.getStatus());
		assertEquals("msg", event.getErrorMessage());
		assertNotNull(event.getException());
		assertEquals(cause, event.getException());
	}

	/** Verifies that withGitInfo sets branch, commit hash, staged files, skipped files, and push flag. */
	@Test(timeout = 30000)
	public void withGitInfoSetsAllFields() {
		List<String> staged = Arrays.asList("file1.java", "file2.java");
		List<String> skipped = Arrays.asList("README.md");

		JobCompletionEvent event = JobCompletionEvent.success("job-3", "Git job")
				.withGitInfo("feature-branch", "abc123", staged, skipped, true);

		assertEquals("feature-branch", event.getTargetBranch());
		assertEquals("abc123", event.getCommitHash());
		assertEquals(staged, event.getStagedFiles());
		assertEquals(skipped, event.getSkippedFiles());
		assertTrue(event.isPushed());
	}

	/**
	 * A successful job whose git info shows no commit, nothing staged and
	 * nothing held back is "without changes"; any one of those, a failure, or
	 * a missing branch makes it not.
	 */
	@Test(timeout = 30000)
	public void successWithoutChangesRequiresAnUntouchedBranch() {
		assertTrue(JobCompletionEvent.success("j", "review")
				.withGitInfo("feature/x", null, null, null, false).isSuccessWithoutChanges());

		assertFalse("a commit is a change", JobCompletionEvent.success("j", "review")
				.withGitInfo("feature/x", "abc", Arrays.asList("A.java"), null, true).isSuccessWithoutChanges());
		assertFalse("a held-back file is a change", JobCompletionEvent.success("j", "review")
				.withGitInfo("feature/x", null, null, Arrays.asList("pom.xml (blocked)"), false)
				.isSuccessWithoutChanges());
		assertFalse("no branch, no review loop", JobCompletionEvent.success("j", "review")
				.withGitInfo(null, null, null, null, false).isSuccessWithoutChanges());
		assertFalse("a failure is not a settled loop", JobCompletionEvent.failed("j", "review", "boom", null)
				.withGitInfo("feature/x", null, null, null, false).isSuccessWithoutChanges());
	}

	/**
	 * A successful job whose only committed change is an {@code .ftignore}-marked
	 * path settles the review loop ({@code isSettledWithoutReview()}) even though
	 * it is a pushed commit, so the controller starts the settled CI instead of
	 * looping; an ordinary commit does not, and the flag survives the JSON
	 * round-trip the controller rebuilds the event from.
	 */
	@Test(timeout = 30000)
	public void onlyIgnoredChangesSettlesTheLoopAndSurvivesSerialization() {
		JobCompletionEvent ignored = JobCompletionEvent.success("j", "review")
				.withGitInfo("feature/x", "abc", Arrays.asList("docs/internals/vendor-promotion-log/e.md"), null, true)
				.withOnlyIgnoredChanges(true);
		assertTrue("an ignored-only commit settles the loop", ignored.isSettledWithoutReview());
		assertFalse("but it is not change-free", ignored.isSuccessWithoutChanges());

		assertFalse("an ordinary commit does not settle the loop",
				JobCompletionEvent.success("j", "review")
						.withGitInfo("feature/x", "abc", Arrays.asList("A.java"), null, true)
						.isSettledWithoutReview());

		JobCompletionEvent restored = JobCompletionEvent.fromStatusBody(
				"j", JobCompletionEvent.Status.SUCCESS, "review", ignored.toJson());
		assertTrue("onlyIgnoredChanges survives the JSON round-trip", restored.isOnlyIgnoredChanges());
		assertTrue(restored.isSettledWithoutReview());
	}

	/**
	 * {@code isPrimaryPushed()} requires both staged primary files and a push;
	 * {@code hasPushedWork()} is also true when only a dependent repository was
	 * pushed, so a dependent-only job still counts as having pushed work.
	 */
	@Test(timeout = 30000)
	public void pushedWorkPredicatesDistinguishPrimaryFromDependent() {
		JobCompletionEvent primary = JobCompletionEvent.success("j", "primary")
				.withGitInfo("feature/x", "abc", Arrays.asList("A.java"), null, true);
		assertTrue("staged files that were pushed are a primary push", primary.isPrimaryPushed());
		assertTrue(primary.hasPushedWork());

		JobCompletionEvent stagedNotPushed = JobCompletionEvent.success("j", "primary")
				.withGitInfo("feature/x", "abc", Arrays.asList("A.java"), null, false);
		assertFalse("staged but not pushed is not a primary push", stagedNotPushed.isPrimaryPushed());
		assertFalse(stagedNotPushed.hasPushedWork());

		JobCompletionEvent dependentOnly = JobCompletionEvent.success("j", "dependent")
				.withGitInfo("feature/x", null, null, null, false)
				.withDependentRepoPushes(List.of(new DependentRepoPush(
						"https://github.com/acme/lib.git", "feature/x", "abc123", false)));
		assertFalse("no primary staged files means no primary push", dependentOnly.isPrimaryPushed());
		assertTrue("a dependent push is still pushed work", dependentOnly.hasPushedWork());

		JobCompletionEvent nothing = JobCompletionEvent.success("j", "review")
				.withGitInfo("feature/x", null, null, null, false);
		assertFalse(nothing.isPrimaryPushed());
		assertFalse("a job that pushed nothing has no pushed work", nothing.hasPushedWork());
	}

	/** Verifies that withPullRequestUrl stores the URL on the event. */
	@Test(timeout = 30000)
	public void withPullRequestUrlSetsUrl() {
		JobCompletionEvent event = JobCompletionEvent.success("job-4", "PR job")
				.withPullRequestUrl("https://github.com/org/repo/pull/1");

		assertEquals("https://github.com/org/repo/pull/1", event.getPullRequestUrl());
	}

	/** Verifies that self-notify defaults to false. */
	@Test(timeout = 30000)
	public void selfNotifyDefaultsToFalse() {
		JobCompletionEvent event = JobCompletionEvent.success("job-5", "Shell job");
		assertFalse(event.isSelfNotify());
	}

	/** Verifies that withSelfNotify stores the flag on the event. */
	@Test(timeout = 30000)
	public void withSelfNotifySetsFlag() {
		JobCompletionEvent event = JobCompletionEvent.success("job-6", "Shell job")
				.withSelfNotify(true);
		assertTrue(event.isSelfNotify());
	}

	/** Verifies that toJson serializes the self-notify flag. */
	@Test(timeout = 30000)
	public void toJsonIncludesSelfNotify() {
		JobCompletionEvent event = JobCompletionEvent.success("job-7", "Shell job")
				.withSelfNotify(true);
		assertTrue("toJson output must include the selfNotify flag: " + event.toJson(),
				event.toJson().contains("\"selfNotify\":true"));
	}

	/**
	 * A dependent-repo push survives {@code toJson()} ->
	 * {@link DependentRepoPush#listFromJson(String)} with its URL, branch, and
	 * hash intact, which is how the job's report reaches the controller.
	 */
	@Test(timeout = 30000)
	public void dependentRepoPushesRoundTripThroughJson() {
		DependentRepoPush push = new DependentRepoPush(
				"https://github.com/acme/lib.git", "feature/x", "0123456789ab", false);
		JobCompletionEvent event = JobCompletionEvent.success("job-dep", "Dependent push")
				.withDependentRepoPushes(List.of(push));

		List<DependentRepoPush> parsed = DependentRepoPush.listFromJson(event.toJson());

		assertEquals(1, parsed.size());
		assertEquals("https://github.com/acme/lib.git", parsed.get(0).repoUrl());
		assertEquals("feature/x", parsed.get(0).branch());
		assertEquals("0123456789ab", parsed.get(0).commitHash());
	}

	/**
	 * A dependent push that only brought the branch up to date with its base
	 * is reported but is not work: it is left out of
	 * {@link JobCompletionEvent#getDependentWorkPushes()}, so a job whose only
	 * push is such a branch has no pushed work, delivers nothing for a pull
	 * request and is still change-free. A push carrying work alongside it
	 * changes every one of those answers.
	 */
	@Test(timeout = 30000)
	public void baseContentOnlyDependentPushIsNotWork() {
		DependentRepoPush upToDate = new DependentRepoPush(
				"https://github.com/acme/lib.git", "feature/x", "0123456789ab", true);
		JobCompletionEvent syncOnly = JobCompletionEvent.success("j", "sync only")
				.withGitInfo("feature/x", null, null, null, false)
				.withDependentRepoPushes(List.of(upToDate));

		Assert.assertEquals("the push is still reported",
				List.of(upToDate), syncOnly.getDependentRepoPushes());
		assertTrue("a branch brought up to date carries no work", syncOnly.getDependentWorkPushes().isEmpty());
		assertFalse(syncOnly.hasPushedDependentWork());
		assertFalse("taking on the base's content is not pushed work", syncOnly.hasPushedWork());
		assertFalse("nothing to open a pull request for", syncOnly.deliveredForPullRequest());
		assertTrue("the branch is as the job found it", syncOnly.isSuccessWithoutChanges());

		DependentRepoPush work = new DependentRepoPush(
				"https://github.com/acme/other.git", "feature/x", "0123456789cd", false);
		JobCompletionEvent withWork = JobCompletionEvent.success("j", "work")
				.withGitInfo("feature/x", null, null, null, false)
				.withDependentRepoPushes(List.of(upToDate, work));

		Assert.assertEquals("only the push with content of its own is work",
				List.of(work), withWork.getDependentWorkPushes());
		assertTrue(withWork.hasPushedDependentWork());
		assertTrue(withWork.hasPushedWork());
		assertTrue(withWork.deliveredForPullRequest());
		assertFalse(withWork.isSuccessWithoutChanges());
	}

	/**
	 * {@link DependentRepoPush#onlyBaseContent()} survives the JSON the
	 * controller rebuilds the event from, and a push serialized without the
	 * member, as by a worker that predates it, reads as work.
	 */
	@Test(timeout = 30000)
	public void onlyBaseContentSurvivesJsonAndDefaultsToWork() {
		JobCompletionEvent event = JobCompletionEvent.success("job-dep", "Dependent push")
				.withDependentRepoPushes(List.of(
						new DependentRepoPush("https://github.com/acme/lib.git", "feature/x", "0123456789ab", true),
						new DependentRepoPush("https://github.com/acme/other.git", "feature/x", "0123456789cd", false)));

		List<DependentRepoPush> parsed = DependentRepoPush.listFromJson(event.toJson());
		assertEquals(2, parsed.size());
		assertTrue("a base-content-only push stays one", parsed.get(0).onlyBaseContent());
		assertFalse("a push with work stays one", parsed.get(1).onlyBaseContent());

		List<DependentRepoPush> legacy = DependentRepoPush.listFromJson(
				"{\"dependentRepoPushes\":[{\"repoUrl\":\"https://github.com/acme/lib.git\","
						+ "\"branch\":\"feature/x\",\"commitHash\":\"0123456789ab\"}]}");
		assertEquals(1, legacy.size());
		assertFalse("a push without the member is treated as work", legacy.get(0).onlyBaseContent());
	}

	/** A body with no pushes yields an empty list rather than null. */
	@Test(timeout = 30000)
	public void jsonWithoutPushesYieldsEmptyList() {
		JobCompletionEvent event = JobCompletionEvent.success("job-none", "No pushes");

		assertNotNull(DependentRepoPush.listFromJson(event.toJson()));
		assertTrue(DependentRepoPush.listFromJson(event.toJson()).isEmpty());
	}

	/** Verifies that staged and skipped file lists default to non-null empty lists. */
	@Test(timeout = 30000)
	public void defaultListsAreEmpty() {
		JobCompletionEvent event = JobCompletionEvent.success("job-5", "Default lists");

		assertNotNull(event.getStagedFiles());
		assertTrue(event.getStagedFiles().isEmpty());
		assertNotNull(event.getSkippedFiles());
		assertTrue(event.getSkippedFiles().isEmpty());
	}

	/** Verifies that toString includes the job ID, status, and commit hash. */
	@Test(timeout = 30000)
	public void toStringIncludesKeyFields() {
		JobCompletionEvent event = JobCompletionEvent.success("job-6", "ToString job")
				.withGitInfo("main", "def456", null, null, false);

		String str = event.toString();
		assertTrue("toString should contain jobId", str.contains("job-6"));
		assertTrue("toString should contain status name", str.contains("SUCCESS"));
		assertTrue("toString should contain commitHash", str.contains("def456"));
	}

	/** A description within the budget is returned unchanged. */
	@Test(timeout = 30000)
	public void shortDescriptionLeavesAFittingDescriptionAlone() {
		JobCompletionEvent event = JobCompletionEvent.success("job-7", "Short");

		assertEquals("Short", event.shortDescription(5));
		assertEquals("Short", event.shortDescription(80));
	}

	/** A description past the budget is elided with an ellipsis. */
	@Test(timeout = 30000)
	public void shortDescriptionElidesPastTheBudget() {
		JobCompletionEvent event = JobCompletionEvent.success("job-7", "Add alert delivery");

		assertEquals("Add a...", event.shortDescription(8));
	}

	/**
	 * A budget too small to hold the ellipsis truncates plainly instead of
	 * throwing. The budget comes from whatever channel is reporting the job,
	 * so an awkward one is a reason to shorten differently.
	 */
	@Test(timeout = 30000)
	public void shortDescriptionSurvivesABudgetSmallerThanTheEllipsis() {
		JobCompletionEvent event = JobCompletionEvent.success("job-7", "Add alert delivery");

		assertEquals("A", event.shortDescription(1));
		assertEquals("Ad", event.shortDescription(2));
		assertEquals("Add", event.shortDescription(3));
	}

	/** A budget of zero or less yields an empty string, never an exception. */
	@Test(timeout = 30000)
	public void shortDescriptionSurvivesANonPositiveBudget() {
		JobCompletionEvent event = JobCompletionEvent.success("job-7", "Add alert delivery");

		assertEquals("", event.shortDescription(0));
		assertEquals("", event.shortDescription(-1));
	}

	/** A missing description yields an empty string rather than null. */
	@Test(timeout = 30000)
	public void shortDescriptionOfAMissingDescriptionIsEmpty() {
		JobCompletionEvent event = JobCompletionEvent.success("job-7", null);

		assertEquals("", event.shortDescription(80));
		assertEquals("", event.shortDescription(1));
	}

	/** Only positively-costed runners survive the positive-cost filter. */
	@Test(timeout = 30000)
	public void positiveCostByRunnerExcludesZeroAndNegativeRunners() {
		JobCompletionEvent event = JobCompletionEvent.success("job-8", "Mixed costs");
		Map<String, Double> costs = new HashMap<>();
		costs.put("claude", 1.25);
		costs.put("free-runner", 0.0);
		costs.put("refunded", -0.5);
		event.setCostByRunner(costs);

		Map<String, Double> positive = event.getPositiveCostByRunner();
		assertEquals(1, positive.size());
		assertEquals(Double.valueOf(1.25), positive.get("claude"));
		assertFalse(positive.containsKey("free-runner"));
		assertFalse(positive.containsKey("refunded"));
	}

	/** Percentages are zero, not a divide-by-zero, when the denominator is absent. */
	@Test(timeout = 30000)
	public void apiAndCostPercentAreZeroWhenNoWallTimeOrCost() {
		JobCompletionEvent event = JobCompletionEvent.success("job-9", "No metrics");

		assertEquals(0, event.getApiTimePercent());
		assertEquals(0, event.getCostPercent(5.0));
	}
}
