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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.flowtree.PrivateReferenceDetector;
import io.flowtree.github.GitHubProxyHandler;
import io.flowtree.jobs.DependentRepoPush;
import io.flowtree.jobs.JobCompletionEvent;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests {@link AutoPullRequestPublisher} against a fake GitHub API served on a
 * local {@link HttpServer}. The fake keeps an in-memory list of pull requests
 * and comments and serves the endpoints the companion-PR path exercises:
 * {@code GET /repos/{o}/{r}}, {@code GET .../compare/...},
 * {@code GET .../pulls?head=...}, {@code GET .../pulls/{n}/commits},
 * {@code GET .../commits/{ref}}, {@code PATCH .../pulls/{n}},
 * {@code POST .../pulls}, and {@code POST .../issues/{n}/comments}.
 */
public class AutoPullRequestPublisherTest extends TestSuiteBase {

    /** JSON parser for request bodies. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Clone URL of the primary repository. */
    private static final String PRIMARY_URL = "https://github.com/acme/app.git";

    /** Clone URL of the dependent repository. */
    private static final String DEPENDENT_URL = "https://github.com/widgets/lib.git";

    /** The fake GitHub API. */
    private FakeGitHub github;

    /** The handler under test's collaborator, pointed at the fake API. */
    private GitHubProxyHandler handler;

    /** The publisher under test. */
    private AutoPullRequestPublisher publisher;

    /** Starts the fake GitHub API and wires the publisher to it. */
    @Before
    public void setUp() throws IOException {
        github = new FakeGitHub();
        github.start();
        // Two orgs so token resolution is by org name, not the single-org default.
        handler = new GitHubProxyHandler(
                Map.of("acme", "tok", "widgets", "tok"), github.root());
        publisher = new AutoPullRequestPublisher(handler);
    }

    /** Stops the fake GitHub API. */
    @After
    public void tearDown() {
        if (github != null) github.stop();
    }

    /**
     * A push with {@code autoCreatePr} produces exactly one companion PR in the
     * dependent repo, based on its default branch, whose title and body come
     * from the commit message. Links point one way: the primary PR receives one
     * comment naming the companion, and the companion never links the primary.
     */
    @Test(timeout = 30000)
    public void companionPrOpenedAndLinkedFromPrimaryOnly() {
        github.messageByRef.put("dep123", "Move the helper into lib\n\nShared by both repos.");
        github.messageByRef.put("abc", "Use the moved helper\n\nPrimary change.");
        publisher.register("job-1", context(false));

        JobCompletionEvent event = eventWithPush("abc", "dep123");
        publisher.publish(event);

        assertNotNull("a primary PR must be opened", event.getPullRequestUrl());
        List<FakePr> companions = github.prsFor("widgets/lib");
        assertEquals("exactly one companion PR", 1, companions.size());
        FakePr companion = companions.get(0);
        assertEquals("master", companion.base);
        assertEquals("Move the helper into lib", companion.title);
        assertFalse("companion body must not link the primary PR: " + companion.body,
                companion.body.contains(event.getPullRequestUrl()));
        assertEquals(List.of(companion.htmlUrl), event.getCompanionPullRequestUrls());

        List<FakeComment> comments = github.commentsFor("acme/app");
        assertEquals("the primary PR gets one reciprocal comment", 1, comments.size());
        assertTrue("the comment must name the companion: " + comments.get(0).body,
                comments.get(0).body.contains(companion.htmlUrl));
    }

    /** An event with no pushes makes no request to the dependent repo. */
    @Test(timeout = 30000)
    public void noDependentPushCreatesNothing() {
        publisher.register("job-1", context(false));

        JobCompletionEvent event = JobCompletionEvent.success("job-1", "Primary only")
                .withGitInfo("feature/x", "abc", null, null, true);
        publisher.publish(event);

        assertTrue("no request may touch the dependent repo",
                github.requests.stream().noneMatch(r -> r.contains("widgets/lib")));
        assertTrue(event.getCompanionPullRequestUrls().isEmpty());
    }

    /** A dependent branch only brought up to date with its base has nothing to review, so it gets no PR. */
    @Test(timeout = 30000)
    public void branchWithOnlyBaseContentGetsNoCompanion() {
        publisher.register("job-1", context(false));

        JobCompletionEvent event = JobCompletionEvent.success("job-1", "Primary only")
                .withGitInfo("feature/x", "abc", null, null, true)
                .withDependentRepoPushes(List.of(
                        new DependentRepoPush(DEPENDENT_URL, "feature/x", "dep123", true)));
        publisher.publish(event);

        assertNotNull("the primary PR is still opened", event.getPullRequestUrl());
        assertTrue("no request may touch the dependent repo",
                github.requests.stream().noneMatch(r -> r.contains("widgets/lib")));
        assertTrue(event.getCompanionPullRequestUrls().isEmpty());
    }

    /**
     * With an open PR already on the dependent branch, publishing opens no new
     * PR, adds no comment, and reports the existing PR's URL.
     */
    @Test(timeout = 30000)
    public void existingCompanionPrIsReused() {
        FakePr existing = github.seedOpenPr("widgets/lib", "feature/x");
        publisher.register("job-1", context(false));

        JobCompletionEvent event = eventWithPush("abc", "dep123");
        publisher.publish(event);

        assertTrue("no companion PR may be created",
                github.requests.stream().noneMatch(r -> r.equals("POST /repos/widgets/lib/pulls")));
        assertTrue("no reciprocal comment may be added", github.commentsFor("acme/app").isEmpty());
        assertEquals(List.of(existing.htmlUrl), event.getCompanionPullRequestUrls());
    }

    /**
     * A reused open companion PR whose title and body are a stale
     * prompt-fallback (the shape the harness used to write: the same fallback
     * text for both) is rebuilt from its branch, so a truncated prompt title
     * does not stick to the PR forever.
     */
    @Test(timeout = 30000)
    public void reusedCompanionPrIsRetitledFromItsCommit() {
        FakePr existing = github.seedOpenPr("widgets/lib", "feature/x",
                "You are hunting for a real defect in this codebase...",
                "You are hunting for a real defect in this codebase...");
        github.messageByRef.put("dep123", "Move the helper into lib\n\nShared by both repos.");
        publisher.register("job-1", context(false));

        JobCompletionEvent event = eventWithPush("abc", "dep123");
        publisher.publish(event);

        assertTrue("no new companion PR may be created",
                github.requests.stream().noneMatch(r -> r.equals("POST /repos/widgets/lib/pulls")));
        assertEquals(List.of(existing.htmlUrl), event.getCompanionPullRequestUrls());
        FakePr refreshed = github.prByNumber(existing.number);
        assertEquals("Move the helper into lib", refreshed.title);
        assertTrue("the refreshed body comes from the commit",
                refreshed.body.contains("Shared by both repos."));
    }

    /**
     * When the reused companion PR's commits cannot be fetched (a transient
     * GitHub/API failure), the PR is left untouched: no PATCH is sent
     * and its existing title and body survive, rather than being overwritten
     * with the generic fallback description. A later completion refreshes it.
     */
    @Test(timeout = 30000)
    public void reusedCompanionPrIsNotClobberedWhenCommitFetchFails() {
        FakePr existing = github.seedOpenPr("widgets/lib", "feature/x",
                "A good human-authored title", "A good human-authored body");
        github.unfetchableRefs.add("dep123");
        publisher.register("job-1", context(false));

        JobCompletionEvent event = eventWithPush("abc", "dep123");
        publisher.publish(event);

        assertTrue("no PATCH may be sent when the commit message cannot be fetched",
                github.requests.stream().noneMatch(r -> r.startsWith("PATCH ")));
        assertEquals(List.of(existing.htmlUrl), event.getCompanionPullRequestUrls());
        FakePr untouched = github.prByNumber(existing.number);
        assertEquals("A good human-authored title", untouched.title);
        assertEquals("A good human-authored body", untouched.body);
    }

    /**
     * Once a reused companion PR's title and body match what its commit
     * derives, a later completion on the same commit sends no further PATCH,
     * so a correctly titled PR is not rewritten on every reuse.
     */
    @Test(timeout = 30000)
    public void reusedCompanionPrAlreadyCurrentIsNotPatchedAgain() {
        FakePr existing = github.seedOpenPr("widgets/lib", "feature/x",
                "Stale prompt title", "Stale prompt title");
        github.messageByRef.put("dep123", "Move the helper into lib\n\nShared by both repos.");

        publisher.register("job-1", context(false));
        JobCompletionEvent first = eventWithPush("abc", "dep123");
        publisher.publish(first);
        assertNotNull("a primary PR must be opened", first.getPullRequestUrl());
        long firstPatches = github.requests.stream().filter(r -> r.startsWith("PATCH ")).count();
        assertEquals("the stale PR is refreshed exactly once", 1L, firstPatches);
        String refreshedBody = github.prByNumber(existing.number).body;

        publisher.register("job-1", context(false));
        // The primary PR now exists, so the next completion arrives carrying it.
        JobCompletionEvent second = eventWithPush("abc", "dep123")
                .withPullRequestUrl(first.getPullRequestUrl());
        publisher.publish(second);

        long totalPatches = github.requests.stream().filter(r -> r.startsWith("PATCH ")).count();
        assertEquals("an already-current PR must not be patched again", 1L, totalPatches);
        assertEquals(List.of(existing.htmlUrl), second.getCompanionPullRequestUrls());
        assertEquals("Move the helper into lib", github.prByNumber(existing.number).title);
        assertEquals(refreshedBody, github.prByNumber(existing.number).body);
    }

    /** A branch that is not ahead of the default branch opens nothing. */
    @Test(timeout = 30000)
    public void branchEqualToDefaultCreatesNothing() {
        github.aheadBy = 0;
        publisher.register("job-1", context(false));

        JobCompletionEvent event = eventWithPush("abc", "dep123");
        publisher.publish(event);

        assertTrue("no companion PR may be created",
                github.requests.stream().noneMatch(r -> r.equals("POST /repos/widgets/lib/pulls")));
        assertTrue(event.getCompanionPullRequestUrls().isEmpty());
    }

    /**
     * A dependent-repo push with no {@code autoCreatePr} context still gets a
     * companion PR: the review and verification jobs that do most dependent-repo
     * pushing are not submitted with a primary-PR request, yet their pushes break
     * the dependent repo on merge just the same. Without a registered context the
     * companion is opened as a non-draft PR from a neutral fallback description.
     */
    @Test(timeout = 30000)
    public void companionOpenedWithoutAutoCreatePrContext() {
        // No register(...) call: the job did not request a primary pull request.
        // The dependent commit carries no message, so the companion title and
        // body must come from the neutral fallback, never the job's prompt.
        github.messageByRef.put("dep123", "");
        JobCompletionEvent event = eventWithPush("abc", "dep123");
        publisher.publish(event);

        List<FakePr> companions = github.prsFor("widgets/lib");
        assertEquals("a companion PR must be opened without an auto-PR context",
                1, companions.size());
        FakePr companion = companions.get(0);
        assertEquals("master", companion.base);
        assertFalse("the companion must not be a draft", companion.draft);
        // Title and body fall back to the neutral description, never the prompt.
        assertEquals("Dependent-repo companion change", companion.title);
        assertEquals("Dependent-repo companion change", companion.body);
        assertEquals(List.of(companion.htmlUrl), event.getCompanionPullRequestUrls());
    }

    /**
     * The exact missed case: a CI review/verification job (no {@code autoCreatePr}
     * context) pushes to a dependent repo and detects an already-open primary PR.
     * The companion PR must still be opened and cross-linked to the detected
     * primary. Previously nothing was opened, so once the primary merged the
     * dependent repo's default branch lost the change and stopped compiling.
     * Although no context carries the primary's owner/repo and token, both are
     * recovered from the detected primary PR URL, so the primary PR receives the
     * comment naming its companion; the companion itself never links back.
     */
    @Test(timeout = 30000)
    public void companionOpenedWithoutContextAndLinkedToDetectedPrimary() {
        github.messageByRef.put("dep123", "Move the helper into lib\n\nShared by both repos.");
        // No register(...) call: the primary PR already existed and was detected.
        JobCompletionEvent event = eventWithPush("abc", "dep123")
                .withPullRequestUrl("https://github.com/acme/app/pull/9");
        publisher.publish(event);

        List<FakePr> companions = github.prsFor("widgets/lib");
        assertEquals("a companion PR must be opened for the detected-primary case",
                1, companions.size());
        FakePr companion = companions.get(0);
        assertEquals("Move the helper into lib", companion.title);
        assertFalse("the companion body must not link the detected primary PR: " + companion.body,
                companion.body.contains("https://github.com/acme/app/pull/9"));
        assertEquals(List.of(companion.htmlUrl), event.getCompanionPullRequestUrls());

        List<FakeComment> comments = github.commentsFor("acme/app");
        assertEquals("the detected primary PR gets one reciprocal comment, "
                + "its owner/repo and token recovered from the PR URL", 1, comments.size());
        assertEquals("the comment lands on the detected primary PR number",
                9, comments.get(0).number);
        assertTrue("the reciprocal comment must name the companion: " + comments.get(0).body,
                comments.get(0).body.contains(companion.htmlUrl));
    }

    /**
     * An event that already carries a {@code pullRequestUrl} (the job detected
     * the primary PR) still gets its companion PR and the reciprocal comment.
     * Guards against nesting the companion step inside the primary-PR guard.
     */
    @Test(timeout = 30000)
    public void companionPrOpenedWhenPrimaryAlreadyExists() {
        github.messageByRef.put("dep123", "Move the helper into lib\n\nShared.");
        publisher.register("job-1", context(false));

        JobCompletionEvent event = eventWithPush("abc", "dep123")
                .withPullRequestUrl("https://github.com/acme/app/pull/9");
        publisher.publish(event);

        assertTrue("no new primary PR may be created",
                github.requests.stream().noneMatch(r -> r.equals("POST /repos/acme/app/pulls")));
        List<FakePr> companions = github.prsFor("widgets/lib");
        assertEquals(1, companions.size());
        assertEquals(List.of(companions.get(0).htmlUrl), event.getCompanionPullRequestUrls());
        assertEquals("https://github.com/acme/app/pull/9", event.getPullRequestUrl());

        List<FakeComment> comments = github.commentsFor("acme/app");
        assertEquals(1, comments.size());
        assertEquals(9, comments.get(0).number);
        assertTrue(comments.get(0).body.contains(companions.get(0).htmlUrl));
    }

    /**
     * A companion reused across a multi-pass branch — created, then a review
     * pass, a fix pass and a merge from the base — keeps the title describing
     * the original change, records every pass in its body, keeps a human's
     * edits to its title and body, and never links to or names the primary
     * repository, even when such a link was added to it before a refresh.
     */
    @Test(timeout = 30000)
    public void multiPassCompanionKeepsTitleRecordsPassesAndNeverLinksPrimary() {
        github.branchShas.clear();
        github.addCommit("c1aaaaaaaa", "Add the tag-provider API\n\nLets clients supply wave tags.");
        publisher.publish(passEvent("c1aaaaaaaa"));
        List<FakePr> companions = github.prsFor("widgets/lib");
        assertEquals("one companion PR is opened", 1, companions.size());
        FakePr companion = companions.get(0);
        assertEquals("Add the tag-provider API", companion.title);
        assertTrue(companion.body.contains("Lets clients supply wave tags."));
        assertTrue(companion.body.contains("`c1aaaaa` Add the tag-provider API"));
        assertNoPrimaryReference(companion);

        github.addCommit("c2bbbbbbbb", "Address review: validate tag names\n\nRejects empty names.");
        publisher.publish(passEvent("c2bbbbbbbb"));
        Assert.assertEquals("the review pass keeps the original title", "Add the tag-provider API", companion.title);
        assertTrue(companion.body.contains("`c1aaaaa` Add the tag-provider API"));
        assertTrue(companion.body.contains("`c2bbbbb` Address review: validate tag names"));
        assertNoPrimaryReference(companion);

        companion.title = "Tag-provider API for wave details";
        companion.body = "Merge this before the player fix.\n\n" + companion.body
                + "\n\nCompanion to the primary pull request: https://github.com/acme/app/pull/9"
                + "\nSee acme/app#9 for the consumer.";
        github.addCommit("c3cccccccc", "Fix checkstyle in AudioLibrary");
        publisher.publish(passEvent("c3cccccccc"));
        Assert.assertEquals("a human-edited title survives a fix pass",
                "Tag-provider API for wave details", companion.title);
        assertTrue("a human's body text survives: " + companion.body,
                companion.body.contains("Merge this before the player fix."));
        assertTrue(companion.body.contains("`c3ccccc` Fix checkstyle in AudioLibrary"));
        assertNoPrimaryReference(companion);

        github.addCommit("c4dddddddd", "Merge branch 'master' into feature/x", "c3cccccccc", "m0");
        publisher.publish(passEvent("c4dddddddd"));
        Assert.assertEquals("a merge pass never retitles the companion",
                "Tag-provider API for wave details", companion.title);
        assertTrue(companion.body.contains("Merge this before the player fix."));
        assertTrue(companion.body.contains("`c4ddddd` Merge branch 'master' into feature/x"));
        assertEquals("every pass is recorded once", 4,
                companion.body.lines().filter(line -> line.startsWith("- `c")).count());
        assertNoPrimaryReference(companion);

        assertEquals("still exactly one companion PR", 1, github.prsFor("widgets/lib").size());
        assertTrue("nothing is posted to the companion's conversation",
                github.commentsFor("widgets/lib").isEmpty());
        assertEquals("the primary PR is told about its companion once",
                1, github.commentsFor("acme/app").size());
    }

    /**
     * A companion opened before the pass record existed, retitled by the old
     * refresh to its latest pass and carrying the old primary-link line, gets
     * the original change's title back, a pass record, and no primary link.
     */
    @Test(timeout = 30000)
    public void legacyCompanionIsRetitledFromOriginalChangeAndUnlinked() {
        github.branchShas.clear();
        github.addCommit("c1aaaaaaaa", "Discard queued output on player stop\n\nSound ends at once.");
        github.addCommit("c2bbbbbbbb", "Bring AudioLibrary back under the file-length limit\n\nSplits it.");
        FakePr legacy = github.seedOpenPr("widgets/lib", "feature/x",
                "Bring AudioLibrary back under the file-length limit",
                "Splits it.\n\nCompanion to the primary pull request: https://github.com/acme/app/pull/9");

        publisher.publish(passEvent("c2bbbbbbbb"));

        assertEquals("Discard queued output on player stop", legacy.title);
        assertTrue(legacy.body.contains("Sound ends at once."));
        assertTrue(legacy.body.contains("`c2bbbbb` Bring AudioLibrary back under the file-length limit"));
        assertNoPrimaryReference(legacy);
    }

    /**
     * A companion whose title and body a human wrote keeps both, with the pass
     * record appended and any line linking the primary repository removed.
     */
    @Test(timeout = 30000)
    public void humanWrittenCompanionKeepsItsTextAndLosesThePrimaryLink() {
        FakePr human = github.seedOpenPr("widgets/lib", "feature/x", "Human title",
                "Human summary of the change.\nRelated: https://github.com/acme/app/pull/9");

        publisher.publish(passEvent("dep123"));

        assertEquals("Human title", human.title);
        assertTrue(human.body.contains("Human summary of the change."));
        assertTrue(human.body.contains("`dep123` Default subject"));
        assertNoPrimaryReference(human);
    }

    /**
     * A private product name in the dependent commit is redacted from a public
     * companion, while the comment on the primary pull request in the private
     * repository itself, which may name it, is still written.
     */
    @Test(timeout = 30000)
    public void privateProductNameIsRedactedFromPublicCompanion() {
        GitHubProxyHandler guarded = new GitHubProxyHandler(Map.of("acme", "tok", "widgets", "tok"),
                github.root(), new PrivateReferenceDetector(List.of("example-private-app"), List.of()));
        AutoPullRequestPublisher privatePublisher = new AutoPullRequestPublisher(guarded);
        github.messageByRef.put("dep123", "Port the example-private-app tag support\n\n"
                + "Needed by example-private-app.");

        privatePublisher.publish(eventWithPush("abc", "dep123")
                .withPullRequestUrl("https://github.com/acme/example-private-app/pull/3"));

        List<FakePr> companions = github.prsFor("widgets/lib");
        assertEquals(1, companions.size());
        assertFalse(companions.get(0).title, companions.get(0).title.contains("example-private-app"));
        assertFalse(companions.get(0).body, companions.get(0).body.contains("example-private-app"));
        assertEquals("the private primary PR still gets its comment",
                1, github.commentsFor("acme/example-private-app").size());
    }

    /**
     * Every write the controller makes is checked: a comment naming a private
     * product, or an update linking a private repository, is refused in a
     * public repository and never sent, and allowed in the private repository
     * itself.
     */
    @Test(timeout = 30000)
    public void controllerWritesNamingPrivateProductAreRefusedOutsideIt() {
        GitHubProxyHandler guarded = new GitHubProxyHandler(Map.of("acme", "tok", "widgets", "tok"),
                github.root(), new PrivateReferenceDetector(List.of("example-private-app"),
                        List.of("acme/internal-tools")));

        assertFalse(guarded.commentOnPullRequest("widgets/lib", 1,
                "Needed by example-private-app", "tok"));
        assertFalse(guarded.updatePullRequest("widgets/lib", 1, "Title",
                "See https://github.com/acme/internal-tools/pull/4", "tok"));
        assertTrue("a refused write never reaches GitHub; only the target's visibility is read",
                github.requests.stream().filter(r -> r.contains("widgets/lib"))
                        .allMatch("GET /repos/widgets/lib"::equals));
        assertTrue(guarded.commentOnPullRequest("acme/example-private-app", 1,
                "Needed by example-private-app", "tok"));
    }

    /**
     * A typed write is refused when its URL, not only its body, carries a
     * private reference: here an owner named like the private product.
     */
    @Test(timeout = 30000)
    public void controllerWriteWhoseUrlNamesPrivateProductIsRefused() {
        GitHubProxyHandler guarded = new GitHubProxyHandler(Map.of("acme", "tok", "widgets", "tok"),
                github.root(), new PrivateReferenceDetector(List.of("example-private-app"), List.of()));

        assertFalse(guarded.commentOnPullRequest("example-private-app/lib", 1, "Plain comment", "tok"));
        assertTrue("a refused write never reaches GitHub",
                github.requests.stream().noneMatch(r -> r.contains("example-private-app")));
        assertTrue(guarded.commentOnPullRequest("widgets/lib", 1, "Plain comment", "tok"));
    }

    /**
     * A branch longer than one page of GitHub's commit listing is read whole: a
     * new companion is titled from the oldest commit and records every pass up
     * to the head.
     */
    @Test(timeout = 30000)
    public void companionOnLongBranchIsDescribedFromEveryPage() {
        github.branchShas.clear();
        github.addCommit(longSha(0), "Original change\n\nWhat the branch does.");
        for (int i = 1; i < 150; i++) {
            github.addCommit(longSha(i), "Pass " + i);
        }

        publisher.publish(passEvent(longSha(149)));

        FakePr companion = github.prsFor("widgets/lib").get(0);
        assertEquals("Original change", companion.title);
        assertTrue(companion.body.contains("What the branch does."));
        assertTrue(companion.body.contains("Pass 149"));
        assertEquals("every pass is recorded", 150,
                companion.body.lines().filter(line -> line.startsWith("- `")).count());
    }

    /**
     * When a reused companion's commit listing stops short of the head (GitHub
     * lists at most 250 commits for a pull request), the history is incomplete
     * and the existing record is kept rather than rewritten from part of it.
     */
    @Test(timeout = 30000)
    public void truncatedPullRequestHistoryKeepsTheRecord() {
        github.branchShas.clear();
        github.addCommit("c1aaaaaaaa", "Add the tag-provider API\n\nLets clients supply wave tags.");
        publisher.publish(passEvent("c1aaaaaaaa"));
        FakePr companion = github.prsFor("widgets/lib").get(0);
        String recorded = companion.body;

        github.pullCommitLimit = 1;
        github.addCommit("c2bbbbbbbb", "Address review: validate tag names");
        publisher.publish(passEvent("c2bbbbbbbb"));

        assertEquals("Add the tag-provider API", companion.title);
        Assert.assertEquals("the record is not rewritten from a partial history", recorded, companion.body);
        assertFalse(companion.body.contains("c2bbbbb"));
    }

    /**
     * When the branch listing for a new companion does not hold the pushed head
     * (a race, or a listing cut short), the history is incomplete: the
     * companion is described from the head commit alone, not from the
     * commits that happened to be listed.
     */
    @Test(timeout = 30000)
    public void newCompanionIgnoresAHistoryWithoutTheHead() {
        github.branchShas.clear();
        github.addCommit("c1aaaaaaaa", "Unrelated listed change\n\nNot what was pushed.");
        github.messageByRef.put("c9zzzzzzzz", "Pushed change\n\nWhat the pass did.");

        publisher.publish(passEvent("c9zzzzzzzz"));

        FakePr companion = github.prsFor("widgets/lib").get(0);
        assertEquals("Pushed change", companion.title);
        assertTrue(companion.body, companion.body.contains("What the pass did."));
        assertFalse(companion.body, companion.body.contains("Unrelated listed change"));
        assertFalse(companion.body, companion.body.contains("Not what was pushed."));
    }

    /**
     * Builds a distinct commit SHA for a long branch.
     *
     * @param index the commit's position on the branch
     * @return the SHA
     */
    private static String longSha(int index) {
        return String.format("%07dabc", index);
    }

    /**
     * Asserts that a companion PR neither links nor names the primary
     * repository {@code acme/app}.
     *
     * @param pr the companion pull request
     */
    private void assertNoPrimaryReference(FakePr pr) {
        for (String text : List.of(pr.title, pr.body)) {
            assertFalse("no primary link: " + text, text.contains("github.com/acme"));
            assertFalse("no primary slug: " + text, text.contains("acme/app"));
            assertFalse("no primary-link line: " + text, text.contains("Companion to the primary"));
        }
    }

    /**
     * Builds a success event for one pass that pushed {@code depHash}, with a
     * detected primary PR.
     *
     * @param depHash the dependent-repo commit the pass pushed
     * @return the event
     */
    private JobCompletionEvent passEvent(String depHash) {
        return eventWithPush("abc", depHash).withPullRequestUrl("https://github.com/acme/app/pull/9");
    }

    /** Builds the auto-PR context for the primary repo. */
    private AutoPrContext context(boolean draft) {
        return new AutoPrContext(PRIMARY_URL, "master", "acme", "Primary work", draft);
    }

    /** Builds a success event carrying one dependent-repo push. */
    private JobCompletionEvent eventWithPush(String primaryHash, String depHash) {
        return JobCompletionEvent.success("job-1", "Primary work")
                .withGitInfo("feature/x", primaryHash, null, null, true)
                .withDependentRepoPushes(List.of(
                        new DependentRepoPush(DEPENDENT_URL, "feature/x", depHash, false)));
    }

    /** A pull request as the fake stored it. */
    private static final class FakePr {
        /** The {@code owner/repo} this PR belongs to. */
        private final String ownerRepo;
        /** The PR number. */
        private final int number;
        /** The head branch. */
        private final String head;
        /** The base branch. */
        private final String base;
        /** The PR title (mutable so a PATCH can refresh it). */
        private String title;
        /** The PR body (mutable so a PATCH can refresh it). */
        private String body;
        /** Whether the PR is open. */
        private final boolean open;
        /** Whether the PR was opened as a draft. */
        private final boolean draft;
        /** The PR's HTML URL. */
        private final String htmlUrl;

        /**
         * Stores one pull request.
         *
         * @param ownerRepo the {@code owner/repo}
         * @param number    the PR number
         * @param head      the head branch
         * @param base      the base branch
         * @param title     the PR title
         * @param body      the PR body
         * @param open      whether the PR is open
         * @param draft     whether the PR was opened as a draft
         * @param htmlUrl   the PR's HTML URL
         */
        private FakePr(String ownerRepo, int number, String head, String base,
                String title, String body, boolean open, boolean draft, String htmlUrl) {
            this.ownerRepo = ownerRepo;
            this.number = number;
            this.head = head;
            this.base = base;
            this.title = title;
            this.body = body;
            this.open = open;
            this.draft = draft;
            this.htmlUrl = htmlUrl;
        }
    }

    /** A comment as the fake stored it. */
    private static final class FakeComment {
        /** The {@code owner/repo} the commented PR belongs to. */
        private final String ownerRepo;
        /** The commented PR's number. */
        private final int number;
        /** The comment body. */
        private final String body;

        /**
         * Stores one comment.
         *
         * @param ownerRepo the commented PR's {@code owner/repo}
         * @param number    the commented PR's number
         * @param body      the comment body
         */
        private FakeComment(String ownerRepo, int number, String body) {
            this.ownerRepo = ownerRepo;
            this.number = number;
            this.body = body;
        }
    }

    /** An in-memory GitHub REST API sufficient for the companion-PR path. */
    private static final class FakeGitHub {
        /** The HTTP server. */
        private HttpServer server;
        /** Every request as {@code METHOD /path} (query stripped), in order. */
        private final List<String> requests = new ArrayList<>();
        /** Stored pull requests. */
        private final List<FakePr> prs = new ArrayList<>();
        /** Stored comments. */
        private final List<FakeComment> comments = new ArrayList<>();
        /** Commit messages by ref. */
        private final Map<String, String> messageByRef = new HashMap<>();
        /** Refs whose commit lookup fails (a transient GitHub/API error). */
        private final Set<String> unfetchableRefs = new HashSet<>();
        /** The dependent branch's commits beyond its base, oldest first. */
        private final List<String> branchShas = new ArrayList<>(List.of("dep123"));
        /** Explicit parents by SHA; a commit without an entry follows the previous one. */
        private final Map<String, List<String>> parentsBySha = new HashMap<>();
        /** The most commits a pull request's commit listing returns, as GitHub caps it. */
        private int pullCommitLimit = Integer.MAX_VALUE;
        /** The {@code ahead_by} every compare reports. */
        private int aheadBy = 3;
        /** The {@code default_branch} every repo reports. */
        private String defaultBranch = "master";
        /** Assigns PR numbers. */
        private final AtomicInteger nextNumber = new AtomicInteger(1);

        /** Binds the server to a free loopback port and starts it. */
        private void start() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        /** Stops the server. */
        private void stop() {
            server.stop(0);
        }

        /** Returns the API root the handler should be pointed at. */
        private String root() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        /**
         * Seeds an already-open pull request so reuse can be exercised.
         *
         * @param ownerRepo the {@code owner/repo}
         * @param head      the head branch
         * @return the seeded pull request
         */
        private FakePr seedOpenPr(String ownerRepo, String head) {
            return seedOpenPr(ownerRepo, head, "existing", "existing");
        }

        /**
         * Seeds an already-open pull request with a specific title and body.
         *
         * @param ownerRepo the {@code owner/repo}
         * @param head      the head branch
         * @param title     the PR title
         * @param body      the PR body
         * @return the seeded pull request
         */
        private FakePr seedOpenPr(String ownerRepo, String head, String title, String body) {
            int n = nextNumber.getAndIncrement();
            FakePr pr = new FakePr(ownerRepo, n, head, defaultBranch, title, body,
                    true, false, root() + "/" + ownerRepo + "/pull/" + n);
            prs.add(pr);
            return pr;
        }

        /**
         * Appends a commit to the dependent branch.
         *
         * @param sha     the commit SHA
         * @param message the commit message
         * @param parents explicit parents, or none to follow the previous commit
         */
        private void addCommit(String sha, String message, String... parents) {
            branchShas.add(sha);
            messageByRef.put(sha, message);
            if (parents.length > 0) {
                parentsBySha.put(sha, List.of(parents));
            }
        }

        /**
         * Serves one page of the dependent branch's commits as GitHub lists
         * them, honouring the {@code per_page} and {@code page} parameters.
         *
         * @param query the request query string, or {@code null}
         * @param limit the most commits the listing reaches, however many pages are read
         * @return the JSON array, or {@code null} when a commit is unfetchable
         */
        private String commitsJson(String query, int limit) {
            int perPage = queryInt(query, "per_page", 30);
            int listed = Math.min(limit, branchShas.size());
            int from = Math.min((queryInt(query, "page", 1) - 1) * perPage, listed);
            int to = Math.min(from + perPage, listed);
            StringBuilder sb = new StringBuilder("[");
            for (int i = from; i < to; i++) {
                String sha = branchShas.get(i);
                if (unfetchableRefs.contains(sha)) {
                    return null;
                }
                List<String> parents = parentsBySha.getOrDefault(sha,
                        List.of(i == 0 ? "base0" : branchShas.get(i - 1)));
                if (i > from) sb.append(",");
                sb.append("{\"sha\":").append(quote(sha)).append(",\"commit\":{\"message\":")
                        .append(quote(messageByRef.getOrDefault(sha, "Default subject\n\nDefault body.")))
                        .append("},\"parents\":[");
                for (int p = 0; p < parents.size(); p++) {
                    if (p > 0) sb.append(",");
                    sb.append("{\"sha\":").append(quote(parents.get(p))).append("}");
                }
                sb.append("]}");
            }
            return sb.append("]").toString();
        }

        /**
         * Reads an integer query parameter.
         *
         * @param query        the request query string, or {@code null}
         * @param name         the parameter name
         * @param defaultValue the value when the parameter is absent
         * @return the parameter's value
         */
        private static int queryInt(String query, String name, int defaultValue) {
            if (query != null) {
                for (String p : query.split("&")) {
                    if (p.startsWith(name + "=")) {
                        return Integer.parseInt(p.substring(name.length() + 1));
                    }
                }
            }
            return defaultValue;
        }

        /**
         * Returns the stored pull request with the given number.
         *
         * @param number the PR number
         * @return the matching pull request, or {@code null}
         */
        private FakePr prByNumber(int number) {
            for (FakePr pr : prs) {
                if (pr.number == number) return pr;
            }
            return null;
        }

        /**
         * Returns the pull requests stored for a repo.
         *
         * @param ownerRepo the {@code owner/repo}
         * @return the matching pull requests
         */
        private List<FakePr> prsFor(String ownerRepo) {
            List<FakePr> result = new ArrayList<>();
            for (FakePr pr : prs) {
                if (pr.ownerRepo.equals(ownerRepo)) result.add(pr);
            }
            return result;
        }

        /**
         * Returns the comments stored for a repo.
         *
         * @param ownerRepo the {@code owner/repo}
         * @return the matching comments
         */
        private List<FakeComment> commentsFor(String ownerRepo) {
            List<FakeComment> result = new ArrayList<>();
            for (FakeComment c : comments) {
                if (c.ownerRepo.equals(ownerRepo)) result.add(c);
            }
            return result;
        }

        /** Records the request and writes the routed reply. */
        private void handle(HttpExchange exchange) throws IOException {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            requests.add(method + " " + path);
            String reply = route(exchange, method, path);
            int status = reply == null ? 404 : (method.equals("POST") ? 201 : 200);
            byte[] bytes = (reply == null ? "{}" : reply).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        /**
         * Routes a request to the right in-memory response, or {@code null} for
         * an unknown path.
         *
         * @param exchange the HTTP exchange
         * @param method   the request method
         * @param path     the request path
         * @return the JSON reply, or {@code null} for a 404
         */
        private String route(HttpExchange exchange, String method, String path) throws IOException {
            // /repos/{o}/{r}/...
            String rest = path.substring("/repos/".length());
            String[] seg = rest.split("/");
            String ownerRepo = seg[0] + "/" + seg[1];

            if (seg.length == 2 && method.equals("GET")) {
                return "{\"default_branch\":\"" + defaultBranch + "\"}";
            }
            if (seg.length >= 3 && seg[2].equals("compare")) {
                String commits = commitsJson(exchange.getRequestURI().getQuery(), Integer.MAX_VALUE);
                return "{\"ahead_by\":" + aheadBy + ",\"commits\":" + (commits == null ? "[]" : commits) + "}";
            }
            if (seg.length >= 5 && seg[2].equals("pulls") && seg[4].equals("commits")) {
                return commitsJson(exchange.getRequestURI().getQuery(), pullCommitLimit);
            }
            if (seg.length >= 3 && seg[2].equals("commits")) {
                String ref = seg[3];
                if (unfetchableRefs.contains(ref)) {
                    return null;
                }
                String message = messageByRef.getOrDefault(ref, "Default subject\n\nDefault body.");
                return "{\"commit\":{\"message\":" + quote(message) + "}}";
            }
            if (seg.length >= 3 && seg[2].equals("pulls") && method.equals("GET")) {
                return pullsListing(ownerRepo, exchange.getRequestURI().getQuery());
            }
            if (seg.length >= 3 && seg[2].equals("pulls") && method.equals("POST")) {
                return createPull(ownerRepo, body(exchange));
            }
            if (seg.length >= 4 && seg[2].equals("pulls") && seg[3].matches("\\d+")
                    && method.equals("PATCH")) {
                return updatePull(ownerRepo, Integer.parseInt(seg[3]), body(exchange));
            }
            if (seg.length >= 4 && seg[2].equals("issues") && seg[3].matches("\\d+")) {
                comments.add(new FakeComment(ownerRepo, Integer.parseInt(seg[3]),
                        MAPPER.readTree(body(exchange)).path("body").asText("")));
                return "{\"id\":1}";
            }
            return null;
        }

        /**
         * Serves the pull-request listing for a repo, filtered by the
         * {@code head=} query parameter when present.
         *
         * @param ownerRepo the {@code owner/repo}
         * @param query     the request query string, or {@code null}
         * @return the JSON array of matching pull requests
         */
        private String pullsListing(String ownerRepo, String query) {
            String head = null;
            if (query != null) {
                for (String p : query.split("&")) {
                    if (p.startsWith("head=")) {
                        String value = URLDecoder.decode(
                                p.substring("head=".length()), StandardCharsets.UTF_8);
                        int colon = value.indexOf(':');
                        head = colon >= 0 ? value.substring(colon + 1) : value;
                    }
                }
            }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (FakePr pr : prs) {
                if (!pr.ownerRepo.equals(ownerRepo)) continue;
                if (head != null && !head.equals(pr.head)) continue;
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"number\":").append(pr.number)
                        .append(",\"state\":\"").append(pr.open ? "open" : "closed")
                        .append("\",\"html_url\":").append(quote(pr.htmlUrl))
                        .append(",\"title\":").append(quote(pr.title))
                        .append(",\"body\":").append(quote(pr.body))
                        .append(",\"head\":{\"ref\":").append(quote(pr.head)).append("}}");
            }
            return sb.append("]").toString();
        }

        /**
         * Stores a newly-created pull request and returns its creation response.
         *
         * @param ownerRepo the {@code owner/repo}
         * @param body      the create-PR request body
         * @return the JSON creation response
         */
        private String createPull(String ownerRepo, String body) throws IOException {
            JsonNode node = MAPPER.readTree(body);
            int n = nextNumber.getAndIncrement();
            String url = root() + "/" + ownerRepo + "/pull/" + n;
            prs.add(new FakePr(ownerRepo, n, node.path("head").asText(""),
                    node.path("base").asText(""), node.path("title").asText(""),
                    node.path("body").asText(""), true, node.path("draft").asBoolean(false), url));
            return "{\"number\":" + n + ",\"html_url\":" + quote(url) + "}";
        }

        /**
         * Applies a PATCH to a stored pull request's title and body.
         *
         * @param ownerRepo the {@code owner/repo}
         * @param number    the PR number
         * @param body      the update request body
         * @return the JSON response, or {@code null} when the PR is unknown
         */
        private String updatePull(String ownerRepo, int number, String body) throws IOException {
            JsonNode node = MAPPER.readTree(body);
            for (FakePr pr : prs) {
                if (pr.ownerRepo.equals(ownerRepo) && pr.number == number) {
                    if (node.has("title")) pr.title = node.path("title").asText(pr.title);
                    if (node.has("body")) pr.body = node.path("body").asText(pr.body);
                    return "{\"number\":" + number + ",\"html_url\":" + quote(pr.htmlUrl) + "}";
                }
            }
            return null;
        }

        /** Reads the request body as a UTF-8 string. */
        private static String body(HttpExchange exchange) throws IOException {
            return new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        }

        /** JSON-quotes a string value. */
        private static String quote(String value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
