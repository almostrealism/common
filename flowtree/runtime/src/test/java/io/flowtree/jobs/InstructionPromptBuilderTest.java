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
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Tests for {@link InstructionPromptBuilder} verifying that conditional
 * sections are included or excluded based on builder configuration.
 */
public class InstructionPromptBuilderTest extends TestSuiteBase {

	/** InstructionPromptBuilder includes user prompt text always. */
	@Test(timeout = 30000)
	public void includesUserPromptAlways() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Fix the authentication bug")
			.build();
		assertTrue("Expected prompt text in output",
			result.contains("Fix the authentication bug"));
	}

	/** InstructionPromptBuilder includes Communication section when workstream URL is set. */
	@Test(timeout = 30000)
	public void includesCommunicationSectionWhenUrlSet() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.build();
		assertTrue("Expected Communication section when workstream URL is set",
			result.contains("## Communication"));
		assertTrue("Expected send_message reference",
			result.contains("send_message"));
	}

	/**
	 * InstructionPromptBuilder tells the agent how to handle an out-of-scope
	 * review point when the workstream URL (and therefore the PR-review tools)
	 * is set: file a follow-up task and reply with its id rather than extend
	 * the branch.
	 */
	@Test(timeout = 30000)
	public void includesOutOfScopeReviewGuidanceWhenUrlSet() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.build();
		assertTrue("Expected Out-of-Scope Review Points section when workstream URL is set",
			result.contains("## Out-of-Scope Review Points"));
		assertTrue("Expected tracker_create_task reference",
			result.contains("tracker_create_task"));
		assertTrue("Expected the guidance to say to reply with the task id",
			result.contains("reply in the review thread with the task id"));
	}

	/**
	 * The GitHub PR section names the review tools and the github_update_pr tool,
	 * with a sentence on when to use the latter, so an agent granted the tool is
	 * told it exists and that it corrects a title/description that no longer
	 * matches the branch. Present only when the workstream URL is set.
	 */
	@Test(timeout = 30000)
	public void includesGithubUpdatePrGuidanceWhenUrlSet() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.build();
		assertTrue("Expected the review tools to still be listed",
			result.contains("github_pr_review_comments"));
		assertTrue("Expected github_update_pr to be named in the GitHub section",
			result.contains("github_update_pr"));
		assertTrue("Expected guidance on when to use github_update_pr",
			result.contains("no longer matches the branch"));
	}

	/**
	 * Without a workstream URL there are no GitHub PR tools in scope, so the
	 * github_update_pr guidance is absent.
	 */
	@Test(timeout = 30000)
	public void omitsGithubUpdatePrGuidanceWithoutUrl() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.build();
		assertFalse("Did not expect github_update_pr without a workstream URL",
			result.contains("github_update_pr"));
	}

	/**
	 * When dependent repos are present, the prompt states that the primary
	 * repository is the target of the task and that the dependents only support
	 * it, so the agent does not hunt for work in a dependent checkout.
	 */
	@Test(timeout = 30000)
	public void dependentReposSectionStatesPrimaryIsTheTarget() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Fix the defect")
			.setTargetBranch("feature/x")
			.setWorkingDirectory("/work/app")
			.setDependentRepoPaths(Arrays.asList("/work/common"))
			.build();
		assertTrue("Expected the Dependent Repositories section",
			result.contains("## Dependent Repositories"));
		assertTrue("Expected the prompt to name the primary repository as the target",
			result.contains("The task targets the primary repository at `/work/app`"));
		assertTrue("Expected the prompt to say not to hunt for work in dependents",
			result.contains("Do not go hunting for work in them"));
		assertTrue("Expected the dependent repo path to be listed",
			result.contains("/work/common"));
	}

	/**
	 * When the branch spans dependent repositories, the prompt lists its open
	 * pull request in every repository and states that review feedback on any
	 * of them is in scope, exempting it from the "do not go hunting in
	 * dependent repositories" warning.
	 */
	@Test(timeout = 30000)
	public void branchPullRequestsAreListedInEveryRepository() {
		FakeGitHubProxy proxy = new FakeGitHubProxy()
			.withOpenPullRequest("example-org/app-primary", 11)
			.withOpenPullRequest("example-lib/framework-dep", 42);
		String result = new InstructionPromptBuilder()
			.setPrompt("please resolve issues found in PR comments")
			.setWorkstreamUrl("http://controller.invalid/api/workstreams/ws-1/jobs/job-1")
			.setTargetBranch(FakeGitHubProxy.BRANCH)
			.setWorkingDirectory(FakeGitHubProxy.PRIMARY_PATH)
			.setDependentRepoPaths(Arrays.asList(FakeGitHubProxy.DEPENDENT_PATH))
			.setBranchPullRequests(new BranchPullRequests(proxy, FakeGitHubProxy.BRANCH,
				FakeGitHubProxy.REPOSITORIES))
			.build();
		assertTrue("Expected the Pull Requests on This Branch section",
			result.contains("## Pull Requests on This Branch"));
		assertTrue("Expected the primary PR with its number and URL",
			result.contains("`example-org/app-primary` #11 -- https://github.com/example-org/app-primary/pull/11"));
		assertTrue("Expected the companion PR with its number and URL",
			result.contains("`example-lib/framework-dep` #42 -- https://github.com/example-lib/framework-dep/pull/42"));
		assertTrue("Expected review feedback on every PR to be declared in scope",
			result.contains("Review feedback on ANY of these pull requests is part of this branch's work"));
		assertTrue("Expected the dependent-repository warning to exempt review feedback",
			result.contains("resolving it there is in scope"));
	}

	/**
	 * A single-repository branch gets no pull-request listing and causes no
	 * GitHub lookup.
	 */
	@Test(timeout = 30000)
	public void singleRepositoryBranchListsNoPullRequests() {
		FakeGitHubProxy proxy = new FakeGitHubProxy()
			.withOpenPullRequest("example-org/app-primary", 11);
		String result = new InstructionPromptBuilder()
			.setPrompt("please resolve issues found in PR comments")
			.setWorkstreamUrl("http://controller.invalid/api/workstreams/ws-1/jobs/job-1")
			.setTargetBranch(FakeGitHubProxy.BRANCH)
			.setWorkingDirectory(FakeGitHubProxy.PRIMARY_PATH)
			.setBranchPullRequests(new BranchPullRequests(proxy, FakeGitHubProxy.BRANCH,
				FakeGitHubProxy.REPOSITORIES.subList(0, 1)))
			.build();
		assertFalse(result.contains("## Pull Requests on This Branch"));
		assertTrue(proxy.requests.isEmpty());
	}

	/**
	 * When dependent repos are present, the prompt tells the agent that nothing it
	 * writes in a dependent repository may reference the primary repository or any
	 * other private one, and that only the primary pull request may name the
	 * dependent pull requests. Without dependents the rule is absent.
	 */
	@Test(timeout = 30000)
	public void dependentReposSectionForbidsReferencesToThePrimary() {
		String withDependents = new InstructionPromptBuilder()
			.setPrompt("Fix the defect")
			.setTargetBranch("feature/x")
			.setWorkingDirectory("/work/app")
			.setDependentRepoPaths(Arrays.asList("/work/common"))
			.build();
		assertTrue("Expected the dependent-repository reference rule",
			withDependents.contains(InstructionPromptBuilder.DEPENDENT_REPOSITORY_REFERENCE_RULE));
		assertTrue("Expected the rule to forbid naming the primary repository's pull requests",
			withDependents.contains("must never link to or name the primary repository's pull "
				+ "requests, branches or issues, nor any other private repository"));
		assertTrue("Expected the rule to allow only the primary pull request to mention dependents",
			withDependents.contains("the primary repository's pull request may mention the dependent "
				+ "repositories' pull requests"));

		String withoutDependents = new InstructionPromptBuilder()
			.setPrompt("Fix the defect")
			.setTargetBranch("feature/x")
			.setWorkingDirectory("/work/app")
			.build();
		assertFalse("Did not expect the rule without dependent repositories",
			withoutDependents.contains(InstructionPromptBuilder.DEPENDENT_REPOSITORY_REFERENCE_RULE));
	}

	/**
	 * The dependent-repository rule claims enforcement only where it exists: the
	 * controller refuses pull request, comment and review writes by real
	 * visibility, while a commit message is checked against the configured list
	 * alone, so the rule must not promise the harness refuses every private
	 * reference in a {@code commit.txt}.
	 */
	@Test(timeout = 30000)
	public void dependentRuleStatesWhereReferencesAreEnforced() {
		String rule = InstructionPromptBuilder.DEPENDENT_REPOSITORY_REFERENCE_RULE;
		assertTrue("Expected the rule to name the writes the controller refuses",
			rule.contains("The controller refuses a pull request, comment or review reply to a public "
				+ "repository that references a private one through a GitHub URL or an `owner/repo#N` reference"));
		assertTrue("Expected the rule to say bare slugs and commit.txt are checked only against the configured list",
			rule.contains("A bare `owner/repo`, and everything in a `commit.txt`, is checked only against"
				+ " the configured private repositories"));
		assertFalse("Did not expect the rule to promise every write is refused",
			rule.contains("The harness refuses a write to a public repository"));
	}

	/**
	 * When dependent repos are present, the commit-message instructions tell the
	 * agent to write a separate commit.txt at each changed repository's root.
	 */
	@Test(timeout = 30000)
	public void commitInstructionsListPerRepositoryRootsWhenDependentsPresent() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Fix the defect")
			.setTargetBranch("feature/x")
			.setWorkingDirectory("/work/app")
			.setDependentRepoPaths(Arrays.asList("/work/common"))
			.build();
		assertTrue("Expected the per-repository commit.txt instruction",
			result.contains("SEPARATE"));
		assertTrue("Expected the primary repository root to be listed under Before You Finish",
			result.contains("`/work/app` (the primary repository)"));
		assertTrue("Expected the dependent repository root to be listed",
			result.contains("`/work/common` (a dependent repository)"));
	}

	/**
	 * Without dependent repos, the prompt carries no "Dependent Repositories"
	 * section.
	 */
	@Test(timeout = 30000)
	public void dependentReposSectionAbsentWithoutDependents() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Fix the defect")
			.setTargetBranch("feature/x")
			.setWorkingDirectory("/work/app")
			.build();
		assertFalse("No Dependent Repositories section without dependent repos",
			result.contains("## Dependent Repositories"));
	}

	/**
	 * InstructionPromptBuilder omits the out-of-scope review guidance when no
	 * workstream URL is set, since the PR-review tools are unavailable then.
	 */
	@Test(timeout = 30000)
	public void excludesOutOfScopeReviewGuidanceWhenNoUrl() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.build();
		assertFalse("Expected no follow-up task guidance without workstream URL",
			result.contains("tracker_create_task"));
	}

	/** InstructionPromptBuilder excludes Communication section when no workstream URL. */
	@Test(timeout = 30000)
	public void excludesMessageSectionWhenNoUrl() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.build();
		assertFalse("Expected no send_message reference without workstream URL",
			result.contains("send_message"));
		assertFalse("Expected no Communication section without workstream URL",
			result.contains("## Communication"));
	}

	/** InstructionPromptBuilder includes Test Integrity Policy when protectTestFiles is true. */
	@Test(timeout = 30000)
	public void includesTestIntegrityWhenProtected() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setProtectTestFiles(true)
			.build();
		assertTrue("Expected Test Integrity Policy section",
			result.contains("Test Integrity Policy"));
	}

	/** InstructionPromptBuilder always includes the Test Execution Limits section. */
	@Test(timeout = 30000)
	public void includesTestExecutionLimitsAlways() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.build();
		assertTrue("Expected Test Execution Limits section",
			result.contains("## Test Execution Limits"));
		assertTrue("Expected bounded-selection guidance",
			result.contains("Run only a bounded selection per invocation"));
		assertTrue("Expected AR_TEST_GROUP shard warning",
			result.contains("AR_TEST_GROUP"));
		assertTrue("Expected 40-minute timeout ceiling",
			result.contains("40"));
		assertTrue("Expected inactivity-kill warning",
			result.contains("killed for inactivity"));
	}

	/** InstructionPromptBuilder includes Merge Conflicts section when hasMergeConflicts is true. */
	@Test(timeout = 30000)
	public void includesMergeConflictSection() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setHasMergeConflicts(true)
			.setBaseBranch("master")
			.setTargetBranch("feature/work")
			.setMergeConflictFiles(Arrays.asList("src/Main.java", "README.md"))
			.build();
		assertTrue("Expected Merge Conflicts section",
			result.contains("## Merge Conflicts"));
		assertTrue("Expected conflict file src/Main.java in output",
			result.contains("src/Main.java"));
		assertTrue("Expected conflict file README.md in output",
			result.contains("README.md"));
	}

	/**
	 * InstructionPromptBuilder names a conflicted dependent repository and its
	 * files in the Merge Conflicts section even when the primary repo did not
	 * conflict, so a job can be sent to resolve a dependent-only conflict.
	 */
	@Test(timeout = 30000)
	public void includesDependentRepoMergeConflictSection() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setHasMergeConflicts(false)
			.setBaseBranch("master")
			.setTargetBranch("feature/work")
			.setDependentMergeConflicts(Arrays.asList(new DependentMergeConflict(
				"/workspace/project/dep", "origin/main",
				Arrays.asList("src/Lib.java", "pom.xml"), "abc123")))
			.build();
		assertTrue("Expected the dependent repo's own base rather than the job's",
			result.contains("`/workspace/project/dep` (merging `origin/main`)"));
		assertTrue("Expected Merge Conflicts section for a dependent-only conflict",
			result.contains("## Merge Conflicts"));
		assertTrue("Expected the dependent repo path in output",
			result.contains("/workspace/project/dep"));
		assertTrue("Expected a dependent conflict file in output",
			result.contains("src/Lib.java"));
		assertTrue("Expected the other dependent conflict file in output",
			result.contains("pom.xml"));
	}

	/**
	 * A dependent-only conflict is described on its own, not as "ALSO" in
	 * progress alongside a primary-repo merge that was never started, while a
	 * conflict in both repositories still says the dependent merge is "ALSO" in
	 * progress.
	 */
	@Test(timeout = 30000)
	public void dependentOnlyConflictIsNotDescribedAsAdditional() {
		DependentMergeConflict dependent = new DependentMergeConflict(
			"/workspace/project/dep", "origin/master", Arrays.asList("src/Lib.java"), "abc123");
		String dependentOnly = new InstructionPromptBuilder()
			.setPrompt("test")
			.setBaseBranch("master")
			.setTargetBranch("feature/work")
			.setMergeConflicts(new MergeConflictSummary(false, null, Arrays.asList(dependent)))
			.build();
		assertFalse("A dependent-only conflict must not claim another merge is in progress",
			dependentOnly.contains("ALSO ALREADY IN PROGRESS"));
		assertTrue("A dependent-only conflict must say its merge is in progress",
			dependentOnly.contains("ALREADY IN PROGRESS in the following dependent repositories"));

		String both = new InstructionPromptBuilder()
			.setPrompt("test")
			.setBaseBranch("master")
			.setTargetBranch("feature/work")
			.setMergeConflicts(new MergeConflictSummary(true,
				Arrays.asList("src/Main.java"), Arrays.asList(dependent)))
			.build();
		assertTrue("A conflict in both repositories must describe the dependent merge as additional",
			both.contains("ALSO ALREADY IN PROGRESS"));
	}

	/**
	 * setMergeConflicts(MergeConflictSummary) fans a single summary value into the
	 * primary flag, primary files and dependent conflicts, so both a primary and a
	 * dependent conflict from one summary appear in the Merge Conflicts section.
	 */
	@Test(timeout = 30000)
	public void setMergeConflictsFromSummary() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setBaseBranch("master")
			.setTargetBranch("feature/work")
			.setMergeConflicts(new MergeConflictSummary(true,
				Arrays.asList("src/Main.java"),
				Arrays.asList(new DependentMergeConflict(
					"/workspace/project/dep", "origin/master", Arrays.asList("src/Lib.java"), "abc123"))))
			.build();
		assertTrue("Expected Merge Conflicts section",
			result.contains("## Merge Conflicts"));
		assertTrue("Expected the primary conflict file from the summary",
			result.contains("src/Main.java"));
		assertTrue("Expected the dependent repo path from the summary",
			result.contains("/workspace/project/dep"));
		assertTrue("Expected the dependent conflict file from the summary",
			result.contains("src/Lib.java"));
	}

	/**
	 * setMergeConflicts(null) records no conflict, so no Merge Conflicts section is
	 * emitted when no repository setup produced a summary.
	 */
	@Test(timeout = 30000)
	public void setMergeConflictsNullSummaryRecordsNothing() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setBaseBranch("master")
			.setTargetBranch("feature/work")
			.setMergeConflicts(null)
			.build();
		assertFalse("Expected no Merge Conflicts section for a null summary",
			result.contains("## Merge Conflicts"));
	}

	/**
	 * setMergeConflicts(null) clears conflict state a prior summary left on the
	 * builder, so a reused builder does not emit a stale Merge Conflicts section.
	 */
	@Test(timeout = 30000)
	public void setMergeConflictsNullSummaryClearsStaleConflicts() {
		InstructionPromptBuilder builder = new InstructionPromptBuilder()
			.setPrompt("test")
			.setBaseBranch("master")
			.setTargetBranch("feature/work")
			.setMergeConflicts(new MergeConflictSummary(true,
				Arrays.asList("src/Main.java"),
				Arrays.asList(new DependentMergeConflict(
					"/workspace/project/dep", "origin/master", Arrays.asList("src/Lib.java"), "abc123"))));
		assertTrue("Expected a Merge Conflicts section before clearing",
			builder.build().contains("## Merge Conflicts"));

		String cleared = builder.setMergeConflicts(null).build();
		assertFalse("Expected no Merge Conflicts section after a null summary clears state",
			cleared.contains("## Merge Conflicts"));
		assertFalse("Expected the stale primary conflict file to be gone",
			cleared.contains("src/Main.java"));
		assertFalse("Expected the stale dependent repo path to be gone",
			cleared.contains("/workspace/project/dep"));
	}

	/**
	 * MergeConflictSummary defensively copies its list components, so mutating the
	 * source lists after construction does not change the summary, and its
	 * accessors return lists that cannot be mutated.
	 */
	@Test(timeout = 30000)
	public void mergeConflictSummaryIsImmutable() {
		List<String> primaryFiles = new ArrayList<>(Arrays.asList("src/Main.java"));
		List<DependentMergeConflict> dependents = new ArrayList<>(Arrays.asList(
			new DependentMergeConflict("/workspace/project/dep", "origin/master",
				Arrays.asList("src/Lib.java"), "abc123")));
		MergeConflictSummary summary = new MergeConflictSummary(true, primaryFiles, dependents);

		primaryFiles.add("src/Injected.java");
		dependents.clear();
		assertEquals("Mutating the source primary list must not affect the summary",
			1, summary.primaryConflictFiles().size());
		assertEquals("Mutating the source dependent list must not affect the summary",
			1, summary.dependentConflicts().size());

		try {
			summary.primaryConflictFiles().add("src/Hacked.java");
			fail("Expected the summary's primary file list to be unmodifiable");
		} catch (UnsupportedOperationException expected) {
			// the accessor returns an unmodifiable copy
		}
	}

	/**
	 * A null list passed to MergeConflictSummary is treated as empty, so the
	 * accessors never return null.
	 */
	@Test(timeout = 30000)
	public void mergeConflictSummaryNullListsBecomeEmpty() {
		MergeConflictSummary summary = new MergeConflictSummary(false, null, null);
		assertTrue("Expected an empty primary file list for a null argument",
			summary.primaryConflictFiles().isEmpty());
		assertTrue("Expected an empty dependent list for a null argument",
			summary.dependentConflicts().isEmpty());
	}

	/**
	 * DependentMergeConflict defensively copies its file list, so mutating the
	 * source list after construction does not change the record and its accessor
	 * returns an unmodifiable list.
	 */
	@Test(timeout = 30000)
	public void dependentMergeConflictIsImmutable() {
		List<String> files = new ArrayList<>(Arrays.asList("src/Lib.java"));
		DependentMergeConflict conflict =
			new DependentMergeConflict("/workspace/project/dep", "origin/master", files, "abc123");

		files.add("src/Injected.java");
		assertEquals("Mutating the source list must not affect the record",
			1, conflict.conflictFiles().size());

		try {
			conflict.conflictFiles().add("src/Hacked.java");
			fail("Expected the record's file list to be unmodifiable");
		} catch (UnsupportedOperationException expected) {
			// the accessor returns an unmodifiable copy
		}
	}

	/** InstructionPromptBuilder includes Branch Awareness section when targetBranch is set. */
	@Test(timeout = 30000)
	public void includesBranchCatchupSection() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setTargetBranch("feature/my-branch")
			.build();
		assertTrue("Expected Branch Awareness section when target branch is set",
			result.contains("Branch Awareness"));
		assertTrue("Expected workstream_context reference",
			result.contains("workstream_context"));
	}

	/** InstructionPromptBuilder includes budget and turn limit when set. */
	@Test(timeout = 30000)
	public void includesBudgetSection() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setMaxTurns(100)
			.setMaxBudgetUsd(5.0)
			.build();
		assertTrue("Expected budget amount in output",
			result.contains("$5.00"));
		assertTrue("Expected turn limit in output",
			result.contains("100 turns"));
	}

	/** InstructionPromptBuilder includes Planning Document section when set. */
	@Test(timeout = 30000)
	public void includesPlanningDocSection() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setPlanningDocument("docs/planning/feature-plan.md")
			.build();
		assertTrue("Expected Planning Document section",
			result.contains("## Planning Document"));
		assertTrue("Expected planning document path in output",
			result.contains("docs/planning/feature-plan.md"));
	}

	/** InstructionPromptBuilder includes Dependent Repositories section when paths are set. */
	@Test(timeout = 30000)
	public void includesDependentReposSection() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setTargetBranch("feature/work")
			.setDependentRepoPaths(Arrays.asList(
				"/workspace/project/repo-a",
				"/workspace/project/repo-b"))
			.build();
		assertTrue("Expected Dependent Repositories section",
			result.contains("## Dependent Repositories"));
		assertTrue("Expected first dep repo path in output",
			result.contains("/workspace/project/repo-a"));
		assertTrue("Expected second dep repo path in output",
			result.contains("/workspace/project/repo-b"));
	}

	/**
	 * The Dependent Repositories section tells the agent that installed Maven
	 * artifacts are private to the job, so the dependent checkout must be
	 * installed before the primary build can resolve it.
	 */
	@Test(timeout = 30000)
	public void dependentReposSectionExplainsPerJobMavenInstalls() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setTargetBranch("feature/work")
			.setDependentRepoPaths(Arrays.asList("/workspace/project/repo-a"))
			.build();
		assertTrue("Expected the per-job install note",
			result.contains("Maven artifacts installed during this job are private to it"));
		assertTrue("Expected the instruction to install the dependent checkout",
			result.contains("run `mvn install -DskipTests` in the dependent checkout first"));
	}

	/** InstructionPromptBuilder excludes Dependent Repositories when paths not set. */
	@Test(timeout = 30000)
	public void excludesDependentReposSectionWhenUnset() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.build();
		assertFalse("Expected no Dependent Repositories section when paths not set",
			result.contains("## Dependent Repositories"));
	}

	/** InstructionPromptBuilder includes inactivity restart preamble when attempt > 0. */
	@Test(timeout = 30000)
	public void includesInactivityRestartPreambleWhenAttemptPositive() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setInactivityRestartAttempt(1)
			.build();
		assertTrue("Expected inactivity restart warning header when attempt > 0",
			result.contains("SESSION RESTARTED -- INACTIVITY TIMEOUT"));
		assertTrue("Expected pgrep -f cause guidance in inactivity preamble",
			result.contains("pgrep -f"));
	}

	/** InstructionPromptBuilder excludes inactivity restart preamble when attempt == 0. */
	@Test(timeout = 30000)
	public void excludesInactivityRestartPreambleWhenAttemptZero() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setInactivityRestartAttempt(0)
			.build();
		assertFalse("Expected no inactivity restart warning when attempt == 0",
			result.contains("SESSION RESTARTED -- INACTIVITY TIMEOUT"));
	}

	// ── Correction-session preamble suppression ─────────────────────────────

	/** Primary session with enforceChanges includes Code Changes Are Required block. */
	@Test(timeout = 30000)
	public void primarySessionWithEnforceChangesIncludesStrictBlock() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.setEnforceChanges(true)
			.build();
		assertTrue("Primary session with enforceChanges should include the strict block",
			result.contains("Code Changes Are Required"));
	}

	/** Correction session suppresses enforceChanges strict block. */
	@Test(timeout = 30000)
	public void correctionSessionSuppressesEnforceChangesStrictBlock() {
		String result = new InstructionPromptBuilder()
			.setPrompt("rule correction prompt")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.setEnforceChanges(true)
			.setCorrectionSession(true)
			.build();
		assertFalse("Correction session must not include the outer enforceChanges strict block",
			result.contains("Code Changes Are Required"));
		assertFalse("Correction session must not include the 'Exiting without code changes' threat",
			result.contains("Exiting without code changes"));
	}

	/** Correction session includes permissive Non-Code Requests block when workstream URL set. */
	@Test(timeout = 30000)
	public void correctionSessionStillIncludesPermissivePromptsWhenWorkstreamUrlSet() {
		// When enforce_changes is true on the outer job but we are inside a
		// correction session, the permissive "no changes is OK" block must
		// appear in place of the strict block so the rule can legitimately
		// exit without changes.
		String result = new InstructionPromptBuilder()
			.setPrompt("rule correction prompt")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.setEnforceChanges(true)
			.setCorrectionSession(true)
			.build();
		assertTrue("Correction session must include the permissive Non-Code Requests block",
			result.contains("Non-Code Requests"));
		assertTrue("Correction session must include the Justifying No Code Changes block",
			result.contains("Justifying No Code Changes"));
	}

	/** Primary session with enforcementAttempt > 0 includes SESSION RESTARTED -- RETRY. */
	@Test(timeout = 30000)
	public void primarySessionIncludesEnforcementRetryPreamble() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setEnforcementAttempt(2)
			.build();
		assertTrue("Primary session with attempt > 0 must include retry preamble",
			result.contains("SESSION RESTARTED -- RETRY"));
	}

	/** Correction session suppresses enforcement retry preamble. */
	@Test(timeout = 30000)
	public void correctionSessionSuppressesEnforcementRetryPreamble() {
		String result = new InstructionPromptBuilder()
			.setPrompt("rule correction prompt")
			.setEnforcementAttempt(2)
			.setCorrectionSession(true)
			.build();
		assertFalse("Correction session must not include the retry preamble",
			result.contains("SESSION RESTARTED -- RETRY"));
	}

	// ── Harness-feedback invitation ─────────────────────────────────────────

	/** InstructionPromptBuilder includes Feedback to Harness when workstream URL is set. */
	@Test(timeout = 30000)
	public void harnessFeedbackInvitationAppearsWhenWorkstreamUrlSet() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.build();
		assertTrue("Harness feedback section must appear when workstream URL is set",
			result.contains("Feedback to the Harness"));
		assertTrue("Harness feedback must reference activity=\"harness_feedback\"",
			result.contains("harness_feedback"));
	}

	/** InstructionPromptBuilder excludes harness feedback when no workstream URL. */
	@Test(timeout = 30000)
	public void harnessFeedbackInvitationAbsentWithoutWorkstreamUrl() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.build();
		assertFalse("Harness feedback should not appear without a workstream URL",
			result.contains("Feedback to the Harness"));
	}

	/** InstructionPromptBuilder includes harness feedback in correction sessions too. */
	@Test(timeout = 30000)
	public void harnessFeedbackInvitationAppearsInCorrectionSessions() {
		// The feedback invitation should be visible in both primary and
		// correction prompts so agents can flag harness issues from any phase.
		String result = new InstructionPromptBuilder()
			.setPrompt("rule correction prompt")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.setCorrectionSession(true)
			.build();
		assertTrue("Harness feedback section must also appear in correction prompts",
			result.contains("Feedback to the Harness"));
	}

	/** Harness feedback invitation appears before the user request marker in prompt. */
	@Test(timeout = 30000)
	public void harnessFeedbackInvitationAppearsBeforeUserRequestMarker() {
		String result = new InstructionPromptBuilder()
			.setPrompt("task body")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.build();
		int feedbackIdx = result.indexOf("Feedback to the Harness");
		int requestIdx = result.indexOf("--- BEGIN USER REQUEST ---");
		assertTrue("Feedback section should appear in the prompt", feedbackIdx >= 0);
		assertTrue("User request marker should appear in the prompt", requestIdx >= 0);
		assertTrue("Feedback section should precede the user request marker",
			feedbackIdx < requestIdx);
	}

	// ── Git workflow reminder ────────────────────────────────────────────────

	/** InstructionPromptBuilder includes Note on git workflow in every prompt. */
	@Test(timeout = 30000)
	public void gitWorkflowReminderAppearsInEveryPrompt() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Do some work")
			.build();
		assertTrue("Git workflow reminder must appear in every prompt",
			result.contains("Note on git workflow"));
		assertTrue("Reminder must state commits land in a single commit",
			result.contains("single commit"));
	}

	/** InstructionPromptBuilder includes git workflow reminder when workstream URL is set. */
	@Test(timeout = 30000)
	public void gitWorkflowReminderAppearsWithWorkstreamUrl() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Do some work")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.build();
		assertTrue("Git workflow reminder must appear when workstream URL is set",
			result.contains("Note on git workflow"));
	}

	/** InstructionPromptBuilder includes git workflow reminder in correction sessions. */
	@Test(timeout = 30000)
	public void gitWorkflowReminderAppearsInCorrectionSession() {
		String result = new InstructionPromptBuilder()
			.setPrompt("rule correction prompt")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.setCorrectionSession(true)
			.build();
		assertTrue("Git workflow reminder must appear in correction sessions too",
			result.contains("Note on git workflow"));
	}

	/** Git workflow reminder appears before the user request marker in prompt. */
	@Test(timeout = 30000)
	public void gitWorkflowReminderAppearsBeforeUserRequestMarker() {
		String result = new InstructionPromptBuilder()
			.setPrompt("task body")
			.build();
		int reminderIdx = result.indexOf("Note on git workflow");
		int requestIdx = result.indexOf("--- BEGIN USER REQUEST ---");
		assertTrue("Git workflow reminder should appear in the prompt", reminderIdx >= 0);
		assertTrue("User request marker should appear in the prompt", requestIdx >= 0);
		assertTrue("Git workflow reminder should precede the user request marker",
			reminderIdx < requestIdx);
	}

	/** Git workflow reminder explains that multi-phase prompts still work. */
	@Test(timeout = 30000)
	public void gitWorkflowReminderExplainsMultiPhaseTreatment() {
		String result = new InstructionPromptBuilder()
			.setPrompt("test")
			.build();
		assertTrue("Reminder must explain that multi-phase prompts still work",
			result.contains("logically separate phases"));
	}

	// ── Language requirement ─────────────────────────────────────────────────

	/** InstructionPromptBuilder includes language requirement in primary prompts. */
	@Test(timeout = 30000)
	public void languageRequirementAppearsInPrimaryPrompt() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Do some work")
			.build();
		assertTrue("Language requirement must appear in every primary prompt",
			result.contains("All output must be in English"));
		assertTrue("Language requirement must explicitly prohibit non-English output",
			result.contains("Do not write in any other language"));
	}

	/** Language requirement appears near top of prompt before user request marker. */
	@Test(timeout = 30000)
	public void languageRequirementAppearsNearTopOfPrompt() {
		String result = new InstructionPromptBuilder()
			.setPrompt("task body")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.build();
		int langIdx = result.indexOf("All output must be in English");
		int requestIdx = result.indexOf("--- BEGIN USER REQUEST ---");
		assertTrue("Language requirement should appear in the prompt", langIdx >= 0);
		assertTrue("User request marker should appear in the prompt", requestIdx >= 0);
		assertTrue("Language requirement should precede the user request marker",
			langIdx < requestIdx);
	}

	/** InstructionPromptBuilder includes language requirement in correction sessions too. */
	@Test(timeout = 30000)
	public void languageRequirementAppearsInCorrectionSession() {
		String result = new InstructionPromptBuilder()
			.setPrompt("rule correction prompt")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.setCorrectionSession(true)
			.build();
		assertTrue("Language requirement must also appear in correction sessions",
			result.contains("All output must be in English"));
	}

	// TODO(review): If CI agent-commit validation forbids modifying base-branch test files,
	// consider moving these Working Efficiently tests into a new test class instead of editing this one.

	/** InstructionPromptBuilder includes the Working Efficiently section in primary prompts. */
	@Test(timeout = 30000)
	public void workingEfficientlySectionAppearsInPrimaryPrompt() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Do some work")
			.build();
		assertTrue("Working Efficiently section must appear in primary prompts",
			result.contains("## Working Efficiently"));
	}

	/** Working Efficiently section mentions all eight principles. */
	@Test(timeout = 30000)
	public void workingEfficientlySectionIncludesAllEightPrinciples() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Do some work")
			.build();
		// Phrase anchors that uniquely identify each principle in the rendered
		// prompt. Each one is a short, distinctive substring from the principle's
		// lead clause; together they assert all eight points are present.
		String[] anchors = new String[] {
			"Read small files whole; don't grep-thrash",
			"One comprehensive git query beats many",
			"Treat confirmed facts as established",
			"Keep an outline of large files",
			"Parallelize independent work",
			"Recall before re-deriving",
			"Hypothesis tree for diagnosis",
			"Set up toolchains in the right order"
		};
		for (String anchor : anchors) {
			assertTrue("Working Efficiently section must include principle: " + anchor,
				result.contains(anchor));
		}
	}

	/** Working Efficiently section appears even when no target branch is set. */
	@Test(timeout = 30000)
	public void workingEfficientlySectionAppearsWithoutTargetBranch() {
		String result = new InstructionPromptBuilder()
			.setPrompt("Do some work")
			.setTargetBranch("")
			.build();
		assertTrue("Working Efficiently section must appear without a target branch",
			result.contains("## Working Efficiently"));
	}

	/** Working Efficiently section appears in correction-session prompts. */
	@Test(timeout = 30000)
	public void workingEfficientlySectionAppearsInCorrectionSession() {
		String result = new InstructionPromptBuilder()
			.setPrompt("rule correction prompt")
			.setWorkstreamUrl("http://controller:8080/api/workstreams/ws1")
			.setCorrectionSession(true)
			.build();
		assertTrue("Working Efficiently section must also appear in correction sessions",
			result.contains("## Working Efficiently"));
	}

	/** Working Efficiently section appears before the user request marker. */
	@Test(timeout = 30000)
	public void workingEfficientlySectionAppearsBeforeUserRequestMarker() {
		String result = new InstructionPromptBuilder()
			.setPrompt("task body")
			.build();
		int sectionIdx = result.indexOf("## Working Efficiently");
		int requestIdx = result.indexOf("--- BEGIN USER REQUEST ---");
		assertTrue("Working Efficiently section should appear in the prompt", sectionIdx >= 0);
		assertTrue("User request marker should appear in the prompt", requestIdx >= 0);
		assertTrue("Working Efficiently section should precede the user request marker",
			sectionIdx < requestIdx);
	}

	/** Working Efficiently section follows Branch Awareness when a target branch is set. */
	@Test(timeout = 30000)
	public void workingEfficientlySectionFollowsBranchAwareness() {
		String result = new InstructionPromptBuilder()
			.setPrompt("task body")
			.setTargetBranch("feature/my-branch")
			.build();
		int branchIdx = result.indexOf("Branch Awareness");
		int workingIdx = result.indexOf("## Working Efficiently");
		assertTrue("Branch Awareness section should appear when target branch is set", branchIdx >= 0);
		assertTrue("Working Efficiently section should appear in the prompt", workingIdx >= 0);
		assertTrue("Working Efficiently section should follow Branch Awareness",
			workingIdx > branchIdx);
	}
}
