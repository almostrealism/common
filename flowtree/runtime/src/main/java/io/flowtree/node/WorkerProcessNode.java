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

import io.flowtree.job.Job;
import io.flowtree.jobs.CodingAgentJobWorker;
import io.flowtree.jobs.ContainerWorkerResult;
import org.almostrealism.io.JobOutput;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * A {@link Node} that runs each job it dequeues in a separate, isolated worker process
 * rather than in the Server's own process. It overrides the {@link #launch(Job)} seam to
 * encode the job, hand it to a {@link ContainerLauncher}, stream the worker's output, and
 * map the worker's exit status back onto the job's completion; everything else a Node
 * does — queueing, {@link #satisfies(Map) label routing}, relay, peer connections,
 * status — is inherited unchanged.
 *
 * <p>The worker process runs {@link CodingAgentJobWorker}, not a Server: it reads the
 * encoded job from its standard input, runs it, and writes a framed
 * {@link ContainerWorkerResult} line. Where that process runs is the subtype's choice,
 * expressed entirely by the {@link ContainerRequest} it builds in
 * {@link #buildRequest(Job, String, String)} and by the {@link ContainerLauncher} it is
 * constructed with: a {@link DockerNode} starts a fresh container per job, and an
 * {@link AccountNode} starts the worker as another account of the host.</p>
 *
 * <p>Credentials ride the serialized job as they always have. The values a job does not
 * carry are forwarded from the host Server's own environment ({@link #FORWARDED_ENV}): the
 * controller's address, the agent's own credential, the fallback git identity, and the
 * endpoint settings of the alternative runner and the consultant. The agent's JVM options
 * ({@code AGENT_JVM_OPTS}) are forwarded as the worker's {@code MAVEN_OPTS}, so the worker
 * JVM is sized by the same setting as the host Server.</p>
 *
 * <p>Three contracts that a Server normally supplies are met here:</p>
 * <ul>
 *   <li><b>Output transport.</b> The worker writes the job's output as a framed
 *       {@link ContainerWorkerResult} line; this Node parses it and forwards the output
 *       to the job's own {@link Job#getOutputConsumer() output consumer}, delivering it
 *       to the same host sink an in-process run would.</li>
 *   <li><b>Success/failure signal.</b> A non-zero worker exit — the worker failing to
 *       run the job, or the process crashing or being killed — is thrown from
 *       {@code launch}, so the inherited worker loop records the job as failed via
 *       {@code addFailedJob}. A job that merely failed its own task still exits zero and
 *       reports its own status, matching native behaviour.</li>
 *   <li><b>Cancellation.</b> {@link #sendKill(String, int)} additionally kills every
 *       worker running the task, so a cancellation reaches a job that the base kill
 *       (which only drops queued jobs and broadcasts a message) cannot. A worker is
 *       registered before it is started and a cancellation is sticky, so a kill that
 *       arrives while the worker is still starting is re-applied until its output ends.</li>
 * </ul>
 *
 * @author  Michael Murray
 * @see DockerNode
 * @see AccountNode
 * @see ContainerLauncher
 * @see CodingAgentJobWorker
 */
public abstract class WorkerProcessNode extends Node {

	/**
	 * Host environment variables forwarded into every worker: values a job needs that
	 * are not serialized with it. The controller's address resolves the job's workstream
	 * and tool URLs; the agent credential authenticates the coding agent; the git
	 * identity is the fallback the worker configures; and the remaining entries point the
	 * alternative runner and the consultant at their inference endpoints. Each is
	 * forwarded only when set on the host.
	 */
	static final List<String> FORWARDED_ENV = List.of(
			"FLOWTREE_ROOT_HOST", "FLOWTREE_ROOT_PORT",
			"CLAUDE_CODE_OAUTH_TOKEN", "ANTHROPIC_API_KEY",
			"GIT_USER_NAME", "GIT_USER_EMAIL",
			"OPENCODE_PROVIDER_URL", "OPENCODE_API_KEY", "OPENCODE_DEFAULT_MODEL",
			"AR_CONSULTANT_LLAMACPP_URL");

	/**
	 * Host environment variable carrying the JVM options of the agent process. The host
	 * Server is started with them, and the worker that runs a job is started with the
	 * same options, so one setting governs every JVM that runs a job.
	 */
	static final String JVM_OPTS_ENV = "AGENT_JVM_OPTS";

	/**
	 * The worker environment variable the worker launchers read their JVM options from;
	 * {@link #JVM_OPTS_ENV} is forwarded under this name. The host's own value of this
	 * variable is never forwarded, because it configures the host's Maven rather than
	 * the agent.
	 */
	static final String WORKER_JVM_OPTS_ENV = "MAVEN_OPTS";

	/** Prefix for the per-job worker name, which also carries the task id. */
	private static final String WORKER_NAME_PREFIX = "flowtree-job-";

	/**
	 * How long the worker may emit nothing at all — not even a heartbeat — before this
	 * Node kills it. This coarse outer guard only catches a worker wedged below the job
	 * (for example a hung clone before the agent starts); the fine-grained
	 * {@code AgentInactivityMonitor} inside the job governs the agent itself, and the
	 * worker's heartbeat keeps this guard satisfied during a long, quiet tool call.
	 */
	private static final long DEFAULT_OUTER_SILENCE_GUARD_MILLIS = TimeUnit.MINUTES.toMillis(5);

	/** How often the silence guard re-checks for stalled output. */
	private static final long GUARD_POLL_MILLIS = TimeUnit.SECONDS.toMillis(15);

	/** Starts and cancels workers; the seam that lets this Node run without a runtime in tests. */
	private final ContainerLauncher launcher;

	/** The host environment values forwarded into every worker, by variable name. */
	private final Map<String, String> forwardedEnv;

	/** The outer silence-guard window in milliseconds. */
	private final long outerSilenceGuardMillis;

	/**
	 * The workers registered for each task id, so a kill can reach every worker running
	 * the task, including one that is still being started.
	 */
	private final Map<String, Set<RunningWorker>> runningWorkers = new ConcurrentHashMap<>();

	/**
	 * The task ids a kill has been delivered for, so a launch that registers its worker
	 * after {@link #sendKill(String, int)} has already scanned the task is still marked
	 * cancelled rather than slipping through the scan and proceeding. An entry is kept
	 * for the life of the Node because a task id names one logical task for one factory,
	 * so a job dequeued later under a cancelled task id must also be cancelled.
	 */
	private final Set<String> cancelledTasks = ConcurrentHashMap.newKeySet();

	/**
	 * @param parent       the owning group; {@code null} starts no worker thread.
	 * @param id           the node id.
	 * @param maxJobs      maximum queued jobs before shedding to peers.
	 * @param maxPeers     maximum peer connections.
	 * @param launcher     the launcher that starts and cancels this Node's workers.
	 * @param environment  the host environment the forwarded values are read from.
	 */
	protected WorkerProcessNode(NodeGroup parent, int id, int maxJobs, int maxPeers,
			ContainerLauncher launcher, Map<String, String> environment) {
		super(parent, id, maxJobs, maxPeers);
		this.launcher = launcher;
		this.forwardedEnv = forwardedEnv(environment);
		this.outerSilenceGuardMillis = DEFAULT_OUTER_SILENCE_GUARD_MILLIS;
	}

	/**
	 * The {@link ContainerLauncher} this Node was built with. Package-private so a test can
	 * confirm which launcher a production constructor wired in.
	 *
	 * @return  the launcher that starts and cancels this Node's workers.
	 */
	ContainerLauncher launcher() {
		return launcher;
	}

	/**
	 * Returns the host environment values forwarded into every worker, by variable name.
	 *
	 * @return  the forwarded values; never {@code null}.
	 */
	protected Map<String, String> forwardedEnv() {
		return forwardedEnv;
	}

	/**
	 * Builds the request describing the worker for one job. The request must carry the
	 * given name, so a cancellation can reach the worker through
	 * {@link ContainerLauncher#kill(String)}, and the job's wire form as its encoded job.
	 *
	 * @param j           the job to run.
	 * @param workerName  the unique name of this launch's worker.
	 * @param launchId    the per-launch identifier, unique even among jobs sharing a task id.
	 * @return  the request to hand to this Node's launcher.
	 */
	protected abstract ContainerRequest buildRequest(Job j, String workerName, String launchId);

	/**
	 * Runs the dequeued job in a separate worker process instead of in-process. Encodes
	 * the job, starts the worker, streams its output under the outer silence guard,
	 * forwards the job's output to its consumer, and maps a non-zero exit onto the job's
	 * failure path by throwing.
	 *
	 * <p>The job's {@link Job#getCompletableFuture() completion future} is completed
	 * once the worker has finished, in a {@code finally} so it is completed whether the
	 * run succeeded or failed. This matches the native path, where
	 * {@code GitManagedJob.run()} always completes the future when the run ends and
	 * reports success or failure separately: here the separate signal is this method
	 * throwing on a non-zero exit. The worker executes the decoded copy of the job, so
	 * the host-side job's own {@code run()} is never called and this is the only place
	 * its future is completed. The job is registered before the request is built, and
	 * the request is built inside the guard, so a cancellation delivered while the job is
	 * still being encoded is honoured and a failure to encode the job still completes
	 * the future rather than leaving a caller waiting forever.</p>
	 *
	 * <p>A cancellation is terminal, not a failure: a launch the task cancelled returns
	 * normally rather than throwing, so the inherited worker loop does not route it
	 * through {@code addFailedJob}. This matches the native path, where a killed job's
	 * {@code run()} returns rather than throwing, and it is what keeps a cancelled task
	 * from being requeued and re-cancelled forever when failed-job retention is enabled.
	 * That includes a launch, input delivery or output read that fails because the kill
	 * removed the worker: a failure under cancellation is reported, not thrown.</p>
	 *
	 * <p>Once the worker has been started, any failure before its exit status is known —
	 * an output read error, an interrupted wait, an unexpected runtime exception — stops
	 * the worker through {@link ContainerLauncher#kill(String)} before the failure
	 * propagates. Closing the session's output does not end the worker process, so without
	 * this the Node would forget a live job and leave its container or account worker
	 * running. The launcher's own process handle is reaped by the JVM once it exits.</p>
	 *
	 * <p>A failure of the job's own output consumer is not a worker failure either: by
	 * then the worker has finished the job and pushed its work, so retrying it would
	 * repeat completed work. It is logged rather than thrown, as the native path absorbs
	 * it inside the job's own run.</p>
	 *
	 * @param j  the job to run; never {@code null}.
	 * @throws Exception  if the worker fails to run the job to completion.
	 */
	@Override
	protected void launch(Job j) throws Exception {
		String taskId = j.getTaskId();
		String launchId = launchId(taskId);
		String workerName = WORKER_NAME_PREFIX + launchId;

		RunningWorker worker = register(taskId, workerName);
		try {
			if (worker.isCancelled()) {
				displayMessage("Task " + taskId + " was cancelled before worker "
						+ workerName + " started");
				return;
			}

			ContainerRequest request = buildRequest(j, workerName, launchId);

			ContainerSession session = launcher.launch(request);
			ContainerWorkerResult result;
			int exit;
			try {
				if (worker.isCancelled()) launcher.kill(workerName);
				result = consumeOutput(session, worker);
				exit = session.awaitExit();
			} catch (Exception e) {
				launcher.kill(workerName);
				throw e;
			}

			if (result != null) forwardOutput(j, result);

			if (worker.isCancelled()) {
				displayMessage("Worker " + workerName + " for job " + taskId
						+ " was killed because the task was cancelled");
				return;
			}
			if (exit != 0) {
				throw new IOException("Worker " + workerName + " for job " + taskId
						+ " exited with status " + exit);
			}
		} catch (IOException e) {
			if (!worker.isCancelled()) throw e;
			displayMessage("Worker " + workerName + " for job " + taskId
					+ " stopped because the task was cancelled: " + e.getMessage());
		} finally {
			unregister(taskId, worker);
			j.getCompletableFuture().complete(null);
		}
	}

	/**
	 * Additionally kills every worker registered for the task, so a cancellation reaches
	 * a job running outside the Server's process. The base behaviour (dropping queued
	 * jobs and broadcasting the kill) still runs first. Each worker is marked cancelled
	 * before it is killed, so a worker that had not yet started when this kill ran is
	 * killed once it starts. The task is also recorded as cancelled before its workers
	 * are scanned, so a launch that registers concurrently still sees the cancellation.
	 *
	 * @param task   the task id of the jobs to cancel.
	 * @param relay  the number of additional hops to relay the kill signal.
	 */
	@Override
	public void sendKill(String task, int relay) {
		super.sendKill(task, relay);

		cancelledTasks.add(task);

		Set<RunningWorker> workers = runningWorkers.get(task);
		if (workers == null) return;

		for (RunningWorker worker : workers) {
			worker.cancel();
			displayMessage("Killing worker " + worker.name() + " for cancelled task " + task);
			launcher.kill(worker.name());
		}
	}

	/**
	 * Registers a worker for a task before it is started, so a cancellation that arrives
	 * during startup can find it. If a kill has already been delivered for the task, the
	 * new worker is marked cancelled at once, closing the race where it registers after
	 * {@link #sendKill(String, int)} has finished scanning the task.
	 *
	 * @param taskId      the task the worker runs.
	 * @param workerName  the worker's unique name.
	 * @return  the registered worker.
	 */
	private RunningWorker register(String taskId, String workerName) {
		RunningWorker worker = new RunningWorker(workerName);
		runningWorkers.compute(taskId, (key, workers) -> {
			Set<RunningWorker> set = workers == null ? ConcurrentHashMap.newKeySet() : workers;
			set.add(worker);
			return set;
		});
		if (cancelledTasks.contains(taskId)) worker.cancel();
		return worker;
	}

	/**
	 * Removes a finished worker from its task's registrations, dropping the task entry
	 * once no worker runs it.
	 *
	 * @param taskId  the task the worker ran.
	 * @param worker  the finished worker.
	 */
	private void unregister(String taskId, RunningWorker worker) {
		runningWorkers.computeIfPresent(taskId, (key, workers) -> {
			workers.remove(worker);
			return workers.isEmpty() ? null : workers;
		});
	}

	/**
	 * Reads the worker's output line by line until it ends, resetting the outer silence
	 * guard on each line, ignoring heartbeats, and capturing the framed result line. The
	 * output reader is closed once consumed, so the process's output pipe is not held
	 * open across repeated launches.
	 *
	 * @param session  the running worker session.
	 * @param worker   the registration whose cancellation the guard re-applies.
	 * @return  the parsed worker result, or {@code null} if the worker reported none.
	 * @throws IOException  if the guard killed the worker for silence, or the stream
	 *                      could not be read.
	 */
	private ContainerWorkerResult consumeOutput(ContainerSession session,
			RunningWorker worker) throws IOException {
		BufferedReader reader = session.output();
		AtomicLong lastActivity = new AtomicLong(System.currentTimeMillis());
		AtomicBoolean killed = new AtomicBoolean(false);
		Thread guard = startSilenceGuard(session, worker, lastActivity, killed);

		ContainerWorkerResult result = null;
		try {
			String line;
			while ((line = reader.readLine()) != null) {
				lastActivity.set(System.currentTimeMillis());
				if (ContainerWorkerResult.isHeartbeat(line)) continue;

				ContainerWorkerResult parsed = ContainerWorkerResult.parseLine(line);
				if (parsed != null) result = parsed;
			}
		} finally {
			guard.interrupt();
			reader.close();
		}

		if (killed.get()) {
			throw new IOException("Worker " + session.name() + " emitted no output for "
					+ outerSilenceGuardMillis + "ms and was killed");
		}
		return result;
	}

	/**
	 * Starts a daemon thread that kills the worker if it emits nothing — not even a
	 * heartbeat — for longer than the outer silence guard window, and that re-applies a
	 * cancellation on every poll so a kill issued before the worker had started still
	 * takes effect.
	 *
	 * @param session       the worker to watch and, if silent, kill.
	 * @param worker        the registration whose cancellation is re-applied.
	 * @param lastActivity  the timestamp of the last line seen, updated by the reader.
	 * @param killed        set {@code true} when the guard kills the worker.
	 * @return  the started guard thread.
	 */
	private Thread startSilenceGuard(ContainerSession session, RunningWorker worker,
			AtomicLong lastActivity, AtomicBoolean killed) {
		Thread guard = new Thread(() -> {
			while (!Thread.currentThread().isInterrupted()) {
				if (worker.isCancelled()) launcher.kill(session.name());

				if (System.currentTimeMillis() - lastActivity.get() > outerSilenceGuardMillis) {
					killed.set(true);
					launcher.kill(session.name());
					return;
				}
				try {
					Thread.sleep(Math.min(outerSilenceGuardMillis, GUARD_POLL_MILLIS));
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return;
				}
			}
		}, "Worker Silence Guard " + session.name());
		guard.setDaemon(true);
		guard.start();
		return guard;
	}

	/**
	 * Forwards the worker's output to the job's own output consumer as the job output
	 * the worker captured — of the type the job emitted, with every field that type
	 * carries — tagged with the host job's task id, so an out-of-process run records the
	 * same output at the same host sink an in-process run would. A failure inside the
	 * consumer is logged and not propagated, so a host sink failure is never mistaken for
	 * a worker failure and retried.
	 *
	 * @param j       the job the output belongs to.
	 * @param result  the worker's parsed result.
	 */
	private void forwardOutput(Job j, ContainerWorkerResult result) {
		Consumer<JobOutput> consumer = j.getOutputConsumer();
		if (consumer == null) return;

		try {
			JobOutput output = result.jobOutput();
			output.setTaskId(j.getTaskId());
			consumer.accept(output);
		} catch (RuntimeException e) {
			warn("Could not deliver the output of job " + j.getTaskId()
					+ " to its output consumer", e);
		}
	}

	/**
	 * Returns the identifier of one launch: the task id, sanitized to the characters a
	 * container runtime accepts in a name, followed by a random nonce. The nonce makes
	 * the worker name and any per-launch directory unique even when several jobs share
	 * a task id or two task ids sanitize to the same text.
	 *
	 * @param taskId  the job's task id.
	 * @return  the per-launch identifier.
	 */
	static String launchId(String taskId) {
		String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		return sanitize(taskId) + "-" + nonce;
	}

	/**
	 * Replaces every character a container runtime does not accept in a name with a
	 * dash.
	 *
	 * @param value  the raw value, possibly {@code null}.
	 * @return  the sanitized value.
	 */
	private static String sanitize(String value) {
		if (value == null || value.isEmpty()) return "unnamed";
		return value.replaceAll("[^A-Za-z0-9_.-]", "-");
	}

	/**
	 * Selects the {@link #FORWARDED_ENV} values that are set in the host environment, plus
	 * the agent's JVM options ({@link #JVM_OPTS_ENV}) under the name the worker launchers
	 * read them from ({@link #WORKER_JVM_OPTS_ENV}).
	 *
	 * @param environment  the host environment.
	 * @return  the values to forward into every worker, by variable name.
	 */
	private static Map<String, String> forwardedEnv(Map<String, String> environment) {
		Map<String, String> forwarded = new LinkedHashMap<>();
		for (String name : FORWARDED_ENV) {
			String value = environment.get(name);
			if (value != null && !value.isEmpty()) forwarded.put(name, value);
		}
		String jvmOptions = environment.get(JVM_OPTS_ENV);
		if (jvmOptions != null && !jvmOptions.isEmpty()) forwarded.put(WORKER_JVM_OPTS_ENV, jvmOptions);
		return forwarded;
	}

	/**
	 * One worker registered for a task, with a sticky cancellation flag that a kill sets
	 * and the launching thread and silence guard re-check.
	 */
	private static final class RunningWorker {

		/** The worker's unique name. */
		private final String name;

		/** Set once the task is cancelled; never cleared. */
		private final AtomicBoolean cancelled = new AtomicBoolean(false);

		/**
		 * @param name  the worker's unique name.
		 */
		private RunningWorker(String name) {
			this.name = name;
		}

		/**
		 * Returns the worker's unique name.
		 *
		 * @return  the worker name.
		 */
		String name() {
			return name;
		}

		/** Marks the worker's task as cancelled. */
		void cancel() {
			cancelled.set(true);
		}

		/**
		 * Returns whether the worker's task has been cancelled.
		 *
		 * @return  {@code true} once {@link #cancel()} has been called.
		 */
		boolean isCancelled() {
			return cancelled.get();
		}
	}
}
