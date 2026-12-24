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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import io.flowtree.jobs.JobCompletionEvent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import io.flowtree.workstream.Workstream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Verifies that {@link NotifierRegistry} resolves and aggregates lookups
 * across multiple per-workspace {@link SlackNotifier} instances.
 */
public class NotifierRegistryTest extends TestSuiteBase {

    /**
     * Creates a minimal {@link Workstream} whose default branch is derived from its id.
     */
    private static Workstream newWorkstream(String id, String channelId) {
        Workstream ws = new Workstream(id, channelId, channelId);
        ws.setDefaultBranch("feature/" + id);
        return ws;
    }

    /**
     * Creates a {@link Workstream} with an explicit default branch and repository URL.
     */
    private static Workstream newWorkstream(String id, String channelId,
                                            String branch, String repoUrl) {
        Workstream ws = new Workstream(id, channelId, channelId);
        ws.setDefaultBranch(branch);
        ws.setRepoUrl(repoUrl);
        return ws;
    }

    /**
     * Creates a {@link SlackNotifier} pre-populated with the given workstreams.
     */
    private static SlackNotifier notifierWith(Workstream... workstreams) {
        SlackNotifier notifier = new SlackNotifier(null);
        for (Workstream ws : workstreams) {
            notifier.registerWorkstream(ws);
        }
        return notifier;
    }

    /**
     * Verifies that a registry with no workspace map always returns the primary notifier
     * and reports isMultiWorkspace as false.
     */
    @Test(timeout = 10000)
    public void testSingleWorkspaceModeFallsBackToPrimary() {
        SlackNotifier primary = notifierWith(newWorkstream("ws-a", "C-a"));
        NotifierRegistry registry = new NotifierRegistry(primary, null);

        assertSame(primary, registry.notifierFor("ws-a"));
        assertSame(primary, registry.notifierFor("ws-missing"));
        assertSame(primary, registry.notifierForWorkspace(null));
        assertSame(primary, registry.notifierForWorkspace("T-anything"));
        assertTrue("Single-workspace mode reports isMultiWorkspace=false",
                !registry.isMultiWorkspace());
    }

    /**
     * Verifies that a multi-workspace registry routes workstream lookups to the
     * correct per-workspace notifier and resolves workspace ids accurately.
     */
    @Test(timeout = 10000)
    public void testMultiWorkspaceLookupRoutesByWorkstreamId() {
        SlackNotifier a = notifierWith(newWorkstream("ws-a", "C-a"));
        SlackNotifier b = notifierWith(newWorkstream("ws-b", "C-b"));
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        assertSame("ws-a lives on workspace TAAA",
                a, registry.notifierFor("ws-a"));
        assertSame("ws-b lives on workspace TBBB",
                b, registry.notifierFor("ws-b"));
        assertEquals("TAAA", registry.workspaceIdFor("ws-a"));
        assertEquals("TBBB", registry.workspaceIdFor("ws-b"));
        assertNull("Unknown workstream resolves to null workspace",
                registry.workspaceIdFor("ws-missing"));
    }

    /**
     * Verifies that {@code allWorkstreams()} aggregates entries from every workspace
     * into a single map.
     */
    @Test(timeout = 10000)
    public void testAllWorkstreamsMergesAcrossWorkspaces() {
        SlackNotifier a = notifierWith(
                newWorkstream("ws-a", "C-a"),
                newWorkstream("ws-a2", "C-a2"));
        SlackNotifier b = notifierWith(newWorkstream("ws-b", "C-b"));
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        Map<String, Workstream> all = registry.allWorkstreams();
        assertEquals(3, all.size());
        assertNotNull(all.get("ws-a"));
        assertNotNull(all.get("ws-a2"));
        assertNotNull(all.get("ws-b"));
    }

    /**
     * Verifies that {@code findByBranch} locates a workstream registered in a
     * non-primary workspace.
     */
    @Test(timeout = 10000)
    public void testFindByBranchSearchesAllWorkspaces() {
        SlackNotifier a = notifierWith(newWorkstream("ws-a", "C-a"));
        SlackNotifier b = notifierWith(newWorkstream("ws-b", "C-b"));
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        Workstream found = registry.findByBranch("feature/ws-b");
        assertNotNull("Workstream on second workspace must be discoverable",
                found);
        assertEquals("ws-b", found.getWorkstreamId());
    }

    /**
     * Verifies that {@code findAllByBranch} returns all workstreams sharing a branch name
     * and that {@code findByBranchAndRepo} disambiguates by repository URL.
     */
    @Test(timeout = 10000)
    public void testFindAllByBranchReturnsEveryWorkstreamSharingBranch() {
        // Two workstreams on different repositories register the same
        // defaultBranch.  Branch-only resolution must surface both so the
        // caller can disambiguate or reject; silently picking the first
        // would route jobs to the wrong repo.
        Workstream wsCommon = newWorkstream("ws-common", "C-1",
                "feature/audio-prototypes",
                "git@github.com:almostrealism/common.git");
        Workstream wsRings = newWorkstream("ws-rings", "C-2",
                "feature/audio-prototypes",
                "git@github.com:almostrealism/ringsdesktop.git");
        SlackNotifier a = notifierWith(wsCommon);
        SlackNotifier b = notifierWith(wsRings);
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        List<Workstream> matches = registry.findAllByBranch("feature/audio-prototypes");
        assertEquals("Both workstreams share the branch", 2, matches.size());
        assertTrue(matches.contains(wsCommon));
        assertTrue(matches.contains(wsRings));

        // findByBranchAndRepo must only return the matching repo, never
        // the other workstream that happens to share the branch.
        assertSame(wsCommon, registry.findByBranchAndRepo(
                "feature/audio-prototypes",
                "git@github.com:almostrealism/common.git"));
        assertSame(wsRings, registry.findByBranchAndRepo(
                "feature/audio-prototypes",
                "git@github.com:almostrealism/ringsdesktop.git"));

        // A repo URL not registered on either workstream must miss.
        assertNull(registry.findByBranchAndRepo(
                "feature/audio-prototypes",
                "git@github.com:almostrealism/nope.git"));
    }

    /**
     * A workstream whose primary repo is a downstream repository and that lists
     * another repository among its {@code dependentRepos} is found by
     * {@link NotifierRegistry#findByBranchAndDependentRepo} for the dependent
     * repository on the shared branch — across SSH/HTTPS/{@code .git} spellings.
     */
    @Test(timeout = 10000)
    public void testFindByBranchAndDependentRepoMatchesAcrossSpellings() {
        Workstream wsRings = newWorkstream("ws-rings", "C-rings",
                "feature/shared",
                "git@github.com:almostrealism/ringsdesktop.git");
        wsRings.setDependentRepos(List.of("https://github.com/almostrealism/common.git"));
        SlackNotifier primary = notifierWith(wsRings);
        NotifierRegistry registry = new NotifierRegistry(primary, null);

        // The registration names Common with a different-but-equivalent spelling.
        assertSame("dependent-of match must hold across repo URL spellings",
                wsRings, registry.findByBranchAndDependentRepo(
                        "feature/shared", "git@github.com:almostrealism/common.git"));

        // A repo nobody depends on misses, even on the shared branch.
        assertNull("an unrelated repo is not a dependent-of match",
                registry.findByBranchAndDependentRepo(
                        "feature/shared", "git@github.com:almostrealism/other.git"));

        // A different branch misses even for the right dependent repo.
        assertNull("a different branch is not a dependent-of match",
                registry.findByBranchAndDependentRepo(
                        "feature/elsewhere", "git@github.com:almostrealism/common.git"));

        // A null/empty repoUrl has nothing to compare against a dependentRepos list.
        assertNull(registry.findByBranchAndDependentRepo("feature/shared", null));
        assertNull(registry.findByBranchAndDependentRepo("feature/shared", ""));
    }

    /**
     * An archived workstream is never returned as a dependent-of match, so an
     * archived downstream workstream does not suppress a fresh registration.
     */
    @Test(timeout = 10000)
    public void testFindByBranchAndDependentRepoSkipsArchived() {
        Workstream wsRings = newWorkstream("ws-rings", "C-rings",
                "feature/shared",
                "git@github.com:almostrealism/ringsdesktop.git");
        wsRings.setDependentRepos(List.of("git@github.com:almostrealism/common.git"));
        wsRings.setArchived(true);
        SlackNotifier primary = notifierWith(wsRings);
        NotifierRegistry registry = new NotifierRegistry(primary, null);

        assertNull("an archived workstream must not match as a dependent-of",
                registry.findByBranchAndDependentRepo(
                        "feature/shared", "git@github.com:almostrealism/common.git"));
    }

    /**
     * The dependent-of lookup fans out across every workspace, mirroring
     * {@link NotifierRegistry#findByBranchAndRepo}.
     */
    @Test(timeout = 10000)
    public void testFindByBranchAndDependentRepoSearchesAllWorkspaces() {
        SlackNotifier a = notifierWith(newWorkstream("ws-a", "C-a"));
        Workstream wsRings = newWorkstream("ws-rings", "C-rings",
                "feature/shared",
                "git@github.com:almostrealism/ringsdesktop.git");
        wsRings.setDependentRepos(List.of("git@github.com:almostrealism/common.git"));
        SlackNotifier b = notifierWith(wsRings);
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        assertSame("dependent-of workstream on a second workspace must be discoverable",
                wsRings, registry.findByBranchAndDependentRepo(
                        "feature/shared", "git@github.com:almostrealism/common.git"));
    }

    /**
     * The plural dependent-of lookup aggregates matches from every workspace,
     * not just the first notifier that carries one. This is the multi-workspace
     * aggregation the registration path relies on to examine every downstream
     * candidate before deciding none still covers the branch, so a stale
     * candidate in one workspace cannot bypass a live one in another.
     */
    @Test(timeout = 10000)
    public void testFindAllByBranchAndDependentRepoAggregatesAcrossWorkspaces() {
        Workstream wsRingsA = newWorkstream("ws-rings-a", "C-rings-a",
                "feature/shared",
                "git@github.com:almostrealism/ringsdesktop.git");
        wsRingsA.setDependentRepos(List.of("git@github.com:almostrealism/common.git"));
        Workstream wsRingsB = newWorkstream("ws-rings-b", "C-rings-b",
                "feature/shared",
                "git@github.com:almostrealism/downstream.git");
        wsRingsB.setDependentRepos(List.of("git@github.com:almostrealism/common.git"));
        // An archived downstream in a third workspace must be excluded.
        Workstream wsArchived = newWorkstream("ws-archived", "C-archived",
                "feature/shared",
                "git@github.com:almostrealism/other.git");
        wsArchived.setDependentRepos(List.of("git@github.com:almostrealism/common.git"));
        wsArchived.setArchived(true);

        SlackNotifier a = notifierWith(wsRingsA);
        SlackNotifier b = notifierWith(wsRingsB);
        SlackNotifier c = notifierWith(wsArchived);
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        byWs.put("TCCC", c);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        List<Workstream> matches = registry.findAllByBranchAndDependentRepo(
                "feature/shared", "git@github.com:almostrealism/common.git");
        assertEquals("both live downstream candidates across workspaces are aggregated",
                2, matches.size());
        assertTrue("candidate from the first workspace is present", matches.contains(wsRingsA));
        assertTrue("candidate from the second workspace is present", matches.contains(wsRingsB));
        assertTrue("archived candidate is excluded", !matches.contains(wsArchived));

        // A repo nobody depends on yields no matches across any workspace.
        assertTrue("an unrelated repo aggregates to nothing",
                registry.findAllByBranchAndDependentRepo(
                        "feature/shared", "git@github.com:almostrealism/nope.git").isEmpty());

        // A different branch yields no matches even for the right dependent repo.
        assertTrue("a different branch aggregates to nothing",
                registry.findAllByBranchAndDependentRepo(
                        "feature/elsewhere", "git@github.com:almostrealism/common.git").isEmpty());
    }

    /**
     * {@code findAllCommittingToBranch} returns every workstream whose jobs
     * commit to a branch of a repository — those tracking it and those carrying
     * it as a dependent repository, archived ones included so a caller can tell
     * an archived owner from no owner — and never a workstream whose branch is
     * its own base branch, which is a trunk and not a feature branch.
     */
    @Test(timeout = 10000)
    public void testFindAllCommittingToBranchCoversTrackingAndDependentWorkstreams() {
        String common = "git@github.com:almostrealism/common.git";
        Workstream tracking = newWorkstream("ws-tracking", "C-tracking", "feature/shared", common);
        Workstream dependent = newWorkstream("ws-dependent", "C-dependent", "feature/shared",
                "git@github.com:almostrealism/downstream.git");
        dependent.setDependentRepos(List.of(common));
        Workstream archived = newWorkstream("ws-archived", "C-archived", "feature/shared",
                "git@github.com:almostrealism/other.git");
        archived.setDependentRepos(List.of(common));
        archived.setArchived(true);
        Workstream trunk = newWorkstream("ws-trunk", "C-trunk", "master", common);
        trunk.setBaseBranch("master");
        Workstream unrelated = newWorkstream("ws-unrelated", "C-unrelated", "feature/shared",
                "git@github.com:almostrealism/nope.git");

        SlackNotifier a = notifierWith(tracking, dependent, trunk);
        SlackNotifier b = notifierWith(archived, unrelated);
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        List<Workstream> matches = registry.findAllCommittingToBranch("feature/shared",
                "https://github.com/almostrealism/common");
        assertEquals(3, matches.size());
        assertTrue(matches.contains(tracking));
        assertTrue(matches.contains(dependent));
        assertTrue("an archived owner is reported", matches.contains(archived));
        assertTrue("a trunk is never reported",
                registry.findAllCommittingToBranch("master", common).isEmpty());
        assertTrue("a peer through a dependent checkout, never itself or an archived one",
                List.of(tracking).equals(registry.findPeersOnBranch(dependent, "feature/shared", null)));
        assertTrue("no peer without a shared repository",
                registry.findPeersOnBranch(unrelated, "feature/shared", null).isEmpty());
    }

    /**
     * Verifies that {@code findAllByBranch} works correctly in single-workspace mode
     * when multiple workstreams share the same branch name.
     */
    @Test(timeout = 10000)
    public void testFindAllByBranchSingleWorkspaceMode() {
        Workstream wsA = newWorkstream("ws-a", "C-a",
                "feature/shared", "git@github.com:org/a.git");
        Workstream wsB = newWorkstream("ws-b", "C-b",
                "feature/shared", "git@github.com:org/b.git");
        SlackNotifier primary = notifierWith(wsA, wsB);
        NotifierRegistry registry = new NotifierRegistry(primary, null);

        List<Workstream> matches = registry.findAllByBranch("feature/shared");
        assertEquals(2, matches.size());
        assertTrue(matches.contains(wsA));
        assertTrue(matches.contains(wsB));
    }

    /**
     * Verifies that {@code findAllByBranch} returns an empty list for a branch name
     * that is not registered, as well as for null and empty inputs.
     */
    @Test(timeout = 10000)
    public void testFindAllByBranchEmptyResults() {
        SlackNotifier primary = notifierWith(newWorkstream("ws-a", "C-a"));
        NotifierRegistry registry = new NotifierRegistry(primary, null);

        assertTrue(registry.findAllByBranch("feature/missing").isEmpty());
        assertTrue(registry.findAllByBranch(null).isEmpty());
        assertTrue(registry.findAllByBranch("").isEmpty());
    }

    /**
     * Verifies that {@code notifierForWorkspace} returns the notifier registered for the
     * given workspace id and falls back to the primary notifier for unknown ids.
     */
    @Test(timeout = 10000)
    public void testNotifierForWorkspaceReturnsMatchingNotifier() {
        SlackNotifier a = new SlackNotifier(null);
        SlackNotifier b = new SlackNotifier(null);
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        assertSame(a, registry.notifierForWorkspace("TAAA"));
        assertSame(b, registry.notifierForWorkspace("TBBB"));
        assertSame("Unknown workspace falls back to primary",
                a, registry.notifierForWorkspace("TUNKNOWN"));
    }

    /**
     * Verifies that {@code workstreamFor} resolves a workstream by its
     * persistent id even when it has no Slack channel, and returns {@code null}
     * for an unknown id. This is the lookup the task close-out reconciler
     * depends on: a channel-keyed map omits a channel-less workstream, so
     * resolving close-out candidates by channel key would skip them.
     */
    @Test(timeout = 10000)
    public void testWorkstreamForResolvesChannellessWorkstreamById() {
        Workstream channelless = new Workstream("ws-no-channel", null, null);
        channelless.setDefaultBranch("feature/ws-no-channel");
        SlackNotifier a = notifierWith(channelless);
        SlackNotifier b = notifierWith(newWorkstream("ws-b", "C-b"));
        Map<String, SlackNotifier> byWs = new LinkedHashMap<>();
        byWs.put("TAAA", a);
        byWs.put("TBBB", b);
        NotifierRegistry registry = new NotifierRegistry(a, byWs);

        assertSame("a channel-less workstream must resolve by its persistent id",
                channelless, registry.workstreamFor("ws-no-channel"));
        assertSame("a workstream in another workspace resolves too",
                b.getWorkstream("ws-b"), registry.workstreamFor("ws-b"));
        assertNull("an unknown id resolves to null",
                registry.workstreamFor("ws-missing"));
    }

    /**
     * Verifies that a registered listener still receives a completion after
     * the workstream's own notifier throws. A chat outage must not decide
     * whether an alert is published — the fan-out isolates the notifier on
     * the same terms as every other consumer.
     */
    @Test(timeout = 10000)
    public void testFailingNotifierDoesNotSuppressOtherListeners() {
        SlackNotifier failing = new SlackNotifier(null) {
            @Override
            public void onJobCompleted(String workstreamId, JobCompletionEvent event) {
                throw new IllegalStateException("chat is down");
            }
        };

        List<String> delivered = new ArrayList<>();
        NotifierRegistry registry = new NotifierRegistry(failing, null);
        registry.addCompletionListener((workstreamId, event) -> delivered.add(event.getJobId()));

        registry.completionListener("ws-1").onJobCompleted("ws-1",
                JobCompletionEvent.success("job-1", "Add alert delivery"));

        assertEquals("the listener runs even though the notifier threw",
                1, delivered.size());
        assertEquals("job-1", delivered.get(0));
    }

    /** A listener that throws does not suppress the ones registered after it. */
    @Test(timeout = 10000)
    public void testFailingListenerDoesNotSuppressLaterListeners() {
        List<String> delivered = new ArrayList<>();
        NotifierRegistry registry = new NotifierRegistry(new SlackNotifier(null), null);
        registry.addCompletionListener((workstreamId, event) -> {
            throw new IllegalStateException("boom");
        });
        registry.addCompletionListener((workstreamId, event) -> delivered.add(event.getJobId()));

        registry.completionListener("ws-1").onJobCompleted("ws-1",
                JobCompletionEvent.success("job-1", "Add alert delivery"));

        assertEquals(1, delivered.size());
    }

    /**
     * Creates a notifier for the given workstreams that records each posted
     * message as {@code channel|text} instead of sending it.
     */
    private static SlackNotifier recordingNotifier(List<String> posted, Workstream... workstreams) {
        SlackNotifier notifier = new SlackNotifier(null) {
            @Override
            public String postMessage(String channelId, String text) {
                posted.add(channelId + "|" + text);
                return "ts";
            }
        };
        for (Workstream ws : workstreams) {
            notifier.registerWorkstream(ws);
        }
        return notifier;
    }

    /** A workstream notice is posted to that workstream's own channel, verbatim. */
    @Test(timeout = 10000)
    public void testWorkstreamNoticeIsPostedToTheWorkstreamChannel() {
        List<String> posted = new ArrayList<>();
        SlackNotifier notifier = recordingNotifier(posted,
                newWorkstream("ws-a", "C-a"), newWorkstream("ws-b", "C-b"));
        NotifierRegistry registry = new NotifierRegistry(notifier, null);

        registry.postWorkstreamNotice("ws-b", "Job silent: no heartbeat for 90 minutes");

        assertEquals(1, posted.size());
        assertEquals("C-b|Job silent: no heartbeat for 90 minutes", posted.get(0));
    }

    /**
     * A notice for a workstream no notifier knows about is dropped rather than
     * posted anywhere or thrown, so a background caller need not guard against
     * a workstream archived between scans.
     */
    @Test(timeout = 10000)
    public void testWorkstreamNoticeForUnknownWorkstreamIsDropped() {
        List<String> posted = new ArrayList<>();
        SlackNotifier notifier = recordingNotifier(posted, newWorkstream("ws-a", "C-a"));
        NotifierRegistry registry = new NotifierRegistry(notifier, null);

        registry.postWorkstreamNotice("ws-archived", "Job silent");
        notifier.postWorkstreamNotice("ws-archived", "Job silent");

        assertTrue("nothing is posted for an unknown workstream", posted.isEmpty());
    }
}
