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

import io.flowtree.JsonFieldExtractor;
import io.flowtree.job.StartVerdict;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * A worker's request, made just before it starts a job, for the controller that accepted the job
 * to confirm that the job is still waiting to start.
 *
 * <p>The controller grants the first claim for a job and refuses every later one, and refuses a
 * claim for a job that was withdrawn. That is what makes it safe to offer a job a second time —
 * to a free worker, when the worker first given it is busy, or when nothing seems to hold it —
 * because two workers holding copies of the same job can no longer both start it: the one that
 * claims second drops its copy. A job without a controller (its workstream URL is {@code null})
 * is started without asking. {@link GitManagedJob#claimStart(String)} makes this claim for a job
 * submitted through a controller. The claim names the job's workstream, read from the same URL,
 * so the controller records the start against the right workstream even when it has no earlier
 * record of the job.</p>
 *
 * <p>The answer is {@link StartVerdict#GRANTED} on HTTP 200, {@link StartVerdict#REFUSED} on HTTP 409, and
 * {@link StartVerdict#GRANTED} on HTTP 404, which is how a controller from before claims existed
 * answers, since such a controller never offers a job twice. Any other answer, or no answer, is
 * {@link StartVerdict#RETRY}: the job is neither started nor dropped, so a controller that is
 * restarting does not cost the job.</p>
 *
 * @author Michael Murray
 * @see GitManagedJob
 */
public final class StartClaim implements ConsoleFeatures {

	/** Path prefix of the controller's per-job routes. */
	public static final String JOBS_PATH = "/api/jobs/";

	/** Route suffix, under a job, of the claim. */
	public static final String ROUTE_SUFFIX = "/claim";

	/** The status URL of the job, through which its controller is found; {@code null} when it has none. */
	private final String workstreamUrl;

	/** The id of the job to be started. */
	private final String taskId;

	/** Who is claiming the job, recorded by the controller as the job's worker. */
	private final String worker;

	/**
	 * Creates the claim, by {@code worker}, of the job {@code taskId} reporting to
	 * {@code workstreamUrl}.
	 *
	 * @param workstreamUrl  the job's status URL, of the form
	 *                       {@code http://host:port/api/workstreams/{workstreamId}/jobs/{jobId}},
	 *                       or {@code null} when the job has no controller
	 * @param taskId         the id of the job about to start
	 * @param worker         a description of the worker starting it
	 */
	public StartClaim(String workstreamUrl, String taskId, String worker) {
		this.workstreamUrl = workstreamUrl;
		this.taskId = taskId;
		this.worker = worker;
	}

	/**
	 * Returns the controller URL the claim is posted to.
	 *
	 * @return  the claim URL, or {@code null} when the job has no controller
	 */
	public String url() {
		String base = WorkspaceResolver.extractControllerBaseUrl(
				WorkspaceResolver.resolveWorkstreamUrl(workstreamUrl));
		if (base == null || taskId == null) return null;
		return base + JOBS_PATH + URLEncoder.encode(taskId, StandardCharsets.UTF_8)
				+ ROUTE_SUFFIX;
	}

	/**
	 * Asks the controller whether the job may start.
	 *
	 * @return  the verdict; see the class documentation
	 */
	public StartVerdict request() {
		String url = url();
		if (url == null) return StartVerdict.GRANTED;

		try {
			String body = JsonFieldExtractor.MAPPER.createObjectNode()
					.put("workstreamId", WorkspaceResolver.extractWorkstreamId(workstreamUrl))
					.put("worker", worker).toString();
			int code = WorkspaceResolver.postToController(url, body);
			if (code == HttpURLConnection.HTTP_OK) return StartVerdict.GRANTED;
			if (code == HttpURLConnection.HTTP_CONFLICT) return StartVerdict.REFUSED;
			if (code == HttpURLConnection.HTTP_NOT_FOUND) {
				log("Controller at " + url + " does not take start claims; starting " + taskId);
				return StartVerdict.GRANTED;
			}
			warn("Start claim for " + taskId + " answered " + code + "; will ask again");
		} catch (IOException e) {
			warn("Start claim for " + taskId + " failed (" + e.getMessage() + "); will ask again");
		}
		return StartVerdict.RETRY;
	}
}
