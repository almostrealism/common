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

package io.flowtree.channel;

import io.flowtree.JsonFieldExtractor;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.controller.JobCompletionListener;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Summarises each finished job of a syndicating workstream into that
 * workstream's FlowTree memory channels.
 *
 * <p>Registered on the API endpoint's own notifier registry, the one
 * {@code completeJob} notifies. For a job that ended {@code SUCCESS},
 * {@code FAILED}, {@code DEGRADED} or {@code BLOCKED} on a workstream with
 * syndication channels, in a workspace with syndication enabled, it claims the
 * job in the {@link SyndicationLedger} (so a replayed completion event is not
 * summarised twice), checks the workspace's daily limit, and calls
 * ar-manager's {@code job_syndicate} tool. ar-manager does the summarising and
 * storing; this class only decides whether, and records what happened.</p>
 *
 * <p>Syndication never delays or fails a job. The listener returns at once:
 * the call runs on a single worker thread behind a queue of
 * {@link #QUEUE_CAPACITY}, whose oldest entry is dropped when it is full and
 * recorded in the ledger as {@link SyndicationLedger#DROPPED}, so no claimed
 * job is left without an outcome. Every exception is contained. A failed call
 * is retried once after {@link #RETRY_DELAY}, on the worker that made it and
 * never through the queue; {@link #FAILURE_ALERT_THRESHOLD}
 * consecutive failures in a workspace raise one alert, and so does the first
 * job each day that the daily limit stops.</p>
 *
 * <p>The call carries the controller's own ar-manager token
 * ({@code AR_MANAGER_SYNDICATION_TOKEN}), the only token holding the
 * {@code syndicate} scope: a job's temporary token cannot make it.</p>
 *
 * @author Michael Murray
 * @see SyndicationLedger
 */
public class SyndicationListener implements JobCompletionListener, ConsoleFeatures, AutoCloseable {

    /** Version of the fixed syndication question; must match ar-manager's. */
    public static final String PROMPT_VERSION = "1";

    /** Most queued calls; the oldest is dropped beyond this. */
    public static final int QUEUE_CAPACITY = 100;

    /** Ledger reason of a job dropped because the queue was full. */
    public static final String DROPPED_QUEUE_FULL = "syndication queue full";

    /** Ledger reason of a job dropped because the listener was closed. */
    public static final String DROPPED_CLOSED = "syndication listener closed";

    /** Delay before the single retry of a failed call. */
    public static final Duration RETRY_DELAY = Duration.ofSeconds(60);

    /** Consecutive failures in one workspace that raise an alert. */
    public static final int FAILURE_ALERT_THRESHOLD = 3;

    /** Statuses that are summarised; CANCELLED and the non-terminal ones are not. */
    private static final Set<JobCompletionEvent.Status> SYNDICATED = EnumSet.of(
            JobCompletionEvent.Status.SUCCESS, JobCompletionEvent.Status.FAILED,
            JobCompletionEvent.Status.DEGRADED, JobCompletionEvent.Status.BLOCKED);

    /** The {@code outcome} field of a {@code job_syndicate} result, quoted or escaped. */
    private static final Pattern OUTCOME = Pattern.compile("outcome\\\\?\"\\s*:\\s*\\\\?\"([a-z-]+)");

    /** The {@code cost_usd} field of a {@code job_syndicate} result, quoted or escaped. */
    private static final Pattern COST = Pattern.compile(
            "cost_usd\\\\?\"\\s*:\\s*(null|[0-9]+(?:\\.[0-9]+)?(?:[eE][-+]?[0-9]+)?)");

    /** Deadline of one ar-manager call; a synthesis takes a while. */
    private static final Duration CALL_TIMEOUT = Duration.ofMinutes(5);

    /** Longest wait in {@link #close()} for an interrupted call to record its outcome. */
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

    /**
     * Where a workstream syndicates to, and under which workspace policy.
     *
     * @param workspaceId the workstream's workspace
     * @param channels    the syndication channels; empty means none
     * @param enabled     whether the workspace has syndication switched on
     * @param dailyLimit  the workspace's daily limit on summaries
     */
    public record Target(String workspaceId, List<String> channels, boolean enabled, int dailyLimit) {

        /** Returns whether a job of this target is to be summarised at all. */
        public boolean syndicates() {
            return enabled && channels != null && !channels.isEmpty()
                    && workspaceId != null && !workspaceId.isEmpty();
        }
    }

    /**
     * The result of one {@code job_syndicate} call.
     *
     * @param outcome {@code stored}, {@code nothing}, {@code already-stored} or
     *                {@code failed}
     * @param reason  a short reason for a failure, or {@code null}
     * @param costUsd what the call spent on synthesis, in USD: {@code 0.0} when
     *                it made no synthesis, {@code null} when unknown (ar-manager
     *                did not say, or the call failed without an answer)
     */
    public record Result(String outcome, String reason, Double costUsd) {

        /**
         * Creates a result whose cost is unknown.
         *
         * @param outcome the outcome
         * @param reason  a short reason for a failure, or {@code null}
         */
        public Result(String outcome, String reason) {
            this(outcome, reason, null);
        }

        /**
         * Returns the cost of this call and {@code earlier} together, for a
         * retried call: {@code null} when either is unknown, since a sum
         * missing one attempt would understate the spend.
         *
         * @param earlier the result of the earlier attempt
         * @return the combined cost, or {@code null} when unknown
         */
        public Double costWith(Result earlier) {
            if (costUsd == null || earlier.costUsd() == null) return null;
            return costUsd + earlier.costUsd();
        }

        /** Returns whether the call reached ar-manager and got a final answer. */
        public boolean completed() {
            return !"failed".equals(outcome);
        }

        /**
         * Reads the outcome out of a {@code tools/call} response, which may be
         * plain JSON or a server-sent event carrying it.
         *
         * @param body the response body
         * @return the result; {@code failed} when no outcome can be found
         */
        public static Result fromResponse(String body) {
            Matcher matcher = OUTCOME.matcher(body == null ? "" : body);
            if (!matcher.find()) {
                return new Result("failed", "no outcome in the ar-manager response");
            }
            String outcome = matcher.group(1);
            Matcher cost = COST.matcher(body);
            Double costUsd = cost.find() && !"null".equals(cost.group(1))
                    ? Double.valueOf(cost.group(1)) : null;
            return new Result(outcome, "failed".equals(outcome) ? "job_syndicate reported failure" : null,
                    costUsd);
        }
    }

    /**
     * One job waiting on the worker, carrying its id so that a full queue can
     * record the job it drops.
     *
     * @param jobId the job
     * @param work  the syndication of the job
     */
    private record Queued(String jobId, Runnable work) implements Runnable {
        @Override
        public void run() {
            work.run();
        }
    }

    /** Resolves a workstream to its syndication target, or {@code null}. */
    private final Function<String, Target> targets;

    /** Idempotency, daily counts and recorded outcomes. */
    private final SyndicationLedger ledger;

    /** The ar-manager base URL, or {@code null} when not configured. */
    private final String managerUrl;

    /** The controller's syndication token for ar-manager, or {@code null}. */
    private final String token;

    /** Delay before the retry; shortened by tests. */
    private final Duration retryDelay;

    /** The single worker and its bounded queue. */
    private final ThreadPoolExecutor worker;

    /** Consecutive failures per workspace. */
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();

    /** The day on which each workspace was last alerted for its daily limit. */
    private final Map<String, LocalDate> limitAlerted = new ConcurrentHashMap<>();

    /** Lazily created HTTP client. */
    private volatile HttpClient http;

    /**
     * Creates a listener.
     *
     * @param targets    resolves a workstream id to its target, or {@code null}
     *                   when the workstream is unknown
     * @param ledger     the syndication ledger
     * @param managerUrl the ar-manager base URL, or {@code null}
     * @param token      the controller's syndication token, or {@code null}
     * @param retryDelay delay before the retry of a failed call
     */
    public SyndicationListener(Function<String, Target> targets, SyndicationLedger ledger,
                               String managerUrl, String token, Duration retryDelay) {
        this.targets = targets;
        this.ledger = ledger;
        this.managerUrl = managerUrl == null || managerUrl.isEmpty() ? null
                : managerUrl.replaceAll("/+$", "");
        this.token = token == null || token.isEmpty() ? null : token;
        this.retryDelay = retryDelay;
        this.worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
                    Thread thread = new Thread(runnable, "syndication");
                    thread.setDaemon(true);
                    return thread;
                }, (rejected, executor) -> {
                    if (executor.isShutdown()) {
                        recordDropped(DROPPED_CLOSED, rejected);
                        return;
                    }
                    recordDropped(DROPPED_QUEUE_FULL, executor.getQueue().poll());
                    if (!executor.getQueue().offer(rejected)) recordDropped(DROPPED_QUEUE_FULL, rejected);
                });
    }

    /**
     * Records a job that was dropped before it ran, so that its claim does not
     * stay {@link SyndicationLedger#PENDING} for ever.
     *
     * @param reason  why it was dropped: {@link #DROPPED_QUEUE_FULL} or
     *                {@link #DROPPED_CLOSED}
     * @param dropped the dropped queue entry, or {@code null} when none was dropped
     */
    private void recordDropped(String reason, Runnable dropped) {
        if (!(dropped instanceof Queued queued)) return;
        warn("Dropped syndication of job " + queued.jobId() + ": " + reason);
        ledger.record(queued.jobId(), PROMPT_VERSION, SyndicationLedger.DROPPED, reason, null);
    }

    /**
     * Creates a listener configured from the controller's environment:
     * {@code AR_MANAGER_URL} and {@code AR_MANAGER_SYNDICATION_TOKEN}.
     *
     * @param targets resolves a workstream id to its target
     * @param ledger  the syndication ledger
     * @return the listener; it records every job as failed when the
     *         environment does not configure ar-manager
     */
    public static SyndicationListener fromEnvironment(Function<String, Target> targets,
                                                      SyndicationLedger ledger) {
        return new SyndicationListener(targets, ledger, SystemUtils.getProperty("AR_MANAGER_URL"),
                SystemUtils.getProperty("AR_MANAGER_SYNDICATION_TOKEN"), RETRY_DELAY);
    }

    @Override
    public void onJobCompleted(String workstreamId, JobCompletionEvent event) {
        try {
            if (event == null || !SYNDICATED.contains(event.getStatus())) return;
            Target target = targets.apply(workstreamId);
            if (target == null || !target.syndicates()) return;
            String jobId = event.getJobId();
            if (!ledger.claim(jobId, PROMPT_VERSION, target.workspaceId(), workstreamId)) return;
            if (ledger.countToday(target.workspaceId()) > target.dailyLimit()) {
                ledger.record(jobId, PROMPT_VERSION, SyndicationLedger.SKIPPED_LIMIT,
                        "daily limit " + target.dailyLimit(), null);
                log("Syndication skipped for job " + jobId + ": workspace "
                        + target.workspaceId() + " reached its daily limit");
                alertLimitOnce(target);
                return;
            }
            worker.execute(new Queued(jobId, () -> run(workstreamId, jobId, target.workspaceId())));
        } catch (RuntimeException e) {
            warn("Syndication listener failed for workstream " + workstreamId + ": " + e.getMessage());
        }
    }

    /**
     * Runs one job's syndication on the worker: the call, the retry, and the
     * recording of the outcome.
     *
     * @param workstreamId the job's workstream
     * @param jobId        the job
     * @param workspaceId  the job's workspace
     */
    void run(String workstreamId, String jobId, String workspaceId) {
        try {
            Result result = callSafely(workstreamId, jobId);
            Double cost = result.costUsd();
            if (!result.completed()) {
                pause(retryDelay);
                Result first = result;
                result = callSafely(workstreamId, jobId);
                cost = result.costWith(first);
            }
            ledger.record(jobId, PROMPT_VERSION, result.outcome(), result.reason(), cost);
            if (result.completed()) {
                failures.remove(workspaceId);
            } else if (failures.merge(workspaceId, 1, Integer::sum) == FAILURE_ALERT_THRESHOLD) {
                alert("Job syndication failed " + FAILURE_ALERT_THRESHOLD
                        + " times in a row in workspace " + workspaceId + ": " + result.reason());
            }
        } catch (RuntimeException e) {
            warn("Syndication of job " + jobId + " failed: " + e.getMessage());
        }
    }

    /**
     * Makes one call, turning every failure into a {@code failed} result.
     *
     * @param workstreamId the job's workstream
     * @param jobId        the job
     * @return the result
     */
    private Result callSafely(String workstreamId, String jobId) {
        try {
            return syndicate(workstreamId, jobId);
        } catch (IOException | RuntimeException e) {
            return new Result("failed", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result("failed", "interrupted");
        }
    }

    /**
     * Calls ar-manager's {@code job_syndicate} tool with one stateless
     * JSON-RPC {@code tools/call} request.
     *
     * @param workstreamId the job's workstream
     * @param jobId        the job
     * @return the tool's outcome
     * @throws IOException          when the request cannot be made
     * @throws InterruptedException when interrupted while waiting
     */
    protected Result syndicate(String workstreamId, String jobId)
            throws IOException, InterruptedException {
        if (managerUrl == null || token == null) {
            return new Result("failed", "AR_MANAGER_URL or AR_MANAGER_SYNDICATION_TOKEN is not set", 0.0);
        }
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"job_syndicate\",\"arguments\":{\"workstream_id\":\""
                + JsonFieldExtractor.escapeJson(workstreamId) + "\",\"job_id\":\""
                + JsonFieldExtractor.escapeJson(jobId) + "\"}}}";
        HttpRequest request = HttpRequest.newBuilder(URI.create(managerUrl + "/"))
                .timeout(CALL_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = client().send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() / 100 != 2) {
            return new Result("failed", "HTTP " + response.statusCode());
        }
        return Result.fromResponse(response.body());
    }

    /** Raises the daily-limit alert for a workspace at most once a day. */
    private void alertLimitOnce(Target target) {
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        if (!today.equals(limitAlerted.put(target.workspaceId(), today))) {
            alert("Workspace " + target.workspaceId() + " reached its job syndication limit of "
                    + target.dailyLimit() + " for today; later jobs are not summarised");
        }
    }

    /** Sleeps for the retry delay, preserving an interrupt. */
    private static void pause(Duration delay) {
        try {
            Thread.sleep(delay.toMillis());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Returns the HTTP client, creating it on first use. */
    private HttpClient client() {
        if (http == null) {
            http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(10)).build();
        }
        return http;
    }

    /**
     * Stops the worker this listener owns. Jobs still waiting in the queue are
     * recorded as {@link SyndicationLedger#DROPPED}; a call in progress is
     * interrupted and given {@link #CLOSE_TIMEOUT} to record its outcome, so
     * the owner can close the ledger afterwards.
     */
    @Override
    public void close() {
        for (Runnable waiting : worker.shutdownNow()) recordDropped(DROPPED_CLOSED, waiting);
        try {
            if (!worker.awaitTermination(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)) {
                warn("Syndication worker did not stop within " + CLOSE_TIMEOUT);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Waits for queued work to finish, for tests and shutdown.
     *
     * @param timeout the longest wait
     * @return {@code true} when the queue drained in time
     * @throws InterruptedException when interrupted while waiting
     */
    public boolean drain(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (worker.getActiveCount() > 0 || !worker.getQueue().isEmpty()) {
            if (System.nanoTime() > deadline) return false;
            Thread.sleep(10);
        }
        return true;
    }
}
