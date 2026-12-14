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

package io.flowtree.github;

import io.flowtree.PrivateLinkIncident;
import io.flowtree.PrivateReferenceDetector;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that {@link GitHubWriteGuard} applies the one-way rule for dependent
 * repositories from the repositories' real visibility, with no private
 * repository configured: a public dependent repository's pull request, comment
 * or reply may not reference the private primary repository, while the primary
 * repository's pull request may name the dependent one. Every repository name
 * here is an invented placeholder.
 */
public class GitHubWriteGuardTest extends TestSuiteBase {

    /** The private primary repository. */
    private static final String PRIMARY = "example-org/closed-app";

    /** The public dependent repository. */
    private static final String DEPENDENT = "example-org/open-lib";

    /** The visibility GitHub would report for each placeholder repository. */
    private static final Map<String, Boolean> VISIBILITY = Map.of(PRIMARY, true, DEPENDENT, false);

    /** The repositories the guard asked GitHub about, in order. */
    private final List<String> lookups = new ArrayList<>();

    /**
     * Returns a guard with no configured private repository, whose visibility
     * is read from {@link #VISIBILITY} and recorded in {@link #lookups}.
     *
     * @return the guard
     */
    private GitHubWriteGuard guard() {
        return guard(new PrivateReferenceDetector(List.of(), List.of()));
    }

    /**
     * Returns a guard over {@code configured}, whose visibility is read from
     * {@link #VISIBILITY} and recorded in {@link #lookups}.
     *
     * @param configured the configured private repositories and products
     * @return the guard
     */
    private GitHubWriteGuard guard(PrivateReferenceDetector configured) {
        return new GitHubWriteGuard(configured,
                new RepositoryVisibility(repository -> {
                    lookups.add(repository);
                    return Optional.ofNullable(VISIBILITY.get(repository));
                }));
    }

    /** A dependent pull request body linking the private primary pull request is refused. */
    @Test(timeout = 10000)
    public void dependentBodyLinkingPrivatePrimaryIsRefused() {
        List<String> matched = guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "{\"body\":\"Needed by https://github.com/" + PRIMARY + "/pull/7\"}");
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
    }

    /** A dependent comment carrying an {@code owner/repo#N} reference to the private primary is refused. */
    @Test(timeout = 10000)
    public void dependentCommentWithIssueReferenceToPrivatePrimaryIsRefused() {
        List<String> matched = guard().refusal("test", "POST",
                "https://api.github.com/repos/" + DEPENDENT + "/issues/3/comments",
                "{\"body\":\"Lands with " + PRIMARY + "#7\"}");
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
    }

    /**
     * A protocol-relative link to the private primary pull request, valid in
     * Markdown and HTML, is refused by GitHub's report of its visibility.
     */
    @Test(timeout = 10000)
    public void dependentBodyWithProtocolRelativeLinkToPrivatePrimaryIsRefused() {
        List<String> matched = guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "{\"body\":\"Needed by [the primary](//github.com/" + PRIMARY + "/pull/7)\"}");
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
        assertTrue("the primary's visibility was looked up", lookups.contains(PRIMARY));
    }

    /** The private primary pull request may name the dependent pull request. */
    @Test(timeout = 10000)
    public void primaryNamingDependentIsAllowed() {
        List<String> matched = guard().refusal("test", "POST",
                "/repos/" + PRIMARY + "/issues/7/comments",
                "{\"body\":\"Companion: https://github.com/" + DEPENDENT + "/pull/3\"}");
        assertTrue(matched.isEmpty());
        Assert.assertEquals("a write to a private repository needs no reference lookups",
                List.of(PRIMARY), lookups);
    }

    /** A public repository naming a public repository, or itself, is allowed. */
    @Test(timeout = 10000)
    public void publicReferencesAreAllowed() {
        GitHubWriteGuard guard = guard();
        assertTrue(guard.refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "See https://github.com/" + DEPENDENT + "/pull/2 and " + DEPENDENT + "#1").isEmpty());
        assertFalse("a write never looks up the repository it is written to twice",
                lookups.stream().filter(DEPENDENT::equals).count() > 1);
    }

    /**
     * A link to the private primary embedded in the query of a link to a public
     * repository is found and refused, not hidden inside the outer link.
     */
    @Test(timeout = 10000)
    public void privateLinkEmbeddedInAnotherLinkIsRefused() {
        List<String> matched = guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "{\"body\":\"See https://github.com/" + DEPENDENT + "/pull/2?from=https://github.com/"
                        + PRIMARY + "/pull/7\"}");
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
    }

    /**
     * A link to a public repository whose path climbs with {@code ..} segments
     * into a private one is refused: the repository the path resolves to is
     * looked up, not only the one written first.
     */
    @Test(timeout = 10000)
    public void privateRepositoryReachedThroughDotSegmentsIsRefused() {
        List<String> matched = guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "{\"body\":\"See https://github.com/" + DEPENDENT + "/../../" + PRIMARY + "/pull/7\"}");
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
        assertTrue(lookups.toString(), lookups.contains(PRIMARY));
    }

    /**
     * A configured private repository embedded in a link to a public one is
     * refused from the configuration alone, without asking GitHub about it, so
     * a repository whose visibility GitHub does not report still cannot escape.
     */
    @Test(timeout = 10000)
    public void configuredRepositoryEmbeddedInAnotherLinkIsRefused() {
        List<String> matched = guard(new PrivateReferenceDetector(List.of("closed-tool"), List.of())).refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "{\"body\":\"See https://github.com/" + DEPENDENT + "/pull/2?from=https://github.com/"
                        + "other-org/closed-tool/pull/7\"}");
        assertTrue(matched.toString(), matched.contains(PrivateReferenceDetector.REPOSITORY_LINK));
        Assert.assertEquals(List.of(DEPENDENT), lookups);
    }

    /** A repository whose visibility GitHub does not report is not treated as private. */
    @Test(timeout = 10000)
    public void unknownVisibilityIsNotPrivate() {
        assertTrue(guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "Ported from https://github.com/example-org/vanished/pull/1").isEmpty());
    }

    /** A write naming many repositories looks up no more than the cap. */
    @Test(timeout = 10000)
    public void lookupsPerWriteAreCapped() {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS + 10; i++) {
            body.append("https://github.com/example-org/repo").append(i).append("/pull/1\n");
        }
        guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls", body.toString());
        Assert.assertEquals("the target plus at most the cap of referenced repositories",
                GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS + 1, lookups.size());
    }

    /**
     * Returns a body of {@code count} links to distinct repositories whose
     * visibility GitHub does not report.
     *
     * @param count how many decoy links to write
     * @return the body
     */
    private static String decoys(int count) {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < count; i++) {
            body.append("https://github.com/example-org/decoy").append(i).append("/pull/1\n");
        }
        return body.toString();
    }

    /**
     * A private reference placed after the cap's worth of decoy references is
     * not forwarded: the write is refused as unchecked, and answered with a
     * message that says so rather than claiming a private repository was named.
     */
    @Test(timeout = 10000)
    public void privateReferencePastTheCapIsNotForwarded() {
        GitHubWriteGuard guard = guard();
        List<String> matched = guard.refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                decoys(GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS) + "Lands with " + PRIMARY + "#7");
        Assert.assertEquals(List.of(GitHubWriteGuard.UNCHECKED_REFERENCES), matched);
        assertTrue(guard.blockMessage(matched).contains("visibility has not been checked"));
        assertFalse(lookups.contains(PRIMARY));
    }

    /** Exactly the cap's worth of unknown references is checked in full and allowed. */
    @Test(timeout = 10000)
    public void referencesUpToTheCapAreAllowed() {
        assertTrue(guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                decoys(GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS)).isEmpty());
    }

    /**
     * A cached status that expires between the guard reading the cache and
     * acting on it costs no uncounted lookup: every decoy here is cached as
     * public, and the clock moves on with every read so the first decoy is
     * fresh when it is read and expired one read later. The referenced
     * repositories looked up stay within the cap.
     */
    @Test(timeout = 10000)
    public void entryExpiringDuringTheCheckCostsNoUncountedLookup() {
        long ttl = Duration.ofMinutes(5).toNanos();
        AtomicLong now = new AtomicLong();
        AtomicLong step = new AtomicLong();
        RepositoryVisibility visibility = new RepositoryVisibility(repository -> {
            lookups.add(repository);
            return Optional.of(PRIMARY.equals(repository));
        }, Duration.ofNanos(ttl), () -> now.getAndAdd(step.get()), RepositoryVisibility.DEFAULT_MAX_ENTRIES);
        String body = decoys(GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS + 10);
        assertFalse(visibility.isPrivate(DEPENDENT));
        PrivateReferenceDetector.referencedRepositories(body).forEach(visibility::isPrivate);
        lookups.clear();

        now.set(ttl - 2);
        step.set(1);
        List<String> matched = new GitHubWriteGuard(new PrivateReferenceDetector(List.of(), List.of()), visibility)
                .refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls", body);
        Assert.assertEquals(List.of(GitHubWriteGuard.UNCHECKED_REFERENCES), matched);
        Assert.assertEquals(GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS, lookups.size());
        assertFalse("the decoy that was fresh when read is not looked up", lookups.contains("example-org/decoy0"));
    }

    /**
     * A repository whose status is cached costs no lookup, so a private
     * reference already known is found even behind the cap's worth of decoys.
     */
    @Test(timeout = 10000)
    public void cachedPrivateReferenceIsFoundPastTheCap() {
        GitHubWriteGuard guard = guard();
        assertFalse(guard.refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "Lands with " + PRIMARY + "#7").isEmpty());
        List<String> matched = guard.refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "Lands with " + PRIMARY + "#7\n" + decoys(GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS + 5));
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
    }

    /**
     * A refusal caused only by a repository GitHub reports as private, which no
     * configured list names, is recorded without that repository's name: the
     * URL in the incident keeps the target and loses the private reference.
     */
    @Test(timeout = 10000)
    public void visibilityDerivedRefusalIsRecordedRedacted() {
        List<String> alerts = new ArrayList<>();
        PrivateLinkIncident.installAlertSink(alerts::add);
        try {
            String url = "/repos/" + DEPENDENT + "/pulls?ref=https://github.com/" + PRIMARY + "/pull/7";
            Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK),
                    guard().refusal("test", "POST", url, url));
        } finally {
            PrivateLinkIncident.installAlertSink(null);
        }
        Assert.assertEquals(1, alerts.size());
        assertTrue(alerts.get(0).contains("/repos/" + DEPENDENT + "/pulls?ref=https://github.com/"
                + PrivateReferenceDetector.REDACTION + "/pull/7"));
        assertFalse(alerts.get(0).contains("closed-app"));
    }

    /**
     * The target repository is read only from a request path that begins with
     * {@code /repos/{owner}/{repo}}, after an optional scheme and host. The
     * segment in a query, in a later path segment, or behind a dot segment
     * names no target.
     */
    @Test(timeout = 10000)
    public void targetRepositoryIsReadOnlyFromTheStartOfThePath() {
        Assert.assertEquals(PRIMARY, GitHubWriteGuard.targetRepository("/repos/" + PRIMARY));
        Assert.assertEquals(PRIMARY, GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "/pulls?state=open"));
        Assert.assertEquals(PRIMARY, GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "#frag"));
        Assert.assertEquals(PRIMARY,
                GitHubWriteGuard.targetRepository("https://api.github.com/repos/" + PRIMARY + "/issues/3/comments"));
        Assert.assertNull(GitHubWriteGuard.targetRepository(null));
        Assert.assertNull(GitHubWriteGuard.targetRepository(""));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/example-org"));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/markdown?next=/repos/" + PRIMARY));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/markdown#/repos/" + PRIMARY));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/gists/1/repos/" + PRIMARY));
        Assert.assertNull(GitHubWriteGuard.targetRepository("https://api.github.com/markdown?r=/repos/" + PRIMARY));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "/../../../markdown"));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "/%2e%2E/x"));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/example-org/.."));
    }

    /**
     * A write to a non-repository route whose query names the private primary
     * repository is not exempted as a write to that repository: its text is
     * still checked, and a link to the private repository is refused.
     */
    @Test(timeout = 10000)
    public void privateRepositoryInQueryDoesNotExemptTheWrite() {
        String url = "/markdown?next=/repos/" + PRIMARY;
        List<String> matched = guard().refusal("test", "POST", url,
                url + "\n{\"text\":\"See https://github.com/" + PRIMARY + "/pull/7\"}");
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
    }

    /**
     * A dot-segment path that starts at the private primary repository but may
     * resolve elsewhere is not exempted either.
     */
    @Test(timeout = 10000)
    public void dotSegmentPathDoesNotExemptTheWrite() {
        String url = "/repos/" + PRIMARY + "/../../../markdown";
        List<String> matched = guard(new PrivateReferenceDetector(List.of("closed-tool"), List.of()))
                .refusal("test", "POST", url, url + "\n{\"text\":\"closed-tool ships soon\"}");
        assertTrue(matched.contains(PrivateReferenceDetector.PRODUCT_NAME));
    }

    /**
     * Dot segments delimited by backslashes or by percent-encoded separators
     * may also resolve to another route, so such a path names no target and a
     * write along it is still checked in full.
     */
    @Test(timeout = 10000)
    public void backslashDotSegmentPathDoesNotExemptTheWrite() {
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "/..%5c..%5cpublic/open-lib/pulls/3"));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "/..%5C%2e%2e%5Cmarkdown"));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "\\..\\..\\markdown"));
        Assert.assertNull(GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "/..%2f..%2fmarkdown"));
        Assert.assertEquals(PRIMARY, GitHubWriteGuard.targetRepository("/repos/" + PRIMARY + "/pulls/..x"));

        String url = "/repos/" + PRIMARY + "/..%5c..%5cpublic/open-lib/pulls/3";
        List<String> matched = guard().refusal("test", "POST", url,
                url + "\n{\"body\":\"See https://github.com/" + PRIMARY + "/pull/7\"}");
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
    }

    /**
     * An issue reference that appears before many URLs is checked before them,
     * so it cannot be pushed past the cap by later links.
     */
    @Test(timeout = 10000)
    public void earlyIssueReferenceIsCheckedBeforeLaterLinks() {
        List<String> matched = guard().refusal("test", "POST", "/repos/" + DEPENDENT + "/pulls",
                "Lands with " + PRIMARY + "#7\n" + decoys(GitHubWriteGuard.MAX_VISIBILITY_LOOKUPS + 5));
        Assert.assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), matched);
        Assert.assertEquals(List.of(DEPENDENT, PRIMARY), lookups);
    }
}
