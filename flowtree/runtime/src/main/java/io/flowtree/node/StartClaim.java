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

package io.flowtree.node;

import io.flowtree.JsonFieldExtractor;
import io.flowtree.job.Job;
import io.flowtree.jobs.WorkspaceResolver;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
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
 * claims second drops its copy. A job without a controller ({@link Job#getWorkstreamUrl()} is
 * {@code null}) is started without asking.</p>
 *
 * <p>The answer is {@link Verdict#GRANTED} on HTTP 200, {@link Verdict#REFUSED} on HTTP 409, and
 * {@link Verdict#GRANTED} on HTTP 404, which is how a controller from before claims existed
 * answers, since such a controller never offers a job twice. Any other answer, or no answer, is
 * {@link Verdict#RETRY}: the job is neither started nor dropped, so a controller that is
 * restarting does not cost the job.</p>
 *
 * @author Michael Murray
 * @see Node
 */
public final class StartClaim implements ConsoleFeatures {

	/** The answer to a claim. */
	public enum Verdict {
		/** The job may start here. */
		GRANTED,
		/** The job has already started elsewhere or was withdrawn; drop this copy. */
		REFUSED,
		/** The controller could not be asked; keep the job and ask again later. */
		RETRY
	}

	/** Path prefix of the controller's per-job routes. */
	public static final String JOBS_PATH = "/api/jobs/";

	/** Route suffix, under a job, of the claim. */
	public static final String ROUTE_SUFFIX = "/claim";

	/** How long a worker waits before claiming again after {@link Verdict#RETRY}. */
	public static final long RETRY_INTERVAL_MILLIS = 15000;

	/** The job to be started. */
	private final Job job;

	/** Who is claiming the job, recorded by the controller as the job's worker. */
	private final String worker;

	/**
	 * Creates the claim of {@code job} by {@code worker}.
	 *
	 * @param job     the job about to start
	 * @param worker  a description of the worker starting it
	 */
	public StartClaim(Job job, String worker) {
		this.job = job;
		this.worker = worker;
	}

	/**
	 * Returns the controller URL the claim is posted to.
	 *
	 * @return  the claim URL, or {@code null} when the job has no controller
	 */
	public String url() {
		String base = WorkspaceResolver.extractControllerBaseUrl(
				WorkspaceResolver.resolveWorkstreamUrl(job.getWorkstreamUrl()));
		if (base == null || job.getTaskId() == null) return null;
		return base + JOBS_PATH + URLEncoder.encode(job.getTaskId(), StandardCharsets.UTF_8)
				+ ROUTE_SUFFIX;
	}

	/**
	 * Asks the controller whether the job may start.
	 *
	 * @return  the verdict; see the class documentation
	 */
	public Verdict request() {
		String url = url();
		if (url == null) return Verdict.GRANTED;

		try {
			HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
			conn.setRequestMethod("POST");
			conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
			conn.setConnectTimeout(5000);
			conn.setReadTimeout(10000);
			conn.setDoOutput(true);
			String body = JsonFieldExtractor.MAPPER.createObjectNode().put("worker", worker).toString();
			try (OutputStream os = conn.getOutputStream()) {
				os.write(body.getBytes(StandardCharsets.UTF_8));
			}

			int code = conn.getResponseCode();
			if (code == HttpURLConnection.HTTP_OK) return Verdict.GRANTED;
			if (code == HttpURLConnection.HTTP_CONFLICT) return Verdict.REFUSED;
			if (code == HttpURLConnection.HTTP_NOT_FOUND) {
				log("Controller at " + url + " does not take start claims; starting " + job.getTaskId());
				return Verdict.GRANTED;
			}
			warn("Start claim for " + job.getTaskId() + " answered " + code + "; will ask again");
		} catch (IOException e) {
			warn("Start claim for " + job.getTaskId() + " failed (" + e.getMessage() + "); will ask again");
		}
		return Verdict.RETRY;
	}
}
