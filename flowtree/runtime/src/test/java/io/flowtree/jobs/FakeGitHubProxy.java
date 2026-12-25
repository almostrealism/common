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
import io.flowtree.github.ReviewThread;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A {@link ControllerGitHubProxy} that answers from canned responses instead
 * of a controller, standing in for a primary repository and a dependent
 * repository that each have a pull request open on the same branch. Every
 * request is recorded so a test can assert what was asked and through which
 * org's token. A pull-request lookup answers an empty list (no pull request
 * open) unless the repository was given one or made to fail; a review-thread
 * query answers {@code null} (a failed request) unless threads were given.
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

	/** Repositories, as {@code owner/repo}, whose pull-request lookup fails. */
	private final Set<String> failing = new HashSet<>();

	/** Canned GraphQL review-thread pages, by {@code owner/repo}, first page first. */
	private final Map<String, List<String>> threads = new HashMap<>();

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
	 * Makes the pull-request lookup of {@code ownerRepo} fail, as a controller
	 * or GitHub outage would.
	 *
	 * @param ownerRepo the repository
	 * @return this proxy
	 */
	FakeGitHubProxy withFailingLookup(String ownerRepo) {
		failing.add(ownerRepo);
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
		return withThreadPages(ownerRepo, nodes);
	}

	/**
	 * Gives the pull request of {@code ownerRepo} review threads split across
	 * pages. Page {@code i} carries the cursor {@code "p<i+1>"} and reports a
	 * next page for every page but the last; a request selects its page by the
	 * {@code cursor} variable ({@code null} for the first page). A {@code null}
	 * page stands for one that cannot be read, and is answered {@code null}.
	 *
	 * @param ownerRepo the repository
	 * @param pages     the thread nodes of each page, as JSON arrays
	 * @return this proxy
	 */
	FakeGitHubProxy withThreadPages(String ownerRepo, String... pages) {
		List<String> responses = new ArrayList<>();
		for (int i = 0; i < pages.length; i++) {
			boolean more = i < pages.length - 1;
			responses.add(pages[i] == null ? null : "{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":"
					+ "{\"pageInfo\":{\"hasNextPage\":" + more + ",\"endCursor\":\"p" + (i + 1) + "\"},"
					+ "\"nodes\":" + pages[i] + "}}}}}");
		}
		threads.put(ownerRepo, responses);
		return this;
	}

	/**
	 * Answers the review-thread query of {@code ownerRepo} with a single page
	 * whose {@code reviewThreads} connection is exactly {@code connection},
	 * so a test can supply a malformed or partial response.
	 *
	 * @param ownerRepo  the repository
	 * @param connection the {@code reviewThreads} object, as JSON
	 * @return this proxy
	 */
	FakeGitHubProxy withThreadConnection(String ownerRepo, String connection) {
		List<String> responses = new ArrayList<>();
		responses.add("{\"data\":{\"repository\":{\"pullRequest\":{\"reviewThreads\":"
				+ connection + "}}}}");
		threads.put(ownerRepo, responses);
		return this;
	}

	/**
	 * Builds one review-thread node. A thread with more than one comment ends
	 * in an agent's reply, which carries {@link ReviewThread#AGENT_REPLY_MARKER}.
	 *
	 * @param resolved whether the thread is resolved
	 * @param comments how many comments the thread has
	 * @param author   the first comment's author
	 * @param url      the first comment's URL
	 * @return the node, as JSON
	 */
	static String thread(boolean resolved, int comments, String author, String url) {
		return thread(resolved, comments, author, url, "Fixed. " + ReviewThread.AGENT_REPLY_MARKER);
	}

	/**
	 * Builds one review-thread node whose latest comment, when it has more than
	 * one, has the given body.
	 *
	 * @param resolved   whether the thread is resolved
	 * @param comments   how many comments the thread has
	 * @param author     the first comment's author
	 * @param url        the first comment's URL
	 * @param latestBody the latest comment's body
	 * @return the node, as JSON
	 */
	static String thread(boolean resolved, int comments, String author, String url, String latestBody) {
		String root = "{\"url\":\"" + url + "\",\"path\":\"src/Thing.java\",\"body\":\"Please fix.\","
				+ "\"author\":{\"login\":\"" + author + "\"}}";
		String latest = comments > 1
				? "{\"url\":\"" + url + "-latest\",\"body\":\"" + latestBody.replace("\"", "\\\"")
						+ "\",\"authorAssociation\":\"OWNER\"}"
				: root;
		return "{\"isResolved\":" + resolved + ",\"comments\":{\"totalCount\":" + comments
				+ ",\"nodes\":[" + root + "]},\"latest\":{\"nodes\":[" + latest + "]}}";
	}

	@Override
	protected JsonNode request(String method, String org, String apiPath, String body) {
		requests.add(method + " " + org + " " + apiPath);
		String canned = null;
		try {
			if ("GET".equals(method)) {
				String ownerRepo = apiPath.substring("/repos/".length(), apiPath.indexOf("/pulls?"));
				canned = failing.contains(ownerRepo) ? null : pulls.getOrDefault(ownerRepo, "[]");
			} else {
				JsonNode variables = MAPPER.readTree(body).path("variables");
				String cursor = variables.path("cursor").asText(null);
				int page = cursor == null ? 0 : Integer.parseInt(cursor.substring(1));
				for (Map.Entry<String, List<String>> entry : threads.entrySet()) {
					String name = entry.getKey().substring(entry.getKey().indexOf('/') + 1);
					if (name.equals(variables.path("name").asText()) && page < entry.getValue().size()) {
						canned = entry.getValue().get(page);
					}
				}
			}
			return canned == null ? null : MAPPER.readTree(canned);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
}
