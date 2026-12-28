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

package io.flowtree.git;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for {@link RepositoryUrl}: the slug and host it parses, whether it is
 * hosted on GitHub, and repository identity across URL forms.
 */
public class RepositoryUrlTest extends TestSuiteBase {

    /**
     * Recognised remotes and a bare local path — each safe to hand to a git
     * subprocess, so {@link RepositoryUrl#usesRemoteHelperTransport()} is false
     * for every one and {@link RepositoryUrl#requireSafeRemote()} accepts each.
     * A null or blank URL is absent on purpose: it is not a remote helper, yet
     * {@code requireSafeRemote()} still rejects it, so the two tests cover that
     * case separately.
     */
    private static final String[] SAFE_REMOTE_URLS = {
            "https://github.com/almostrealism/common.git",
            "git@github.com:almostrealism/common.git",
            "ssh://git@github.com/almostrealism/common.git",
            "git://github.com/almostrealism/common.git",
            "https://[2001:db8::1]:443/owner/repo.git",
            "file:///tmp/local/repo",
            "/tmp/local/repo" };

    /** Every recognised URL form yields its slug and its exact host. */
    @Test(timeout = 10000)
    public void parsesSlugAndHost() {
        RepositoryUrl ssh = new RepositoryUrl("git@github.com:almostrealism/common.git");
        Assert.assertEquals("almostrealism/common", ssh.getSlug());
        Assert.assertEquals("github.com", ssh.getHost());

        RepositoryUrl port = new RepositoryUrl("https://gitlab.example:8443/acme/repo/");
        Assert.assertEquals("acme/repo", port.getSlug());
        Assert.assertEquals("gitlab.example", port.getHost());

        RepositoryUrl ipv6 = new RepositoryUrl("https://[2001:db8::1]:443/owner/repo.git");
        Assert.assertEquals("owner/repo", ipv6.getSlug());
        Assert.assertEquals("[2001:db8::1]", ipv6.getHost());

        for (String unrecognised : new String[] { null, "", "   ", "not-a-url", "https://github.com/almostrealism" }) {
            RepositoryUrl url = new RepositoryUrl(unrecognised);
            Assert.assertNull(url.getSlug());
            Assert.assertNull(url.getHost());
            Assert.assertFalse(url.isGitHub());
        }
    }

    /**
     * A GitHub repository has a GitHub slug in every URL form, whatever the
     * case of its host and whether or not a port is given; a repository on
     * another host, a look-alike host, or an unrecognised URL has none.
     */
    @Test(timeout = 10000)
    public void gitHubSlugRequiresTheGitHubHost() {
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("git@github.com:almostrealism/common.git").getGitHubSlug());
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("https://GitHub.com/almostrealism/common").getGitHubSlug());
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("ssh://git@github.com:22/almostrealism/common.git").getGitHubSlug());
        Assert.assertEquals("almostrealism/common",
                new RepositoryUrl("https://x-access-token:secret@github.com/almostrealism/common.git").getGitHubSlug());

        Assert.assertNull(new RepositoryUrl("https://gitlab.com/almostrealism/common.git").getGitHubSlug());
        Assert.assertNull(new RepositoryUrl("git@gitlab.com:almostrealism/common.git").getGitHubSlug());
        Assert.assertNull(new RepositoryUrl("https://github.com.evil.example/almostrealism/common.git").getGitHubSlug());
        Assert.assertNull(new RepositoryUrl("https://[2001:db8::1]/almostrealism/common.git").getGitHubSlug());
        Assert.assertNull(new RepositoryUrl("https://github.com/almostrealism").getGitHubSlug());
        Assert.assertNull(new RepositoryUrl(null).getGitHubSlug());
        Assert.assertNull(new RepositoryUrl("   ").getGitHubSlug());
    }

    /**
     * Only git remote schemes are recognised: a {@code file://} or
     * {@code ftp://} URL naming {@code github.com} has no slug, no host, and
     * so no GitHub slug, while every supported scheme is accepted in any case.
     */
    @Test(timeout = 10000)
    public void onlyGitRemoteSchemesAreRecognised() {
        for (String scheme : new String[] { "http", "https", "HTTPS", "ssh", "git", "git+ssh", "ssh+git" }) {
            RepositoryUrl url = new RepositoryUrl(scheme + "://github.com/almostrealism/common.git");
            Assert.assertEquals(scheme, "almostrealism/common", url.getGitHubSlug());
        }

        for (String unsupported : new String[] {
                "file://github.com/almostrealism/common.git",
                "ftp://github.com/almostrealism/common.git",
                "ftps://github.com/almostrealism/common.git",
                "svn+ssh://github.com/almostrealism/common.git",
                "xhttps://github.com/almostrealism/common.git" }) {
            RepositoryUrl url = new RepositoryUrl(unsupported);
            Assert.assertNull(unsupported, url.getSlug());
            Assert.assertNull(unsupported, url.getHost());
            Assert.assertNull(unsupported, url.getGitHubSlug());
            Assert.assertFalse(unsupported, url.isGitHub());
        }
    }

    /**
     * Forms of one repository are the same repository ignoring case; an
     * unrecognised URL matches only itself, and an absent URL matches nothing.
     */
    @Test(timeout = 10000)
    public void sameRepositoryComparesBySlug() {
        RepositoryUrl ssh = new RepositoryUrl("git@github.com:almostrealism/common.git");
        Assert.assertTrue(ssh.isSameRepository(new RepositoryUrl("https://github.com/AlmostRealism/Common")));
        Assert.assertFalse(ssh.isSameRepository(new RepositoryUrl("https://github.com/almostrealism/other")));
        Assert.assertFalse(ssh.isSameRepository(null));
        Assert.assertFalse(ssh.isSameRepository(new RepositoryUrl(null)));
        Assert.assertFalse(new RepositoryUrl(null).isSameRepository(new RepositoryUrl(null)));

        Assert.assertTrue(new RepositoryUrl("not-a-url").isSameRepository(new RepositoryUrl("not-a-url")));
        Assert.assertFalse(new RepositoryUrl("not-a-url").isSameRepository(new RepositoryUrl("also-not-a-url")));
    }

    /**
     * Every spelling of one remote has one canonical URL, which carries no
     * credentials; an unrecognised URL is its own canonical form.
     */
    @Test(timeout = 10000)
    public void everySpellingHasOneCanonicalUrl() {
        for (String spelling : new String[] {
                "git@github.com:acme/gadgets.git",
                "https://github.com/acme/gadgets.git",
                "https://github.com/Acme/Gadgets/",
                " https://user:secret@github.com:443/acme/gadgets ",
                "ssh://git@github.com/acme/gadgets.git" }) {
            Assert.assertEquals(spelling, "https://github.com/acme/gadgets",
                    new RepositoryUrl(spelling).getCanonicalUrl());
        }
        Assert.assertEquals("/srv/Repos/gadgets", new RepositoryUrl(" /srv/Repos/gadgets ").getCanonicalUrl());
        Assert.assertNull(new RepositoryUrl(null).getCanonicalUrl());
    }

    /**
     * One canonical URL means one repository, but not the reverse: the same
     * {@code owner/repo} on two hosts is the same project mirrored, while each
     * host has pull requests of its own, so the canonical URLs differ.
     */
    @Test(timeout = 10000)
    public void canonicalUrlKeepsTheHostSameRepositoryIgnores() {
        RepositoryUrl github = new RepositoryUrl("git@github.com:acme/gadgets.git");
        RepositoryUrl respelled = new RepositoryUrl("https://github.com/Acme/Gadgets");
        RepositoryUrl mirror = new RepositoryUrl("https://gitlab.example/acme/gadgets.git");

        Assert.assertEquals(github.getCanonicalUrl(), respelled.getCanonicalUrl());
        Assert.assertTrue(github.isSameRepository(respelled));
        Assert.assertTrue(github.isSameRepository(mirror));
        Assert.assertNotEquals(github.getCanonicalUrl(), mirror.getCanonicalUrl());
    }

    /**
     * The {@code <transport>::<address>} remote-helper form is recognised, and
     * nothing else is: a recognised remote (including an IPv6 host whose own
     * {@code ::} must not be mistaken for the helper separator), a bare local
     * path, and an absent URL are all reported as not using it. The transport
     * name follows git's own scheme-character rule (an alphanumeric first
     * character, then alphanumerics, {@code +}, {@code -} or {@code .}): git
     * stops scanning at any other character, so a prefix such as
     * {@code foo_bar::} never reaches the {@code ::} check and git does not
     * start a helper for it.
     */
    @Test(timeout = 10000)
    public void usesRemoteHelperTransportFlagsOnlyTheRemoteHelperForm() {
        for (String helper : new String[] {
                "ext::sh -c 'id'", "ext::cat /etc/passwd", "fd::17",
                "custom-helper::whatever", "::address", "::sh -c 'id'" }) {
            Assert.assertTrue(helper, new RepositoryUrl(helper).usesRemoteHelperTransport());
        }

        for (String ordinary : SAFE_REMOTE_URLS) {
            Assert.assertFalse(ordinary, new RepositoryUrl(ordinary).usesRemoteHelperTransport());
        }
        for (String blank : new String[] { null, "", "   " }) {
            Assert.assertFalse(String.valueOf(blank),
                    new RepositoryUrl(blank).usesRemoteHelperTransport());
        }
        for (String notSchemeChars : new String[] { "foo_bar::address", "+foo::address", "-foo::x" }) {
            Assert.assertFalse(notSchemeChars, new RepositoryUrl(notSchemeChars).usesRemoteHelperTransport());
        }
    }

    /**
     * A remote URL that git would misread is refused before it reaches a
     * subprocess: a command-executing remote-helper URL and a value git would
     * parse as an option (a leading {@code -}), as well as a null or blank URL,
     * each throw; every recognised remote and a bare local path pass.
     */
    @Test(timeout = 10000)
    public void requireSafeRemoteRejectsCommandExecutingAndOptionUrls() {
        for (String unsafe : new String[] {
                "ext::sh -c 'id'", "fd::17", "::address", "::sh -c 'id'",
                "-upload-pack=touch /tmp/x", "--config", null, "", "   " }) {
            try {
                new RepositoryUrl(unsafe).requireSafeRemote();
                Assert.fail("expected rejection of unsafe git remote URL: " + unsafe);
            } catch (IllegalArgumentException expected) {
                // expected: the URL must not reach a git subprocess
            }
        }

        for (String safe : SAFE_REMOTE_URLS) {
            new RepositoryUrl(safe).requireSafeRemote();
        }
    }

    /**
     * A {@code <scheme>://} URL whose scheme git does not serve itself makes
     * git execute an external {@code git-remote-<scheme>} program, so it is
     * reported as a remote-helper transport and refused. git matches its own
     * schemes case-sensitively, so an upper-case {@code HTTPS://} is refused
     * too, while every native scheme (including {@code http},
     * {@code git+ssh} and {@code ssh+git}) passes.
     */
    @Test(timeout = 10000)
    public void unrecognisedSchemeIsTreatedAsRemoteHelper() {
        for (String helper : new String[] {
                "foo://host/owner/repo", "evil+helper://x", "sftp://host/owner/repo.git",
                "HTTPS://github.com/owner/repo.git", "FTP://host/owner/repo.git",
                "  foo://host/owner/repo", "1foo://host/owner/repo" }) {
            Assert.assertTrue(helper, new RepositoryUrl(helper).usesRemoteHelperTransport());
            try {
                new RepositoryUrl(helper).requireSafeRemote();
                Assert.fail("expected rejection of unrecognised scheme: " + helper);
            } catch (IllegalArgumentException expected) {
                Assert.assertTrue(expected.getMessage().contains("remote helper"));
            }
        }

        for (String nativeScheme : new String[] {
                "http://host/owner/repo.git", "git+ssh://git@host/owner/repo.git",
                "ssh+git://git@host/owner/repo.git", "ftp://host/owner/repo.git",
                "ftps://host/owner/repo.git" }) {
            Assert.assertFalse(nativeScheme, new RepositoryUrl(nativeScheme).usesRemoteHelperTransport());
            new RepositoryUrl(nativeScheme).requireSafeRemote();
        }
    }
}
