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

import com.fasterxml.jackson.databind.JsonNode;
import fi.iki.elonen.NanoHTTPD;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.job.StartVerdict;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.ShellCommandJob;
import io.flowtree.jobs.StartClaim;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.workstream.Workstream;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.Files;
import java.time.Instant;

/**
 * HTTP-level tests for the controller's dispatch routes ({@link JobDispatchHandler}) on a live
 * {@link FlowTreeApiEndpoint}: a job held by two workers is started by exactly one of them, a job
 * that has not started can be withdrawn and is then never started, a started job cannot be
 * withdrawn, a waiting job is offered to the workers again from its persisted factory, and the
 * dispatch view lists where each pending job sits.
 *
 * <p>The claims are made through {@link StartClaim}, the worker's own client, so the test covers
 * the path a worker takes as well as the controller's answer.</p>
 *
 * @author Michael Murray
 */
public class JobDispatchEndpointTest extends FlowTreeApiSubmitTestBase {

	/** Workstream every test submits to. */
	private static final String WORKSTREAM_ID = "ws-dispatch";

	/** Server that captures the factories the endpoint dispatches. */
	private QueueCapturingServer server;

	/** Stats store backing the endpoint's job records. */
	private JobStatsStore stats;

	/**
	 * Wires a capturing server, a stats store and a data directory, and registers the workstream.
	 *
	 * @throws IOException if the data directory cannot be created
	 */
	@Before
	public void wire() throws IOException {
		File dataDir = Files.createTempDirectory("endpoint-dispatch").toFile();
		dataDir.deleteOnExit();
		stats = new JobStatsStore(new File(dataDir, "stats").getAbsolutePath());
		stats.initialize();
		server = new QueueCapturingServer();
		endpoint.setServer(server);
		endpoint.setStatsStore(stats);
		endpoint.setDataDirectory(dataDir);
		Workstream ws = new Workstream(WORKSTREAM_ID, "C_dispatch", "#dispatch");
		ws.setDefaultBranch("project/task-dispatch");
		ws.setGitUserName("Test User");
		ws.setGitUserEmail("test@example.com");
		notifier.registerWorkstream(ws);
	}

	/** Closes the stats store. */
	@After
	public void closeStats() {
		stats.close();
	}

	/**
	 * A job offered to a second worker while the first still holds it is started by exactly one:
	 * the first worker to claim it is granted, the other is refused and drops its copy.
	 *
	 * @throws IOException if the submission fails
	 */
	@Test(timeout = 30000)
	public void jobHeldByTwoWorkersStartsOnce() throws IOException {
		String jobId = submit();

		Assert.assertEquals(StartVerdict.GRANTED, claim(jobId, "worker-b").request());
		Assert.assertEquals(StartVerdict.REFUSED, claim(jobId, "worker-a").request());
		Assert.assertEquals(1, stats.getActiveJobs(WORKSTREAM_ID).size());
		Assert.assertEquals("worker-b", stats.getActiveJobs(WORKSTREAM_ID).get(0).node());
	}

	/**
	 * A job submitted through a controller claims its own start from the controller its
	 * workstream URL names ({@link io.flowtree.jobs.GitManagedJob#claimStart(String)}): the
	 * first worker is granted and a second is refused, while a job with no workstream URL starts
	 * without asking.
	 *
	 * @throws IOException if the submission fails
	 */
	@Test(timeout = 30000)
	public void controllerJobClaimsItsOwnStart() throws IOException {
		String jobId = submit();
		ShellCommandJob job = new ShellCommandJob(jobId, "true");
		job.setWorkstreamUrl("http://localhost:" + port + "/api/workstreams/" + WORKSTREAM_ID + "/jobs/" + jobId);

		Assert.assertEquals(StartVerdict.GRANTED, job.claimStart("worker-a"));
		Assert.assertEquals(StartVerdict.REFUSED, job.claimStart("worker-b"));
		Assert.assertEquals("worker-a", stats.getActiveJobs(WORKSTREAM_ID).get(0).node());

		Assert.assertEquals("a job with no workstream URL has no controller to ask",
				StartVerdict.GRANTED, new ShellCommandJob("unsubmitted", "true").claimStart("worker-b"));
		Assert.assertEquals(1, stats.getActiveJobs(WORKSTREAM_ID).size());
	}

	/**
	 * A worker whose granted claim lost its answer asks again and is granted again, through the
	 * worker's own client, while another worker is still refused and the job stays started on
	 * the first.
	 *
	 * @throws IOException if the submission fails
	 */
	@Test(timeout = 30000)
	public void repeatedClaimBySameWorkerIsGranted() throws IOException {
		String jobId = submit();

		Assert.assertEquals(StartVerdict.GRANTED, claim(jobId, "host/7/Node 0").request());
		Assert.assertEquals(StartVerdict.GRANTED, claim(jobId, "host/7/Node 0").request());
		Assert.assertEquals(StartVerdict.REFUSED, claim(jobId, "host/8/Node 0").request());
		Assert.assertEquals(1, stats.getActiveJobs(WORKSTREAM_ID).size());
		Assert.assertEquals("host/7/Node 0", stats.getActiveJobs(WORKSTREAM_ID).get(0).node());
	}

	/**
	 * Without a job store nothing offers a job twice, so the controller grants every claim and
	 * keeps no record of them; offering a job again, which a claim must arbitrate, needs the store.
	 */
	@Test(timeout = 30000)
	public void claimWithoutStoreIsGrantedAndNothingIsReoffered() {
		JobDispatchHandler handler = new JobDispatchHandler(() -> null, () -> null, () -> null,
				() -> null, (ws, event) -> { }, id -> false, session -> "");
		Instant now = Instant.now();

		Assert.assertEquals(NanoHTTPD.Response.Status.OK, handler.claim("job-1", WORKSTREAM_ID, "worker-a", now).getStatus());
		Assert.assertEquals(NanoHTTPD.Response.Status.OK, handler.claim("job-1", WORKSTREAM_ID, "worker-a", now).getStatus());
		Assert.assertEquals(NanoHTTPD.Response.Status.OK, handler.claim("job-2", WORKSTREAM_ID, null, now).getStatus());

		Assert.assertEquals("a controller without a store re-dispatches nothing", 0, handler.recover());
		Assert.assertFalse("a controller without a store offers nothing again", handler.reoffer("job-1"));
	}

	/**
	 * A job that has not started is withdrawn as cancelled, naming who asked and why; a worker
	 * holding it is then refused its start; and a started job cannot be withdrawn.
	 *
	 * @throws IOException if a request fails
	 */
	@Test(timeout = 30000)
	public void withdrawalBeforeStartOnly() throws IOException {
		String waiting = submit();
		HttpURLConnection conn = openPost(StartClaim.JOBS_PATH + waiting + "/withdraw",
				"{\"reason\":\"superseded\",\"requestedBy\":\"orchestrator\"}");
		Assert.assertEquals(200, conn.getResponseCode());
		JobCompletionEvent withdrawn = stats.getJob(waiting);
		Assert.assertEquals(JobCompletionEvent.Status.CANCELLED, withdrawn.getStatus());
		Assert.assertTrue(withdrawn.getErrorMessage(), withdrawn.getErrorMessage().contains("orchestrator"));
		Assert.assertTrue(withdrawn.getErrorMessage(), withdrawn.getErrorMessage().contains("superseded"));
		Assert.assertEquals(StartVerdict.REFUSED, claim(waiting, "worker-a").request());
		Assert.assertFalse("a withdrawn job is not offered again", endpoint.reofferPendingJob(waiting));

		String started = submit();
		Assert.assertEquals(StartVerdict.GRANTED, claim(started, "worker-a").request());
		conn = openPost(StartClaim.JOBS_PATH + started + "/withdraw", "{\"requestedBy\":\"orchestrator\"}");
		Assert.assertEquals(409, conn.getResponseCode());
		Assert.assertTrue(readErrorBody(conn).contains("\"status\":\"STARTED\""));
	}

	/**
	 * A waiting job is offered to the workers again from the factory persisted when it was
	 * accepted, carrying the same job id, so whichever worker claims it first starts it.
	 *
	 * @throws IOException if the submission fails
	 */
	@Test(timeout = 30000)
	public void waitingJobIsOfferedAgainFromItsFactory() throws IOException {
		String jobId = submit();

		Assert.assertTrue(endpoint.reofferPendingJob(jobId));
		Assert.assertEquals(2, server.queued.size());
		Assert.assertEquals(jobId, server.queued.get(1).getTaskId());
	}

	/**
	 * The dispatch view lists each pending job with where it sits.
	 *
	 * @throws IOException if a request fails
	 */
	@Test(timeout = 30000)
	public void dispatchViewListsPendingJobs() throws IOException {
		String jobId = submit();

		HttpURLConnection conn = (HttpURLConnection) new URL(
				"http://localhost:" + port + JobDispatchHandler.DISPATCH_PATH).openConnection();
		Assert.assertEquals(200, conn.getResponseCode());
		JsonNode view = JsonFieldExtractor.MAPPER.readTree(readBody(conn));
		Assert.assertTrue(view.get("workers").isArray());
		Assert.assertTrue(view.get("controllerQueue").isArray());
		JsonNode pending = view.get("pending");
		Assert.assertEquals(1, pending.size());
		Assert.assertEquals(jobId, pending.get(0).get("jobId").asText());
		Assert.assertEquals(WORKSTREAM_ID, pending.get(0).get("workstreamId").asText());
		Assert.assertTrue(pending.get(0).has("place"));
		Assert.assertTrue(pending.get(0).has("reason"));
	}

	/**
	 * A controller from before claims existed answers {@code 404}, which a worker reads as leave
	 * to start, and a controller that cannot be reached leaves the job to be claimed again.
	 */
	@Test(timeout = 30000)
	public void claimAgainstOlderOrUnreachableController() throws IOException {
		NanoHTTPD older = new NanoHTTPD(0) {
			@Override
			public Response serve(IHTTPSession session) {
				return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "Not found");
			}
		};
		older.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false);
		try {
			String url = "http://localhost:" + older.getListeningPort() + "/api/workstreams/ws/jobs/job-1";
			Assert.assertEquals(StartVerdict.GRANTED, new StartClaim(url, "job-1", "worker-a").request());
		} finally {
			older.stop();
		}
		stats.close();
		Assert.assertEquals("a controller whose store is unavailable is asked again",
				StartVerdict.RETRY, claim("job-2", "worker-a").request());
		endpoint.stop();
		Assert.assertEquals(StartVerdict.RETRY, claim("job-3", "worker-a").request());
		Assert.assertEquals("a job with no controller starts without asking",
				StartVerdict.GRANTED, new StartClaim(null, "job-4", "worker-a").request());
	}

	/**
	 * Submits a job to the test workstream and returns its id.
	 *
	 * @return the job id
	 * @throws IOException if the request fails
	 */
	private String submit() throws IOException {
		int before = server.queued.size();
		HttpURLConnection conn = openPost("/api/submit",
				"{\"prompt\":\"Dispatch me.\",\"workstreamId\":\"" + WORKSTREAM_ID + "\"}");
		Assert.assertEquals(200, conn.getResponseCode());
		Assert.assertEquals(before + 1, server.queued.size());
		return server.queued.get(before).getTaskId();
	}

	/**
	 * Returns the claim, by {@code worker}, of the job {@code jobId} whose status URL points at the
	 * endpoint under test.
	 *
	 * @param jobId   the job id
	 * @param worker  the worker making the claim
	 * @return the claim
	 */
	private StartClaim claim(String jobId, String worker) {
		return new StartClaim("http://localhost:" + port + "/api/workstreams/" + WORKSTREAM_ID + "/jobs/" + jobId,
				jobId, worker);
	}
}
