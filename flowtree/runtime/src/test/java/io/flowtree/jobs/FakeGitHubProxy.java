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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A {@link ControllerGitHubProxy} that answers from canned responses instead
 * of a controller, standing in for a primary repository and a dependent
 * repository that each have a pull request open on the same branch. Every
 * request is recorded so a test can assert what was asked and through which
 * org's token.
 */
class FakeGitHubProxy extends ControllerGitHubProxy {

	/** The branch both repositories share. */
	static final String BRANCH = "feature/shared-work";

	/** The primary repository's working directory. */
	static final String PRIMARY_PATH = "/work/app-primary";

	/** The dependent repository's working directory. */
	static final String DEPENDENT_PATH = "/work/framework-dep";

	/** The repositories, primary first. */
	static final List<BranchPullRequests.Repository> REPOSITORIES = List.of(
			new BranchPullRequests.Repository(PRIMARY_PATH,
					"git@github.com:example-org/app-primary.git", false),
			new BranchPullRequests.Repository(DEPENDENT_PATH,
					"https://github.com/example-lib/framework-dep.git", true));

	/** Jackson mapper for the canned responses. */
	private static final ObjectMapper MAPPER = new ObjectMapper();

	/** Canned GET responses, by {@code owner/repo}. */
	private final Map<String, String> pulls = new HashMap<>();

	/** Canned GraphQL responses, by {@code owner/repo}. */
	private final Map<String, String> threads = new HashMap<>();

	/** Every request made, as {@code METHOD org path}. */
	final List<String> requests = new ArrayList<>();

	/** Creates a proxy with no canned responses: every request answers {@code null}. */
	FakeGitHubProxy() {
		super(null);
	}

	/**
	 * Gives {@code ownerRepo} an open pull request on {@link #BRANCH}.
	 *
	 * @param ownerRepo the repository
	 * @param number    the pull request number
	 * @return this proxy
	 */
	FakeGitHubProxy withOpenPullRequest(String ownerRepo, int number) {
		pulls.put(ownerRepo, "[{\"number\":" + number + ",\"state\":\"open\",\"html_url\":"
				+ "\"https://github.com/" + ownerRepo + "/pull/" + number + "\"}]");
		return this;
	}

	/**
	 * Gives the pull request of {@code ownerRepo} the given review threads.
	 *
	 * @param ownerRepo the repository
	 * @param nodes     the thread nodes, as a JSON array
	 * @return this proxy
	 */
	FakeGitHubProxy withThreads(String ownerRepo, String nodes) {
		threads.put(ownerRepo, "{\"data\":{\"repository\":{\"pullRequest\":"
				+ "{\"reviewThreads\":{\"nodes\":" + nodes + "}}}}}");
		return this;
	}

	/**
	 * Builds one review-thread node.
	 *
	 * @param resolved whether the thread is resolved
	 * @param comments how many comments the thread has
	 * @param author   the first comment's author
	 * @param url      the first comment's URL
	 * @return the node, as JSON
	 */
	static String thread(boolean resolved, int comments, String author, String url) {
		return "{\"isResolved\":" + resolved + ",\"comments\":{\"totalCount\":" + comments
				+ ",\"nodes\":[{\"url\":\"" + url + "\",\"path\":\"src/Thing.java\","
				+ "\"author\":{\"login\":\"" + author + "\"}}]}}";
	}

	@Override
	protected JsonNode request(String method, String org, String apiPath, String body) {
		requests.add(method + " " + org + " " + apiPath);
		String canned = null;
		if ("GET".equals(method)) {
			for (Map.Entry<String, String> entry : pulls.entrySet()) {
				if (apiPath.startsWith("/repos/" + entry.getKey() + "/pulls?")) canned = entry.getValue();
			}
		} else {
			for (Map.Entry<String, String> entry : threads.entrySet()) {
				String name = entry.getKey().substring(entry.getKey().indexOf('/') + 1);
				if (body.contains("\"name\":\"" + name + "\"")) canned = entry.getValue();
			}
		}
		try {
			return canned == null ? null : MAPPER.readTree(canned);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
