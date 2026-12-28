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

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A git repository URL, parsed into the parts that identify the repository:
 * its {@link #getSlug() owner/repo slug} and the {@link #getHost() host}
 * that serves it.
 *
 * <p>The same repository is routinely written several ways — an SSH remote
 * ({@code git@github.com:owner/repo.git}), an HTTPS clone URL
 * ({@code https://github.com/owner/repo.git}), and the browser URL a CI
 * system reports ({@code https://github.com/owner/repo}) — so comparing the
 * raw strings reports "different repository" for what is in fact one
 * repository. A {@code RepositoryUrl} compares by slug instead
 * ({@link #isSameRepository(RepositoryUrl)}).</p>
 *
 * <p>Any string may be wrapped, including {@code null}; a string that is not
 * a recognised SSH ({@code user@host:owner/repo} or {@code ssh://}), HTTP(S),
 * or {@code git://} repository URL — including one with any other scheme,
 * such as {@code file://} or {@code ftp://} — simply has no slug and no
 * host.</p>
 *
 * @author Michael Murray
 */
public final class RepositoryUrl {

    /** The host of every repository the GitHub API serves. */
    public static final String GITHUB_HOST = "github.com";

    /**
     * Pattern matching an SSH-form repository URL ({@code git@host:owner/repo.git}),
     * capturing the host (group 1) and the {@code owner/repo} path (group 2)
     * with the optional {@code .git} suffix excluded.
     */
    private static final Pattern SSH_PATTERN =
            Pattern.compile("^[^/@]+@([^:/]+):([^/]+/[^/]+?)(?:\\.git)?/?$");

    /**
     * Pattern matching an HTTP(S)-form, {@code ssh://} or {@code git://}
     * repository URL (scheme compared ignoring case, {@code git+ssh://} and
     * {@code ssh+git://} included). Any other scheme — {@code file://},
     * {@code ftp://} — is not a remote this class recognises, so a
     * {@code file://github.com/owner/repo} never passes for a GitHub
     * repository. The authority (after the scheme and optional credentials) is captured as the
     * host (group 1), excluding an optional {@code :port} so a URL with an
     * explicit port reports the same host as one without; a bracketed IPv6
     * literal ({@code [2001:db8::1]}) is captured whole. The {@code owner/repo}
     * path (group 2) is captured with the optional {@code .git} suffix excluded.
     */
    private static final Pattern HTTP_PATTERN =
            Pattern.compile("^(?i:https?|ssh|git|git\\+ssh|ssh\\+git)://(?:[^@/]+@)?(\\[[^\\]]+\\]|[^:/]+)(?::[0-9]+)?/([^/]+/[^/]+?)(?:\\.git)?/?$");

    /**
     * Pattern matching git's {@code <transport>::<address>} remote-helper
     * form, anchored at the start so the {@code ::} inside a bracketed IPv6
     * host (for example {@code https://[2001:db8::1]/owner/repo}) is never
     * mistaken for it, and so a normal scheme ({@code https://}, with a single
     * colon before the {@code //}) does not match either. The transport name
     * is optional because git accepts the empty-transport form {@code ::address}
     * as well: its parser scans zero scheme characters, sees the leading
     * {@code ::}, and starts {@code git-remote-} (empty name) just as it starts
     * {@code git-remote-<transport>} for a named one. git resolves a URL in
     * this form by executing that external program: the built-in {@code ext::}
     * helper runs its argument as a shell command, so such a URL handed to
     * {@code git clone} is a command-execution vector.
     */
    private static final Pattern REMOTE_HELPER_PATTERN =
            Pattern.compile("^(?:[A-Za-z0-9][A-Za-z0-9+.-]*)?::");

    /**
     * Pattern matching a {@code <scheme>://} URL prefix, capturing the scheme
     * (group 1). git serves only the schemes in {@link #NATIVE_SCHEMES} itself;
     * for any other scheme it executes an external {@code git-remote-<scheme>}
     * program, exactly as for the {@code <transport>::} form.
     */
    private static final Pattern SCHEME_PATTERN =
            Pattern.compile("^([A-Za-z0-9][A-Za-z0-9+.-]*)://");

    /**
     * The URL schemes git handles with its own transports and bundled
     * helpers, compared case-sensitively as git does. A scheme outside this
     * set makes git look up and run an external {@code git-remote-<scheme>}.
     * {@code ftp} and {@code ftps} are served by the same bundled curl helper
     * as {@code http} and {@code https}, so they are native in the same sense.
     */
    private static final Set<String> NATIVE_SCHEMES =
            Set.of("http", "https", "ftp", "ftps", "ssh", "git", "git+ssh", "ssh+git", "file");

    /** The URL as given; may be {@code null}. */
    private final String url;

    /** The host with its original case, or {@code null} when unrecognised. */
    private final String host;

    /** The {@code owner/repo} slug with its original case, or {@code null} when unrecognised. */
    private final String slug;

    /**
     * Parses a repository URL.
     *
     * @param url the repository URL in SSH, HTTP(S), or {@code git://} form;
     *            may be {@code null}, blank, or unrecognised, in which case
     *            the result has no slug and no host
     */
    public RepositoryUrl(String url) {
        this.url = url;

        Matcher matcher = matcher(url);
        this.host = matcher == null ? null : matcher.group(1);
        this.slug = matcher == null ? null : matcher.group(2);
    }

    /**
     * Returns the matcher for whichever recognised form {@code url} is in.
     *
     * @param url the URL to match; may be {@code null}
     * @return a matcher that has matched, or {@code null} when {@code url}
     *         is {@code null}, blank, or not a recognised repository URL
     */
    private static Matcher matcher(String url) {
        if (url == null) return null;
        String trimmed = url.trim();
        if (trimmed.isEmpty()) return null;

        Matcher ssh = SSH_PATTERN.matcher(trimmed);
        if (ssh.matches()) return ssh;

        Matcher http = HTTP_PATTERN.matcher(trimmed);
        if (http.matches()) return http;

        return null;
    }

    /**
     * Returns the canonical {@code owner/repo} slug of this repository. Host
     * and scheme are deliberately not part of the slug: the same repository
     * reached over SSH and HTTPS is one repository.
     *
     * @return the slug with its original case, or {@code null} when this is
     *         not a recognised repository URL
     */
    public String getSlug() {
        return slug;
    }

    /**
     * Returns the host that serves this repository, so that a caller which
     * needs a particular service can reject URLs pointing elsewhere. Because
     * the {@link #getSlug() slug} drops the host, a substring check against
     * the raw URL is not a host check — it accepts a look-alike host such as
     * {@code github.com.evil.example} — whereas this is the exact host.
     *
     * @return the host with its original case and without any port, or
     *         {@code null} when this is not a recognised repository URL
     */
    public String getHost() {
        return host;
    }

    /**
     * Returns whether this repository is hosted on GitHub: its
     * {@link #getHost() host} is exactly {@value #GITHUB_HOST}, compared
     * ignoring case.
     *
     * @return {@code true} for a recognised URL whose host is GitHub
     */
    public boolean isGitHub() {
        return GITHUB_HOST.equalsIgnoreCase(host);
    }

    /**
     * Returns the {@code owner/repo} slug of this repository for use with the
     * GitHub API. A repository hosted elsewhere — or on a look-alike host such
     * as {@code github.com.evil.example} — has no GitHub slug, so it is never
     * mapped onto whichever GitHub repository happens to share its path.
     *
     * @return the slug with its original case, or {@code null} when this is
     *         not a recognised repository URL or is not {@link #isGitHub()
     *         hosted on GitHub}
     */
    public String getGitHubSlug() {
        return isGitHub() ? slug : null;
    }

    /**
     * Returns one URL for every way this repository's remote is written:
     * {@code https://<host>/<owner>/<repo>} in lower case, without the
     * credentials, port, {@code .git} suffix or trailing slash the URL was
     * given with. It stands for the repository where a string has to carry its
     * identity, such as a stored key; clone from the URL as given, which
     * carries the transport and credentials to use.
     *
     * @return the canonical URL; the URL as given, without surrounding blanks,
     *         when it is not a recognised repository URL; {@code null} when it
     *         is {@code null}
     */
    public String getCanonicalUrl() {
        if (slug == null) return url == null ? null : url.strip();
        return ("https://" + host + "/" + slug).toLowerCase(Locale.ROOT);
    }

    /**
     * Returns whether git would resolve this URL by executing an external
     * {@code git-remote-<name>} program. That happens for the explicit
     * {@code <transport>::<address>} remote-helper form, and for a
     * {@code <scheme>://} URL whose scheme is not one git serves itself
     * ({@code http}, {@code https}, {@code ftp}, {@code ftps}, {@code ssh}, {@code git},
     * {@code git+ssh}, {@code ssh+git}, {@code file}, matched
     * case-sensitively as git matches them). The built-in {@code ext::} helper
     * runs its argument as a shell command, and any other helper on the
     * {@code PATH} is arbitrary code, so such a URL must never be cloned or
     * fetched from a source a caller controls:
     * {@link GitOperations#cloneRepository(String, String)} rejects one. A
     * recognised remote, the scp-like {@code user@host:owner/repo} form, and a
     * bare local path all return {@code false}.
     *
     * @return {@code true} when git would run an external remote helper for this URL
     */
    public boolean usesRemoteHelperTransport() {
        if (url == null) {
            return false;
        }
        String trimmed = url.trim();
        if (REMOTE_HELPER_PATTERN.matcher(trimmed).find()) {
            return true;
        }
        Matcher scheme = SCHEME_PATTERN.matcher(trimmed);
        return scheme.find() && !NATIVE_SCHEMES.contains(scheme.group(1));
    }

    /**
     * Verifies this URL is safe to hand to a git subprocess as a remote
     * (clone, fetch, remote add), throwing when it is not. A repository URL
     * reaches git from job configuration a submitter supplies, so two forms git
     * would misread must be refused before they reach the subprocess: a value
     * beginning with {@code -}, which git parses as an option rather than a URL
     * (argument injection), and the {@link #usesRemoteHelperTransport()
     * remote-helper transport form} (an explicit {@code <transport>::} URL or
     * an unrecognised {@code <scheme>://}), which makes git execute an external
     * helper program — the built-in {@code ext::} runs its argument as a
     * shell command. A recognised remote and a bare local
     * path pass unchanged; the check fails closed rather than proceeding.
     *
     * @throws IllegalArgumentException if the URL is null, blank, begins with
     *         {@code -}, or uses the remote-helper transport form
     */
    public void requireSafeRemote() {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("repository URL must not be null or blank");
        }
        if (url.trim().startsWith("-") || usesRemoteHelperTransport()) {
            throw new IllegalArgumentException("refusing an unsafe git remote URL: a value "
                    + "beginning with '-' is read as a git option, and a '<transport>::' "
                    + "or unrecognised '<scheme>://' URL makes git run an external remote "
                    + "helper. Supply an https, ssh, git, or file URL, or a local path.");
        }
    }

    /**
     * Determines whether this URL and another name the same repository,
     * comparing them by {@link #getSlug() slug} ignoring case, since a
     * repository is reachable under any capitalisation of its owner and name.
     * URLs that cannot be parsed into a slug fall back to an exact
     * (case-sensitive) string comparison rather than being reported as a
     * match — an unrecognised URL form matches only itself.
     *
     * @param other the other repository URL; may be {@code null}
     * @return {@code true} when both URLs name the same repository; never
     *         when either URL is {@code null}
     */
    public boolean isSameRepository(RepositoryUrl other) {
        if (other == null || url == null || other.url == null) return false;
        if (slug != null && other.slug != null) return slug.equalsIgnoreCase(other.slug);
        return url.equals(other.url);
    }

    /**
     * Returns the URL as given.
     *
     * @return the URL this was parsed from; may be {@code null}
     */
    @Override
    public String toString() {
        return url;
    }
}
