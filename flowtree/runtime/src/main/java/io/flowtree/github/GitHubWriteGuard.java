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

import io.flowtree.PrivateLinkDetector;
import io.flowtree.PrivateLinkIncident;
import io.flowtree.PrivateReferenceDetector;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The check every GitHub write the controller makes passes before it is sent:
 * the requests the proxy forwards for agents, and the pull requests, updates
 * and comments the controller writes itself.
 *
 * <p>A write is refused when its text carries a private Claude session link
 * ({@link PrivateLinkDetector}), or — when it is written to a repository that
 * is not itself private — a link to a private repository or the name of a
 * private product ({@link PrivateReferenceDetector}). Each refusal is recorded
 * as a {@link PrivateLinkIncident} and logged with the URL redacted.</p>
 *
 * <p>A repository is private when it is configured as private or when GitHub
 * reports it so ({@link RepositoryVisibility}). The second source is what makes
 * the one-way rule for dependent repositories hold without a hand-kept list: a
 * companion pull request, comment or review reply in a public dependent
 * repository that links the private primary repository's pull request, or
 * carries an {@code owner/repo#N} reference to it, is refused, while the
 * private primary repository's pull request may name the dependent one.</p>
 *
 * @author Michael Murray
 */
public class GitHubWriteGuard implements ConsoleFeatures {

    /**
     * A GitHub API URL or path whose request path begins with
     * {@code /repos/{owner}/{repo}}. The match is anchored at the start of the
     * path, after an optional scheme and host, so the segment cannot be supplied
     * from a query string or a later path segment of a request to another route.
     */
    private static final Pattern REPOS_PATH = Pattern.compile(
            "^(?:[A-Za-z][A-Za-z0-9+.-]*://[^/?#]*)?/repos/([^/?#]+)/([^/?#]+)(?:[/?#].*)?$",
            Pattern.DOTALL);

    /**
     * A path separator as a server or {@link PrivateReferenceDetector} may read
     * it: {@code /} or {@code \}, literal or percent-encoded.
     */
    private static final String SEPARATOR = "(?:/|\\\\|%2[fF]|%5[cC])";

    /**
     * A {@code .} or {@code ..} segment, literal or percent-encoded, between any
     * {@link #SEPARATOR}s, which a server may resolve to another route.
     */
    private static final Pattern DOT_SEGMENT = Pattern.compile(
            "(?:^|" + SEPARATOR + ")(?:\\.|%2[eE]){1,2}(?:" + SEPARATOR + "|$)");

    /**
     * The most referenced repositories one write may cause to be looked up, so
     * a body listing hundreds of links cannot turn into hundreds of GitHub
     * requests; the write's own target may cost one lookup more. Repositories
     * whose status is already cached cost no lookup and do not count. A write
     * that would need more lookups than this is refused with
     * {@link #UNCHECKED_REFERENCES} rather than sent with references unchecked.
     */
    static final int MAX_VISIBILITY_LOOKUPS = 20;

    /**
     * The pattern name a write is refused with when it references more
     * repositories of uncached visibility than {@link #MAX_VISIBILITY_LOOKUPS}.
     */
    public static final String UNCHECKED_REFERENCES = "UNCHECKED_REPOSITORY_REFERENCES";

    /** The message a write refused with {@link #UNCHECKED_REFERENCES} is answered with. */
    private static final String UNCHECKED_MESSAGE = "BLOCKED: this write references more than "
            + MAX_VISIBILITY_LOOKUPS + " repositories whose visibility has not been checked, so it"
            + " cannot be confirmed to name no private repository. Reference fewer repositories.";

    /** The configured private repositories and products. */
    private final PrivateReferenceDetector privateReferences;

    /** The real public/private status of the repositories a write targets or references. */
    private final RepositoryVisibility visibility;

    /**
     * Creates a guard that treats a repository as private when it is configured
     * as private or when GitHub reports it so.
     *
     * @param privateReferences the configured private repositories and products
     * @param visibility        the real visibility of GitHub repositories
     */
    public GitHubWriteGuard(PrivateReferenceDetector privateReferences, RepositoryVisibility visibility) {
        this.privateReferences = privateReferences;
        this.visibility = visibility;
    }

    /**
     * Returns the configured private repositories and products, so a writer can
     * remove a reference itself rather than have the whole write refused.
     *
     * @return the private-reference configuration
     */
    public PrivateReferenceDetector privateReferences() {
        return privateReferences;
    }

    /**
     * Checks one write and, when it must not be sent, records and logs why.
     *
     * @param route the incident route, e.g. {@code controller_github_proxy}
     * @param verb  the HTTP verb
     * @param url   the request URL or API path; it names the target repository
     * @param text  everything the write publishes (URL included where it reaches GitHub)
     * @return the matched pattern names; empty when the write may be sent
     */
    public List<String> refusal(String route, String verb, String url, String text) {
        List<String> matched = new ArrayList<>(PrivateLinkDetector.scan(text));
        if (matched.isEmpty()) {
            matched.addAll(privateReferencesIn(targetRepository(url), text));
        }
        if (matched.isEmpty()) {
            return matched;
        }
        String redactedUrl = PrivateReferenceDetector.redactRepositoriesExcept(targetRepository(url),
                privateReferences.redact(PrivateLinkDetector.redact(url)));
        warn("Refusing GitHub " + verb + " " + redactedUrl
                + ": it carries private content (" + String.join(",", matched) + ")");
        new PrivateLinkIncident(route, verb.toUpperCase(Locale.ROOT) + " " + redactedUrl, matched).record();
        return matched;
    }

    /**
     * Returns whether {@code repository} is private: configured as private, or
     * reported private by GitHub. A write to a private repository may name other
     * private repositories, so its text is not checked for references.
     *
     * @param repository the {@code owner/repo}, or {@code null} when unknown
     * @return {@code true} when the repository is private
     */
    private boolean isPrivate(String repository) {
        return privateReferences.isPrivateRepository(repository) || visibility.isPrivate(repository);
    }

    /**
     * Returns the private references {@code text} carries when it is written to
     * {@code target}: configured product names and repositories, and links or
     * {@code owner/repo#N} references to repositories GitHub reports as
     * private. Nothing is found when the target is itself private. GitHub is
     * asked only when the text references a repository other than the target.
     *
     * <p>Every referenced repository is checked; the cap bounds only the
     * lookups. When a reference would need a lookup past
     * {@link #MAX_VISIBILITY_LOOKUPS}, the write is reported as
     * {@link #UNCHECKED_REFERENCES}, so a run of decoy references cannot push a
     * private one past the point where checking stops.</p>
     *
     * @param target the repository written to, or {@code null} when unknown
     * @param text   everything the write publishes
     * @return {@value PrivateReferenceDetector#REPOSITORY_LINK},
     *         {@value PrivateReferenceDetector#PRODUCT_NAME} and/or
     *         {@value #UNCHECKED_REFERENCES}; empty when clean
     */
    private List<String> privateReferencesIn(String target, String text) {
        List<String> found = privateReferences.scan(text);
        List<String> referenced = PrivateReferenceDetector.referencedRepositories(text).stream()
                .filter(repository -> !repository.equalsIgnoreCase(target)).toList();
        if ((found.isEmpty() && referenced.isEmpty()) || isPrivate(target)) {
            return new ArrayList<>();
        }
        if (found.contains(PrivateReferenceDetector.REPOSITORY_LINK)) {
            return found;
        }
        int lookups = 0;
        for (String repository : referenced) {
            Optional<Boolean> cached = visibility.cachedStatus(repository);
            if (cached.isEmpty() && ++lookups > MAX_VISIBILITY_LOOKUPS) {
                found.add(UNCHECKED_REFERENCES);
                return found;
            }
            if (cached.orElseGet(() -> visibility.isPrivate(repository))) {
                found.add(PrivateReferenceDetector.REPOSITORY_LINK);
                return found;
            }
        }
        return found;
    }

    /**
     * Returns the message a refused write is answered with.
     *
     * @param matched the pattern names {@link #refusal} reported
     * @return the private-link block message when a session link matched, the
     *         unchecked-references message when only that matched, otherwise
     *         the private-reference block message
     */
    public String blockMessage(List<String> matched) {
        if (matched.equals(List.of(UNCHECKED_REFERENCES))) {
            return UNCHECKED_MESSAGE;
        }
        boolean referenceOnly = matched.stream().allMatch(name ->
                name.equals(PrivateReferenceDetector.PRODUCT_NAME)
                        || name.equals(PrivateReferenceDetector.REPOSITORY_LINK)
                        || name.equals(UNCHECKED_REFERENCES));
        return referenceOnly ? PrivateReferenceDetector.blockMessage() : PrivateLinkDetector.blockMessage();
    }

    /**
     * Returns the repository a GitHub API URL or path addresses: the
     * {@code owner/repo} of a request path that begins with {@code /repos/}.
     * A {@code /repos/...} segment anywhere else, such as in the query of a
     * request to another route, does not name the target. A path with a
     * {@code .} or {@code ..} segment, whether delimited by slashes, backslashes
     * or their percent-encodings, names none, because the server may resolve
     * it to a different route. An unknown target is never treated as private,
     * so the write's references are then checked in full.
     *
     * @param url the URL or path, possibly {@code null}
     * @return the {@code owner/repo}, or {@code null} when it names none
     */
    static String targetRepository(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = REPOS_PATH.matcher(url);
        if (!m.matches()) {
            return null;
        }
        String path = url.split("[?#]", 2)[0];
        return DOT_SEGMENT.matcher(path).find() ? null : m.group(1) + "/" + m.group(2);
    }
}
