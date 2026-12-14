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

package io.flowtree;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests {@link PrivateReferenceDetector} with invented placeholder names: a
 * product {@code example-private-app}, a capitalised product {@code Lantern},
 * and a listed repository {@code acme/internal-tools}.
 */
public class PrivateReferenceDetectorTest extends TestSuiteBase {

    /** The detector under test. */
    private final PrivateReferenceDetector detector = new PrivateReferenceDetector(
            List.of("example-private-app", "Lantern"), List.of("acme/internal-tools"));

    /** A product name is found as a whole word, in any case when configured in lower case. */
    @Test(timeout = 10000)
    public void productNamesAreFoundAsWholeWords() {
        assertEquals(List.of(PrivateReferenceDetector.PRODUCT_NAME),
                detector.scan("Needed by Example-Private-App for its tag support."));
        assertTrue(detector.scan("an example-private-application").isEmpty());
        assertEquals(List.of(PrivateReferenceDetector.PRODUCT_NAME), detector.scan("Lantern needs it"));
        assertTrue("a capitalised name matches only as written",
                detector.scan("hang a lantern").isEmpty());
    }

    /** GitHub links and slugs of a private repository are found, in every URL form. */
    @Test(timeout = 10000)
    public void privateRepositoryLinksAreFound() {
        for (String text : List.of("https://github.com/acme/internal-tools/pull/4",
                "git@github.com:acme/internal-tools.git",
                "https://api.github.com/repos/acme/internal-tools/pulls/4",
                "see acme/internal-tools#4")) {
            assertTrue(text, detector.scan(text).contains(PrivateReferenceDetector.REPOSITORY_LINK));
        }
        assertTrue("a repository named like a product is private",
                detector.scan("https://github.com/someone/example-private-app/pull/1")
                        .contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertTrue("a public repository link is not private",
                detector.scan("https://github.com/widgets/lib/pull/7").isEmpty());
    }

    /**
     * A bare slug of a repository named like a product is found and redacted
     * under any owner and in any case, while a longer path ending in the
     * product's name, or an ordinary word, is not taken for one.
     */
    @Test(timeout = 10000)
    public void productNamedRepositorySlugsAreFound() {
        for (String text : List.of("see acme/lantern#4", "See Someone/Lantern.", "acme/example-private-app")) {
            assertTrue(text, detector.scan(text).contains(PrivateReferenceDetector.REPOSITORY_LINK));
            String redacted = detector.redact(text);
            assertTrue(redacted, detector.scan(redacted).isEmpty());
            assertTrue(redacted, redacted.contains(PrivateReferenceDetector.REDACTION));
        }
        assertTrue(detector.scan("docs/guides/lantern/setup.md").isEmpty());
        assertTrue(detector.scan("acme/lanterns and a lantern").isEmpty());
        Assert.assertEquals("a public slug is left alone", "see widgets/lib#7", detector.redact("see widgets/lib#7"));
    }

    /**
     * A relative path shaped like a slug is not taken for a product-named
     * repository unless something marks it as one: an issue reference, the
     * owner of a listed repository, or the product name written as it matches.
     */
    @Test(timeout = 10000)
    public void slugShapedPathsAreNotTakenForProductRepositories() {
        for (String text : List.of("see assets/lantern", "src/lantern.", "Copy src/LANTERN here")) {
            assertTrue(text, detector.scan(text).isEmpty());
            assertEquals(text, detector.redact(text));
        }
        assertTrue(detector.scan("Fixes widgets/lantern#12")
                .contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertEquals("Fixes " + PrivateReferenceDetector.REDACTION + " now",
                detector.redact("Fixes widgets/lantern#12 now"));
        assertTrue("the owner of a listed repository marks a slug",
                detector.scan("ACME/LANTERN").contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertTrue("the name as written marks a slug",
                detector.scan("assets/Lantern").contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertTrue("a lower-case product matches in any case",
                detector.scan("assets/Example-Private-App").contains(PrivateReferenceDetector.REPOSITORY_LINK));
    }

    /** A GitHub URL is recognised only at the GitHub host itself, not inside another host's name. */
    @Test(timeout = 10000)
    public void githubUrlsRequireAHostBoundary() {
        assertFalse(detector.isPrivateRepository("https://notgithub.com/acme/internal-tools"));
        assertFalse(detector.isPrivateRepository("https://github.com.evil.example/acme/internal-tools"));
        assertFalse(detector.scanFor("https://notgithub.com/acme/internal-tools", "Needed by Lantern").isEmpty());
        assertTrue(detector.isPrivateRepository("https://www.github.com/acme/internal-tools"));
        assertTrue(detector.isPrivateRepository("git@github.com:acme/internal-tools.git"));
    }

    /**
     * A target that is neither a GitHub URL nor a bare slug names no private
     * repository, even when its last segment is a product name, so writes to it are checked.
     */
    @Test(timeout = 10000)
    public void nonGitHubTargetsAreNeverPrivate() {
        assertFalse(detector.isPrivateRepository("https://notgithub.example/acme/example-private-app"));
        assertFalse(detector.isPrivateRepository("https://gitlab.example/acme/internal-tools"));
        assertFalse(detector.isPrivateRepository("some/path/example-private-app"));
        assertFalse(detector.isPrivateRepository("example-private-app"));
        assertFalse(detector.scanFor("https://notgithub.example/acme/example-private-app",
                "Needed by Lantern").isEmpty());
        assertEquals(detector.redact("Needed by Lantern"),
                detector.redactFor("https://notgithub.example/acme/example-private-app", "Needed by Lantern"));
        assertTrue(detector.isPrivateRepository("https://api.github.com/repos/someone/example-private-app"));
        assertTrue(detector.isPrivateRepository("someone/Example-Private-App.git"));
    }

    /**
     * A target on another host that embeds a GitHub URL of a private repository
     * in its path is not that repository, so writes to it are still checked.
     */
    @Test(timeout = 10000)
    public void embeddedGitHubUrlDoesNotMakeATargetPrivate() {
        String embedded = "https://evil.example/https://github.com/acme/internal-tools";
        assertFalse(detector.isPrivateRepository(embedded));
        assertFalse(detector.isPrivateRepository("see https://github.com/acme/internal-tools"));
        assertFalse(detector.isPrivateRepository("https://evil.example/git@github.com:someone/example-private-app"));
        assertFalse(detector.scanFor(embedded, "Needed by Lantern").isEmpty());
        assertEquals(detector.redact("Needed by Lantern"), detector.redactFor(embedded, "Needed by Lantern"));
        assertTrue(detector.isPrivateRepository("  https://github.com/acme/internal-tools/pull/3"));
        assertTrue(detector.isPrivateRepository("git@github.com:someone/example-private-app.git"));
    }

    /**
     * A credentialed remote of a private repository is that repository, but a
     * URL whose host is not GitHub is not, even with GitHub in its userinfo.
     */
    @Test(timeout = 10000)
    public void credentialedRemotesOfAPrivateRepositoryArePrivate() {
        String remote = "https://x-access-token:secret@github.com/acme/internal-tools.git";
        assertTrue(detector.isPrivateRepository(remote));
        assertTrue(detector.isPrivateRepository("https://user@github.com/someone/example-private-app"));
        assertTrue(detector.isPrivateRepository("ssh://git@github.com/acme/internal-tools.git"));
        assertTrue(detector.scanFor(remote, "Needed by Lantern").isEmpty());
        assertEquals("Needed by Lantern", detector.redactFor(remote, "Needed by Lantern"));
        assertFalse(detector.isPrivateRepository("https://user:token@github.com/widgets/lib.git"));
        assertFalse(detector.isPrivateRepository("https://github.com@evil.example/acme/internal-tools"));
        assertFalse(detector.isPrivateRepository("https://user@notgithub.com/acme/internal-tools"));
        assertTrue(detector.scan("clone https://user:token@github.com/acme/internal-tools.git")
                .contains(PrivateReferenceDetector.REPOSITORY_LINK));
    }

    /** A write to a private repository itself may reference it. */
    @Test(timeout = 10000)
    public void writesToAPrivateRepositoryAreNotChecked() {
        assertTrue(detector.isPrivateRepository("acme/internal-tools"));
        assertTrue(detector.isPrivateRepository("https://github.com/acme/example-private-app.git"));
        assertFalse(detector.isPrivateRepository("widgets/lib"));
        assertTrue(detector.scanFor("acme/internal-tools", "Needed by Lantern").isEmpty());
        assertFalse(detector.scanFor("widgets/lib", "Needed by Lantern").isEmpty());
        assertFalse("an unknown target is checked", detector.scanFor(null, "Needed by Lantern").isEmpty());
    }

    /** Redaction removes every private reference and leaves public text alone. */
    @Test(timeout = 10000)
    public void redactionRemovesEveryReference() {
        String redacted = detector.redact("Port Lantern support; see "
                + "https://github.com/acme/internal-tools/pull/4 and https://github.com/widgets/lib/pull/7");
        assertTrue(detector.scan(redacted).isEmpty());
        assertTrue(redacted, redacted.contains("https://github.com/widgets/lib/pull/7"));
        assertTrue(redacted, redacted.contains(PrivateReferenceDetector.REDACTION));
        Assert.assertEquals("clean text is unchanged", "Plain text", detector.redact("Plain text"));
    }

    /** Redaction for a target leaves text bound for a private repository alone and redacts the rest. */
    @Test(timeout = 10000)
    public void redactionForATargetExemptsPrivateRepositories() {
        String text = "Needed by Lantern";
        assertEquals(text, detector.redactFor("acme/internal-tools", text));
        assertEquals(detector.redact(text), detector.redactFor("widgets/lib", text));
        Assert.assertEquals("an unknown target is redacted", detector.redact(text), detector.redactFor(null, text));
        assertEquals("", detector.redactFor("acme/internal-tools", null));
    }

    /** Without configuration nothing is private. */
    @Test(timeout = 10000)
    public void anUnconfiguredDetectorFindsNothing() {
        PrivateReferenceDetector empty = new PrivateReferenceDetector(List.of(), List.of(" "));
        assertFalse(empty.isConfigured());
        assertTrue(empty.scan("example-private-app https://github.com/acme/internal-tools").isEmpty());
        assertEquals(List.of("a", "b"), PrivateReferenceDetector.parseList(" a, ,b "));
    }

    /**
     * Referenced repositories come back in order of first appearance, with URLs
     * and {@code owner/repo#N} references interleaved by position, lower-cased,
     * without a {@code .git} suffix and without duplicates.
     */
    @Test(timeout = 10000)
    public void referencedRepositoriesFollowTextOrder() {
        String text = "Lands with Acme/First#3, see https://github.com/acme/second/pull/1,"
                + " then https://github.com/acme/first.git and acme/third#9";
        assertEquals(List.of("acme/first", "acme/second", "acme/third"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(text)));
    }

    /**
     * A GitHub URL embedded in the query or fragment of another GitHub URL is a
     * reference of its own, not part of the outer link.
     */
    @Test(timeout = 10000)
    public void embeddedGitHubUrlsAreReferences() {
        assertEquals(List.of("acme/lib", "acme/hidden", "acme/other"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/acme/lib/pulls?see=https://github.com/acme/hidden/pull/7"
                                + "#https://api.github.com/repos/acme/other")));
    }

    /**
     * A protocol-relative or scheme-less GitHub link, as Markdown and HTML allow,
     * is a reference like a full URL, while a host that merely ends in
     * {@code github.com} is not.
     */
    @Test(timeout = 10000)
    public void protocolRelativeGitHubUrlsAreReferences() {
        assertEquals(List.of("acme/closed-app", "acme/second", "acme/third"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "[pr](//github.com/acme/closed-app/pull/7) <a href=\"//www.github.com/acme/second\">"
                                + " github.com/acme/third //notgithub.com/acme/fourth")));
    }

    /** Text with no URL and no issue reference, or none at all, references nothing. */
    @Test(timeout = 10000)
    public void plainTextReferencesNoRepository() {
        assertTrue(PrivateReferenceDetector.referencedRepositories("see src/main for details").isEmpty());
        assertTrue(PrivateReferenceDetector.referencedRepositories("").isEmpty());
        assertTrue(PrivateReferenceDetector.referencedRepositories(null).isEmpty());
    }

    /**
     * Every referenced repository other than the target is redacted, in URL
     * (web, API, SSH, {@code .git}) and {@code owner/repo#N} form, whatever its
     * case, while the target and plain paths are kept.
     */
    @Test(timeout = 10000)
    public void repositoriesOtherThanTheTargetAreRedacted() {
        String text = "https://api.github.com/repos/Acme/Lib/pulls?see=https://github.com/acme/hidden/pull/7"
                + " git@github.com:acme/other.git Acme/Hidden#3 acme/lib#2 src/main";
        String r = PrivateReferenceDetector.REDACTION;
        assertEquals("https://api.github.com/repos/Acme/Lib/pulls?see=https://github.com/" + r + "/pull/7"
                        + " git@github.com:" + r + " " + r + "#3 acme/lib#2 src/main",
                PrivateReferenceDetector.redactRepositoriesExcept("acme/lib", text));
    }

    /** With no target every reference is redacted; text with none, or no text, is returned as is. */
    @Test(timeout = 10000)
    public void redactingWithoutATargetRemovesEveryRepository() {
        String r = PrivateReferenceDetector.REDACTION;
        assertEquals("https://github.com/" + r + "/pull/1 and " + r + "#4",
                PrivateReferenceDetector.redactRepositoriesExcept(null,
                        "https://github.com/acme/lib/pull/1 and acme/lib#4"));
        assertEquals("see src/main for details",
                PrivateReferenceDetector.redactRepositoriesExcept("acme/lib", "see src/main for details"));
        assertEquals("", PrivateReferenceDetector.redactRepositoriesExcept("acme/lib", null));
    }

    /**
     * A link to a private repository embedded in the query of a link to a
     * public one is found and redacted with the outer link, rather than hidden
     * by it; the same outer link without the embedded one is left alone.
     */
    @Test(timeout = 10000)
    public void privateLinkEmbeddedInPublicLinkIsFoundAndRedacted() {
        String outer = "https://github.com/someone/open-repo/pull/1";
        String text = "see " + outer + "?from=https://github.com/other-org/example-private-app/pull/7 today";
        assertTrue(detector.scan(text).contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertEquals("see " + PrivateReferenceDetector.REDACTION + " today", detector.redact(text));
        assertTrue(detector.scan("see " + outer + "?from=x today").isEmpty());
    }

    /**
     * A GitHub link whose path climbs out of its first repository with
     * {@code ..} segments, literal or percent-encoded, references both the
     * repository written first and the one the path resolves to. A {@code ..}
     * above the owner segment is dropped, and a dot segment is never itself
     * taken for an owner or repository.
     */
    @Test(timeout = 10000)
    public void dotSegmentsReferenceTheRepositoryThePathResolvesTo() {
        assertEquals(List.of("public/repo", "acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/public/repo/../../acme/closed/pull/1")));
        assertEquals(List.of("public/repo", "acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/public/repo/%2e%2e/%2E%2E/./acme/closed.git")));
        assertEquals(List.of("public/repo", "public/other"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/public/repo/../other?q=../../x/y")));
        assertEquals(List.of("acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/../../acme/closed")));
        assertEquals(List.of("public/repo"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/public/repo/pull/../1")));
        assertTrue(PrivateReferenceDetector.referencedRepositories("https://github.com/public/..").isEmpty());
    }

    /**
     * A configured private repository reached through {@code ..} segments of a
     * link to a public one is found and the whole link redacted; the same link
     * resolving to a public repository is left alone.
     */
    @Test(timeout = 10000)
    public void privateRepositoryReachedThroughDotSegmentsIsFoundAndRedacted() {
        String text = "see https://github.com/someone/open-repo/../../acme/internal-tools/pull/1 today";
        assertTrue(detector.scan(text).contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertEquals("see " + PrivateReferenceDetector.REDACTION + " today", detector.redact(text));
        assertTrue(detector.scan("see https://github.com/someone/open-repo/../other/pull/1 today").isEmpty());
    }

    /**
     * Redacting every repository but the target removes the whole dotted path
     * when it resolves elsewhere, so the repository it climbs to is not left in
     * the text, and keeps a dotted path that stays within the target.
     */
    @Test(timeout = 10000)
    public void dotSegmentPathsAreRedactedWhole() {
        String r = PrivateReferenceDetector.REDACTION;
        assertEquals("https://github.com/" + r + "?x=1 and https://github.com/acme/lib/pull/../2",
                PrivateReferenceDetector.redactRepositoriesExcept("acme/lib",
                        "https://github.com/acme/lib/../../acme/hidden/pull/1?x=1"
                                + " and https://github.com/acme/lib/pull/../2"));
    }

    /**
     * A backslash separates path segments the way a browser reads it, so a
     * path climbing through {@code ..\} segments, written plainly or
     * percent-encoded, references, finds and redacts the repository it reaches.
     */
    @Test(timeout = 10000)
    public void backslashSeparatedDotSegmentsResolveLikeSlashes() {
        assertEquals(List.of("public/repo", "acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/public/repo/..\\..\\acme\\closed/pull/1")));
        assertEquals(List.of("public/repo", "acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/public/repo%5c..%5C..%5cacme%5cclosed")));
        assertEquals(List.of("public/repo"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/public/repo\\pull\\1")));

        String text = "see https://github.com/someone/open-repo/..\\..\\acme\\internal-tools today";
        assertTrue(detector.scan(text).contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertEquals("see " + PrivateReferenceDetector.REDACTION + " today", detector.redact(text));
        assertEquals("https://github.com/" + PrivateReferenceDetector.REDACTION + " end",
                PrivateReferenceDetector.redactRepositoriesExcept("acme/lib",
                        "https://github.com/acme/lib\\..\\..\\acme\\hidden end"));
    }

    /**
     * A backslash right after the host, after {@code /repos}, or between owner
     * and repository separates segments like a slash, so such a link is a
     * reference that is found, judged private and redacted. A backslash after
     * a host that is not GitHub's, or after {@code github.com@}, is not one.
     */
    @Test(timeout = 10000)
    public void backslashAfterHostOrBetweenOwnerAndRepoIsAReference() {
        assertEquals(List.of("acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories("https://github.com\\acme\\closed")));
        assertEquals(List.of("acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories("https://github.com/acme\\closed/pull/2")));
        assertEquals(List.of("acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://api.github.com\\repos\\acme\\closed")));
        assertEquals(List.of("acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories("https://github.com%5Cacme%5cclosed")));
        assertTrue(PrivateReferenceDetector.referencedRepositories("https://notgithub.com\\acme\\closed").isEmpty());
        assertTrue(PrivateReferenceDetector.referencedRepositories("https://github.com@other.example\\a\\b").isEmpty());

        assertTrue(detector.isPrivateRepository("https://github.com\\acme\\internal-tools"));
        String text = "see https://github.com\\acme\\internal-tools\\pull\\3 today";
        assertTrue(detector.scan(text).contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertEquals("see " + PrivateReferenceDetector.REDACTION + " today", detector.redact(text));
        assertEquals("https://github.com\\" + PrivateReferenceDetector.REDACTION + "\\pull end",
                PrivateReferenceDetector.redactRepositoriesExcept("acme/lib",
                        "https://github.com\\acme\\hidden\\pull end"));
        assertEquals("https://github.com\\acme\\lib end",
                PrivateReferenceDetector.redactRepositoriesExcept("acme/lib", "https://github.com\\acme\\lib end"));
    }

    /**
     * Punctuation that closes the sentence around a repository-root link is not
     * part of the repository name, so {@code someone/lantern,} and
     * {@code someone/lantern.} name the product-named repository and are found,
     * judged private and redacted, while a {@code ..} segment at the end of a
     * path keeps its dots and still resolves.
     */
    @Test(timeout = 10000)
    public void punctuationAfterARepositoryLinkIsNotPartOfItsName() {
        for (String end : List.of(",", ".", ";", ":", "!", ".,")) {
            String text = "Needed by https://github.com/someone/lantern" + end + " and more";
            assertEquals(List.of("someone/lantern"),
                    List.copyOf(PrivateReferenceDetector.referencedRepositories(text)));
            assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), detector.scan(text));
            assertFalse(text, detector.redact(text).contains("lantern"));
        }
        assertEquals(List.of("public/repo", "acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "see https://github.com/public/repo/../../acme/closed/x/..")));
        assertEquals(List.of("public/repo", "acme/closed"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "see https://github.com/public/repo/../../acme/closed/x/..,")));
        assertEquals(List.of("acme/lib.js"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories("https://github.com/acme/lib.js.")));
    }

    /**
     * A link whose segments are separated by JSON-escaped backslashes, as the
     * serialised body a proxy caller forwards carries them, is read the way
     * GitHub stores it once decoded, so the repository it links is found and
     * redacted.
     */
    @Test(timeout = 10000)
    public void jsonEscapedBackslashSeparatorsAreDecoded() {
        String text = "{\"body\":\"see https://github.com\\\\acme\\\\internal-tools\\\\pull\\\\7\"}";
        assertEquals(List.of("acme/internal-tools"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(text)));
        assertTrue(detector.scan(text).contains(PrivateReferenceDetector.REPOSITORY_LINK));
        assertFalse(detector.redact(text).contains("internal-tools"));
    }

    /**
     * Only the API host carries a {@code repos} segment before the owner. On
     * the web host {@code repos} is the owner, so a private repository it owns
     * is found, judged private and redacted rather than being read as the
     * next two segments.
     */
    @Test(timeout = 10000)
    public void reposSegmentPrecedesTheOwnerOnlyOnTheApiHost() {
        assertEquals(List.of("repos/hidden", "widgets/lib", "repos/other"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com/repos/hidden/pull/1 https://api.github.com/repos/widgets/lib/pulls/3"
                                + " https://www.github.com/repos/other")));
        PrivateReferenceDetector reposOwner = new PrivateReferenceDetector(List.of(), List.of("repos/hidden"));
        String text = "see https://github.com/repos/hidden/pull/1";
        assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), reposOwner.scan(text));
        assertTrue(reposOwner.isPrivateRepository("https://github.com/repos/hidden"));
        assertFalse(reposOwner.isPrivateRepository("https://github.com/repos/public-lib"));
        assertEquals("see " + PrivateReferenceDetector.REDACTION, reposOwner.redact(text));
    }

    /**
     * A port after the host is not taken for the owner: a web, API or
     * {@code ssh://} URL with a port names the repository after it, while the
     * colon of an SCP-like remote still separates a numeric owner.
     */
    @Test(timeout = 10000)
    public void portAfterTheHostIsNotTheOwner() {
        assertEquals(List.of("acme/closed-app", "acme/remote", "acme/api", "acme/bare", "1234/numeric"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com:443/acme/closed-app/pull/7 ssh://git@github.com:22/acme/remote.git"
                                + " https://api.github.com:443/repos/acme/api github.com:443/acme/bare"
                                + " git@github.com:1234/numeric")));
        String text = "see https://github.com:443/acme/internal-tools/pull/4 now";
        assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), detector.scan(text));
        assertTrue(detector.isPrivateRepository("https://github.com:443/acme/internal-tools"));
        assertTrue(detector.isPrivateRepository("ssh://git@github.com:22/acme/internal-tools.git"));
        assertEquals("see " + PrivateReferenceDetector.REDACTION + " now", detector.redact(text));
        assertEquals("see https://github.com:443/" + PrivateReferenceDetector.REDACTION + "/pull/4 now",
                PrivateReferenceDetector.redactRepositoriesExcept(null, text));
    }

    /**
     * An empty port is no port: {@code https://github.com:/acme/closed} links
     * to {@code acme/closed}, so it is found, judged private and redacted, while
     * the SCP-like {@code git@github.com:acme/closed} still names the owner
     * after the colon.
     */
    @Test(timeout = 10000)
    public void emptyPortAfterTheHostIsNoPort() {
        assertEquals(List.of("acme/closed-app", "acme/api", "acme/scp"),
                List.copyOf(PrivateReferenceDetector.referencedRepositories(
                        "https://github.com:/acme/closed-app/pull/1 https://api.github.com:/repos/acme/api"
                                + " git@github.com:acme/scp.git")));
        String text = "see https://github.com:/acme/internal-tools/pull/1 now";
        assertEquals(List.of(PrivateReferenceDetector.REPOSITORY_LINK), detector.scan(text));
        assertTrue(detector.isPrivateRepository("https://github.com:/acme/internal-tools"));
        assertFalse(detector.isPrivateRepository("https://github.com:/acme/public-lib"));
        assertEquals("see " + PrivateReferenceDetector.REDACTION + " now", detector.redact(text));
        assertEquals("see https://github.com:/" + PrivateReferenceDetector.REDACTION + "/pull/1 now",
                PrivateReferenceDetector.redactRepositoriesExcept(null, text));
    }
}
