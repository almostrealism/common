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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Tests for the pull-request section of {@link ReviewPromptBuilder}: a
 * second-pass review of a branch that spans dependent repositories reads the
 * review threads on every repository's pull request.
 */
public class ReviewPromptBuilderTest extends TestSuiteBase {

	/** Every repository's open pull request is listed and declared in scope. */
	@Test(timeout = 30000)
	public void pullRequestSectionListsCompanionPullRequests() {
		FakeGitHubProxy proxy = new FakeGitHubProxy()
				.withOpenPullRequest("example-org/app-primary", 11)
				.withOpenPullRequest("example-lib/framework-dep", 42);
		String section = ReviewPromptBuilder.pullRequestSection(new BranchPullRequests(
				proxy, FakeGitHubProxy.BRANCH, FakeGitHubProxy.REPOSITORIES));
		assertTrue(section.startsWith("PULL REQUESTS ON THIS BRANCH"));
		assertTrue(section.contains("`example-org/app-primary` #11"));
		assertTrue(section.contains("`example-lib/framework-dep` #42"));
		assertTrue(section.contains("A thread on a companion pull request in a dependent repository is in scope"));
	}

	/** A single-repository branch gets no section and causes no lookup. */
	@Test(timeout = 30000)
	public void singleRepositoryBranchHasNoSection() {
		FakeGitHubProxy proxy = new FakeGitHubProxy()
				.withOpenPullRequest("example-org/app-primary", 11);
		assertEquals("", ReviewPromptBuilder.pullRequestSection(new BranchPullRequests(
				proxy, FakeGitHubProxy.BRANCH, FakeGitHubProxy.REPOSITORIES.subList(0, 1))));
		assertTrue(proxy.requests.isEmpty());
	}
}
