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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import fi.iki.elonen.NanoHTTPD;
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.github.GitHubProxyHandler.BodyReader.InvalidRequestBodyException;
import io.flowtree.github.GitHubWebhookEvent;
import io.flowtree.github.GitHubWebhookSignature;
import io.flowtree.github.PullRequest;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.slack.NotifierRegistry.BranchResolution;
import io.flowtree.slack.SlackEventDeduplicator;
import io.flowtree.tracker.TrackerService;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.ConsoleFeatures;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

/**
 * Receives GitHub webhook deliveries on {@code POST /api/github/webhook} and
 * announces the ones a workstream cares about in that workstream's Slack
 * channel.
 *
 * <p>Each delivery goes through these steps, in order:</p>
 * <ol>
 *   <li>Without a configured webhook secret every delivery is refused
 *       ({@link Outcome#NOT_CONFIGURED}): an endpoint that cannot verify
 *       deliveries must not act on them.</li>
 *   <li>The {@code X-Hub-Signature-256} header is verified against the raw
 *       body ({@link GitHubWebhookSignature}); an unsigned or badly signed
 *       delivery is refused.</li>
 *   <li>{@code ping}, which GitHub sends when the webhook is created, is
 *       answered and otherwise ignored.</li>
 *   <li>The {@code X-GitHub-Delivery} identifier is claimed. GitHub redelivers
 *       a delivery with the same identifier, both automatically and when an
 *       operator presses "Redeliver", so a second claim is answered as a
 *       {@link Outcome#DUPLICATE} without posting again.</li>
 *   <li>{@link GitHubWebhookEvent#notification()} decides whether the
 *       delivery is announced and renders the message; it is the one place
 *       that maps events to messages.</li>
 *   <li>The pull request's head branch and head repository are resolved to a
 *       workstream. Only a workstream that names that repository matches, so
 *       a fork's pull request from a branch of the same name never reaches an
 *       unrelated workstream. A delivery with no matching workstream is
 *       ignored and logged at debug level only, since a webhook configured on
 *       a repository sees every pull request, most of which no workstream
 *       owns.</li>
 *   <li>A merge also decides a {@link MergeArchiveOffer} for the workstream,
 *       which asks GitHub whether another pull request on its branch is still
 *       open:
 *       the offer to archive it, or why none is made yet, is appended to the
 *       merge announcement and returned in the response body as
 *       {@code archiveOffer}. The handler never archives anything itself.</li>
 * </ol>
 *
 * <p>A delivery that is claimed but then fails (a malformed body, a failed
 * post) releases its claim so a redelivery can succeed.</p>
 *
 * @author Michael Murray
 * @see GitHubWebhookEvent
 */
public final class GitHubWebhookHandler implements ConsoleFeatures {

    /** The path GitHub is configured to deliver to. */
    public static final String PATH = "/api/github/webhook";

    /**
     * How long a delivery identifier is remembered. An operator can redeliver
     * from GitHub's settings page long after the original delivery, so the
     * window is a day rather than the few minutes of an automatic retry.
     */
    public static final long DELIVERY_WINDOW_MILLIS = TimeUnit.HOURS.toMillis(24);

    /**
     * How long, in milliseconds, a merge's archive offer may spend listing the
     * pull requests still open on the workstream's branch. Together with the
     * tracker's own short deadline this keeps the reply inside GitHub's
     * ten-second delivery window; a lookup that has not answered by then
     * leaves the offer deferred.
     */
    static final long PULL_REQUEST_LOOKUP_MILLIS = 4000;

    /** Debug-level logger for deliveries that match no workstream. */
    private static final Logger DEBUG = LoggerFactory.getLogger(GitHubWebhookHandler.class);

    /** Builds the JSON response bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** What became of one delivery, and the HTTP status GitHub is answered with. */
    public enum Outcome {
        /** A message was posted to the matched workstream's channel. */
        POSTED(Response.Status.OK),
        /** Verified, but not announced or owned by no workstream. */
        IGNORED(Response.Status.OK),
        /** The {@code ping} sent when the webhook is created. */
        PONG(Response.Status.OK),
        /** A redelivery of a delivery that was already handled. */
        DUPLICATE(Response.Status.OK),
        /** No {@code X-Hub-Signature-256}, or a signature that does not match. */
        BAD_SIGNATURE(Response.Status.UNAUTHORIZED),
        /** No webhook secret is configured, so no delivery can be verified. */
        NOT_CONFIGURED(Response.Status.SERVICE_UNAVAILABLE),
        /** The body could not be read or is not JSON. */
        MALFORMED(Response.Status.BAD_REQUEST),
        /** Posting the message failed. */
        FAILED(Response.Status.INTERNAL_ERROR);

        /** The HTTP status for this outcome. */
        private final Response.Status status;

        /**
         * Creates an outcome answered with {@code status}.
         *
         * @param status the HTTP status
         */
        Outcome(Response.Status status) {
            this.status = status;
        }

        /**
         * Returns the HTTP status GitHub is answered with.
         *
         * @return the status
         */
        Response.Status status() {
            return status;
        }
    }

    /**
     * What became of one delivery, with the archive offer a merge produced.
     *
     * @param outcome      what became of the delivery
     * @param archiveOffer the offer for the merged workstream, or {@code null}
     *                     when the delivery was not a merge of a workstream's
     *                     pull request
     */
    public record Delivery(Outcome outcome, MergeArchiveOffer archiveOffer) {

        /**
         * Returns the response GitHub receives for this delivery; GitHub keeps
         * it in the webhook's delivery log, where the offer can be read.
         *
         * @return a JSON response carrying the outcome name and any offer
         */
        Response toResponse() {
            ObjectNode json = MAPPER.createObjectNode();
            json.put("ok", outcome.status() == Response.Status.OK);
            json.put("outcome", outcome.name().toLowerCase(Locale.ROOT));
            if (archiveOffer != null) json.set("archiveOffer", archiveOffer.toJson());
            return NanoHTTPD.newFixedLengthResponse(outcome.status(), "application/json",
                    json.toString());
        }
    }

    /** Resolves a delivery to its workstream and posts to that workstream's channel. */
    private final NotifierRegistry notifiers;

    /** Reads the raw body bytes the signature covers. */
    private final RequestBodyReader bodyReader;

    /** Remembers the delivery identifiers already handled. */
    private final SlackEventDeduplicator deliveries;

    /** Verifies deliveries; {@code null} until a secret is configured. */
    private volatile GitHubWebhookSignature signature;

    /** Lists the backlog tasks a merge offer names; {@code null} until configured. */
    private volatile TrackerService tracker;

    /**
     * Lists a branch's pull requests by {@code (owner/repo, branch)};
     * {@code null} until configured, which leaves every offer deferred.
     */
    private volatile BiFunction<String, String, List<PullRequest>> pullRequests;

    /**
     * Runs the pull-request lookups, so one that outlasts
     * {@link #PULL_REQUEST_LOOKUP_MILLIS} can be abandoned without holding the
     * delivery. An abandoned lookup is cancelled by interruption, which ends
     * the GitHub exchange it is waiting on, so its thread is released at once
     * rather than left blocked. Daemon threads, created on demand and released
     * when idle.
     */
    private final ExecutorService lookups = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "merge-offer-pull-requests");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Creates a handler with no secret; it refuses every delivery until
     * {@link #setSecret(String)} is called.
     *
     * @param notifiers  resolves workstreams and posts to their channels
     * @param bodyReader reads the raw request body
     */
    public GitHubWebhookHandler(NotifierRegistry notifiers, RequestBodyReader bodyReader) {
        this(notifiers, bodyReader, new SlackEventDeduplicator(DELIVERY_WINDOW_MILLIS));
    }

    /**
     * Creates a handler with an explicit delivery record, so a test can
     * choose the retention window.
     *
     * @param notifiers  resolves workstreams and posts to their channels
     * @param bodyReader reads the raw request body
     * @param deliveries remembers handled delivery identifiers
     */
    GitHubWebhookHandler(NotifierRegistry notifiers, RequestBodyReader bodyReader,
            SlackEventDeduplicator deliveries) {
        this.notifiers = notifiers;
        this.bodyReader = bodyReader;
        this.deliveries = deliveries;
    }

    /**
     * Sets the secret deliveries are signed with.
     *
     * @param secret the webhook secret configured on GitHub; {@code null} or
     *               blank leaves the endpoint refusing every delivery
     */
    public void setSecret(String secret) {
        this.signature = secret == null || secret.isBlank() ? null : new GitHubWebhookSignature(secret);
    }

    /**
     * Sets the tracker a merge's archive offer lists the workstream's linked
     * backlog tasks from. Without one the offer is still made, naming no tasks.
     *
     * @param tracker the tracker, or {@code null}
     */
    public void setTracker(TrackerService tracker) {
        this.tracker = tracker;
    }

    /**
     * Sets how a merge's archive offer lists the pull requests of the
     * workstream's branch, to learn whether another one is still open. Without
     * one, whether a pull request is open cannot be known, so no offer is made.
     *
     * @param pullRequests lists the pull requests of {@code (owner/repo, branch)},
     *                     as {@link io.flowtree.github.GitHubProxyHandler#listPullRequestsForBranch}
     *                     does, returning {@code null} when GitHub could not be
     *                     asked; or {@code null}
     */
    public void setPullRequests(BiFunction<String, String, List<PullRequest>> pullRequests) {
        this.pullRequests = pullRequests;
    }

    /**
     * Handles one HTTP delivery.
     *
     * @param session the NanoHTTPD session
     * @return the response for the delivery's {@link Outcome}
     */
    public Response handle(IHTTPSession session) {
        byte[] body;
        try {
            body = bodyReader.readBytes(session);
        } catch (IOException | InvalidRequestBodyException e) {
            warn("Unreadable GitHub webhook delivery: " + e.getMessage());
            return new Delivery(Outcome.MALFORMED, null).toResponse();
        }
        return deliver(header(session, GitHubWebhookEvent.EVENT_HEADER),
                header(session, GitHubWebhookEvent.DELIVERY_HEADER),
                header(session, GitHubWebhookSignature.HEADER), body).toResponse();
    }

    /**
     * Verifies, deduplicates, matches and announces one delivery.
     *
     * @param eventType       the {@code X-GitHub-Event} value
     * @param deliveryId      the {@code X-GitHub-Delivery} value
     * @param signatureHeader the {@code X-Hub-Signature-256} value, or {@code null}
     * @param body            the raw body
     * @return what became of the delivery
     */
    public Outcome accept(String eventType, String deliveryId, String signatureHeader, byte[] body) {
        return deliver(eventType, deliveryId, signatureHeader, body).outcome();
    }

    /**
     * Verifies, deduplicates, matches and announces one delivery. A merge of a
     * workstream's pull request also carries a {@link MergeArchiveOffer},
     * whose text is appended to the merge announcement so a single message
     * reports both.
     *
     * @param eventType       the {@code X-GitHub-Event} value
     * @param deliveryId      the {@code X-GitHub-Delivery} value
     * @param signatureHeader the {@code X-Hub-Signature-256} value, or {@code null}
     * @param body            the raw body
     * @return what became of the delivery, with any archive offer
     */
    public Delivery deliver(String eventType, String deliveryId, String signatureHeader, byte[] body) {
        GitHubWebhookSignature verifier = signature;
        if (verifier == null) {
            warn("GitHub webhook delivery refused: no webhook secret is configured");
            return new Delivery(Outcome.NOT_CONFIGURED, null);
        }
        if (!verifier.verifies(body, signatureHeader)) {
            warn("GitHub webhook delivery refused: " + (signatureHeader == null
                    ? "unsigned" : "signature mismatch") + " (deliveryId=" + deliveryId + ")");
            return new Delivery(Outcome.BAD_SIGNATURE, null);
        }
        if (GitHubWebhookEvent.PING.equals(eventType)) return new Delivery(Outcome.PONG, null);
        if (deliveryId == null || deliveryId.isBlank()) {
            warn("GitHub webhook delivery refused: no " + GitHubWebhookEvent.DELIVERY_HEADER);
            return new Delivery(Outcome.MALFORMED, null);
        }
        if (!deliveries.claim(deliveryId)) return new Delivery(Outcome.DUPLICATE, null);

        GitHubWebhookEvent event;
        try {
            event = GitHubWebhookEvent.parse(eventType, body);
        } catch (IOException e) {
            deliveries.release(deliveryId);
            warn("GitHub webhook delivery is not JSON (deliveryId=" + deliveryId + "): " + e.getMessage());
            return new Delivery(Outcome.MALFORMED, null);
        }

        String announcement = event.notification();
        if (announcement == null) return new Delivery(Outcome.IGNORED, null);

        String workstreamId = workstreamIdFor(event);
        if (workstreamId == null) {
            DEBUG.debug("No workstream for {}.{} on branch={} repoUrl={}; ignored",
                    eventType, event.action(), event.headBranch(), event.headRepoUrl());
            return new Delivery(Outcome.IGNORED, null);
        }
        MergeArchiveOffer offer = event.isMerge() ? archiveOfferFor(workstreamId, event.pullRequest()) : null;
        String offerText = offer == null ? null : offer.slackText();
        String message = offerText == null ? announcement : announcement + "\n" + offerText;
        boolean posted;
        try {
            posted = notifiers.postWorkstreamNotice(workstreamId, message);
        } catch (RuntimeException e) {
            deliveries.release(deliveryId);
            warn("Failed to post GitHub " + eventType + "." + event.action()
                    + " to workstreamId=" + workstreamId, e);
            return new Delivery(Outcome.FAILED, offer);
        }
        if (!posted) {
            deliveries.release(deliveryId);
            warn("Slack did not accept GitHub " + eventType + "." + event.action()
                    + " for workstreamId=" + workstreamId);
            return new Delivery(Outcome.FAILED, offer);
        }
        log("Posted GitHub " + eventType + "." + event.action() + " to workstreamId=" + workstreamId
                + (offer == null ? "" : " archiveOffer=" + offer.disposition()));
        return new Delivery(Outcome.POSTED, offer);
    }

    /**
     * Decides the archive offer for a workstream whose pull request merged.
     * This runs inside the delivery, before GitHub is answered; the pull-request
     * lookup it may make is bounded by {@link #PULL_REQUEST_LOOKUP_MILLIS} and
     * the tracker lookup by {@link TrackerService#openBacklogTasks}'s own short
     * timeout, so the reply still reaches GitHub within its ten-second delivery
     * window. The offer is
     * an addition to the announcement, so a failure while deciding it (a job
     * store query that throws, for example) is logged and the merge is still
     * announced, without an offer, rather than losing the delivery.
     *
     * @param workstreamId the matched workstream
     * @param merged       the pull request that merged, which the branch's
     *                     listing may still show open for a moment and which is
     *                     therefore never one of the others that defer the offer
     * @return the offer, or {@code null} when the workstream is no longer known
     *         or the offer could not be decided
     */
    private MergeArchiveOffer archiveOfferFor(String workstreamId, PullRequest merged) {
        Workstream workstream = notifiers.workstreamFor(workstreamId);
        if (workstream == null) return null;
        try {
            MergeArchiveOffer offer = MergeArchiveOffer.of(workstream,
                    notifiers.getInFlightJobIds(workstreamId), () -> openPullRequests(workstream, merged), tracker);
            if (offer.backlogError() != null) {
                warn("Could not list linked backlog tasks for workstreamId=" + workstreamId
                        + ": linkedBacklogError=" + offer.backlogError());
            }
            return offer;
        } catch (RuntimeException e) {
            warn("Could not decide the archive offer for workstreamId=" + workstreamId
                    + "; announcing the merge without one", e);
            return null;
        }
    }

    /**
     * Lists the pull requests other than {@code merged} still open on
     * {@code workstream}'s branch, in its own and its dependent repositories,
     * waiting at most {@link #PULL_REQUEST_LOOKUP_MILLIS}. The lister reports a
     * repository GitHub could not be asked about by returning {@code null}, so
     * an exception it throws is a defect rather than a failed lookup: it is
     * rethrown, never read as a deferred offer, and {@link #archiveOfferFor}
     * then announces the merge without an offer, as for any other failure to
     * decide one.
     *
     * @param workstream the merged workstream
     * @param merged     the pull request that merged, or {@code null}
     * @return the open pull requests, or {@code null} when no lookup is
     *         configured, or the lookup could not read a repository or
     *         did not answer in time
     */
    private List<PullRequest> openPullRequests(Workstream workstream, PullRequest merged) {
        BiFunction<String, String, List<PullRequest>> lister = pullRequests;
        String id = workstream.getWorkstreamId();
        if (lister == null) {
            warn("No pull-request lookup is configured; not offering to archive workstreamId=" + id);
            return null;
        }
        Future<List<PullRequest>> lookup = lookups.submit(() -> workstream.openPullRequests(lister));
        try {
            List<PullRequest> open = lookup.get(PULL_REQUEST_LOOKUP_MILLIS, TimeUnit.MILLISECONDS);
            if (open == null) {
                warn("Could not check the open pull requests of workstreamId=" + id);
                return null;
            }
            return open.stream().filter(pr -> !pr.isSamePullRequest(merged)).toList();
        } catch (TimeoutException e) {
            lookup.cancel(true);
            warn("Open pull requests of workstreamId=" + id + " not listed within "
                    + PULL_REQUEST_LOOKUP_MILLIS + " ms");
            return null;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Error error) throw error;
            if (e.getCause() instanceof RuntimeException defect) throw defect;
            throw new IllegalStateException("Pull-request lookup failed for workstreamId=" + id, e.getCause());
        } catch (InterruptedException e) {
            lookup.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Finds the workstream whose branch is the event's head branch and which
     * names the event's head repository.
     *
     * @param event the delivery
     * @return the workstream id, or {@code null} when none matches
     */
    private String workstreamIdFor(GitHubWebhookEvent event) {
        String branch = event.headBranch();
        String repoUrl = event.headRepoUrl();
        if (branch == null || repoUrl == null) return null;
        BranchResolution resolution = notifiers.resolveBranch(branch, repoUrl);
        if (resolution == null) return null;
        if (resolution.error() != null) {
            warn("GitHub webhook delivery not routed: " + resolution.error());
            return null;
        }
        Workstream match = resolution.match();
        return match != null && match.matchesRepo(repoUrl) ? match.getWorkstreamId() : null;
    }

    /**
     * Reads a request header; NanoHTTPD stores header names in lower case.
     *
     * @param session the session
     * @param name    the header name in any case
     * @return the value, or {@code null} when absent
     */
    private static String header(IHTTPSession session, String name) {
        return session.getHeaders().get(name.toLowerCase(Locale.ROOT));
    }
}
