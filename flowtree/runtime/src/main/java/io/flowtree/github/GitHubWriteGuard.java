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
 * @author Michael Murray
 */
public class GitHubWriteGuard implements ConsoleFeatures {

    /** The {@code /repos/{owner}/{repo}} segment of a GitHub API URL or path. */
    private static final Pattern REPOS_PATH = Pattern.compile("/repos/([^/?#]+)/([^/?#]+)");

    /** The configured private repositories and products. */
    private final PrivateReferenceDetector privateReferences;

    /**
     * Creates a guard over the given private-repository configuration.
     *
     * @param privateReferences the configured private repositories and products
     */
    public GitHubWriteGuard(PrivateReferenceDetector privateReferences) {
        this.privateReferences = privateReferences;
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
        matched.addAll(privateReferences.scanFor(targetRepository(url), text));
        if (matched.isEmpty()) {
            return matched;
        }
        String redactedUrl = privateReferences.redact(PrivateLinkDetector.redact(url));
        warn("Refusing GitHub " + verb + " " + redactedUrl
                + ": it carries private content (" + String.join(",", matched) + ")");
        new PrivateLinkIncident(route, verb.toUpperCase(Locale.ROOT) + " " + redactedUrl, matched).record();
        return matched;
    }

    /**
     * Returns the message a refused write is answered with.
     *
     * @param matched the pattern names {@link #refusal} reported
     * @return the private-link block message when a session link matched,
     *         otherwise the private-reference block message
     */
    public String blockMessage(List<String> matched) {
        boolean referenceOnly = matched.stream().allMatch(name ->
                name.equals(PrivateReferenceDetector.PRODUCT_NAME)
                        || name.equals(PrivateReferenceDetector.REPOSITORY_LINK));
        return referenceOnly ? PrivateReferenceDetector.blockMessage() : PrivateLinkDetector.blockMessage();
    }

    /**
     * Returns the repository a GitHub API URL or path addresses.
     *
     * @param url the URL or path, possibly {@code null}
     * @return the {@code owner/repo}, or {@code null} when it names none
     */
    static String targetRepository(String url) {
        if (url == null) {
            return null;
        }
        Matcher m = REPOS_PATH.matcher(url);
        return m.find() ? m.group(1) + "/" + m.group(2) : null;
    }
}
