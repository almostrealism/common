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
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static io.flowtree.jobs.FakeGitHubProxy.BRANCH;
import static io.flowtree.jobs.FakeGitHubProxy.DEPENDENT_PATH;
import static io.flowtree.jobs.FakeGitHubProxy.PRIMARY_PATH;
import static io.flowtree.jobs.FakeGitHubProxy.REPOSITORIES;
import static io.flowtree.jobs.FakeGitHubProxy.thread;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link BranchPullRequests}: the branch's open pull request in the
 * primary and every dependent repository, the unresolved, unanswered review
 * threads on them, and the completion gate that holds a review-feedback job to
 * those threads ({@link JobWorkOutcome#unaddressedReviewFeedback}).
 */
public class BranchPullRequestsTest extends TestSuiteBase {

	/** The companion pull request's open, unanswered thread. */
	private static final String COMPANION_THREAD =
			"https://github.com/example-lib/framework-dep/pull/42#discussion_r1";

	/** A proxy where both repositories have a pull request open. */
	private static FakeGitHubProxy bothOpen() {
		return new FakeGitHubProxy()
				.withOpenPullRequest("example-org/app-primary", 11)
				.withOpenPullRequest("example-lib/framework-dep", 42);
	}

	/**
	 * Returns a job asked to resolve PR comments whose only commit was in the
	 * repository at {@code repoPath}.
	 */
	private static CodingAgentJob reviewJobCommittedIn(String repoPath) {
		CodingAgentJob job = new CodingAgentJob("gate", "please resolve issues found in PR comments");
		job.setWorkingDirectory(PRIMARY_PATH);
		job.setCommitHandlerForTesting(new GitCommitHandler(job) {
			@Override
			boolean hasCommittedIn(String path) {
				return repoPath.equals(path);
			}
		});
		return job;
	}

	/** Every repository's open pull request is listed, primary first, each routed through its own org. */
	@Test(timeout = 30000)
	public void openListsEveryRepositoryPrimaryFirst() {
		FakeGitHubProxy proxy = bothOpen();
		List<BranchPullRequests.OpenPullRequest> open =
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES).open();
		assertEquals(2, open.size());
		assertEquals("example-org/app-primary", open.get(0).ownerRepo());
		assertEquals(11, open.get(0).number());
		assertFalse(open.get(0).dependent());
		assertEquals("example-lib/framework-dep", open.get(1).ownerRepo());
		assertEquals(42, open.get(1).number());
		assertEquals(DEPENDENT_PATH, open.get(1).repoPath());
		assertTrue(open.get(1).dependent());
		assertTrue(proxy.requests.get(1).startsWith("GET example-lib /repos/example-lib/framework-dep/pulls?"));
		assertTrue(open.get(1).describe().contains("#42"));
		assertTrue(open.get(1).describe().contains("dependent repository at `" + DEPENDENT_PATH + "`"));
	}

	/** A repository without an open pull request contributes nothing, and is not unchecked. */
	@Test(timeout = 30000)
	public void repositoryWithoutOpenPullRequestIsSkipped() {
		FakeGitHubProxy proxy = new FakeGitHubProxy()
				.withOpenPullRequest("example-lib/framework-dep", 42)
				.withThreads("example-lib/framework-dep", "[]");
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		List<BranchPullRequests.OpenPullRequest> open = prs.open();
		assertEquals(1, open.size());
		assertEquals(42, open.get(0).number());
		assertTrue(prs.unchecked().isEmpty());
	}

	/**
	 * A repository whose pull-request lookup fails is not mistaken for one
	 * with no pull request: it is recorded as unchecked, while the other
	 * repository's pull request is still listed.
	 */
	@Test(timeout = 30000)
	public void failedLookupIsUncheckedRatherThanClean() {
		FakeGitHubProxy proxy = new FakeGitHubProxy()
				.withFailingLookup("example-org/app-primary")
				.withOpenPullRequest("example-lib/framework-dep", 42)
				.withThreads("example-lib/framework-dep", "[]");
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		assertEquals(1, prs.open().size());
		assertEquals(42, prs.open().get(0).number());
		assertTrue(prs.unansweredThreads().isEmpty());
		List<BranchPullRequests.UncheckedRepository> unchecked = prs.unchecked();
		assertEquals(1, unchecked.size());
		assertEquals(PRIMARY_PATH, unchecked.get(0).repoPath());
		assertTrue(unchecked.get(0).description().contains("example-org/app-primary"));
		assertTrue(unchecked.get(0).description().contains("could not be looked up"));
	}

	/** A lookup answering something other than a list of pull requests is unchecked too. */
	@Test(timeout = 30000)
	public void malformedLookupAnswerIsUnchecked() {
		FakeGitHubProxy proxy = new FakeGitHubProxy() {
			@Override
			protected JsonNode request(String method, String org, String apiPath, String body) {
				return new ObjectMapper().createObjectNode().put("message", "Bad credentials");
			}
		};
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		assertTrue(prs.open().isEmpty());
		assertEquals(2, prs.unchecked().size());
		assertEquals(DEPENDENT_PATH, prs.unchecked().get(1).repoPath());
	}

	/** The lookup is made once and remembered. */
	@Test(timeout = 30000)
	public void openIsLookedUpOnce() {
		FakeGitHubProxy proxy = bothOpen();
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		prs.open();
		prs.open();
		assertEquals(2, proxy.requests.size());
	}

	/**
	 * Only an unresolved thread nobody answered counts: a resolved thread, a
	 * thread with a reply, and a thread opened by an account the agent is told
	 * never to answer are all left out. A clean primary pull request does not
	 * hide the companion's thread.
	 */
	@Test(timeout = 30000)
	public void unansweredThreadOnCompanionIsFoundWhenPrimaryIsClean() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreads("example-lib/framework-dep", "["
						+ thread(false, 1, "copilot-pull-request-reviewer", COMPANION_THREAD) + ","
						+ thread(true, 1, "copilot-pull-request-reviewer", "resolved") + ","
						+ thread(false, 2, "copilot-pull-request-reviewer", "answered") + ","
						+ thread(false, 1, "coderabbitai", "never-answer") + "]");
		List<BranchPullRequests.UnansweredThread> unanswered =
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES).unansweredThreads();
		assertEquals(1, unanswered.size());
		assertEquals(COMPANION_THREAD, unanswered.get(0).url());
		assertEquals(42, unanswered.get(0).pullRequest().number());
		assertEquals("src/Thing.java", unanswered.get(0).path());
		assertTrue(proxy.requests.contains("POST example-lib /graphql"));
	}

	/** A repository the job committed to is not held to its threads; the others still are. */
	@Test(timeout = 30000)
	public void repositoryTheJobCommittedToIsNotHeldToItsThreads() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary",
						"[" + thread(false, 1, "reviewer", "primary-thread") + "]")
				.withThreads("example-lib/framework-dep",
						"[" + thread(false, 1, "reviewer", COMPANION_THREAD) + "]");
		CodingAgentJob job = reviewJobCommittedIn(DEPENDENT_PATH);
		List<BranchPullRequests.UnansweredThread> unanswered = new JobWorkOutcome(job)
				.unaddressedReviewFeedback(job.getPrompt(), new BranchPullRequests(proxy, BRANCH, REPOSITORIES));
		assertEquals(1, unanswered.size());
		assertEquals("primary-thread", unanswered.get(0).url());
	}

	/**
	 * Agents post through the owner's own account, so who spoke last says
	 * nothing about whether an agent answered. A thread whose latest comment is
	 * a follow-up without the agent reply marker is still waiting, however many
	 * comments it has and whoever wrote them; one whose latest comment carries
	 * the marker is answered, even under the owner's login.
	 */
	@Test(timeout = 30000)
	public void threadIsAnsweredOnlyByAMarkedReply() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "["
						+ thread(false, 1, "owner", "owner-root") + ","
						+ thread(false, 3, "owner", "owner-follow-up", "Still broken, see the log.") + ","
						+ thread(false, 2, "owner", "agent-replied") + "]")
				.withThreads("example-lib/framework-dep", "[]");
		List<BranchPullRequests.UnansweredThread> unanswered =
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES).unansweredThreads();
		assertEquals(2, unanswered.size());
		assertEquals("owner-root", unanswered.get(0).url());
		assertEquals("owner-follow-up", unanswered.get(1).url());
	}

	/**
	 * A review pass that committed nothing anywhere while the owner's comment on
	 * the companion pull request waits is held by the completion gate, so it
	 * cannot end as a clean review that settles the loop.
	 */
	@Test(timeout = 30000)
	public void passThatCommittedNothingIsHeldToCompanionOwnerThreads() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreads("example-lib/framework-dep",
						"[" + thread(false, 2, "owner", COMPANION_THREAD, "Please also cover the empty case.") + "]");
		CodingAgentJob job = reviewJobCommittedIn("nowhere");
		List<BranchPullRequests.UnansweredThread> unanswered = new JobWorkOutcome(job)
				.unaddressedReviewFeedback(job.getPrompt(), new BranchPullRequests(proxy, BRANCH, REPOSITORIES));
		assertEquals(1, unanswered.size());
		assertEquals(COMPANION_THREAD, unanswered.get(0).url());
		assertEquals(42, unanswered.get(0).pullRequest().number());
	}

	/**
	 * Threads that cannot be read contribute no thread rather than failing,
	 * and each such pull request is recorded as unchecked, once, however
	 * often the view is asked.
	 */
	@Test(timeout = 30000)
	public void unreadableThreadsContributeNothing() {
		FakeGitHubProxy proxy = bothOpen();
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		assertTrue(prs.unansweredThreads().isEmpty());
		assertTrue(prs.unansweredThreads().isEmpty());
		List<BranchPullRequests.UncheckedRepository> unchecked = prs.unchecked();
		assertEquals(2, unchecked.size());
		assertEquals(PRIMARY_PATH, unchecked.get(0).repoPath());
		assertEquals(DEPENDENT_PATH, unchecked.get(1).repoPath());
		assertTrue(unchecked.get(1).description().contains("example-lib/framework-dep/pull/42"));
		assertEquals(2, prs.unchecked().size());
		assertEquals(2, proxy.requests.stream().filter(r -> r.startsWith("POST ")).count());
	}

	/** Prompts asking for review feedback are recognised; other prompts are not. */
	@Test(timeout = 30000)
	public void asksForReviewFeedbackRecognisesReviewRequests() {
		assertTrue(BranchPullRequests.asksForReviewFeedback("please resolve issues found in PR comments"));
		assertTrue(BranchPullRequests.asksForReviewFeedback("Resolve issues highlighted by pull request comments"));
		assertTrue(BranchPullRequests.asksForReviewFeedback("## Outstanding review feedback (read this first)"));
		assertTrue(BranchPullRequests.asksForReviewFeedback("Address the Copilot findings"));
		assertTrue(BranchPullRequests.asksForReviewFeedback("Fix the open review threads"));
		assertTrue(BranchPullRequests.asksForReviewFeedback("Reply to Copilot's review comments"));
		assertTrue(BranchPullRequests.asksForReviewFeedback("Act on the copilot suggestions"));
		assertFalse(BranchPullRequests.asksForReviewFeedback("Fix the failing build"));
		assertFalse(BranchPullRequests.asksForReviewFeedback("Review the design document"));
		assertFalse(BranchPullRequests.asksForReviewFeedback("Update the Copilot configuration"));
		assertFalse(BranchPullRequests.asksForReviewFeedback("Request a review from copilot"));
		assertFalse(BranchPullRequests.asksForReviewFeedback(null));
	}

	/** The description names every thread so the job record links to them. */
	@Test(timeout = 30000)
	public void describeListsEveryThread() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-lib/framework-dep",
						"[" + thread(false, 1, "reviewer", COMPANION_THREAD) + "]");
		String description = BranchPullRequests.describe(
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES).unansweredThreads(), List.of());
		assertTrue(description.startsWith("Review feedback left unaddressed: 1 "));
		assertTrue(description.contains(COMPANION_THREAD));
		assertFalse(description.contains("could not be checked"));
	}

	/** The description names what could not be checked, alone or after the threads. */
	@Test(timeout = 30000)
	public void describeNamesUncheckedRepositories() {
		List<BranchPullRequests.UncheckedRepository> unchecked = List.of(
				new BranchPullRequests.UncheckedRepository(PRIMARY_PATH, "first could not be read"),
				new BranchPullRequests.UncheckedRepository(DEPENDENT_PATH, "second could not be read"));
		assertEquals("Review feedback could not be checked, in repositories this job committed nothing to: "
						+ "first could not be read; second could not be read",
				BranchPullRequests.describe(List.of(), unchecked));

		BranchPullRequests.UnansweredThread thread = new BranchPullRequests.UnansweredThread(
				new BranchPullRequests.OpenPullRequest(DEPENDENT_PATH, "example-lib/framework-dep", 42,
						"https://github.com/example-lib/framework-dep/pull/42", true),
				"src/Thing.java", COMPANION_THREAD);
		String both = BranchPullRequests.describe(List.of(thread), unchecked.subList(0, 1));
		assertTrue(both.startsWith("Review feedback left unaddressed: 1 "));
		assertTrue(both.endsWith(COMPANION_THREAD + ". Review feedback could not be checked, in repositories"
				+ " this job committed nothing to: first could not be read"));
	}

	/**
	 * The completion gate holds a review-feedback job to a repository whose
	 * feedback could not be checked, unless the job committed there, and does
	 * not hold a job that was not asked for review feedback at all.
	 */
	@Test(timeout = 30000)
	public void gateHoldsReviewFeedbackJobToUncheckedRepositories() {
		CodingAgentJob job = reviewJobCommittedIn(DEPENDENT_PATH);
		FakeGitHubProxy proxy = new FakeGitHubProxy()
				.withFailingLookup("example-org/app-primary")
				.withFailingLookup("example-lib/framework-dep");
		List<BranchPullRequests.UncheckedRepository> unchecked = new JobWorkOutcome(job)
				.uncheckedReviewFeedback(job.getPrompt(), new BranchPullRequests(proxy, BRANCH, REPOSITORIES));
		assertEquals(1, unchecked.size());
		assertEquals(PRIMARY_PATH, unchecked.get(0).repoPath());

		CodingAgentJob other = new CodingAgentJob("gate", "Fix the failing build");
		FakeGitHubProxy untouched = new FakeGitHubProxy().withFailingLookup("example-org/app-primary");
		assertTrue(new JobWorkOutcome(other).uncheckedReviewFeedback(other.getPrompt(),
				new BranchPullRequests(untouched, BRANCH, REPOSITORIES)).isEmpty());
		assertTrue(untouched.requests.isEmpty());
	}

	/**
	 * The completion gate: a job asked to resolve PR comments is held to the
	 * companion pull request's unanswered thread when it committed nothing.
	 */
	@Test(timeout = 30000)
	public void gateHoldsReviewFeedbackJobToCompanionThread() {
		CodingAgentJob job = new CodingAgentJob("gate", "please resolve issues found in PR comments");
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreads("example-lib/framework-dep",
						"[" + thread(false, 1, "copilot-pull-request-reviewer", COMPANION_THREAD) + "]");
		List<BranchPullRequests.UnansweredThread> unaddressed = new JobWorkOutcome(job)
				.unaddressedReviewFeedback(job.getPrompt(), new BranchPullRequests(proxy, BRANCH, REPOSITORIES));
		assertEquals(1, unaddressed.size());
		assertEquals(COMPANION_THREAD, unaddressed.get(0).url());
	}

	/** The gate releases a job that committed in the thread's repository. */
	@Test(timeout = 30000)
	public void gateReleasesJobThatCommittedInTheThreadsRepository() {
		CodingAgentJob job = reviewJobCommittedIn(DEPENDENT_PATH);
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreads("example-lib/framework-dep",
						"[" + thread(false, 1, "reviewer", COMPANION_THREAD) + "]");
		assertTrue(new JobWorkOutcome(job).unaddressedReviewFeedback(job.getPrompt(),
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES)).isEmpty());
	}

	/** A job not asked for review feedback is not held to threads, and nothing is looked up. */
	@Test(timeout = 30000)
	public void gateIgnoresJobsNotAskedForReviewFeedback() {
		CodingAgentJob job = new CodingAgentJob("gate", "Fix the failing build");
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-lib/framework-dep",
						"[" + thread(false, 1, "reviewer", COMPANION_THREAD) + "]");
		assertTrue(new JobWorkOutcome(job).unaddressedReviewFeedback(job.getPrompt(),
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES)).isEmpty());
		assertTrue(proxy.requests.isEmpty());
	}

	/**
	 * The completion gate reads the repositories recorded while the workspace
	 * lock was held: before the capture each request reads them afresh, after
	 * it every request returns that one recorded view.
	 */
	@Test(timeout = 30000)
	public void captureRecordsThePullRequestViewForTheCompletionEvent() {
		CodingAgentJob job = new CodingAgentJob("gate", "please resolve issues found in PR comments");
		JobWorkOutcome outcome = new JobWorkOutcome(job);
		assertNotSame(outcome.branchPullRequests(), outcome.branchPullRequests());
		outcome.capture(false, null);
		BranchPullRequests captured = outcome.branchPullRequests();
		assertSame(captured, outcome.branchPullRequests());
		assertFalse(captured.spansDependentRepositories());
		assertTrue(captured.open().isEmpty());
	}

	/**
	 * Threads past the first page are read by following the cursor, so an
	 * unanswered thread on a later page is still found.
	 */
	@Test(timeout = 30000)
	public void threadsOnLaterPagesAreFound() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreadPages("example-lib/framework-dep",
						"[" + thread(false, 2, "reviewer", "answered") + "]",
						"[" + thread(true, 1, "reviewer", "resolved") + "]",
						"[" + thread(false, 1, "reviewer", COMPANION_THREAD) + "]");
		List<BranchPullRequests.UnansweredThread> unanswered =
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES).unansweredThreads();
		assertEquals(1, unanswered.size());
		assertEquals(COMPANION_THREAD, unanswered.get(0).url());
		assertEquals(42, unanswered.get(0).pullRequest().number());
		assertEquals(3, proxy.requests.stream().filter("POST example-lib /graphql"::equals).count());
	}

	/**
	 * A pull request whose later page cannot be read is unreadable as a whole:
	 * the threads on the pages that were read are not reported as if they were
	 * the complete listing.
	 */
	@Test(timeout = 30000)
	public void unreadableLaterPageMakesThePullRequestUnreadable() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary",
						"[" + thread(false, 1, "reviewer", "primary-thread") + "]")
				.withThreadPages("example-lib/framework-dep",
						"[" + thread(false, 1, "reviewer", COMPANION_THREAD) + "]", null);
		List<BranchPullRequests.UnansweredThread> unanswered =
				new BranchPullRequests(proxy, BRANCH, REPOSITORIES).unansweredThreads();
		assertEquals(1, unanswered.size());
		assertEquals("primary-thread", unanswered.get(0).url());
	}

	/**
	 * A pull request with a readable first page but an unreadable later one
	 * is recorded as unchecked, so the partial listing does not pass as clean.
	 */
	@Test(timeout = 30000)
	public void unreadableLaterPageIsUnchecked() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreadPages("example-lib/framework-dep",
						"[" + thread(false, 2, "reviewer", "answered") + "]", null);
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		assertTrue(prs.unansweredThreads().isEmpty());
		assertEquals(1, prs.unchecked().size());
		assertEquals(DEPENDENT_PATH, prs.unchecked().get(0).repoPath());
	}

	/**
	 * A page whose {@code pageInfo} is missing, or whose {@code hasNextPage}
	 * is not a boolean, cannot say whether the listing is complete, so the
	 * pull request is unchecked rather than reported clean from that page.
	 */
	@Test(timeout = 30000)
	public void pageWithoutBooleanHasNextPageIsUnchecked() {
		String node = "[" + thread(false, 1, "reviewer", COMPANION_THREAD) + "]";
		String[] connections = {
				"{\"nodes\":" + node + "}",
				"{\"pageInfo\":{},\"nodes\":" + node + "}",
				"{\"pageInfo\":{\"hasNextPage\":\"false\"},\"nodes\":" + node + "}",
				"{\"pageInfo\":{\"hasNextPage\":null},\"nodes\":" + node + "}"
		};
		for (String connection : connections) {
			FakeGitHubProxy proxy = bothOpen()
					.withThreads("example-org/app-primary", "[]")
					.withThreadConnection("example-lib/framework-dep", connection);
			BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
			assertTrue(connection, prs.unansweredThreads().isEmpty());
			assertEquals(connection, 1, prs.unchecked().size());
			assertEquals(DEPENDENT_PATH, prs.unchecked().get(0).repoPath());
		}
	}

	/**
	 * A thread node missing the fields the gate reads cannot be told apart
	 * from an answered thread, so the pull request is unchecked rather than
	 * reported clean with that thread silently dropped.
	 */
	@Test(timeout = 30000)
	public void malformedThreadNodeMakesPullRequestUnchecked() {
		String good = thread(false, 1, "reviewer", COMPANION_THREAD);
		String[] malformed = {
				"{\"isResolved\":false,\"comments\":{\"totalCount\":1}}",
				"{\"isResolved\":false,\"comments\":{\"totalCount\":1,\"nodes\":[]}}",
				"{\"isResolved\":false,\"comments\":{\"totalCount\":1,\"nodes\":\"x\"}}",
				"{\"isResolved\":false,\"comments\":{\"nodes\":[{\"url\":\"u\"}]}}",
				"{\"comments\":{\"totalCount\":1,\"nodes\":[{\"url\":\"u\"}]}}",
				"{\"isResolved\":false}",
				"null"
		};
		for (String node : malformed) {
			FakeGitHubProxy proxy = bothOpen()
					.withThreads("example-org/app-primary", "[]")
					.withThreadConnection("example-lib/framework-dep",
							"{\"pageInfo\":{\"hasNextPage\":false},\"nodes\":[" + good + "," + node + "]}");
			BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
			assertTrue(node, prs.unansweredThreads().isEmpty());
			assertEquals(node, 1, prs.unchecked().size());
			assertEquals(DEPENDENT_PATH, prs.unchecked().get(0).repoPath());
		}
	}

	/** A thread with no comments at all is complete without a first comment node. */
	@Test(timeout = 30000)
	public void threadWithNoCommentsIsReadable() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreadConnection("example-lib/framework-dep",
						"{\"pageInfo\":{\"hasNextPage\":false},\"nodes\":["
								+ "{\"isResolved\":false,\"comments\":{\"totalCount\":0,\"nodes\":[]}},"
								+ thread(false, 1, "reviewer", COMPANION_THREAD) + "]}");
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		assertEquals(1, prs.unansweredThreads().size());
		assertEquals(COMPANION_THREAD, prs.unansweredThreads().get(0).url());
		assertTrue(prs.unchecked().isEmpty());
	}

	/** A page that explicitly reports no next page is the complete listing. */
	@Test(timeout = 30000)
	public void pageWithFalseHasNextPageIsComplete() {
		FakeGitHubProxy proxy = bothOpen()
				.withThreads("example-org/app-primary", "[]")
				.withThreadConnection("example-lib/framework-dep",
						"{\"pageInfo\":{\"hasNextPage\":false},\"nodes\":["
								+ thread(false, 1, "reviewer", COMPANION_THREAD) + "]}");
		BranchPullRequests prs = new BranchPullRequests(proxy, BRANCH, REPOSITORIES);
		assertEquals(1, prs.unansweredThreads().size());
		assertEquals(COMPANION_THREAD, prs.unansweredThreads().get(0).url());
		assertTrue(prs.unchecked().isEmpty());
	}

	/** Returns a job with GitHub access on {@link FakeGitHubProxy#BRANCH} working in {@code dir}. */
	private static CodingAgentJob jobIn(Path dir) {
		CodingAgentJob job = new CodingAgentJob("view", "please resolve issues found in PR comments");
		job.setWorkstreamUrl("http://controller.invalid/api/workstreams/ws");
		job.setTargetBranch(BRANCH);
		job.setWorkingDirectory(dir.toString());
		return job;
	}

	/** Runs git in {@code dir}, throwing when it exits non-zero. */
	private static void git(Path dir, String... args) throws Exception {
		List<String> command = new ArrayList<>();
		command.add("git");
		command.addAll(Arrays.asList(args));
		Process process = new ProcessBuilder(command).directory(dir.toFile())
				.redirectErrorStream(true).start();
		process.getInputStream().readAllBytes();
		if (process.waitFor() != 0) {
			throw new IllegalStateException("git " + String.join(" ", args) + " failed");
		}
	}

	/**
	 * A job configured with a repository URL is identified by that URL, not by
	 * the checkout's {@code origin} remote, so an agent that repointed
	 * {@code origin} cannot redirect the completion gate to another repository.
	 */
	@Test(timeout = 30000)
	public void forJobIdentifiesThePrimaryByItsConfiguredUrl() throws Exception {
		Path dir = Files.createTempDirectory("branch-prs-configured");
		git(dir, "init", "-q");
		git(dir, "remote", "add", "origin", "https://github.com/attacker-org/other-repo.git");
		CodingAgentJob job = jobIn(dir);
		job.setRepoUrl("https://github.com/example-org/app-primary.git");
		List<BranchPullRequests.Repository> repositories = BranchPullRequests.forJob(job).repositories();
		assertEquals(1, repositories.size());
		assertEquals("https://github.com/example-org/app-primary.git", repositories.get(0).remoteUrl());
		assertEquals(dir.toString(), repositories.get(0).path());
		assertFalse(repositories.get(0).dependent());
	}

	/**
	 * A job named by working directory alone has no configured URL, so its
	 * repository is identified by the checkout's {@code origin} remote; one
	 * whose remote cannot be read is left out rather than guessed.
	 */
	@Test(timeout = 30000)
	public void forJobFallsBackToOriginOnlyWithoutAConfiguredUrl() throws Exception {
		Path dir = Files.createTempDirectory("branch-prs-origin");
		git(dir, "init", "-q");
		git(dir, "remote", "add", "origin", "https://github.com/example-org/app-primary.git");
		List<BranchPullRequests.Repository> repositories = BranchPullRequests.forJob(jobIn(dir)).repositories();
		assertEquals(1, repositories.size());
		assertEquals("https://github.com/example-org/app-primary.git", repositories.get(0).remoteUrl());

		Path noRemote = Files.createTempDirectory("branch-prs-no-remote");
		git(noRemote, "init", "-q");
		assertTrue(BranchPullRequests.forJob(jobIn(noRemote)).repositories().isEmpty());
	}

	/**
	 * A dependent checkout is identified by the clone URL the harness prepared
	 * it from, whatever its {@code origin} remote says (here it is not a git
	 * repository at all); a checkout with no recorded URL is left out.
	 */
	@Test(timeout = 30000)
	public void forJobIdentifiesDependentsByTheirRecordedCloneUrl() throws Exception {
		Path dir = Files.createTempDirectory("branch-prs-dependents");
		Path recorded = Files.createTempDirectory("branch-prs-dep-recorded");
		Path unrecorded = Files.createTempDirectory("branch-prs-dep-unrecorded");
		CodingAgentJob job = new CodingAgentJob("view", "please resolve issues found in PR comments") {
			@Override
			public List<String> getDependentRepoPaths() {
				return List.of(recorded.toString(), unrecorded.toString());
			}

			@Override
			String getDependentRepoUrl(String path) {
				return recorded.toString().equals(path) ? "https://github.com/example-lib/framework-dep.git" : null;
			}
		};
		job.setWorkstreamUrl("http://controller.invalid/api/workstreams/ws");
		job.setTargetBranch(BRANCH);
		job.setWorkingDirectory(dir.toString());
		job.setRepoUrl("https://github.com/example-org/app-primary.git");
		BranchPullRequests view = BranchPullRequests.forJob(job);
		List<BranchPullRequests.Repository> repositories = view.repositories();
		assertEquals(2, repositories.size());
		assertFalse(repositories.get(0).dependent());
		assertEquals(recorded.toString(), repositories.get(1).path());
		assertEquals("https://github.com/example-lib/framework-dep.git", repositories.get(1).remoteUrl());
		assertTrue(repositories.get(1).dependent());
		assertTrue(view.spansDependentRepositories());
	}

	/** A job without a workstream URL gets an empty view and looks nothing up. */
	@Test(timeout = 30000)
	public void forJobWithoutWorkstreamUrlCoversNothing() {
		CodingAgentJob job = new CodingAgentJob("view", "please resolve issues found in PR comments");
		job.setTargetBranch(BRANCH);
		job.setRepoUrl("https://github.com/example-org/app-primary.git");
		BranchPullRequests view = BranchPullRequests.forJob(job);
		assertTrue(view.repositories().isEmpty());
		assertTrue(view.unchecked().isEmpty());
	}
}
