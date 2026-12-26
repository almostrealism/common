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
import fi.iki.elonen.NanoHTTPD.IHTTPSession;
import fi.iki.elonen.NanoHTTPD.Response;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.channel.ChannelRegistry;
import io.flowtree.channel.ChannelSubscriptions;
import io.flowtree.github.CiTrigger;
import io.flowtree.job.AbstractJobFactory;
import io.flowtree.jobs.PullRequestDetector.BranchPullRequestState;
import io.flowtree.jobs.agent.PhaseConfigBundle;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.stream.Collectors;
import io.flowtree.submission.PhaseConfigResolver;
import io.flowtree.submission.SkippedSubmission;
import io.flowtree.workstream.ListenerCycleChecker;
import io.flowtree.workstream.TrackerRoles;
import io.flowtree.workstream.Workstream;
import io.flowtree.slack.SlackListener;
import io.flowtree.slack.SlackNotifier;
import io.flowtree.slack.WorkstreamChannelName;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.github.GitHubOrgs;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.PullRequest;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Handles workstream registration and update endpoints
 * ({@code POST /api/workstreams} and
 * {@code POST /api/workstreams/{id}/update}) for {@link FlowTreeApiEndpoint}.
 *
 * <p>Both endpoints share the same field surface ({@code defaultBranch},
 * {@code baseBranch}, {@code repoUrl}, {@code planningDocument},
 * {@code planInstructions}, {@code channelName}, {@code requiredLabels},
 * {@code dependentRepos}, {@code settledCiTrigger}, {@code defaultPhaseConfig},
 * {@code phaseConfigs}).
 * Registration additionally derives the target workspace from
 * {@code workspaceId}, the GitHub org of {@code repoUrl}, or the
 * primary notifier in single-workspace mode, then auto-creates a Slack
 * channel on that workspace when the workspace has Slack configured.
 * {@code slackWorkspaceId} is read as a legacy body alias for
 * {@code workspaceId} and is not part of the documented surface.</p>
 *
 * <p>Runner / model / effort configuration is supplied exclusively through
 * the per-phase shape ({@code defaultPhaseConfig} / {@code phaseConfigs}),
 * applied via {@link PhaseConfigResolver#applyToWorkstream}. The legacy
 * top-level {@code model} / {@code effort} / {@code runners} /
 * {@code defaultRunner} fields are no longer accepted: a request carrying
 * any of them is rejected with a 400 by
 * {@link PhaseConfigResolver#rejectLegacyRequestFields(String)}.</p>
 *
 * @author Michael Murray
 * @see FlowTreeApiEndpoint
 */
final class WorkstreamRegistrationHandler implements ConsoleFeatures {

    /** Aggregates the per-workspace notifiers used for routing and lookups. */
    private final NotifierRegistry notifiers;
    /** Maps GitHub org names to the workspace ID that owns them; never {@code null}. */
    private final Map<String, String> orgToWorkspaceId;
    /** Slack listener used to persist YAML edits; may be {@code null} in tests. */
    private final SlackListener listener;
    /** Reads the request body of a NanoHTTPD session. */
    private final GitHubProxyHandler.BodyReader bodyReader;
    /** Builds the 400 response for a rejected request. */
    private final GitHubProxyHandler.ErrorResponder badRequest;
    /**
     * Lists a repository's pull requests for a branch, keyed by
     * {@code (ownerRepo, branch)}. Returns {@code null} when GitHub could not be
     * asked (no token, transport failure) and an empty list when the branch has
     * none. Used to tell whether the owner of a companion branch has an open
     * pull request of its own on the branch; see
     * {@link #ownerPullRequestState(Registration, String)}.
     */
    private final BiFunction<String, String, List<PullRequest>> branchPullRequestLookup;
    /**
     * The FlowTree memory channel registry in which a channel named by a
     * subscription is created when unknown; {@code null} when none is open.
     */
    private final ChannelRegistry channels;
    /**
     * Gates registrations made through the agent-facing token boundary and
     * records every registration; {@code null} only in tests that exercise
     * neither, in which case nothing is gated or recorded.
     */
    private final RegistrationGate gate;

    /**
     * Constructs a new handler bound to the given notifier registry.
     *
     * @param notifiers               the workspace notifier registry
     * @param orgToWorkspaceId        GitHub-org to workspace-ID lookup; never {@code null}
     * @param listener                Slack listener for YAML persistence (may be {@code null})
     * @param bodyReader              reads the request body of a session
     * @param badRequest              builds the 400 response for a rejected request
     * @param branchPullRequestLookup lists a repository's pull requests for a
     *                                branch, keyed by {@code (ownerRepo, branch)};
     *                                {@code null} result means "could not ask"
     */
    WorkstreamRegistrationHandler(NotifierRegistry notifiers,
                                  Map<String, String> orgToWorkspaceId,
                                  SlackListener listener,
                                  GitHubProxyHandler.BodyReader bodyReader,
                                  GitHubProxyHandler.ErrorResponder badRequest,
                                  BiFunction<String, String, List<PullRequest>> branchPullRequestLookup) {
        this(notifiers, orgToWorkspaceId, listener, bodyReader, badRequest, branchPullRequestLookup, null, null);
    }

    /**
     * Constructs a new handler that creates the memory channels workstreams
     * subscribe to in {@code channels}.
     *
     * @param notifiers               the workspace notifier registry
     * @param orgToWorkspaceId        GitHub-org to workspace-ID lookup; never {@code null}
     * @param listener                Slack listener for YAML persistence (may be {@code null})
     * @param bodyReader              reads the request body of a session
     * @param badRequest              builds the 400 response for a rejected request
     * @param branchPullRequestLookup lists a repository's pull requests for a branch
     * @param channels                the memory channel registry, or {@code null}
     */
    WorkstreamRegistrationHandler(NotifierRegistry notifiers,
                                  Map<String, String> orgToWorkspaceId,
                                  SlackListener listener,
                                  GitHubProxyHandler.BodyReader bodyReader,
                                  GitHubProxyHandler.ErrorResponder badRequest,
                                  BiFunction<String, String, List<PullRequest>> branchPullRequestLookup,
                                  ChannelRegistry channels) {
        this(notifiers, orgToWorkspaceId, listener, bodyReader, badRequest, branchPullRequestLookup,
                channels, null);
    }

    /**
     * Constructs a new handler that gates and records registrations with {@code gate}.
     *
     * @param notifiers               the workspace notifier registry
     * @param orgToWorkspaceId        GitHub-org to workspace-ID lookup; never {@code null}
     * @param listener                Slack listener for YAML persistence (may be {@code null})
     * @param bodyReader              reads the request body of a session
     * @param badRequest              builds the 400 response for a rejected request
     * @param branchPullRequestLookup lists a repository's pull requests for a branch
     * @param channels                the memory channel registry, or {@code null}
     * @param gate                    the registration gate, or {@code null} for none
     */
    WorkstreamRegistrationHandler(NotifierRegistry notifiers,
                                  Map<String, String> orgToWorkspaceId,
                                  SlackListener listener,
                                  GitHubProxyHandler.BodyReader bodyReader,
                                  GitHubProxyHandler.ErrorResponder badRequest,
                                  BiFunction<String, String, List<PullRequest>> branchPullRequestLookup,
                                  ChannelRegistry channels,
                                  RegistrationGate gate) {
        this.gate = gate;
        this.channels = channels;
        this.notifiers = notifiers;
        this.orgToWorkspaceId = orgToWorkspaceId;
        this.listener = listener;
        this.bodyReader = bodyReader;
        this.badRequest = badRequest;
        this.branchPullRequestLookup = branchPullRequestLookup;
    }

    /**
     * Handles {@code POST /api/workstreams} to register a new workstream.
     *
     * <p>All fields are optional except {@code defaultBranch}. When
     * {@code channelName} is absent the controller derives one from
     * {@code defaultBranch} with {@link WorkstreamChannelName#fromBranch}:
     * {@code "w-"} plus the branch's last segment, with earlier segments
     * joined in front while the segments taken hold fewer than
     * {@link WorkstreamChannelName#MIN_SEGMENT_CHARACTERS} characters (e.g.
     * {@code "feature/my-xyz"} → {@code "w-my-xyz"}, {@code "feature/foo"} →
     * {@code "w-feature-foo"}), and appends a numeric suffix if the name
     * collides with an existing workstream. Supply {@code channelName} to
     * override.</p>
     *
     * <p>Runner / model / effort defaults are configured through
     * {@code defaultPhaseConfig} / {@code phaseConfigs}; the legacy
     * {@code model} / {@code effort} / {@code runners} / {@code defaultRunner}
     * fields are rejected with a 400, as is a required label that
     * {@link AbstractJobFactory#requireEncodableLabel} refuses.</p>
     *
     * @param session the HTTP session
     * @return JSON with {@code workstreamId}, {@code channelId}, {@code channelName}
     */
    Response handleRegister(IHTTPSession session) {
        String body = bodyReader.read(session);
        if (body == null) {
            return badRequest.respond("Failed to read request body");
        }
        String legacyErr = PhaseConfigResolver.rejectLegacyRequestFields(body);
        if (legacyErr != null) return badRequest.respond(legacyErr);

        String defaultBranch = JsonFieldExtractor.extractString(body, "defaultBranch");
        if (defaultBranch == null || defaultBranch.isEmpty()) {
            return badRequest.respond("Missing required field: defaultBranch");
        }

        Registration registration = register(body, defaultBranch);
        if (registration.failure() != null) return registration.failure();

        Workstream workstream = registration.workstream();
        if (registration.existing()) {
            String dependentFlag = registration.matchedAsDependentRepo()
                    ? ",\"matchedAsDependentRepo\":true" : "";
            return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json",
                    "{\"ok\":true,\"existing\":true" + dependentFlag + ",\"workstreamId\":\""
                    + JsonFieldExtractor.escapeJson(workstream.getWorkstreamId()) + "\"}");
        }

        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true");
        json.append(",\"workstreamId\":\"").append(JsonFieldExtractor.escapeJson(workstream.getWorkstreamId())).append("\"");
        if (registration.channelId() != null) {
            json.append(",\"channelId\":\"").append(JsonFieldExtractor.escapeJson(registration.channelId())).append("\"");
        }
        if (registration.channelName() != null) {
            json.append(",\"channelName\":\"").append(JsonFieldExtractor.escapeJson(registration.channelName())).append("\"");
        }
        PhaseConfigBundle registeredBundle = workstream.getPhaseConfigBundle();
        PhaseConfigResolver.appendBundleJson(json, registeredBundle);
        if (registration.gateAnswer() != null) {
            registration.gateAnswer().fields().forEachRemaining(field -> {
                if (!"ok".equals(field.getKey())) {
                    json.append(",").append(JsonFieldExtractor.MAPPER.valueToTree(field.getKey()))
                        .append(":").append(field.getValue());
                }
            });
        }
        json.append("}");

        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK,
                "application/json", json.toString());
    }

    /**
     * Outcome of {@link #register(String, String)}: the workstream that now
     * exists for the requested branch, or the HTTP failure that stopped it
     * from being created.
     *
     * <p>Failures are carried as a ready-made {@link Response} rather than a
     * message because registration fails in three distinct ways — a 400 for a
     * malformed or unroutable request, and two 500s for a record that did not
     * reach disk or is not readable back afterwards — and every caller should
     * report the same status the registration endpoint would.</p>
     */
    static final class Registration {

        /** The registered or already-registered workstream; {@code null} on failure. */
        private final Workstream workstream;
        /** The Slack channel created for a new workstream, or {@code null}. */
        private final String channelId;
        /** The Slack channel name used for a new workstream, or {@code null}. */
        private final String channelName;
        /** Whether the workstream already existed rather than being created here. */
        private final boolean existing;
        /**
         * Whether the match was made because the workstream lists the
         * requested repository among its {@code dependentRepos} rather than
         * tracking it as its own primary repo. Always implies {@link #existing}.
         */
        private final boolean matchedAsDependentRepo;
        /** Whether the submission named the workstream by its identifier; see {@link #isNamed()}. */
        private final boolean named;
        /** The failure response, or {@code null} when registration succeeded. */
        private final Response failure;
        /** The registration gate's answer fields for a gated creation, or {@code null}. */
        private final ObjectNode gateAnswer;

        /**
         * Creates a registration outcome. Callers should use the static
         * factory methods rather than this constructor.
         *
         * @param workstream             the resolved workstream, or {@code null} on failure
         * @param channelId              the created Slack channel ID, or {@code null}
         * @param channelName            the Slack channel name, or {@code null}
         * @param existing               whether the workstream already existed
         * @param matchedAsDependentRepo whether the match was a dependent-repo match
         * @param failure                the failure response, or {@code null} on success
         */
        private Registration(Workstream workstream, String channelId, String channelName,
                             boolean existing, boolean matchedAsDependentRepo, Response failure) {
            this(workstream, channelId, channelName, existing, matchedAsDependentRepo, false, failure, null);
        }

        /**
         * Creates a registration outcome from all of its parts.
         *
         * @param workstream             the resolved workstream, or {@code null} on failure
         * @param channelId              the created Slack channel ID, or {@code null}
         * @param channelName            the Slack channel name, or {@code null}
         * @param existing               whether the workstream already existed
         * @param matchedAsDependentRepo whether the match was a dependent-repo match
         * @param named                  whether the submission named the workstream by its identifier
         * @param failure                the failure response, or {@code null} on success
         * @param gateAnswer             the gate's answer fields, or {@code null}
         */
        private Registration(Workstream workstream, String channelId, String channelName,
                             boolean existing, boolean matchedAsDependentRepo, boolean named,
                             Response failure, ObjectNode gateAnswer) {
            this.gateAnswer = gateAnswer;
            this.named = named;
            this.workstream = workstream;
            this.channelId = channelId;
            this.channelName = channelName;
            this.existing = existing;
            this.matchedAsDependentRepo = matchedAsDependentRepo;
            this.failure = failure;
        }

        /** Returns the registered workstream, or {@code null} when registration failed. */
        Workstream workstream() { return workstream; }

        /** Returns the Slack channel ID created for a new workstream, or {@code null}. */
        String channelId() { return channelId; }

        /** Returns the Slack channel name used for a new workstream, or {@code null}. */
        String channelName() { return channelName; }

        /** Returns whether the workstream already existed rather than being created. */
        boolean existing() { return existing; }

        /**
         * Returns whether the match was made because the workstream lists the
         * requested repository among its {@code dependentRepos}, rather than
         * tracking it as its primary repo. A dependent-repo match is always
         * also an {@link #existing()} match.
         */
        boolean matchedAsDependentRepo() { return matchedAsDependentRepo; }

        /**
         * Returns whether the submission named this workstream by its
         * identifier, in the body or the request path, rather than being
         * matched to it by branch and repository alone. A submission whose
         * branch matched the workstream its path also names is a named one.
         */
        boolean isNamed() { return named; }

        /**
         * Returns the skip of a submission that resolved here, naming the
         * owning workstream when the match was a dependent-repo match.
         *
         * @param reason why nothing is dispatched
         * @return the skip
         */
        SkippedSubmission skipped(String reason) {
            SkippedSubmission skip = new SkippedSubmission(reason);
            return matchedAsDependentRepo ? skip.with("matchedAsDependentRepo", true)
                    .with("workstreamId", workstream.getWorkstreamId()) : skip;
        }

        /**
         * Returns the response that answers the request in place of a
         * workstream — a failure, or a registration gate's clearance to
         * dispatch — or {@code null} when a workstream was resolved.
         */
        Response failure() { return failure; }

        /** Returns the registration gate's answer fields for a gated creation, or {@code null}. */
        ObjectNode gateAnswer() { return gateAnswer; }

        /**
         * Returns a copy of this outcome carrying the registration gate's answer fields.
         *
         * @param answer the gate's answer fields
         * @return the outcome
         */
        Registration withGateAnswer(ObjectNode answer) {
            return new Registration(workstream, channelId, channelName, existing,
                    matchedAsDependentRepo, named, failure, answer);
        }

        /**
         * Returns a copy of this outcome for a submission that named the workstream.
         *
         * @return the outcome, with {@link #isNamed()} set
         */
        Registration asNamed() {
            return new Registration(workstream, channelId, channelName, existing,
                    matchedAsDependentRepo, true, failure, gateAnswer);
        }

        /**
         * Returns an outcome describing a workstream created by this call.
         *
         * @param workstream  the newly registered workstream
         * @param channelId   the created Slack channel ID, or {@code null}
         * @param channelName the Slack channel name, or {@code null}
         * @return the success outcome
         */
        static Registration created(Workstream workstream, String channelId, String channelName) {
            return new Registration(workstream, channelId, channelName, false, false, null);
        }

        /**
         * Returns an outcome describing a workstream that was already
         * registered for the requested branch and repository.
         *
         * @param workstream the existing workstream
         * @return the success outcome
         */
        static Registration alreadyRegistered(Workstream workstream) {
            return new Registration(workstream, null, null, true, false, null);
        }

        /**
         * Returns an outcome describing a workstream reused because it lists
         * the requested repository among its {@code dependentRepos}. The
         * outcome is marked {@link #existing()} — so every existing-match code
         * path keeps working and nothing new is created — and additionally
         * {@link #matchedAsDependentRepo()}, so a caller can distinguish a
         * genuine pre-existing match from a dependent-of match.
         *
         * @param workstream the owning (dependent-of) workstream
         * @return the success outcome
         */
        static Registration dependentRepoMatch(Workstream workstream) {
            return new Registration(workstream, null, null, true, true, null);
        }

        /**
         * Returns an outcome describing a registration that failed.
         *
         * @param failure the response to return to the caller
         * @return the failure outcome
         */
        static Registration failed(Response failure) {
            return new Registration(null, null, null, false, false, failure);
        }
    }

    /**
     * Resolves the workstream a job submission targets, registering one when
     * the request asks for that and nothing matches.
     *
     * <p>The resolution ladder is: an explicit {@code workstreamId} in the
     * body, then the {@code targetBranch} (disambiguated by {@code repoUrl}
     * when several workstreams share the branch), then the workstream named
     * in the request path. When every rung misses and {@code createIfMissing}
     * is set, the workstream is registered here — so a branch nobody
     * registered in advance still gets its job — and the result reports
     * {@link Registration#existing()} as {@code false}.</p>
     *
     * <p>An ambiguous branch is an error rather than a reason to create:
     * two workstreams already share the branch, and adding a third would
     * make the ambiguity permanent.</p>
     *
     * @param body             the raw submission body JSON
     * @param targetBranch     the branch named by the submission; may be {@code null}
     * @param repoUrl          the repository named by the submission; may be {@code null}
     * @param pathWorkstreamId the workstream from the request path; may be {@code null}
     * @param createIfMissing  whether to register a workstream when none matches
     * @return the resolved, created, or failed {@link Registration}
     */
    Registration resolveOrRegister(String body, String targetBranch, String repoUrl,
                                   String pathWorkstreamId, boolean createIfMissing) {
        String bodyWorkstreamId = JsonFieldExtractor.extractString(body, "workstreamId");
        if (bodyWorkstreamId != null && !bodyWorkstreamId.isEmpty()) {
            Workstream match = workstreamById(bodyWorkstreamId);
            if (match != null) {
                log("Workstream resolved from request body: " + bodyWorkstreamId);
                return named(match, targetBranch, repoUrl);
            }
        }

        if (targetBranch != null && !targetBranch.isEmpty()) {
            NotifierRegistry.BranchResolution res = notifiers.resolveBranch(targetBranch, repoUrl);
            if (res.error() != null) return Registration.failed(badRequest.respond(res.error()));
            if (res.match() != null) {
                log("Workstream resolved by branch=" + targetBranch
                    + (repoUrl != null && !repoUrl.isEmpty() ? "/repo=" + repoUrl : "")
                    + ": " + res.match().getWorkstreamId());
                Registration matched = Registration.alreadyRegistered(res.match());
                return res.match().getWorkstreamId().equals(pathWorkstreamId) ? matched.asNamed() : matched;
            }
        }

        if (pathWorkstreamId != null) {
            Workstream match = workstreamById(pathWorkstreamId);
            if (match != null) return named(match, targetBranch, repoUrl);
        }

        // A branch another workstream carries as a dependent-repository branch
        // is that workstream's, whether or not this call may create one.
        Registration dependent = dependentMatch(targetBranch, repoUrl);
        if (dependent != null) return dependent;

        if (!createIfMissing) {
            String detail = pathWorkstreamId != null
                ? "Unknown workstream: " + pathWorkstreamId
                : "No workstream found for branch: " + targetBranch
                    + ". Register a workstream for this branch, or submit with"
                    + " createWorkstreamIfMissing and a repoUrl to have one created.";
            return Registration.failed(badRequest.respond(detail));
        }

        // A workstream is identified by repository and branch together, so
        // creating one without either would produce a record that cannot be
        // matched again on the next submission — and, without a repository,
        // nothing for the agent to check out.
        if (targetBranch == null || targetBranch.isEmpty()) {
            return Registration.failed(badRequest.respond("createWorkstreamIfMissing requires"
                + " targetBranch — a workstream cannot be created without the branch it tracks."));
        }
        if (repoUrl == null || repoUrl.isEmpty()) {
            return Registration.failed(badRequest.respond("createWorkstreamIfMissing requires"
                + " repoUrl — a workstream is identified by repository and branch together, and"
                + " one created without a repository would have nothing to check out."));
        }

        // A submission forwarded by ar-manager carries its caller's identity, and a
        // workstream registered as a side effect of it would skip the registration
        // gate; such a caller registers through workstream_register instead.
        if (RegistrationGate.isGated(body)) {
            // Same key as RegistrationGate.CALLER_FIELD, written literally because the submit-key
            // parity scanner resolves only constants declared in the file it reads.
            String caller = JsonFieldExtractor.extractString(body, "registrationCaller");
            return Registration.failed(NanoHTTPD.newFixedLengthResponse(Response.Status.CONFLICT,
                "application/json", "{\"ok\":false,\"refusal\":\"registration-required\",\"error\":"
                + "\"No workstream exists for branch " + JsonFieldExtractor.escapeJson(targetBranch)
                + " (requested by " + JsonFieldExtractor.escapeJson(caller)
                + "). A submission made through ar-manager cannot create one: carry the work on the"
                + " existing workstream it belongs to (change that workstream's branch with"
                + " workstream_update_config if needed), or register a workstream with"
                + " workstream_register, which records and checks the justification.\"}"));
        }
        Registration created = register(
                registrationRequest(targetBranch, repoUrl,
                        JsonFieldExtractor.extractString(body, "baseBranch"),
                        JsonFieldExtractor.hasField(body, "settledCiTrigger"),
                        JsonFieldExtractor.extractString(body, "settledCiTrigger")),
                targetBranch);
        if (created.failure() == null) {
            log("Workstream " + (created.existing() ? "resolved" : "created")
                + " on submit for branch=" + targetBranch + "/repo=" + repoUrl
                + ": " + created.workstream().getWorkstreamId());
        }
        return created;
    }

    /**
     * Returns the resolution of a submission that names {@code workstream} by
     * its identifier ({@link Registration#isNamed()}). Naming the owner of a
     * companion branch resolves to it as
     * the same {@link Registration#dependentRepoMatch} the branch alone finds
     * ({@link #dependentMatch}): how the owner was found does not change that
     * the submission is for a repository the owner carries as a dependent.
     *
     * @param workstream the workstream the submission names
     * @param branch     the branch the submission names; {@code null} for the
     *                   workstream's default branch
     * @param repoUrl    the repository the submission names; may be {@code null}
     * @return the resolution
     */
    private Registration named(Workstream workstream, String branch, String repoUrl) {
        String carried = workstream.branchFor(branch);
        boolean dependent = !workstream.matchesRepo(repoUrl)
                && notifiers.findAllCommittingToBranch(carried, repoUrl).contains(workstream);
        return (dependent ? Registration.dependentRepoMatch(workstream)
                : Registration.alreadyRegistered(workstream)).asNamed();
    }

    /**
     * Resolves the workstream a submission targets without registering one:
     * the {@link #resolveOrRegister resolution ladder} with creation off, which
     * includes the workstream that carries the branch as a
     * {@link #dependentMatch dependent repository}. Used where nothing may be
     * created — a submission refused because automated jobs are off — but the
     * branch's owner must still be known.
     *
     * @param body             the raw submission body JSON
     * @param targetBranch     the branch named by the submission; may be {@code null}
     * @param repoUrl          the repository named by the submission; may be {@code null}
     * @param pathWorkstreamId the workstream from the request path; may be {@code null}
     * @return the resolved workstream, a dependent-repo match, or a failure
     */
    Registration resolveExisting(String body, String targetBranch, String repoUrl,
                                 String pathWorkstreamId) {
        return resolveOrRegister(body, targetBranch, repoUrl, pathWorkstreamId, false);
    }

    /**
     * Decides who owns {@code branch} of {@code repoUrl} when no workstream
     * tracks that pair itself but other workstreams carry it as a dependent
     * repository: their primary repository is elsewhere, they list
     * {@code repoUrl} among their {@code dependentRepos}, and their jobs check
     * it out and commit to it on the same branch.
     *
     * <p>Every case that is not one live owner refuses rather than registering
     * a workstream of its own, because a second workstream would put a second
     * agent on a branch the owner's jobs already commit to:</p>
     * <ul>
     *   <li>exactly one live owner: a {@link Registration#dependentRepoMatch};</li>
     *   <li>several live owners: refused as ambiguous, naming them;</li>
     *   <li>only archived owners: refused, naming them — an archived workstream
     *       takes no work, and whoever unarchives it gets the branch back with
     *       nothing else registered beside it;</li>
     *   <li>none: {@code null}, and the caller goes on to its other rungs.</li>
     * </ul>
     *
     * <p>Whether the owner's primary repository has an open pull request on the
     * branch is deliberately not part of this decision: the owner commits to
     * the branch either way (see {@link CompanionDispatch} for how a submission
     * for the branch reaches it).</p>
     *
     * @param branch  the branch to match; may be {@code null}
     * @param repoUrl the repository the branch belongs to; may be {@code null}
     * @return the owner match, a refusal, or {@code null} when nothing else carries the branch
     */
    private Registration dependentMatch(String branch, String repoUrl) {
        if (repoUrl == null || repoUrl.isEmpty() || branch == null || branch.isEmpty()) return null;
        List<Workstream> live = new ArrayList<>();
        List<Workstream> archived = new ArrayList<>();
        for (Workstream candidate : notifiers.findAllCommittingToBranch(branch, repoUrl)) {
            if (candidate.matchesRepo(repoUrl)) continue;
            (candidate.isArchived() ? archived : live).add(candidate);
        }
        if (live.size() == 1) {
            log("Branch " + branch + " of " + repoUrl
                + " is carried as a dependent repo of workstream "
                + live.get(0).getWorkstreamId() + " — reusing it");
            return Registration.dependentRepoMatch(live.get(0));
        }
        if (live.isEmpty() && archived.isEmpty()) return null;
        String ids = (live.isEmpty() ? archived : live).stream()
            .map(Workstream::getWorkstreamId).collect(Collectors.joining(", "));
        String detail = live.isEmpty()
            ? "is carried as a dependent-repository branch only by archived workstream(s) "
                + ids + ". Unarchive the owner to have its jobs work the branch;"
                + " no workstream was registered and no job was dispatched."
            : "is carried as a dependent-repository branch by " + live.size()
                + " live workstreams (" + ids + "), so its owner cannot be determined."
                + " Archive all but one; no workstream was registered and no job was dispatched.";
        log("Refusing branch " + branch + " of " + repoUrl + ": " + detail);
        return Registration.failed(badRequest.respond("Branch " + branch + " of " + repoUrl + " " + detail));
    }

    /**
     * Builds the registration request for a workstream created during a job
     * submission.
     *
     * <p>Only the fields that describe the workstream itself carry over. The
     * submission body is deliberately not forwarded: fields such as
     * {@code requiredLabels} and {@code phaseConfigs} mean "for this job"
     * there and "for every job on this workstream" in a registration, and a
     * one-off job constraint must not silently become a permanent default of
     * the workstream it created. Everything else — the Slack channel name,
     * the planning document, runner configuration — takes the same defaults a
     * bare {@code POST /api/workstreams} would produce, and can be set
     * afterwards through the update endpoint or {@code /flowtree config}.</p>
     *
     * <p>{@code settledCiTrigger} is the exception, because it has no
     * per-job meaning: it names the CI the controller starts when a job on
     * the workstream ends with nothing to commit. Without it, a branch whose
     * first job creates its workstream would never have its merge-gating
     * test run started.</p>
     *
     * <p>The field's <em>presence</em> is preserved, not merely its value: a
     * submission that supplies an explicit empty {@code settledCiTrigger}
     * emits the field with an empty value so {@link #register} reads it as a
     * deliberate clear, exactly as the direct registration endpoint does. An
     * absent field is omitted so the create path's field-absent default
     * applies. Collapsing the two would turn an explicit clear into the
     * default and make the submit path inconsistent with direct registration.</p>
     *
     * @param targetBranch        the branch the workstream tracks
     * @param repoUrl             the repository the workstream tracks
     * @param baseBranch          the base branch, or {@code null} for the default
     * @param hasSettledCiTrigger whether the submission named {@code settledCiTrigger}
     *                            at all; when {@code false} the field is omitted
     * @param settledCiTrigger    the settled-CI trigger spec the submission named,
     *                            or {@code null}
     * @return the registration request JSON
     */
    private static String registrationRequest(String targetBranch, String repoUrl,
                                              String baseBranch, boolean hasSettledCiTrigger,
                                              String settledCiTrigger) {
        StringBuilder json = new StringBuilder();
        json.append("{\"defaultBranch\":\"")
            .append(JsonFieldExtractor.escapeJson(targetBranch)).append("\"");
        json.append(",\"repoUrl\":\"")
            .append(JsonFieldExtractor.escapeJson(repoUrl)).append("\"");
        if (baseBranch != null && !baseBranch.isEmpty()) {
            json.append(",\"baseBranch\":\"")
                .append(JsonFieldExtractor.escapeJson(baseBranch)).append("\"");
        }
        if (hasSettledCiTrigger) {
            json.append(",\"settledCiTrigger\":\"")
                .append(JsonFieldExtractor.escapeJson(settledCiTrigger == null ? "" : settledCiTrigger))
                .append("\"");
        }
        json.append("}");
        return json.toString();
    }

    /**
     * Returns the workstream with the given identifier, or {@code null} when
     * no workspace knows it.
     *
     * @param workstreamId the workstream identifier
     * @return the workstream, or {@code null}
     */
    private Workstream workstreamById(String workstreamId) {
        SlackNotifier notifier = notifiers.notifierFor(workstreamId);
        return notifier != null ? notifier.getWorkstream(workstreamId) : null;
    }

    /**
     * Creates the Slack channel for a workstream that has a channel name but
     * no channel ID, and persists the result.
     *
     * <p>Channel creation at registration time can fail — most often for lack
     * of permission — leaving the workstream with a name and no channel. This
     * retries it, so a workstream registered before the permission was
     * granted starts reporting into Slack without being re-registered.</p>
     *
     * @param workstream the workstream to backfill; may be {@code null}
     */
    void backfillChannel(Workstream workstream) {
        if (workstream == null) return;
        if (workstream.getChannelId() != null && !workstream.getChannelId().isEmpty()) return;
        if (workstream.getChannelName() == null || workstream.getChannelName().isEmpty()) return;

        String workstreamId = workstream.getWorkstreamId();
        String name = workstream.getChannelName();
        if (name.startsWith("#")) {
            name = name.substring(1);
        }
        log("Workstream " + workstreamId
            + " has no channel ID; retrying channel creation for " + name);
        String channelId = notifiers.notifierFor(workstreamId).createChannel(name);
        if (channelId == null) return;

        workstream.setChannelId(channelId);
        log("Channel resolved for workstream " + workstreamId + ": " + channelId);
        // Re-register so channelToWorkstream picks up the new channelId,
        // then persist so the YAML reflects it too.
        if (listener != null) {
            listener.registerWorkstream(workstream);
            listener.persistConfig();
        }
    }

    /**
     * Registers a workstream for {@code defaultBranch}, or returns the one
     * already registered for that branch and repository.
     *
     * <p>This is the shared body of {@code POST /api/workstreams} and of the
     * {@code createWorkstreamIfMissing} path of {@code POST /api/submit}: a
     * job submitted for a branch nobody registered in advance creates the
     * workstream it needs instead of failing. Every optional field is read
     * from {@code body} under the names the registration endpoint uses
     * ({@code baseBranch}, {@code repoUrl}, {@code channelName}, …); the
     * branch is a separate parameter because a submission names it
     * {@code targetBranch}. The submission path supplies a request built by
     * {@link #registrationRequest(String, String, String, boolean, String)} rather than its own
     * body, so job-level fields never become workstream defaults.</p>
     *
     * <p>Deduplication runs in two steps. An exact {@code (branch, repo)}
     * match is returned as an ordinary {@link Registration#alreadyRegistered}
     * outcome. When that misses, and a {@code repoUrl} was supplied, a second
     * lookup checks whether another workstream carries this branch as a
     * <em>dependent repo</em> — its primary repo is a downstream repository
     * that lists {@code repoUrl} among its {@code dependentRepos} and shares
     * this branch. One live such workstream is reused via
     * {@link Registration#dependentRepoMatch}; several, or only archived ones,
     * refuse the registration ({@link #dependentMatch}). Nothing is ever
     * registered beside such an owner, whatever the state of its pull
     * requests: its jobs commit to this repository's branch, so a second
     * workstream would put a second agent there. A pull request of
     * {@code repoUrl} that needs work while the owner's primary repository has
     * none open is worked through the owner (see {@link CompanionDispatch}).
     * The exact match always wins, so a workstream that genuinely tracks
     * {@code (branch, repo)} is never returned as a dependent-repo match.</p>
     *
     * <p>A genuinely new branch (neither match above) whose
     * {@code planningDocument} a non-archived workstream on the same repository
     * already owns is refused rather than registered, naming that workstream
     * (see {@link NotifierRegistry#findByRepoAndPlanningDocument}). A workstream
     * is a long-lived collection of work, not a commit or a PR per change, so a
     * second branch aimed at an existing plan — the obvious case being a
     * {@code docs/...} branch that only edits a plan document — belongs on the
     * workstream that already owns it. The check fires only when the request
     * names a planning document, so the {@code createWorkstreamIfMissing} submit
     * path, which forwards none, is unaffected.</p>
     *
     * <p>Registration is idempotent under concurrency as well as in sequence:
     * the lookup and the creation run as one step
     * ({@link NotifierRegistry#registerExclusively}), so of two requests for
     * the same branch and repository that arrive together, one creates the
     * workstream and the other is answered with it as
     * {@link Registration#alreadyRegistered}. Several callers register the
     * same branch at the same moment by design — a pull request's opening
     * starts more than one CI workflow that does — and none of them has to
     * coordinate with the others.</p>
     *
     * <p>A registration that names a {@code repoUrl} but omits
     * {@code settledCiTrigger} entirely is given the
     * {@link CiTrigger#defaultSettled() default} ({@code deployment:test}). A
     * branch workstream whose merge gate is a long-running test run must carry a
     * trigger, or its pull request settles the review loop and then stalls in
     * {@code ci: auto-review} with no test run ever started. The controller is
     * the single chokepoint every registration passes through, so defaulting
     * here closes the gap for any client that omits the field when a workstream
     * is first created. An already-registered workstream — matched by
     * {@code (branch, repo)} or as a dependent repo above — is returned before
     * this point and keeps whatever trigger it already has; repairing one that
     * was registered without a trigger is left to the path that re-applies it on
     * update. The default is gated on a {@code repoUrl} because a workstream
     * with no repository runs no CI. The default fires only on an absent field,
     * matching the presence-signal convention the update endpoint uses for this
     * and the sibling fields: a client that supplies an explicit empty
     * {@code settledCiTrigger} wants none, and the create path honours that
     * clear rather than overriding it with the default.</p>
     *
     * @param body          the raw request body JSON
     * @param defaultBranch the branch the workstream tracks; must be non-empty
     * @return the resulting {@link Registration}
     */
    Registration register(String body, String defaultBranch) {
        return notifiers.registerExclusively(() -> findOrCreate(body, defaultBranch));
    }

    /**
     * The lookup-then-create behind {@link #register(String, String)}, which
     * documents its outcomes. Must run only through that method: nothing here
     * keeps a second caller from creating the same workstream between this
     * call's lookup and its store.
     *
     * <p>A registration from the agent-facing token boundary must pass the
     * {@link RegistrationGate}, which records it, before anything is created.
     * Both reuse outcomes — the exact match and the dependent-repo match —
     * create nothing, so they are answered before the gate and recorded as
     * {@code EXISTING}; no token is issued or spent for them. A confirming
     * call spends its confirmation token at the gate, so every refusal of the request itself — phase configuration, completion-listener
     * cycle, channel-subscription names and limits — runs before the gate, and
     * no Slack channel is created until the gate has let the call through. The
     * planning-document refusal stays after the gate: for a gated call the
     * gate's own duplicate-work check already refuses (and records) a plan
     * another workstream owns, on a normalised path, before any token is
     * spent, so the handler's check is reached by a gated call only when an
     * owner override let it through — and an override is spent by the
     * creation it allows, not by a refusal.</p>
     *
     * @param body          the raw request body JSON
     * @param defaultBranch the branch the workstream tracks; must be non-empty
     * @return the resulting {@link Registration}
     */
    private Registration findOrCreate(String body, String defaultBranch) {
        String baseBranch = JsonFieldExtractor.extractString(body, "baseBranch");
        String repoUrl = JsonFieldExtractor.extractString(body, "repoUrl");
        String planningDocument = JsonFieldExtractor.extractString(body, "planningDocument");
        String planInstructions = JsonFieldExtractor.extractString(body, "planInstructions");
        String channelName = JsonFieldExtractor.extractString(body, "channelName");
        if (channelName == null || channelName.isEmpty()) {
            if (defaultBranch.endsWith("/")) {
                return Registration.failed(badRequest.respond("defaultBranch is malformed: ends with '/'"));
            }
            WorkstreamChannelName derived = WorkstreamChannelName.fromBranch(defaultBranch);
            WorkstreamChannelName unique = derived == null ? null
                : derived.uniqueAmong(notifiers.allWorkstreams().values());
            if (unique == null) {
                return Registration.failed(badRequest.respond(
                    "Could not derive a valid channel name from defaultBranch: " + defaultBranch));
            }
            channelName = unique.toString();
        }
        String explicitWorkspaceId = JsonFieldExtractor.extractString(body, "workspaceId");
        if (explicitWorkspaceId == null || explicitWorkspaceId.isEmpty()) {
            explicitWorkspaceId = JsonFieldExtractor.extractString(body, "slackWorkspaceId"); // legacy alias
        }
        Map<String, String> requiredLabels = JsonFieldExtractor.extractStringObject(body, "requiredLabels");
        List<String> dependentRepos = JsonFieldExtractor.extractStringArray(body, "dependentRepos");
        List<String> completionListeners = extractCompletionListeners(body);
        boolean dispatchCapable = JsonFieldExtractor.extractBoolean(body, "dispatchCapable");
        boolean hasSettledCiTrigger = JsonFieldExtractor.hasField(body, "settledCiTrigger");
        List<String> trackerCapabilities;
        CiTrigger settledCiTrigger;
        try {
            trackerCapabilities = readTrackerCapabilities(body);
            settledCiTrigger = CiTrigger.parse(JsonFieldExtractor.extractString(body, "settledCiTrigger"));
            requiredLabels.forEach(AbstractJobFactory::requireEncodableLabel);
        } catch (IllegalArgumentException e) {
            return Registration.failed(badRequest.respond(e.getMessage()));
        }
        boolean hasMaxWallClockHours = JsonFieldExtractor.hasField(body, "maxWallClockHours");
        int maxWallClockHours = hasMaxWallClockHours
                ? JsonFieldExtractor.extractInt(body, "maxWallClockHours") : 0;
        boolean defaultUseTmux = JsonFieldExtractor.extractBoolean(body, "defaultUseTmux");
        boolean dormantForCompletionListeners = JsonFieldExtractor.extractBoolean(body, "dormantForCompletionListeners");
        // Explicit kind wins over the heuristic. A missing or empty value means
        // "infer from branch name below"; an unknown value is rejected here so
        // the operator learns of the typo at registration time rather than at
        // the next archive scan. See Workstream.setKind for the vocabulary.
        String kind = JsonFieldExtractor.extractString(body, "kind");
        if (kind != null && !kind.isEmpty() && !Workstream.getKnownKinds().contains(kind)) {
            return Registration.failed(badRequest.respond(
                "Unknown workstream kind '" + kind
                + "'. Expected one of: " + Workstream.getKnownKinds() + "."));
        }

        // Resolve the target workspace: an explicit workspaceId wins, then a
        // workspace derived from the repoUrl's GitHub org, then (in legacy
        // single-workspace mode) null / the primary notifier. In
        // multi-workspace mode failing to resolve a workspace is a 400 — the
        // alternative is silently placing the workstream in the wrong one.
        // The org comparison ignores case: GitHub org names are themselves
        // case-insensitive, and the casing in workstreams.yaml routinely
        // differs from the casing CI puts in the submitted repoUrl.
        String targetWorkspaceId = explicitWorkspaceId;
        if ((targetWorkspaceId == null || targetWorkspaceId.isEmpty()) && repoUrl != null) {
            String org = GitHubProxyHandler.extractOrgFromRepoUrl(repoUrl);
            if (org != null) {
                targetWorkspaceId = GitHubOrgs.lookup(orgToWorkspaceId, org);
            }
        }
        if ((targetWorkspaceId == null || targetWorkspaceId.isEmpty())
                && notifiers.isMultiWorkspace()) {
            return Registration.failed(badRequest.respond("Could not determine target"
                    + " workspace. Supply workspaceId in the request body, or a repoUrl"
                    + " whose GitHub org matches a workspace in the controller config."));
        }
        if (targetWorkspaceId != null && !targetWorkspaceId.isEmpty()
                && notifiers.isMultiWorkspace()
                && !notifiers.notifiersByWorkspace().containsKey(targetWorkspaceId)) {
            return Registration.failed(badRequest.respond("Unknown workspace: " + targetWorkspaceId));
        }

        SlackNotifier targetNotifier = notifiers.notifierForWorkspace(targetWorkspaceId);

        // Check for an existing workstream with the same branch and repo
        // across every workspace so callers don't race-create duplicates if
        // the workspace derivation ever differs between calls.
        Workstream existing = notifiers.findByBranchAndRepo(defaultBranch, repoUrl);
        boolean gated = gate != null && RegistrationGate.isGated(body);
        if (existing != null) {
            log("Workstream already exists for branch " + defaultBranch
                + ": " + existing.getWorkstreamId() + " — returning existing");
            if (gated) gate.recordExisting(RegistrationGate.Request.from(body, defaultBranch, targetWorkspaceId), existing);
            return Registration.alreadyRegistered(existing);
        }

        // Reuse the workstream that carries this branch as a dependent repo, or
        // refuse (see method javadoc). Like the exact match a reuse creates
        // nothing, so it is answered before the gate and recorded as EXISTING.
        Registration dependent = dependentMatch(defaultBranch, repoUrl);
        if (dependent != null) {
            if (gated && dependent.failure() == null) {
                gate.recordExisting(RegistrationGate.Request.from(body, defaultBranch, targetWorkspaceId),
                        dependent.workstream());
            }
            return dependent;
        }

        // Every request-shape refusal runs before the gate and before any
        // Slack channel exists: a confirming call's token is spent by the
        // gate, so nothing after it may answer 400 for the request itself.
        Workstream workstream = new Workstream(null, channelName);

        workstream.setDefaultBranch(defaultBranch);

        if (baseBranch != null && !baseBranch.isEmpty()) {
            workstream.setBaseBranch(baseBranch);
        }

        if (repoUrl != null && !repoUrl.isEmpty()) {
            workstream.setRepoUrl(repoUrl);
        }

        if (planningDocument != null && !planningDocument.isEmpty()) {
            workstream.setPlanningDocument(planningDocument);
        }

        if (planInstructions != null && !planInstructions.isEmpty()) {
            workstream.setPlanInstructions(planInstructions);
        }

        // Default only an absent trigger so no branch workstream is left unable
        // to start its merge-gating test run, while an explicit empty clears it;
        // see this method's javadoc.
        if (!hasSettledCiTrigger && repoUrl != null && !repoUrl.isEmpty()) {
            settledCiTrigger = CiTrigger.defaultSettled();
        }
        workstream.setSettledCiTrigger(settledCiTrigger);

        if (!requiredLabels.isEmpty()) {
            workstream.setRequiredLabels(requiredLabels);
        }

        if (dependentRepos != null && !dependentRepos.isEmpty()) {
            workstream.setDependentRepos(dependentRepos);
        }
        String phaseConfigErr = PhaseConfigResolver.applyToWorkstream(workstream, body);
        if (phaseConfigErr != null) return Registration.failed(badRequest.respond(phaseConfigErr));

        workstream.setPushToOrigin(true);

        // Stamp the workspace assignment so listener.registerWorkstream()
        // routes to the correct per-workspace notifier and so subsequent
        // API calls can identify the owning workspace.
        if (targetWorkspaceId != null && !targetWorkspaceId.isEmpty()) {
            workstream.setWorkspaceId(targetWorkspaceId);
        }

        // Cycle-check the proposed listener list against the live graph
        // BEFORE persisting. A self-edge or a 2-node / N-node cycle is
        // rejected with a 400; the error message names the offending
        // path so the operator can correct the registration.
        String cycleErr = checkListenerCycle(workstream, completionListeners);
        if (cycleErr != null) return Registration.failed(badRequest.respond(cycleErr));
        workstream.setCompletionListeners(completionListeners);
        ChannelSubscriptions subscriptions;
        try {
            subscriptions = proposedSubscriptions(workstream, body);
        } catch (IllegalArgumentException e) {
            return Registration.failed(badRequest.respond(e.getMessage()));
        }

        RegistrationGate.Decision decision = null;
        if (gated) {
            decision = gate.evaluate(RegistrationGate.Request.from(body, defaultBranch, targetWorkspaceId));
            if (!decision.proceeds() || decision.dispatchOnly()) return Registration.failed(decision.response());
        }

        // Refuse a workstream whose plan a non-archived one already owns (see
        // findByRepoAndPlanningDocument and this method's javadoc).
        if (planningDocument != null && !planningDocument.isEmpty()) {
            Workstream planOwner =
                notifiers.findByRepoAndPlanningDocument(repoUrl, planningDocument);
            if (planOwner != null) {
                log("Refusing to register branch " + defaultBranch
                    + ": planning document " + planningDocument
                    + " is already owned by workstream " + planOwner.getWorkstreamId());
                return Registration.failed(badRequest.respond(
                    "A non-archived workstream already owns this planning document: "
                    + planOwner.getWorkstreamId() + " (branch "
                    + planOwner.getDefaultBranch() + "). A workstream is a collection"
                    + " of work that fits together and lives for many days while a"
                    + " project completes — not a commit, and not a PR per change."
                    + " Owner input on active work, a doc tweak, or a single change"
                    + " belongs on that existing workstream: send a task to "
                    + planOwner.getWorkstreamId() + " instead. Register a new"
                    + " workstream only for a genuinely new project, with its own"
                    + " planning document."));
            }
        }

        // Auto-create Slack channel if a name is provided — must be created
        // on the target workspace's notifier so the channel lives in the
        // right Slack.
        String channelId = null;
        if (channelName != null && !channelName.isEmpty()) {
            channelId = targetNotifier.createChannel(channelName);
        }
        if (channelId != null) {
            workstream.setChannelId(channelId);
            workstream.setChannelName("#" + channelName);
        }
        String channelErr = createSubscribedChannels(workstream, subscriptions);
        if (channelErr != null) return Registration.failed(badRequest.respond(channelErr));
        // Dispatch capability: the default is false; only opt-in workstreams
        // can register or update child workstreams. The flag is purely a
        // harness-CSV switch on the agent allowlist (see McpConfigBuilder);
        // the controller-side backstop is enforced on the calling workstream
        // when an ar-manager tool that requires dispatch is invoked.
        workstream.setDispatchCapable(dispatchCapable);
        workstream.setTrackerCapabilities(trackerCapabilities);
        // Workstream-level default for tmux-backed agent launches. The
        // default is false; opt in explicitly to make every job on this
        // workstream launch inside a tmux session by default. The per-job
        // use_tmux flag still wins on a per-job basis, so individual jobs
        // can opt in or out of tmux even when the workstream default is on.
        workstream.setUseTmux(defaultUseTmux);
        // Workstream-level wall-clock ceiling. Left null unless the caller
        // supplied one, so an unset workstream inherits the governor default
        // rather than pinning today's default into its persisted config.
        if (hasMaxWallClockHours) {
            workstream.setMaxWallClockHours(Integer.valueOf(maxWallClockHours));
        }
        // Listener-side dormancy flag for the completion-listener
        // cascade. Default false on register; mutable on update so
        // the orchestrator can flip its own state mid-run.
        workstream.setDormantForCompletionListeners(dormantForCompletionListeners);
        // Workstream classification. Explicit kind wins; otherwise infer
        // from the branch name. orchestrator when defaultBranch equals
        // baseBranch (the branch is the trunk); standing when defaultBranch
        // starts with the orchestration/ convention; feature otherwise.
        // The heuristic is intentionally narrow — it only fires when the
        // caller did not pass an explicit kind — so an operator who knows
        // better always wins.
        if (kind != null && !kind.isEmpty()) {
            workstream.setKind(kind);
        } else {
            String base = workstream.getBaseBranch();
            String def = workstream.getDefaultBranch();
            if (base != null && !base.isEmpty() && base.equals(def)) {
                workstream.setKind(Workstream.KIND_ORCHESTRATOR);
            } else if (def != null && def.startsWith("orchestration/")) {
                workstream.setKind(Workstream.KIND_STANDING);
            } else {
                workstream.setKind(Workstream.KIND_FEATURE);
            }
        }

        boolean persisted;
        if (listener != null) {
            persisted = listener.registerAndPersistWorkstream(workstream);
        } else {
            targetNotifier.registerWorkstream(workstream);
            persisted = true;
        }
        // Never confirm a registration whose record did not reach disk.
        if (!persisted) {
            log("Registration persist failed for " + workstream.getWorkstreamId()
                + " (branch=" + defaultBranch + ", channel=" + channelName + ")");
            return Registration.failed(FlowTreeApiEndpoint.persistFailureResponse("Registration"));
        }

        // Read the workstream back through the same view the list and context
        // endpoints use (notifiers.allWorkstreams()) before reporting success.
        // Registration mutates several in-memory maps and persists to YAML; if
        // any step silently failed — or a concurrent reload raced the persist —
        // this catches it so the caller gets an honest failure instead of a
        // green ok:true for a workstream that cannot actually be used.
        if (!notifiers.allWorkstreams().containsKey(workstream.getWorkstreamId())) {
            log("Registration read-back failed for " + workstream.getWorkstreamId()
                + " (branch=" + defaultBranch + ", channel=" + channelName + ")"
                + " — workstream not resolvable after register");
            return Registration.failed(NanoHTTPD.newFixedLengthResponse(
                Response.Status.INTERNAL_ERROR, "application/json",
                "{\"ok\":false,\"error\":\"Workstream registered but not resolvable after"
                + " persistence; registration is not durable. Retry.\"}"));
        }

        log("Registered workstream via API: " + workstream.getWorkstreamId()
            + " (branch=" + defaultBranch + ", channel=" + channelName + ")");

        if (gate != null) {
            gate.recordCreated(body, workstream, decision).ifPresent(reason ->
                log("Registration ledger write failed for " + workstream.getWorkstreamId()
                    + "; the workstream is registered but its creation is not in the ledger: " + reason));
        }
        Registration created = Registration.created(workstream, channelId, channelName);
        return decision == null ? created : created.withGateAnswer(decision.body());
    }

    /**
     * Returns the state of the owner's pull request that covers a submission
     * resolved as a companion: when {@code resolution} is a
     * {@link Registration#matchedAsDependentRepo() dependent-repository match},
     * the state of the pull request the owning workstream's primary repository
     * has on {@code branch}. While it is open, its review loop covers the
     * companion pull request in the dependent repository too. Any other
     * resolution is the workstream's own repository, which no other pull request
     * covers, and answers {@link BranchPullRequestState#NONE} without a lookup.
     *
     * <p>This is the one place the companion-covered condition is decided; both
     * {@link CompanionDispatch} and {@link SettledCiHandler#automatedRejection}
     * ask it. An owner whose primary repository is not on GitHub has no pull
     * request whose review loop could cover the companion, and answers
     * {@link BranchPullRequestState#NONE}. A lookup that could not reach GitHub
     * answers {@link BranchPullRequestState#UNKNOWN}, which neither caller takes
     * for an open pull request: the former fails the submission, so it can be
     * sent again, and the latter starts the companion's own run.</p>
     *
     * @param resolution the successful resolution of the submission's workstream
     * @param branch     the shared branch
     * @return the state of the owner's primary pull request on the branch
     */
    BranchPullRequestState ownerPullRequestState(Registration resolution, String branch) {
        if (!resolution.matchedAsDependentRepo()) return BranchPullRequestState.NONE;
        String ownerRepo = resolution.workstream().getGitHubSlug();
        if (ownerRepo == null) return BranchPullRequestState.NONE;
        return BranchPullRequestState.of(branchPullRequestLookup.apply(ownerRepo, branch));
    }

    /**
     * Handles {@code POST /api/workstreams/{id}/update} to update an existing workstream.
     *
     * <p>Supports updating any combination of: {@code channelId}, {@code channelName},
     * {@code defaultBranch}, {@code baseBranch}, {@code repoUrl},
     * {@code planningDocument}, {@code planInstructions}, {@code requiredLabels},
     * {@code dependentRepos}, {@code settledCiTrigger} (an empty string clears it),
     * {@code defaultPhaseConfig}, {@code phaseConfigs}. A required label that
     * {@link AbstractJobFactory#requireEncodableLabel} refuses is a 400, and
     * nothing is changed.</p>
     *
     * <p>Runner / model / effort defaults are configured through
     * {@code defaultPhaseConfig} / {@code phaseConfigs}; the legacy
     * {@code model} / {@code effort} / {@code runners} / {@code defaultRunner}
     * fields are rejected with a 400.</p>
     *
     * @param session      the HTTP session
     * @param workstreamId the workstream identifier from the URL path
     * @return JSON response confirming the update
     */
    Response handleUpdate(IHTTPSession session, String workstreamId) {
        String body = bodyReader.read(session);
        if (body == null) {
            return badRequest.respond("Failed to read request body");
        }
        String legacyErr = PhaseConfigResolver.rejectLegacyRequestFields(body);
        if (legacyErr != null) return badRequest.respond(legacyErr);

        SlackNotifier ownerNotifier = notifiers.notifierFor(workstreamId);
        Workstream workstream = ownerNotifier != null
                ? ownerNotifier.getWorkstream(workstreamId) : null;
        if (workstream == null) {
            return badRequest.respond("Unknown workstream: " + workstreamId);
        }

        String channelId = JsonFieldExtractor.extractString(body, "channelId");
        String channelName = JsonFieldExtractor.extractString(body, "channelName");
        String defaultBranch = JsonFieldExtractor.extractString(body, "defaultBranch");
        String baseBranch = JsonFieldExtractor.extractString(body, "baseBranch");
        String repoUrl = JsonFieldExtractor.extractString(body, "repoUrl");
        String planningDocument = JsonFieldExtractor.extractString(body, "planningDocument");
        String planInstructions = JsonFieldExtractor.extractString(body, "planInstructions");
        Map<String, String> requiredLabels = JsonFieldExtractor.extractStringObject(body, "requiredLabels");
        List<String> dependentRepos = JsonFieldExtractor.extractStringArray(body, "dependentRepos");
        boolean hasCompletionListeners = JsonFieldExtractor.hasField(body, "completionListeners");
        List<String> completionListeners = hasCompletionListeners
                ? extractCompletionListeners(body) : null;

        // Validated before any setter below mutates the live workstream, so an
        // unknown role rejects the whole update rather than leaving another
        // field's change applied to a workstream whose update was refused.
        boolean hasTrackerCapabilities = JsonFieldExtractor.hasField(body, "trackerCapabilities");
        boolean hasSettledCiTrigger = JsonFieldExtractor.hasField(body, "settledCiTrigger");
        List<String> trackerCapabilities;
        CiTrigger settledCiTrigger;
        try {
            trackerCapabilities = readTrackerCapabilities(body);
            settledCiTrigger = CiTrigger.parse(JsonFieldExtractor.extractString(body, "settledCiTrigger"));
            requiredLabels.forEach(AbstractJobFactory::requireEncodableLabel);
        } catch (IllegalArgumentException e) {
            return badRequest.respond(e.getMessage());
        }

        if (channelId != null && !channelId.isEmpty()) {
            workstream.setChannelId(channelId);
        }
        if (channelName != null && !channelName.isEmpty()) {
            workstream.setChannelName(channelName);
        }
        if (defaultBranch != null && !defaultBranch.isEmpty()) {
            workstream.setDefaultBranch(defaultBranch);
        }
        if (baseBranch != null && !baseBranch.isEmpty()) {
            workstream.setBaseBranch(baseBranch);
        }
        if (repoUrl != null && !repoUrl.isEmpty()) {
            workstream.setRepoUrl(repoUrl);
        }
        if (planningDocument != null && !planningDocument.isEmpty()) {
            workstream.setPlanningDocument(planningDocument);
        }
        if (planInstructions != null && !planInstructions.isEmpty()) {
            workstream.setPlanInstructions(planInstructions);
        }
        String phaseConfigErr = PhaseConfigResolver.applyToWorkstream(workstream, body);
        if (phaseConfigErr != null) return badRequest.respond(phaseConfigErr);
        if (!requiredLabels.isEmpty()) {
            workstream.setRequiredLabels(requiredLabels);
        }
        if (dependentRepos != null && !dependentRepos.isEmpty()) {
            workstream.setDependentRepos(dependentRepos);
        }
        if (hasCompletionListeners) {
            // Cycle-check the proposed listener list against the live
            // graph BEFORE persisting. The check accepts the new state
            // of {@code workstream} (including the proposed listener list
            // when present) so the update is validated against the
            // post-update graph, not the pre-update one.
            String cycleErr = checkListenerCycle(workstream, completionListeners);
            if (cycleErr != null) return badRequest.respond(cycleErr);
            workstream.setCompletionListeners(completionListeners);
        }
        String channelErr = applyChannelSubscriptions(workstream, body);
        if (channelErr != null) return badRequest.respond(channelErr);
        // Dispatch capability: only mutated when the field is present in
        // the body (presence signal mirrors the completion_listeners
        // pattern). Omitting the field leaves the workstream's existing
        // value untouched so an unrelated update does not silently
        // revoke dispatch. A boolean false in the body explicitly
        // clears the flag.
        if (JsonFieldExtractor.hasField(body, "dispatchCapable")) {
            workstream.setDispatchCapable(
                    JsonFieldExtractor.extractBoolean(body, "dispatchCapable"));
        }
        // Tracker roles: same presence signal. The list replaces the current
        // one, so an empty list revokes every role. Validated above before any
        // setter ran.
        if (hasTrackerCapabilities) {
            workstream.setTrackerCapabilities(trackerCapabilities);
        }
        // Settled CI trigger: same presence signal; an empty string clears it.
        // Validated above before any setter ran.
        if (hasSettledCiTrigger) {
            workstream.setSettledCiTrigger(settledCiTrigger);
        }
        // Workstream-level tmux default: same presence-signal pattern as
        // dispatch_capable so an unrelated update does not silently flip
        // the workstream's tmux opt-in. Omitting the field leaves the
        // workstream's existing useTmux value untouched; a boolean false
        // in the body explicitly clears the opt-in.
        if (JsonFieldExtractor.hasField(body, "defaultUseTmux")) {
            workstream.setUseTmux(
                    JsonFieldExtractor.extractBoolean(body, "defaultUseTmux"));
        }
        // Workstream-level wall-clock ceiling: same presence-signal pattern.
        // A negative value clears the override so the workstream returns to
        // inheriting the default; zero is retained as "no ceiling", which is
        // a different thing and must stay expressible.
        if (JsonFieldExtractor.hasField(body, "maxWallClockHours")) {
            int hours = JsonFieldExtractor.extractInt(body, "maxWallClockHours");
            workstream.setMaxWallClockHours(hours < 0 ? null : Integer.valueOf(hours));
        }
        // Listener-side dormancy flag for the completion-listener
        // cascade. Same presence-signal pattern as useTmux above:
        // omitting the field leaves the existing value untouched; a
        // boolean in the body explicitly sets it. See
        // Workstream#dormantForCompletionListeners for the semantics.
        if (JsonFieldExtractor.hasField(body, "dormantForCompletionListeners")) {
            workstream.setDormantForCompletionListeners(
                    JsonFieldExtractor.extractBoolean(body, "dormantForCompletionListeners"));
        }
        // kind: presence signal. An explicit value (one of
        // "feature"/"orchestrator"/"standing") sets it; an unknown value
        // is rejected so a typo does not silently change the lifecycle
        // verdict. Omitting the field leaves the workstream's existing
        // classification untouched so an unrelated update does not
        // downgrade a standing row back to feature.
        if (JsonFieldExtractor.hasField(body, "kind")) {
            String updateKind = JsonFieldExtractor.extractString(body, "kind");
            if (updateKind != null && !updateKind.isEmpty()) {
                if (!Workstream.getKnownKinds().contains(updateKind)) {
                    return badRequest.respond(
                        "Unknown workstream kind '" + updateKind
                        + "'. Expected one of: " + Workstream.getKnownKinds() + ".");
                }
                workstream.setKind(updateKind);
            }
        }

        if (listener != null && !listener.registerAndPersistWorkstream(workstream)) {
            return FlowTreeApiEndpoint.persistFailureResponse("Update");
        }

        log("Updated workstream via API: " + workstreamId);

        StringBuilder json = new StringBuilder();
        json.append("{\"ok\":true,\"workstreamId\":\"")
                .append(JsonFieldExtractor.escapeJson(workstreamId))
                .append("\"");
        PhaseConfigBundle updatedBundle = workstream.getPhaseConfigBundle();
        PhaseConfigResolver.appendBundleJson(json, updatedBundle);
        json.append("}");

        return NanoHTTPD.newFixedLengthResponse(Response.Status.OK,
                "application/json", json.toString());
    }

    /**
     * Reads and validates the {@code trackerCapabilities} field of a request
     * body. The field grants permissions, so it is parsed strictly: a value
     * that is not an array of strings, or that names an unknown role, is
     * refused rather than coerced into some other grant. A legacy alias
     * ({@code steward}) is accepted here and stored as the role it stands for
     * by {@link Workstream#setTrackerCapabilities(List)}.
     *
     * @param body the request body JSON
     * @return the requested roles, or {@code null} when the field is absent
     *         or explicitly {@code null}
     * @throws IllegalArgumentException with a client-facing message when the
     *         field is malformed or names an unknown role
     */
    private static List<String> readTrackerCapabilities(String body) {
        if (!JsonFieldExtractor.hasField(body, "trackerCapabilities")) return null;
        List<String> capabilities = JsonFieldExtractor.extractStrictStringArray(body, "trackerCapabilities");
        String unknownCapability = TrackerRoles.firstUnknown(capabilities);
        if (unknownCapability != null) {
            throw new IllegalArgumentException("Unknown tracker capability: " + unknownCapability);
        }
        return capabilities;
    }

    /**
     * Applies the {@code subscribedChannels} / {@code syndicationChannels}
     * arrays of a request body, each only when present (an empty array clears
     * it). The names are validated with {@link ChannelSubscriptions}, the
     * per-channel subscriber limit is checked against the live workstreams,
     * and every named channel unknown in the workstream's workspace is created
     * there. Nothing is changed when an error is returned.
     *
     * @param workstream the workstream being registered or updated
     * @param body       the request body
     * @return an error message, or {@code null} when applied
     */
    private String applyChannelSubscriptions(Workstream workstream, String body) {
        ChannelSubscriptions proposed;
        try {
            proposed = proposedSubscriptions(workstream, body);
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
        return createSubscribedChannels(workstream, proposed);
    }

    /**
     * Reads and validates the {@code subscribedChannels} /
     * {@code syndicationChannels} arrays of a request body without changing
     * anything: the names are validated with {@link ChannelSubscriptions} and
     * the per-channel subscriber limit is checked against the live workstreams.
     * A field that is absent keeps the workstream's current value.
     *
     * @param workstream the workstream being registered or updated; its
     *                   workspace must already be set
     * @param body       the request body
     * @return the proposed subscriptions, or {@code null} when the body names
     *         neither field
     * @throws IllegalArgumentException with a client-facing message when a
     *         name is invalid or a channel would exceed its subscriber limit
     */
    private ChannelSubscriptions proposedSubscriptions(Workstream workstream, String body) {
        boolean hasSubscribed = JsonFieldExtractor.hasField(body, "subscribedChannels");
        boolean hasSyndication = JsonFieldExtractor.hasField(body, "syndicationChannels");
        if (!hasSubscribed && !hasSyndication) return null;
        ChannelSubscriptions current = workstream.getChannelSubscriptions();
        ChannelSubscriptions proposed = new ChannelSubscriptions(
                hasSubscribed ? JsonFieldExtractor.extractStringArray(body, "subscribedChannels")
                        : current.subscribed(),
                hasSyndication ? JsonFieldExtractor.extractStringArray(body, "syndicationChannels")
                        : current.syndication());
        String limitErr = proposed.checkSubscriberLimit(workstream.getWorkstreamId(),
                workstream.getWorkspaceId(), notifiers);
        if (limitErr != null) throw new IllegalArgumentException(limitErr);
        return proposed;
    }

    /**
     * Creates every channel of already-validated subscriptions that is unknown
     * in the workstream's workspace, then stores the subscriptions on the
     * workstream. Nothing is changed when an error is returned.
     *
     * @param workstream the workstream being registered or updated
     * @param proposed   the subscriptions from {@link #proposedSubscriptions},
     *                   or {@code null} for none to apply
     * @return an error message, or {@code null} when applied
     */
    private String createSubscribedChannels(Workstream workstream, ChannelSubscriptions proposed) {
        if (proposed == null) return null;
        String workspaceId = workstream.getWorkspaceId();
        if (channels != null && channels.isOpen() && workspaceId != null && !workspaceId.isEmpty()) {
            try {
                proposed.createChannels(channels, workspaceId, workstream.getWorkstreamId());
            } catch (IOException | IllegalStateException e) {
                return "Could not create channel: " + e.getMessage();
            }
        }
        workstream.setChannelSubscriptions(proposed);
        return null;
    }

    /**
     * Extracts the {@code completionListeners} array from a request
     * body. The field is always emitted as a JSON array; the MCP
     * layer translates a comma-separated string into one before
     * posting to the controller, so this method reads the array
     * shape directly. A missing or null field maps to an empty list
     * (the inert default — no fan-out, no error).
     *
     * @param body the request body JSON
     * @return the listener list; never {@code null}
     */
    private static List<String> extractCompletionListeners(String body) {
        if (body == null) return Collections.emptyList();
        List<String> parsed = JsonFieldExtractor.extractStringArray(body, "completionListeners");
        if (parsed == null) return Collections.emptyList();
        // Strip blanks and nulls so a stray "  ,  " entry from a
        // hand-rolled client does not become a phantom listener.
        List<String> cleaned = new ArrayList<>(parsed.size());
        for (String s : parsed) {
            if (s == null) continue;
            String trimmed = s.trim();
            if (trimmed.isEmpty()) continue;
            cleaned.add(trimmed);
        }
        return cleaned;
    }

    /**
     * Runs the {@link ListenerCycleChecker} on the proposed listener
     * list against the live listener graph and translates a non-empty
     * cycle path into a 400-style error string. The check accepts the
     * in-flight workstream's current listener list (which may have
     * been pre-populated for an update) so the validation reflects
     * the post-update graph, not the pre-update one.
     *
     * @param workstream        the workstream being configured
     * @param proposedListeners the proposed listener list (may be
     *                          empty or {@code null})
     * @return the error string to return in a 400 response, or
     *         {@code null} when the configuration is valid
     */
    private String checkListenerCycle(Workstream workstream,
                                      List<String> proposedListeners) {
        if (proposedListeners == null) return null;
        Map<String, Workstream> all = notifiers.allWorkstreams();
        // Build a snapshot that includes the in-flight workstream with
        // its POST-update listener list, so the DFS sees the graph as
        // it will exist after this registration completes.
        Map<String, Workstream> effective = new LinkedHashMap<>(all);
        effective.put(workstream.getWorkstreamId(), workstream);
        List<String> path = ListenerCycleChecker.check(
                workstream.getWorkstreamId(), proposedListeners, effective);
        if (path == null || path.isEmpty()) return null;
        if ("self-listing".equals(path.get(0))) {
            return "self-listing: workstream " + path.get(1)
                    + " cannot list itself as a completion listener";
        }
        StringBuilder sb = new StringBuilder("cycle: ");
        for (int i = 1; i < path.size(); i++) {
            if (i > 1) sb.append(" -> ");
            sb.append(path.get(i));
        }
        // Close the loop visually so the operator sees the cycle as
        // an actual cycle, not just a chain.
        if (path.size() > 2) {
            sb.append(" -> ").append(path.get(1));
        }
        return sb.toString();
    }
}
