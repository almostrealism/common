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

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.Server;
import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.PendingJob;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.job.JobFactory;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.msg.NodeProxy;
import io.flowtree.node.JobCustody;
import io.flowtree.node.NodeGroup;
import io.flowtree.node.StartClaim;
import org.almostrealism.io.ConsoleFeatures;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Serves the routes through which the controller decides, and reports, which
 * worker runs a job that has been accepted but has not started.
 *
 * <ul>
 *   <li>{@code POST /api/jobs/{jobId}/claim} with {@code {"worker":"..."}} — a
 *       worker asks to start a job it holds. The first claim moves the job from
 *       {@code SUBMITTED} to {@code STARTED} and is answered {@code 200}; a
 *       repeated claim by that same worker (whose answer was lost) is answered
 *       {@code 200} again; a claim by any other worker, and a claim for a job
 *       that was withdrawn or has ended, is answered {@code 409} and the worker
 *       drops the job. A store failure is
 *       answered {@code 503} and the worker asks again. This single decision is
 *       what makes it safe to offer a job to a second worker: only one of them
 *       can start it. See {@link StartClaim}.</li>
 *   <li>{@code POST /api/jobs/{jobId}/withdraw} with {@code {"reason":"...",
 *       "requestedBy":"..."}} — ends a job that has not started, as
 *       {@code CANCELLED}. Refused with {@code 409} once the job has started
 *       or ended. Who may ask is decided by the caller (the manager allows an
 *       owner or an orchestrator, never a coding agent); the requester and the
 *       reason are recorded on the job's terminal record.</li>
 *   <li>{@code GET /api/dispatch} — the dispatch view: each connected worker
 *       with its reported slots and held jobs, the jobs still queued on the
 *       controller, and where each pending job sits ({@link JobCustody}).</li>
 * </ul>
 *
 * <p>The handler also owns the controller's re-offer action, {@link #reoffer},
 * which {@link io.flowtree.controller.LostJobRecovery} calls for a pending job
 * that sits with a worker that cannot start it, or nowhere at all.</p>
 *
 * @author Michael Murray
 * @see FlowTreeApiEndpoint
 */
final class JobDispatchHandler implements ConsoleFeatures {

	/** The path of the dispatch view. */
	static final String DISPATCH_PATH = "/api/dispatch";

	/** The route suffix, under a job, that withdraws it before it starts. */
	private static final String WITHDRAW_SUFFIX = "/withdraw";

	/** Supplies the job store; may supply {@code null} when none is attached. */
	private final Supplier<JobStatsStore> store;

	/** Supplies the controller's server; may supply {@code null}. */
	private final Supplier<Server> server;

	/** Supplies the store of accepted jobs' factories; may supply {@code null}. */
	private final Supplier<PendingJobRecovery> recovery;

	/** Supplies the queue that hands a factory to the controller's group; may supply {@code null}. */
	private final Supplier<DelayedJobQueue> dispatch;

	/** The controller's terminal choke point for a job that ends without running. */
	private final BiConsumer<String, JobCompletionEvent> terminal;

	/** Tells whether a job is still held by its requested submission delay. */
	private final Predicate<String> deferred;

	/** Reads request bodies. */
	private final GitHubProxyHandler.BodyReader bodies;

	/** The worker granted each job's start while no store is attached; see {@link #claim}. */
	private final Map<String, String> claimedWithoutStore = new HashMap<>();

	/**
	 * Creates a handler over the controller's collaborators, each supplied
	 * lazily because the endpoint attaches them after construction.
	 *
	 * @param store     supplies the job store
	 * @param server    supplies the controller's server
	 * @param recovery  supplies the store of accepted jobs' factories
	 * @param dispatch  supplies the queue that hands a factory to the controller's group
	 * @param terminal  the terminal choke point, given the workstream and the event
	 * @param deferred  tells whether a job is held by its submission delay
	 * @param bodies    reads a request body
	 */
	JobDispatchHandler(Supplier<JobStatsStore> store, Supplier<Server> server,
					   Supplier<PendingJobRecovery> recovery, Supplier<DelayedJobQueue> dispatch,
					   BiConsumer<String, JobCompletionEvent> terminal, Predicate<String> deferred,
					   GitHubProxyHandler.BodyReader bodies) {
		this.store = store;
		this.server = server;
		this.recovery = recovery;
		this.dispatch = dispatch;
		this.terminal = terminal;
		this.deferred = deferred;
		this.bodies = bodies;
	}

	/**
	 * Answers a request when it is one of the routes this handler serves.
	 *
	 * @param method  the request method
	 * @param uri     the request path
	 * @param session the request
	 * @return the response, or {@code null} when the request is not one of these routes
	 */
	Response handleIfMatches(NanoHTTPD.Method method, String uri, NanoHTTPD.IHTTPSession session) {
		if (NanoHTTPD.Method.GET.equals(method) && DISPATCH_PATH.equals(uri)) {
			return json(Response.Status.OK, view(Instant.now()));
		}
		if (!NanoHTTPD.Method.POST.equals(method) || !uri.startsWith(StartClaim.JOBS_PATH)) return null;
		if (uri.endsWith(StartClaim.ROUTE_SUFFIX)) {
			String worker = JsonFieldExtractor.extractString(bodies.read(session), "worker");
			return claim(jobId(uri, StartClaim.ROUTE_SUFFIX), worker, Instant.now());
		}
		if (uri.endsWith(WITHDRAW_SUFFIX)) {
			String body = bodies.read(session);
			return withdraw(jobId(uri, WITHDRAW_SUFFIX),
					JsonFieldExtractor.extractString(body, "reason"),
					JsonFieldExtractor.extractString(body, "requestedBy"), Instant.now());
		}
		return null;
	}

	/**
	 * Decides a worker's claim to start a job; see the class documentation.
	 * Without a store the controller cannot see the job's state, so it grants
	 * each job to the first worker that claims it and refuses every other
	 * worker. As with the store, a repeated claim by the worker already granted
	 * (whose first answer was lost) is granted again.
	 *
	 * @param jobId  the job
	 * @param worker the claiming worker, for the record
	 * @param now    when the claim is made
	 * @return {@code 200}, {@code 409} or {@code 503}
	 */
	Response claim(String jobId, String worker, Instant now) {
		JobStatsStore jobs = store.get();
		StartClaim.Verdict verdict;
		if (jobs != null) {
			verdict = jobs.claimStart(jobId, worker, now);
		} else {
			synchronized (claimedWithoutStore) {
				boolean first = !claimedWithoutStore.containsKey(jobId);
				if (first) claimedWithoutStore.put(jobId, worker);
				verdict = first || (worker != null && worker.equals(claimedWithoutStore.get(jobId)))
						? StartClaim.Verdict.GRANTED : StartClaim.Verdict.REFUSED;
			}
		}

		ObjectNode body = JsonFieldExtractor.MAPPER.createObjectNode();
		body.put("ok", verdict == StartClaim.Verdict.GRANTED);
		body.put("jobId", jobId);
		body.put("verdict", verdict.name());
		if (verdict == StartClaim.Verdict.REFUSED) {
			log("Refused a start claim (jobId=" + jobId + " worker=" + worker
					+ "): the job was already started, withdrawn or ended");
			return json(Response.Status.CONFLICT, body);
		}
		if (verdict == StartClaim.Verdict.RETRY) return json(Response.Status.SERVICE_UNAVAILABLE, body);
		log("Granted the start of job " + jobId + " to " + worker);
		return json(Response.Status.OK, body);
	}

	/**
	 * Withdraws a job that has not started; see the class documentation.
	 *
	 * @param jobId       the job
	 * @param reason      why, recorded on the job
	 * @param requestedBy who asked, recorded on the job
	 * @param now         when the withdrawal is made
	 * @return {@code 200} when withdrawn, {@code 409} when the job is not pending,
	 *         {@code 503} without a store
	 */
	Response withdraw(String jobId, String reason, String requestedBy, Instant now) {
		ObjectNode body = JsonFieldExtractor.MAPPER.createObjectNode();
		body.put("jobId", jobId);
		JobStatsStore jobs = store.get();
		if (jobs == null) {
			body.put("ok", false);
			body.put("error", "no job store is attached");
			return json(Response.Status.SERVICE_UNAVAILABLE, body);
		}

		PendingJob pending = jobs.getPendingJobs(null).stream()
				.filter(job -> jobId.equals(job.jobId())).findFirst().orElse(null);
		String why = "Withdrawn before it started by " + (requestedBy == null ? "an unnamed requester" : requestedBy)
				+ (reason == null || reason.isBlank() ? "" : ": " + reason);
		JobCompletionEvent event = JobCompletionEvent.cancelled(jobId,
				pending == null ? null : pending.description(), why);
		if (pending == null || !jobs.withdrawIfPending(jobId, event.getTimestamp(), why)) {
			JobCompletionEvent current = jobs.getJob(jobId);
			body.put("ok", false);
			body.put("status", current == null ? "UNKNOWN" : current.getStatus().name());
			body.put("error", "only a job that has not started can be withdrawn");
			return json(Response.Status.CONFLICT, body);
		}

		Server controller = server.get();
		if (controller != null && controller.getNodeGroup() != null) {
			controller.getNodeGroup().withdraw(jobId);
		}
		warn("Withdrew job " + jobId + " (workstreamId=" + pending.workstreamId() + "): " + why);
		terminal.accept(pending.workstreamId(), event);
		body.put("ok", true);
		body.put("status", JobCompletionEvent.Status.CANCELLED.name());
		body.put("workstreamId", pending.workstreamId());
		return json(Response.Status.OK, body);
	}

	/**
	 * Offers a pending job to the workers again by handing its persisted factory
	 * to the controller's group once more. Nothing is offered while the
	 * controller's own group still holds the job, so the job is never queued on
	 * the controller twice; a worker that still holds the earlier offer cannot
	 * also run it, because the start claim admits only one worker.
	 *
	 * @param jobId the job
	 * @return whether the job was offered again
	 */
	boolean reoffer(String jobId) {
		Server controller = server.get();
		NodeGroup group = controller == null ? null : controller.getNodeGroup();
		PendingJobRecovery factories = recovery.get();
		DelayedJobQueue queue = dispatch.get();
		if (group == null || factories == null || queue == null || group.holdsJob(jobId)) return false;
		JobFactory factory = factories.factory(jobId);
		if (factory == null) return false;
		log("Offering job " + jobId + " to the workers again");
		queue.submit(factory, 0);
		return true;
	}

	/**
	 * Re-dispatches every job the job store still reports as {@code SUBMITTED}
	 * for which a serialized factory was persisted, so work the controller
	 * accepted but had not yet started survives a restart.
	 *
	 * <p>Called once at controller startup, after the endpoint and its dispatch
	 * queue are wired. Each recovered factory is handed to the same dispatch
	 * path a fresh submission uses. Only jobs still {@code SUBMITTED} are
	 * re-run, a job this process already dispatched is skipped (see
	 * {@link PendingJobRecovery#recover}), and the existing job record is reused
	 * rather than duplicated. A job a worker accepted before the restart and
	 * still holds may therefore be offered twice; the start claim admits only
	 * one of the two. A no-op when no recovery store, dispatch queue or job
	 * store is configured.</p>
	 *
	 * @return the number of jobs re-dispatched
	 */
	int recover() {
		PendingJobRecovery factories = recovery.get();
		DelayedJobQueue queue = dispatch.get();
		JobStatsStore jobs = store.get();
		if (factories == null || queue == null || jobs == null) return 0;

		Set<String> pendingIds = new HashSet<>();
		for (PendingJob job : jobs.getPendingJobs(null)) {
			pendingIds.add(job.jobId());
		}
		int recovered = factories.recover(pendingIds, factory -> queue.submit(factory, 0));
		if (recovered > 0) {
			log("Re-dispatched " + recovered + " pending job(s) after restart");
		}
		return recovered;
	}

	/**
	 * Builds the dispatch view; see the class documentation.
	 *
	 * @param now the reference instant for ages
	 * @return the view
	 */
	ObjectNode view(Instant now) {
		ObjectNode json = JsonFieldExtractor.MAPPER.createObjectNode();
		json.put("ok", true);
		json.put("at", now.toString());
		ArrayNode workers = json.putArray("workers");
		ArrayNode queued = json.putArray("controllerQueue");
		Server controller = server.get();
		NodeGroup group = controller == null ? null : controller.getNodeGroup();
		if (group != null) {
			for (NodeProxy peer : group.getServers()) {
				if (peer == null) continue;
				ObjectNode worker = peer.toJson();
				Integer free = group.getHandOffs().freeSlotsOf(peer);
				if (free != null) worker.put("freeSlotsAfterHandOffs", Math.max(0, free));
				worker.put("handOffsAwaitingReport", group.getHandOffs().countAwaitingReport(peer));
				workers.add(worker);
			}
			Set<String> held = new LinkedHashSet<>();
			group.appendHeldTaskIds(held);
			held.forEach(queued::add);
		}

		ArrayNode pending = json.putArray("pending");
		JobStatsStore jobs = store.get();
		List<PendingJob> waiting = jobs == null ? List.of() : jobs.getPendingJobs(null);
		for (PendingJob job : waiting) {
			ObjectNode entry = pending.addObject();
			entry.put("jobId", job.jobId());
			entry.put("workstreamId", job.workstreamId());
			if (job.submittedAt() != null) entry.put("submittedAt", job.submittedAt().toString());
			entry.put("ageSeconds", job.age(now).getSeconds());
			if (job.requiredLabels() != null) entry.put("requiredLabels", job.requiredLabels());
			if (deferred != null && deferred.test(job.jobId())) {
				entry.put("place", "DEFERRED");
				entry.put("reason", "it is waiting out its requested submission delay");
				continue;
			}
			JobCustody custody = group == null ? JobCustody.unknown()
					: JobCustody.of(group, job.jobId(), job.requiredLabelMap(), now);
			entry.put("place", custody.place().name());
			entry.put("capacity", custody.capacity().name());
			entry.put("reason", custody.describe());
			if (custody.offeredAt() != null) entry.put("offeredAt", custody.offeredAt().toString());
			entry.put("reofferable", custody.isReofferable());
		}
		return json;
	}

	/**
	 * Returns the job id in a route of the form {@code /api/jobs/{jobId}{suffix}}.
	 *
	 * @param uri    the request path
	 * @param suffix the route suffix
	 * @return the job id
	 */
	private static String jobId(String uri, String suffix) {
		return uri.substring(StartClaim.JOBS_PATH.length(), uri.length() - suffix.length());
	}

	/**
	 * Wraps a JSON document in a response.
	 *
	 * @param status the response status
	 * @param body   the document
	 * @return the response
	 */
	private static Response json(Response.Status status, ObjectNode body) {
		return NanoHTTPD.newFixedLengthResponse(status, "application/json", body.toString());
	}
}
