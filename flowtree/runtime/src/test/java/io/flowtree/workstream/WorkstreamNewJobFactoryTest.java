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

package io.flowtree.workstream;

import io.flowtree.jobs.CodingAgentJob;
import io.flowtree.jobs.ShellCommandJob;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests for {@link Workstream#newJobFactory(String, String, String)} and
 * {@link Workstream#newShellJobFactory(String, String, String)}, the single places every
 * submission path takes its workstream job defaults from, and for the
 * per-job values derived from workstream state.
 */
public class WorkstreamNewJobFactoryTest extends TestSuiteBase {

	/** Builds a workstream with every job default populated. */
	private static Workstream configuredWorkstream() {
		Workstream workstream = new Workstream("ws", "C", "#c");
		workstream.setAllowedTools("Read,Edit");
		workstream.setMaxTurns(42);
		workstream.setMaxBudgetUsd(7.5);
		workstream.setDefaultBranch("feature/default");
		workstream.setBaseBranch("develop");
		workstream.setPushToOrigin(false);
		workstream.setWorkingDirectory("/work");
		workstream.setRepoUrl("https://github.com/owner/repo.git");
		workstream.setGitUserName("Agent");
		workstream.setGitUserEmail("agent@example.com");
		workstream.setPlanningDocument("design/PLAN.md");
		workstream.setDependentRepos(List.of("https://github.com/owner/dep.git"));
		workstream.setUseTmux(true);
		workstream.setMaxWallClockHours(0);
		return workstream;
	}

	/** Every workstream default is carried onto the factory. */
	@Test(timeout = 10000)
	public void carriesWorkstreamDefaults() {
		CodingAgentJob.Factory factory = configuredWorkstream().newJobFactory("prompt");

		assertEquals("Read,Edit", factory.getAllowedTools());
		assertEquals(42, factory.getMaxTurns());
		assertEquals(7.5, factory.getMaxBudgetUsd(), 0.0);
		assertEquals("feature/default", factory.getTargetBranch());
		assertEquals("develop", factory.getBaseBranch());
		assertFalse(factory.isPushToOrigin());
		assertEquals("/work", factory.getWorkingDirectory());
		assertEquals("https://github.com/owner/repo.git", factory.getRepoUrl());
		assertEquals("Agent", factory.getGitUserName());
		assertEquals("agent@example.com", factory.getGitUserEmail());
		assertEquals("design/PLAN.md", factory.getPlanningDocument());
		assertEquals(List.of("https://github.com/owner/dep.git"), factory.getDependentRepos());
		assertTrue(factory.isUseTmux());
		assertEquals("zero wall-clock hours is carried, not treated as absent",
				Integer.valueOf(0), factory.getMaxWallClockHours());
	}

	/** An explicit target branch replaces the workstream default. */
	@Test(timeout = 10000)
	public void explicitTargetBranchOverridesDefault() {
		CodingAgentJob.Factory factory = configuredWorkstream().newJobFactory("prompt", "ci/explicit", null);
		assertEquals("ci/explicit", factory.getTargetBranch());
		assertFalse(factory.isPushToOrigin());
	}

	/** A workstream with no branch and no wall-clock setting leaves those unset. */
	@Test(timeout = 10000)
	public void unsetDefaultsStayUnset() {
		CodingAgentJob.Factory factory = new Workstream("ws", "C", "#c").newJobFactory("prompt");
		assertNull(factory.getTargetBranch());
		assertNull(factory.getRepoUrl());
		assertNull(factory.getMaxWallClockHours());
		assertFalse(factory.isUseTmux());
	}

	/**
	 * Naming the repository a job works in makes the workstream's others its
	 * dependent checkouts, and replaces the ones the factory had: a workstream
	 * with nothing else to check out leaves none behind.
	 */
	@Test(timeout = 10000)
	public void configureCheckoutsReplacesTheFactorysRepositories() {
		CodingAgentJob.Factory factory = configuredWorkstream().newJobFactory("prompt");
		RepositoryBinding pair = new RepositoryBinding();
		pair.setRepoUrl("https://github.com/owner/repo.git");
		pair.setDependentRepos(List.of("https://github.com/owner/dep.git"));
		pair.configureCheckouts(factory, "https://github.com/owner/dep.git");
		assertEquals("https://github.com/owner/dep.git", factory.getRepoUrl());
		assertEquals(List.of("https://github.com/owner/repo.git"), factory.getDependentRepos());

		RepositoryBinding single = new RepositoryBinding();
		single.setRepoUrl("https://github.com/owner/only.git");
		single.configureCheckouts(factory, null);
		assertEquals("https://github.com/owner/only.git", factory.getRepoUrl());
		List<String> left = factory.getDependentRepos();
		assertTrue("no stale dependent checkout: " + left, left == null || left.isEmpty());
	}

	/**
	 * A factory created for the repository a job works in checks that repository
	 * out as its primary, with the workstream's own primary beside it.
	 */
	@Test(timeout = 10000)
	public void newJobFactoryChecksOutTheNamedPrimary() {
		CodingAgentJob.Factory factory = configuredWorkstream()
				.newJobFactory("prompt", null, "https://github.com/owner/dep.git");
		assertEquals("https://github.com/owner/dep.git", factory.getRepoUrl());
		assertEquals(List.of("https://github.com/owner/repo.git"), factory.getDependentRepos());
	}

	/**
	 * A submission may name a repository its workstream does not list, as it
	 * could before repositories were resolved through the workstream: the job
	 * works in that repository, with every repository the workstream lists
	 * checked out beside it, and another URL form of a listed repository still
	 * resolves to the listed one.
	 */
	@Test(timeout = 10000)
	public void unlistedRepositoryIsCheckedOutAsNamed() {
		Workstream workstream = configuredWorkstream();
		CodingAgentJob.Factory factory = workstream.newJobFactory("prompt", null, " https://github.com/owner/other.git ");
		assertEquals("https://github.com/owner/other.git", factory.getRepoUrl());
		assertEquals(List.of("https://github.com/owner/repo.git", "https://github.com/owner/dep.git"),
				factory.getDependentRepos());
		assertEquals("https://github.com/owner/dep.git", workstream.repoFor("git@github.com:owner/dep.git"));
	}

	/** A shell-job factory carries the repository, branch, and checkout location. */
	@Test(timeout = 10000)
	public void shellJobFactoryCarriesCheckoutDefaults() {
		ShellCommandJob.Factory factory = configuredWorkstream().newShellJobFactory("echo hi", null, null);
		assertEquals("echo hi", factory.getCommand());
		assertEquals("feature/default", factory.getTargetBranch());
		assertEquals("/work", factory.getWorkingDirectory());
		assertEquals("https://github.com/owner/repo.git", factory.getRepoUrl());
	}

	/** A shell job for a named repository checks out that one, as a coding-agent job does. */
	@Test(timeout = 10000)
	public void shellJobFactoryChecksOutTheNamedPrimary() {
		ShellCommandJob.Factory factory = configuredWorkstream()
				.newShellJobFactory("echo hi", null, "https://github.com/owner/dep.git");
		assertEquals("https://github.com/owner/dep.git", factory.getRepoUrl());
	}

	/** An explicit shell-job target branch replaces the workstream default. */
	@Test(timeout = 10000)
	public void shellJobExplicitTargetBranchOverridesDefault() {
		ShellCommandJob.Factory factory = configuredWorkstream().newShellJobFactory("echo hi", "ci/explicit", null);
		assertEquals("ci/explicit", factory.getTargetBranch());
	}

	/** An empty target branch names no branch, so both factories use the workstream default. */
	@Test(timeout = 10000)
	public void emptyTargetBranchFallsBackToDefault() {
		Workstream workstream = configuredWorkstream();
		assertEquals("feature/default", workstream.newJobFactory("prompt", "", null).getTargetBranch());
		assertEquals("feature/default", workstream.newShellJobFactory("echo hi", "", null).getTargetBranch());
	}

	/** A named branch wins; a null or empty one falls back to the default, which may itself be unset. */
	@Test(timeout = 10000)
	public void branchForPrefersNamedBranch() {
		Workstream workstream = configuredWorkstream();
		assertEquals("ci/explicit", workstream.branchFor("ci/explicit"));
		assertEquals("feature/default", workstream.branchFor(null));
		assertEquals("feature/default", workstream.branchFor(""));

		Workstream bare = new Workstream("ws", "C", "#c");
		assertEquals("ci/explicit", bare.branchFor("ci/explicit"));
		assertNull(bare.branchFor(null));
		assertNull(bare.branchFor(""));
	}

	/** A named repository wins; a null or empty one falls back to the workstream's, which may itself be unset. */
	@Test(timeout = 10000)
	public void repoForPrefersNamedRepository() {
		Workstream workstream = configuredWorkstream();
		assertEquals("https://github.com/owner/dep.git", workstream.repoFor("https://github.com/owner/dep.git"));
		assertEquals("https://github.com/owner/repo.git", workstream.repoFor(null));
		assertEquals("https://github.com/owner/repo.git", workstream.repoFor(""));

		Workstream bare = new Workstream("ws", "C", "#c");
		assertEquals("https://github.com/owner/dep.git", bare.repoFor("https://github.com/owner/dep.git"));
		assertNull(bare.repoFor(null));
		assertNull(bare.repoFor(""));
	}

	/** Submission labels replace the workstream defaults; absent ones fall back to them. */
	@Test(timeout = 10000)
	public void requiredLabelsFallBackToWorkstreamDefaults() {
		Workstream workstream = new Workstream("ws", "C", "#c");
		assertTrue(workstream.requiredLabelsWith(null).isEmpty());

		workstream.setRequiredLabels(Map.of("platform", "macos"));
		assertEquals(Map.of("platform", "macos"), workstream.requiredLabelsWith(Map.of()));
		assertEquals(Map.of("gpu", "true"), workstream.requiredLabelsWith(Map.of("gpu", "true")));
	}

	/** The job URL names this workstream and the job, and is absent without a bound port. */
	@Test(timeout = 10000)
	public void jobUrlRequiresBoundPort() {
		Workstream workstream = new Workstream("ws", "C", "#c");
		assertEquals("http://0.0.0.0:7780/api/workstreams/ws/jobs/job-1", workstream.jobUrl(7780, "job-1"));
		assertNull(workstream.jobUrl(0, "job-1"));
	}
}
