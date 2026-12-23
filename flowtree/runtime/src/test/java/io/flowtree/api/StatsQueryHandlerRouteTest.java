/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.github.GitHubProxyHandler;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Verifies that {@link StatsQueryHandler#route} sends {@code /api/stats/daily}
 * to the per-day endpoint and every other stats path to the weekly one.
 *
 * <p>The two endpoints are told apart by their behaviour on a request without
 * parameters: the per-day endpoint rejects it through the error callback,
 * because {@code from} and {@code to} are required, while the weekly endpoint
 * answers it with the {@code thisWeek}/{@code lastWeek} object.</p>
 */
public class StatsQueryHandlerRouteTest extends TestSuiteBase {

	/** The status of the responses the recording error callback builds. */
	private static final Response.Status ERROR_STATUS = Response.Status.BAD_REQUEST;

	/** The daily path reaches the per-day endpoint, which rejects missing dates. */
	@Test(timeout = 30000)
	public void dailyPathRoutesToDailyEndpoint() throws Exception {
		JobStatsStore store = newStore();
		try {
			List<String> errors = new ArrayList<>();
			Response response = new StatsQueryHandler(store)
					.route(session("/api/stats/daily", Map.of()), recording(errors));
			assertEquals(ERROR_STATUS, response.getStatus());
			assertEquals(List.of("'from' and 'to' must be ISO dates, e.g. 2026-10-01"), errors);
		} finally {
			store.close();
		}
	}

	/** A valid daily request is answered by the per-day endpoint, not the weekly one. */
	@Test(timeout = 30000)
	public void dailyPathWithDatesAnswersPerDay() throws Exception {
		JobStatsStore store = newStore();
		try {
			List<String> errors = new ArrayList<>();
			Response response = new StatsQueryHandler(store).route(
					session("/api/stats/daily", Map.of("from", "2026-10-01", "to", "2026-10-02")),
					recording(errors));
			assertEquals(Response.Status.OK, response.getStatus());
			assertTrue(errors.isEmpty());
			String body = body(response);
			assertTrue(body, body.startsWith("{\"tz\":\"UTC\",\"days\":[{\"date\":\"2026-10-01\""));
			assertTrue(body, body.contains("{\"date\":\"2026-10-02\""));
			assertTrue(body, !body.contains("thisWeek"));
		} finally {
			store.close();
		}
	}

	/** The bare stats path reaches the weekly endpoint. */
	@Test(timeout = 30000)
	public void statsPathRoutesToWeeklyEndpoint() throws Exception {
		assertWeekly("/api/stats");
	}

	/**
	 * A stats path other than the daily one also reaches the weekly endpoint,
	 * including one that merely starts with the daily path.
	 */
	@Test(timeout = 30000)
	public void otherStatsPathsRouteToWeeklyEndpoint() throws Exception {
		assertWeekly("/api/stats/weekly");
		assertWeekly("/api/stats/daily/extra");
	}

	/**
	 * Asserts that routing a parameterless request for {@code uri} produces the
	 * weekly response without calling the error callback.
	 *
	 * @param uri the request path
	 */
	private void assertWeekly(String uri) throws Exception {
		JobStatsStore store = newStore();
		try {
			List<String> errors = new ArrayList<>();
			Response response = new StatsQueryHandler(store).route(session(uri, Map.of()), recording(errors));
			assertEquals(Response.Status.OK, response.getStatus());
			assertTrue(errors.isEmpty());
			String body = body(response);
			assertTrue(body, body.startsWith("{\"thisWeek\":"));
			assertTrue(body, body.contains("\"lastWeek\":"));
		} finally {
			store.close();
		}
	}

	/** Creates and initialises a store backed by a fresh temporary HSQLDB. */
	private static JobStatsStore newStore() throws IOException {
		File dir = Files.createTempDirectory("stats-route-handler").toFile();
		dir.deleteOnExit();
		JobStatsStore store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
		store.initialize();
		return store;
	}

	/**
	 * Returns an error callback that records each message and answers with
	 * {@link #ERROR_STATUS}.
	 *
	 * @param errors the list each message is added to
	 * @return the recording callback
	 */
	private static GitHubProxyHandler.ErrorResponder recording(List<String> errors) {
		return message -> {
			errors.add(message);
			return NanoHTTPD.newFixedLengthResponse(ERROR_STATUS, "text/plain", message);
		};
	}

	/**
	 * Returns a session answering only {@code getUri} and {@code getParms}.
	 *
	 * @param uri    the request path
	 * @param params the query parameters
	 * @return the session
	 */
	private static IHTTPSession session(String uri, Map<String, String> params) {
		return (IHTTPSession) Proxy.newProxyInstance(IHTTPSession.class.getClassLoader(),
				new Class<?>[] { IHTTPSession.class }, (proxy, method, args) -> {
					switch (method.getName()) {
						case "getUri":
							return uri;
						case "getParms":
							return params;
						default:
							throw new UnsupportedOperationException(method.getName());
					}
				});
	}

	/**
	 * Reads a response body as a string.
	 *
	 * @param response the response
	 * @return the body
	 */
	private static String body(Response response) throws IOException {
		return new String(response.getData().readAllBytes(), StandardCharsets.UTF_8);
	}
}
