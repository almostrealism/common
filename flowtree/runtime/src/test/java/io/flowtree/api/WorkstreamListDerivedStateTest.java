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

import fi.iki.elonen.NanoHTTPD;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.Instant;

/**
 * Verifies that {@code GET /api/workstreams?includeStatus=true} reports the
 * derived state of a workstream's in-flight job rather than its persisted one:
 * {@code LOST} for a submitted job waiting past
 * {@link PendingJob#DEFAULT_LOST_THRESHOLD}, {@code UNRESPONSIVE} for a started
 * job silent past {@link StatsQueryHandler#DEFAULT_SILENT_THRESHOLD}, and the
 * unchanged {@code SUBMITTED}/{@code STARTED} for a job within its threshold.
 *
 * <p>Drives the real endpoint over HTTP, as {@link WorkstreamListFilterTest}
 * does, so the wiring from the endpoint's stats handler into the listing is
 * exercised along with the derivation.</p>
 */
public class WorkstreamListDerivedStateTest extends TestSuiteBase {

	/** Endpoint under test, bound to an ephemeral port. */
	private FlowTreeApiEndpoint endpoint;

	/** Job history backing the listing's status enrichment. */
	private JobStatsStore store;

	/** Registers one workstream per job state and seeds each with its in-flight job. */
	@Before
	public void setUp() throws Exception {
		SlackNotifier notifier = new SlackNotifier(null);
		for (String id : new String[] {"ws-lost", "ws-queued", "ws-silent", "ws-running", "ws-done"}) {
			Workstream ws = new Workstream(id, "C-" + id, "#" + id);
			ws.setRepoUrl("git@github.com:org/alpha.git");
			notifier.registerWorkstream(ws);
		}

		File dir = Files.createTempDirectory("workstream-derived-state").toFile();
		dir.deleteOnExit();
		store = new JobStatsStore(new File(dir, "stats").getAbsolutePath());
		store.initialize();

		Instant now = Instant.now();
		store.recordJobSubmitted("job-lost", "ws-lost", "job", "submitter", null,
				now.minus(PendingJob.DEFAULT_LOST_THRESHOLD).minus(Duration.ofMinutes(5)), null, null);
		store.recordJobSubmitted("job-queued", "ws-queued", "job", "submitter", null,
				now.minus(Duration.ofMinutes(5)), null, null);
		store.recordJobStarted("job-silent", "ws-silent", "job",
				now.minus(StatsQueryHandler.DEFAULT_SILENT_THRESHOLD).minus(Duration.ofMinutes(5)));
		store.recordJobStarted("job-running", "ws-running", "job",
				now.minus(Duration.ofMinutes(1)));
		Instant longAgo = now.minus(PendingJob.DEFAULT_LOST_THRESHOLD)
				.minus(StatsQueryHandler.DEFAULT_SILENT_THRESHOLD).minus(Duration.ofHours(1));
		store.recordJobSubmitted("job-done", "ws-done", "job", "submitter", null, longAgo, null, null);
		store.recordJobStarted("job-done", "ws-done", "job", longAgo.plusSeconds(10));
		store.recordJobCompleted("ws-done", JobCompletionEvent.success("job-done", "job"));

		endpoint = new FlowTreeApiEndpoint(0, notifier);
		endpoint.setStatsStore(store);
		endpoint.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
	}

	/** Releases the ephemeral port and the store between tests. */
	@After
	public void tearDown() {
		if (endpoint != null) endpoint.stop();
		if (store != null) store.close();
	}

	/** A submitted job waiting past the lost threshold is listed as LOST, not SUBMITTED. */
	@Test(timeout = 30000)
	public void pendingJobPastLostThresholdIsListedLost() throws Exception {
		String entry = entry(get("?includeStatus=true"), "ws-lost");
		assertTrue("the listing names the lost job", entry.contains("\"lastJobId\":\"job-lost\""));
		assertTrue("a job past the lost threshold reads LOST",
				entry.contains("\"lastJobStatus\":\"LOST\""));
		assertFalse("the stale persisted SUBMITTED is no longer shown",
				entry.contains("\"lastJobStatus\":\"SUBMITTED\""));
	}

	/** A started job silent past the silence threshold is listed as UNRESPONSIVE, not STARTED. */
	@Test(timeout = 30000)
	public void activeJobPastSilenceThresholdIsListedUnresponsive() throws Exception {
		String entry = entry(get("?includeStatus=true"), "ws-silent");
		assertTrue("the listing names the silent job", entry.contains("\"lastJobId\":\"job-silent\""));
		assertTrue("a job past the silence threshold reads UNRESPONSIVE",
				entry.contains("\"lastJobStatus\":\"UNRESPONSIVE\""));
		assertFalse("the stale persisted STARTED is no longer shown",
				entry.contains("\"lastJobStatus\":\"STARTED\""));
	}

	/** In-flight jobs within their thresholds keep their persisted status unchanged. */
	@Test(timeout = 30000)
	public void jobsWithinThresholdKeepPersistedStatus() throws Exception {
		String body = get("?includeStatus=true");
		assertTrue("a recently submitted job still reads SUBMITTED",
				entry(body, "ws-queued").contains("\"lastJobStatus\":\"SUBMITTED\""));
		assertTrue("a recently started job still reads STARTED",
				entry(body, "ws-running").contains("\"lastJobStatus\":\"STARTED\""));
	}

	/**
	 * A finished job keeps its recorded terminal status even though it was
	 * submitted and started long before both thresholds: only in-flight jobs
	 * are relabelled.
	 */
	@Test(timeout = 30000)
	public void finishedJobKeepsTerminalStatus() throws Exception {
		String entry = entry(get("?includeStatus=true"), "ws-done");
		assertTrue("the listing names the finished job", entry.contains("\"lastJobId\":\"job-done\""));
		assertTrue("a finished job reads its terminal status",
				entry.contains("\"lastJobStatus\":\"SUCCESS\""));
		assertFalse("a finished job is never relabelled LOST",
				entry.contains("\"lastJobStatus\":\"LOST\""));
		assertFalse("a finished job is never relabelled UNRESPONSIVE",
				entry.contains("\"lastJobStatus\":\"UNRESPONSIVE\""));
	}

	/**
	 * Returns the JSON object for one workstream from a listing body. Workstream
	 * summaries carry no nested arrays, so the object runs from its id to the
	 * next {@code "workstreamId"} member or the end of the array.
	 *
	 * @param body         the listing response body
	 * @param workstreamId the workstream whose entry to extract
	 * @return the entry's text
	 */
	private String entry(String body, String workstreamId) {
		int start = body.indexOf("\"workstreamId\":\"" + workstreamId + "\"");
		assertTrue("the listing includes " + workstreamId, start >= 0);
		int end = body.indexOf("\"workstreamId\":", start + 1);
		return body.substring(start, end < 0 ? body.length() : end);
	}

	/**
	 * Issues a GET against the workstream listing.
	 *
	 * @param query the query string, including its leading {@code ?}
	 * @return the response body
	 */
	private String get(String query) throws Exception {
		URL url = new URL("http://localhost:" + endpoint.getListeningPort()
				+ "/api/workstreams" + query);
		HttpURLConnection conn = (HttpURLConnection) url.openConnection();
		conn.setRequestMethod("GET");
		assertEquals(200, conn.getResponseCode());
		return new String(conn.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
	}
}
