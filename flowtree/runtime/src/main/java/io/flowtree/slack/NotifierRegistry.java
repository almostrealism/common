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

package io.flowtree.slack;

import io.flowtree.jobs.JobAlertNotifier;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.JobCompletionListener;

import java.util.function.Function;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.Supplier;
import io.flowtree.api.FlowTreeApiEndpoint;
import io.flowtree.controller.FlowTreeController;
import io.flowtree.workstream.Workstream;
import org.almostrealism.io.Console;

/**
 * Aggregation helper used by {@link FlowTreeApiEndpoint} to resolve workstream
 * and job lookups across multiple per-workspace {@link SlackNotifier}
 * instances.
 *
 * <p>In single-workspace (legacy) mode only {@link #primary} is populated; in
 * multi-workspace mode the map {@link #byWorkspace} carries one notifier per
 * Slack team ID and {@link #primary} points at the first entry for operations
 * that need a sensible default. All resolution methods walk the map and fall
 * back to the primary when the lookup yields nothing.</p>
 */
public final class NotifierRegistry {

    /**
     * The notifier used when no workspace claims a workstream (single-workspace
     * mode, or operations that are scheduled before a workspace is chosen —
     * e.g. brand-new channel creation).
     */
    private final SlackNotifier primary;

    /**
     * All notifiers keyed by Slack team ID (T...). Empty in single-workspace
     * mode; populated in multi-workspace mode by
     * {@link FlowTreeController#startApiEndpoint()}.
     */
    private final Map<String, SlackNotifier> byWorkspace;

    /**
     * Workspace-independent listeners notified of every job event alongside
     * the resolved notifier. Seeded with the {@link JobAlertNotifier} by the
     * constructor and extended through
     * {@link #addCompletionListener(JobCompletionListener)}.
     */
    private final List<JobCompletionListener> additional = new CopyOnWriteArrayList<>();

    /**
     * Held for the whole of a workstream registration; see
     * {@link #registerExclusively(Supplier)}.
     */
    private final Object registrationLock = new Object();

    /**
     * Creates a registry backed by the given primary notifier and optional
     * per-workspace map. The map is defensively copied.
     *
     * <p>A {@link JobAlertNotifier} is registered as a completion listener so
     * that job outcomes reach the console alert bus whether or not the
     * workstream has a chat channel. It is inert until an
     * {@link org.almostrealism.io.AlertDeliveryProvider} is attached, so an
     * unconfigured deployment pays nothing for it.</p>
     *
     * @param primary     the fallback notifier (may be {@code null})
     * @param byWorkspace workspace-ID → notifier map, or {@code null} for empty
     */
    public NotifierRegistry(SlackNotifier primary, Map<String, SlackNotifier> byWorkspace) {
        this.primary = primary;
        this.byWorkspace = byWorkspace != null
                ? new LinkedHashMap<>(byWorkspace)
                : new LinkedHashMap<>();
        addCompletionListener(new JobAlertNotifier(this::workstreamFor));
    }

    /** Returns the primary (fallback) notifier; may be {@code null}. */
    public SlackNotifier primary() {
        return primary;
    }

    /**
     * Runs a workstream registration while no other registration against this
     * registry is in progress, and returns its result.
     *
     * <p>Registering a workstream is a lookup followed by a creation: is there
     * already a workstream for this branch and repository, and if not, which
     * channel name is still free, then create and store it. Between the lookup
     * and the store the registration talks to the network (the pull-request
     * lookup behind a dependent-repo match, the chat channel's creation), so
     * the two are far apart in time. Two requests for the same branch that
     * arrive together — a pull request's opening starts more than one CI
     * workflow that registers its branch, and a job submission can create the
     * workstream it needs — would otherwise both find nothing and both create
     * one. Two workstreams on one branch cannot be told apart by a later
     * lookup that names only the branch, which then fails as ambiguous, so the
     * duplicate is worse than a wasted record.</p>
     *
     * <p>The lock is this registry's because the registry is what every
     * lookup reads: the endpoint builds a handler per request, but all of them
     * share one registry, so it is the one object every concurrent
     * registration has in common. It covers every branch rather than one,
     * because the derived channel name must be unique among all workstreams
     * and is chosen by the same lookup-then-create. A registration can take
     * as long as its network calls do, and a second one waits that long; they
     * are infrequent enough (one per new branch) that the wait is acceptable,
     * and it is bounded by those calls' own timeouts.</p>
     *
     * @param registration the lookup-and-create to run; its lookups must go
     *                     through this registry
     * @param <T>          the registration's result type
     * @return whatever {@code registration} returns
     */
    public <T> T registerExclusively(Supplier<T> registration) {
        synchronized (registrationLock) {
            return registration.get();
        }
    }

    /** Returns {@code true} when this registry was built in multi-workspace mode. */
    public boolean isMultiWorkspace() {
        return !byWorkspace.isEmpty();
    }

    /** Returns the live notifiers keyed by workspace ID (unmodifiable view). */
    public Map<String, SlackNotifier> notifiersByWorkspace() {
        return Collections.unmodifiableMap(byWorkspace);
    }

    /**
     * Returns the notifier owning the given workstream, or {@link #primary}
     * when no workspace claims it.
     */
    public SlackNotifier notifierFor(String workstreamId) {
        if (workstreamId != null && !byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                if (n.getWorkstream(workstreamId) != null) {
                    return n;
                }
            }
        }
        return primary;
    }

    /**
     * Registers a listener notified of a workstream's job events alongside
     * the workstream's own notifier.
     *
     * <p>The chat notifier is one consumer of job events among several — an
     * alert publisher, a metrics recorder and an external webhook are all
     * plausible siblings — so consumers that are not tied to a workspace
     * register here and are reached through
     * {@link #completionListener(String)} like any other.</p>
     *
     * @param listener the listener to add
     * @return this registry, for chaining
     */
    public NotifierRegistry addCompletionListener(JobCompletionListener listener) {
        if (listener != null) additional.add(listener);
        return this;
    }

    /**
     * Returns the listener that reaches every consumer of the given
     * workstream's job events: the notifier resolved by
     * {@link #notifierFor(String)} followed by each listener registered
     * through {@link #addCompletionListener(JobCompletionListener)}.
     *
     * <p>A listener that throws does not prevent the remaining listeners
     * from being notified, so one misconfigured consumer cannot suppress
     * the others.</p>
     *
     * @param workstreamId the workstream whose job event is being dispatched
     * @return a listener fanning the event out to every consumer
     */
    public JobCompletionListener completionListener(String workstreamId) {
        return new Fanout(notifierFor(workstreamId), additional);
    }

    /**
     * Returns the workstream with the given ID, or {@code null} when no
     * workspace claims it.
     *
     * @param workstreamId the workstream identifier
     * @return the workstream, or {@code null} if unknown
     */
    public Workstream workstreamFor(String workstreamId) {
        SlackNotifier owner = notifierFor(workstreamId);
        return owner != null ? owner.getWorkstream(workstreamId) : null;
    }

    /**
     * Posts an operational notice to a workstream's channel through its owning
     * notifier. Reports {@code false} when no workspace claims the workstream,
     * so a caller on a background timer need not guard against an archived
     * workstream yet a caller that must know the post landed (the GitHub
     * webhook handler, which releases its delivery claim on failure) can.
     *
     * @param workstreamId the workstream whose channel receives the notice
     * @param message      the notice text
     * @return {@code true} when the message was posted; {@code false} when no
     *         workspace claims the workstream or the post failed
     */
    public boolean postWorkstreamNotice(String workstreamId, String message) {
        SlackNotifier owner = notifierFor(workstreamId);
        return owner != null && owner.postWorkstreamNotice(workstreamId, message);
    }

    /**
     * Returns when a workstream last ran a job, from its notifier's job record,
     * or {@code null} when no notifier holds the workstream or it has run none.
     *
     * @param workstreamId the workstream
     * @return the time of its most recent job, or {@code null}
     */
    public Instant lastJobAt(String workstreamId) {
        SlackNotifier owner = notifierFor(workstreamId);
        if (owner == null) return null;
        List<JobCompletionEvent> recent = owner.getRecentJobs(workstreamId, 1);
        return recent.isEmpty() ? null : recent.get(0).getEventTime();
    }

    /**
     * Returns the workspace ID owning the given workstream, or {@code null}
     * if no workspace claims it.
     */
    public String workspaceIdFor(String workstreamId) {
        if (workstreamId == null) return null;
        for (Map.Entry<String, SlackNotifier> e : byWorkspace.entrySet()) {
            if (e.getValue().getWorkstream(workstreamId) != null) {
                return e.getKey();
            }
        }
        return null;
    }

    /**
     * Returns the workspace a workstream belongs to: its own
     * {@link Workstream#getWorkspaceId() workspace id} when it carries one,
     * else the workspace whose notifier holds it.
     *
     * @param workstream the workstream
     * @return the workspace id, or {@code null} in a single-workspace setup
     *         where the workstream names none
     */
    public String workspaceOf(Workstream workstream) {
        String id = workstream.getWorkspaceId();
        return id != null ? id : workspaceIdFor(workstream.getWorkstreamId());
    }

    /**
     * Returns the live (non-archived) workstreams of a workspace that subscribe
     * to a FlowTree memory channel. A workstream whose workspace is unknown
     * ({@link #workspaceOf} is {@code null}) belongs to every workspace, so the
     * same workstreams are counted as subscribers and receive the channel's messages.
     *
     * @param workspaceId the channel's workspace
     * @param channel     the channel name
     * @return the subscribing workstreams; empty when there are none
     */
    public List<Workstream> subscribersOf(String workspaceId, String channel) {
        List<Workstream> subscribers = new ArrayList<>();
        for (Workstream ws : allWorkstreams().values()) {
            if (ws.isArchived() || !ws.getChannelSubscriptions().subscribesTo(channel)) continue;
            String wsWorkspace = workspaceOf(ws);
            if (wsWorkspace == null || wsWorkspace.equals(workspaceId)) subscribers.add(ws);
        }
        return subscribers;
    }

    /**
     * Returns the notifier for the given workspace ID, or {@link #primary}
     * when the ID is {@code null} or unknown.
     */
    public SlackNotifier notifierForWorkspace(String workspaceId) {
        if (workspaceId != null && byWorkspace.containsKey(workspaceId)) {
            return byWorkspace.get(workspaceId);
        }
        return primary;
    }

    /**
     * Returns every workstream across every workspace, merged into a single
     * map keyed by workstream ID.
     */
    public Map<String, Workstream> allWorkstreams() {
        if (byWorkspace.isEmpty()) {
            return primary != null ? primary.getWorkstreams() : new LinkedHashMap<>();
        }
        Map<String, Workstream> merged = new LinkedHashMap<>();
        for (SlackNotifier n : byWorkspace.values()) {
            merged.putAll(n.getWorkstreams());
        }
        return merged;
    }

    /**
     * Returns the job IDs of any active ({@link JobCompletionEvent.Status#STARTED})
     * jobs on the given workstream, searching across every notifier.
     *
     * @param workstreamId the workstream identifier
     * @return a (possibly empty) list of active job IDs
     */
    public List<String> getActiveJobIds(String workstreamId) {
        SlackNotifier owner = notifierFor(workstreamId);
        return owner != null ? owner.getActiveJobIds(workstreamId) : new ArrayList<>();
    }

    /**
     * Returns the job IDs of the running or pending jobs on the given
     * workstream, searching across every notifier; see
     * {@link SlackNotifier#getInFlightJobIds(String)}.
     *
     * @param workstreamId the workstream identifier
     * @return a (possibly empty) list of running or pending job IDs
     */
    public List<String> getInFlightJobIds(String workstreamId) {
        SlackNotifier owner = notifierFor(workstreamId);
        return owner != null ? owner.getInFlightJobIds(workstreamId) : new ArrayList<>();
    }

    /**
     * Returns the workstream ID that owns the given job, searching all
     * notifiers. Returns {@code null} if no workstream claims this job.
     */
    public String findWorkstreamIdForJob(String jobId) {
        if (jobId == null) return null;
        if (!byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                String wsId = n.getWorkstreamIdForJob(jobId);
                if (wsId != null) return wsId;
            }
            return null;
        }
        return primary != null ? primary.getWorkstreamIdForJob(jobId) : null;
    }

    /**
     * Searches every workspace's in-memory job history for the given job ID,
     * skipping the persistent store; see {@link SlackNotifier#getRecentJob}.
     *
     * @param jobId the job identifier
     * @return the first in-memory match, or {@code null}
     */
    public JobCompletionEvent findRecentJob(String jobId) {
        return firstJob(n -> n.getRecentJob(jobId));
    }

    /**
     * Searches every workspace for the given job ID; returns the first match
     * or {@code null}.
     */
    public JobCompletionEvent findJob(String jobId) {
        return firstJob(n -> n.getJob(jobId));
    }

    /**
     * Asks every workspace's notifier (or the primary in single-workspace
     * mode) for a job event and returns the first answer.
     *
     * @param lookup the question put to each notifier
     * @return the first non-{@code null} answer, or {@code null}
     */
    private JobCompletionEvent firstJob(Function<SlackNotifier, JobCompletionEvent> lookup) {
        if (!byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                JobCompletionEvent ev = lookup.apply(n);
                if (ev != null) return ev;
            }
            return null;
        }
        return primary != null ? lookup.apply(primary) : null;
    }

    /**
     * Searches every workspace for a workstream whose default branch matches
     * the given branch; returns the first match or {@code null}.
     *
     * <p>This lookup is ambiguous when two workstreams (typically on
     * different repositories) share a {@code defaultBranch}. Callers that
     * cannot tolerate cross-routing should use
     * {@link #findAllByBranch(String)} instead and disambiguate explicitly,
     * either by passing a {@code repoUrl} to
     * {@link #findByBranchAndRepo(String, String)} or by rejecting the
     * request when more than one match is returned.</p>
     */
    public Workstream findByBranch(String branch) {
        if (!byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                Workstream w = n.findWorkstreamByBranch(branch);
                if (w != null) return w;
            }
            return null;
        }
        return primary != null ? primary.findWorkstreamByBranch(branch) : null;
    }

    /**
     * Outcome of {@link #resolveBranch(String, String)}: either a single
     * matched workstream, an error message describing why no unambiguous
     * match could be made, or both fields {@code null} when the branch
     * matches no workstream at all.
     */
    public static final class BranchResolution {
        /** The matched workstream, or {@code null} when ambiguous or missing. */
        private final Workstream match;
        /** Human-readable error description when the lookup is ambiguous. */
        private final String error;

        /**
         * Creates a resolution result. Exactly one of {@code match} and
         * {@code error} should be non-null; both null means "no match".
         *
         * @param match the resolved workstream, or {@code null}
         * @param error the ambiguity error message, or {@code null}
         */
        private BranchResolution(Workstream match, String error) {
            this.match = match;
            this.error = error;
        }

        /** Returns the matched workstream, or {@code null} when none. */
        public Workstream match() { return match; }
        /** Returns the ambiguity error message, or {@code null} when none. */
        public String error() { return error; }

        /** Returns a "no match" resolution. */
        public static BranchResolution none() { return new BranchResolution(null, null); }
        /** Returns a successful resolution carrying {@code w}. */
        public static BranchResolution of(Workstream w) { return new BranchResolution(w, null); }
        /** Returns an ambiguous resolution describing why in {@code msg}. */
        public static BranchResolution failed(String msg) { return new BranchResolution(null, msg); }
    }

    /**
     * Resolves a workstream by branch (and optional repoUrl), returning a
     * {@link BranchResolution} that the caller can convert into either a
     * routing decision or an error response.
     *
     * <p>When {@code repoUrl} is supplied the lookup is unambiguous: the
     * unique workstream registered for {@code (branch, repoUrl)} is
     * returned, or {@code none()} when nothing matches. When {@code repoUrl}
     * is absent the lookup falls back to branch-only matching but rejects
     * ambiguous cases — two workstreams sharing a branch across different
     * repositories must not be cross-routed silently.</p>
     *
     * @param branch  the requested target branch
     * @param repoUrl the repository URL used to disambiguate (may be {@code null})
     * @return a {@link BranchResolution} describing the outcome
     */
    public BranchResolution resolveBranch(String branch, String repoUrl) {
        if (branch == null || branch.isEmpty()) {
            return BranchResolution.none();
        }
        if (repoUrl != null && !repoUrl.isEmpty()) {
            Workstream m = findByBranchAndRepo(branch, repoUrl);
            return m != null ? BranchResolution.of(m) : BranchResolution.none();
        }
        List<Workstream> matches = findAllByBranch(branch);
        if (matches.isEmpty()) return BranchResolution.none();
        if (matches.size() == 1) return BranchResolution.of(matches.get(0));
        StringBuilder repos = new StringBuilder();
        for (Workstream m : matches) {
            if (repos.length() > 0) repos.append(", ");
            String r = m.getRepoUrl();
            repos.append(r != null && !r.isEmpty() ? r : "(no repoUrl)");
        }
        return BranchResolution.failed("Ambiguous workstream resolution: " + matches.size()
            + " workstreams share defaultBranch '" + branch
            + "' on different repositories (" + repos + "). Supply repoUrl in the"
            + " request body to disambiguate, or pass workstreamId explicitly.");
    }

    /**
     * Returns every workstream whose default branch matches the given branch,
     * across every workspace. Useful for detecting branch-name collisions
     * between workstreams on different repositories before routing a job
     * submission.
     *
     * @param branch the branch name to match
     * @return all matching workstreams (never {@code null})
     */
    public List<Workstream> findAllByBranch(String branch) {
        List<Workstream> matches = new ArrayList<>();
        if (branch == null || branch.isEmpty()) {
            return matches;
        }
        if (!byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                matches.addAll(n.findWorkstreamsByBranch(branch));
            }
        } else if (primary != null) {
            matches.addAll(primary.findWorkstreamsByBranch(branch));
        }
        return matches;
    }

    /**
     * Searches every workspace for a workstream matching both branch and
     * repoUrl; returns the first match or {@code null}.
     */
    public Workstream findByBranchAndRepo(String branch, String repoUrl) {
        if (!byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                Workstream w = n.findWorkstreamByBranchAndRepo(branch, repoUrl);
                if (w != null) return w;
            }
            return null;
        }
        return primary != null ? primary.findWorkstreamByBranchAndRepo(branch, repoUrl) : null;
    }

    /**
     * Searches every workspace for a non-archived workstream whose default
     * branch matches {@code branch} and that lists {@code repoUrl} among its
     * dependent repositories; returns the first match or {@code null}.
     *
     * <p>This is the first-match convenience over
     * {@link #findAllByBranchAndDependentRepo(String, String)}: it recognises
     * that the branch is already covered by a workstream whose primary repo is
     * a downstream repository depending on {@code repoUrl}. Registration does
     * not use it: it decides a companion branch's owner with
     * {@link #findAllCommittingToBranch(String, String)}, which also reports
     * archived owners. Archived candidates are excluded here, in the lookup, so the existing
     * {@link #findByBranchAndRepo(String, String)} contract is unchanged.</p>
     *
     * @param branch  the branch name to match
     * @param repoUrl the repository URL to find among dependent repos
     * @return the first matching workstream, or {@code null} if none matches
     */
    public Workstream findByBranchAndDependentRepo(String branch, String repoUrl) {
        if (!byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                Workstream w = n.findWorkstreamByBranchAndDependentRepo(branch, repoUrl);
                if (w != null) return w;
            }
            return null;
        }
        return primary != null
                ? primary.findWorkstreamByBranchAndDependentRepo(branch, repoUrl) : null;
    }

    /**
     * Returns every non-archived workstream, across every workspace, whose
     * default branch matches {@code branch} and that lists {@code repoUrl}
     * among its dependent repositories.
     *
     * <p>Where {@link #findByBranchAndDependentRepo(String, String)} returns
     * only the first match, this returns all of them. Archived candidates are
     * excluded in the per-notifier lookup. Registration decides a companion
     * branch's owner with {@link #findAllCommittingToBranch(String, String)}
     * instead, which keeps archived owners so it can refuse rather than
     * register a second workstream beside them.</p>
     *
     * @param branch  the branch name to match
     * @param repoUrl the repository URL to find among dependent repos
     * @return all matching workstreams (never {@code null})
     */
    public List<Workstream> findAllByBranchAndDependentRepo(String branch, String repoUrl) {
        List<Workstream> matches = new ArrayList<>();
        if (!byWorkspace.isEmpty()) {
            for (SlackNotifier n : byWorkspace.values()) {
                matches.addAll(n.findWorkstreamsByBranchAndDependentRepo(branch, repoUrl));
            }
        } else if (primary != null) {
            matches.addAll(primary.findWorkstreamsByBranchAndDependentRepo(branch, repoUrl));
        }
        return matches;
    }

    /**
     * Returns every workstream, archived ones included, across every workspace
     * whose jobs commit to {@code branch} of {@code repoUrl}: those whose default
     * branch is {@code branch} and that track {@code repoUrl} as their primary
     * repository or list it among their dependent repositories.
     *
     * <p>A job checks out every repository of its workstream on the same branch,
     * so a workstream whose primary repository is elsewhere but which lists
     * {@code repoUrl} as a dependent commits to that repository's branch just as
     * a workstream tracking it does. A workstream whose default branch is its own
     * base branch (a trunk workstream) is left out: it never carries a feature
     * branch of a dependent repository, and every repository has such a trunk.
     * Callers decide what an archived match means.</p>
     *
     * @param branch  the branch name to match
     * @param repoUrl the repository to match as primary or dependent
     * @return the matching workstreams (never {@code null})
     */
    public List<Workstream> findAllCommittingToBranch(String branch, String repoUrl) {
        List<Workstream> matches = new ArrayList<>();
        if (branch == null || branch.isEmpty() || repoUrl == null || repoUrl.isEmpty()) {
            return matches;
        }
        for (Workstream ws : allWorkstreams().values()) {
            if (!branch.equals(ws.getDefaultBranch())) continue;
            String base = ws.getBaseBranch() == null ? "master" : ws.getBaseBranch();
            if (branch.equals(base)) continue;
            if (ws.matchesRepo(repoUrl) || ws.dependsOnRepo(repoUrl)) matches.add(ws);
        }
        return matches;
    }

    /**
     * Returns every live workstream other than {@code workstream} whose jobs
     * commit to {@code branch} of any repository a job on {@code workstream}
     * checks out ({@link Workstream#checkouts}), not only the one it works in.
     *
     * @param workstream the workstream a job runs on
     * @param branch     the branch the job targets
     * @param repoUrl    the job's primary checkout, or {@code null} for the workstream's own
     * @return the other workstreams, each listed once (never {@code null})
     */
    public List<Workstream> findPeersOnBranch(Workstream workstream, String branch, String repoUrl) {
        Map<String, Workstream> peers = new LinkedHashMap<>();
        for (String repo : workstream.checkouts(repoUrl)) {
            for (Workstream candidate : findAllCommittingToBranch(branch, repo)) {
                if (!candidate.isArchived()) peers.put(candidate.getWorkstreamId(), candidate);
            }
        }
        peers.remove(workstream.getWorkstreamId());
        return new ArrayList<>(peers.values());
    }

    /**
     * Returns the first non-archived workstream that tracks {@code repoUrl}
     * and already names {@code planningDocument} as its planning document, or
     * {@code null} when none does.
     *
     * <p>Registration uses this to refuse a second workstream that would
     * duplicate an active one's plan. A workstream is a long-lived collection
     * of work, not a commit or a PR per change, so a new branch whose plan is
     * one an existing workstream already owns — the obvious case being a
     * {@code docs/...} branch aimed only at an existing plan document — belongs
     * on that workstream rather than on a competing registration. Archived
     * workstreams are skipped: their plan is settled, so a new workstream may
     * legitimately revisit the same document once the old one is closed out.</p>
     *
     * @param repoUrl          the repository URL the new workstream would track
     * @param planningDocument the planning document path the new workstream names
     * @return the first non-archived workstream on the same repository with the
     *         same planning document, or {@code null} when none matches
     */
    public Workstream findByRepoAndPlanningDocument(String repoUrl, String planningDocument) {
        if (repoUrl == null || repoUrl.isEmpty()
                || planningDocument == null || planningDocument.isEmpty()) {
            return null;
        }
        for (Workstream ws : allWorkstreams().values()) {
            if (ws.isArchived()) continue;
            if (!ws.matchesRepo(repoUrl)) continue;
            if (planningDocument.equals(ws.getPlanningDocument())) {
                return ws;
            }
        }
        return null;
    }

    /**
     * Notifies a workstream's notifier and then every workspace-independent
     * listener, isolating each from the others' failures.
     */
    private static final class Fanout implements JobCompletionListener {

        /** The notifier owning the workstream, or {@code null} when none does. */
        private final SlackNotifier owner;

        /** The workspace-independent listeners, in registration order. */
        private final List<JobCompletionListener> additional;

        /**
         * Creates a fan-out over the given notifier and listeners.
         *
         * @param owner      the resolved notifier, or {@code null}
         * @param additional the workspace-independent listeners
         */
        private Fanout(SlackNotifier owner, List<JobCompletionListener> additional) {
            this.owner = owner;
            this.additional = additional;
        }

        @Override
        public void onJobCompleted(String workstreamId, JobCompletionEvent event) {
            deliver(l -> l.onJobCompleted(workstreamId, event));
        }

        @Override
        public void onJobSubmitted(String workstreamId, JobCompletionEvent event) {
            deliver(l -> l.onJobSubmitted(workstreamId, event));
        }

        @Override
        public void onJobStarted(String workstreamId, JobCompletionEvent event) {
            deliver(l -> l.onJobStarted(workstreamId, event));
        }

        /**
         * Applies the given notification to the owner and to each additional
         * listener. A listener that throws is reported and skipped so the
         * remaining listeners still receive the event.
         *
         * <p>The owner is isolated on the same terms as the rest. A chat
         * outage must not decide whether an alert is published: that
         * independence is the point of delivering job events to more than one
         * consumer, and it would be lost if the first consumer could abort
         * the fan-out.</p>
         *
         * @param notification the notification to deliver
         */
        private void deliver(Consumer<JobCompletionListener> notification) {
            if (owner != null) accept(notification, owner);

            for (JobCompletionListener listener : additional) {
                accept(notification, listener);
            }
        }

        /**
         * Delivers one notification to one listener, containing any failure.
         *
         * @param notification the notification to deliver
         * @param listener     the listener to deliver it to
         */
        private void accept(Consumer<JobCompletionListener> notification,
                            JobCompletionListener listener) {
            try {
                notification.accept(listener);
            } catch (RuntimeException ex) {
                Console.root().warn(listener.getClass().getSimpleName()
                        + " failed to handle a job event: " + ex.getMessage(), ex);
            }
        }
    }
}
