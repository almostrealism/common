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

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects references to configured private repositories and private products
 * in text bound for a public surface: a pull request title or body, a comment,
 * or a commit message.
 *
 * <p>{@link PrivateLinkDetector} finds private Claude session data, which is
 * private wherever it appears. A private product is different: its name and
 * repository are configuration of the machine, not of the public repository
 * the text is written to, so they are read from the environment
 * ({@value #NAMES_VARIABLE} and {@value #REPOSITORIES_VARIABLE}, both
 * comma-separated), the same variables the in-session checks
 * ({@code tools/mcp/commit/commit_check.py} and
 * {@code .claude/hooks/lib/private_url_check.py}) read. With neither set the
 * detector finds nothing.</p>
 *
 * <p>Two kinds of reference are found:</p>
 * <ul>
 *   <li>{@value #PRODUCT_NAME}: a configured product name as a whole word. A
 *       name written in lower case matches in any case; a name with capitals
 *       matches only as written, so a product named like an ordinary word is
 *       not found in prose that uses the word.</li>
 *   <li>{@value #REPOSITORY_LINK}: a GitHub URL, or an {@code owner/repo}
 *       slug, naming a private repository — one listed in
 *       {@value #REPOSITORIES_VARIABLE}, or one whose repository name is a
 *       configured product name. A slug of the second kind is told apart from
 *       a relative path such as {@code assets/lantern}, which has the same
 *       shape, by what marks it as a repository: it matches in any case when
 *       it carries an issue reference ({@code owner/product#4}) or its owner
 *       is the owner of a listed repository, and otherwise only where the
 *       product name itself would match. It must be a whole two-segment
 *       slug, so a longer path that ends in the product's name is not one.</li>
 * </ul>
 *
 * <p>A private repository naturally names itself, so a write whose target is a
 * private repository is not checked ({@link #scanFor}).</p>
 *
 * @author Michael Murray
 */
public final class PrivateReferenceDetector {

    /** The environment variable listing private product names, comma-separated. */
    public static final String NAMES_VARIABLE = "AR_PRIVATE_PRODUCT_NAMES";

    /** The environment variable listing private repositories as {@code owner/repo}, comma-separated. */
    public static final String REPOSITORIES_VARIABLE = "AR_PRIVATE_REPOSITORIES";

    /** The match name reported for a private product name. */
    public static final String PRODUCT_NAME = "private_product_name";

    /** The match name reported for a link to, or slug of, a private repository. */
    public static final String REPOSITORY_LINK = "private_repository_link";

    /** The text that replaces a private reference in {@link #redact}. */
    public static final String REDACTION = "(private reference removed)";

    /** The start of a GitHub host name, which no other host name character may precede. */
    private static final String HOST_START = "(?<![A-Za-z0-9.-])";

    /** A path separator: a slash, or a backslash, which a browser reads as one. */
    private static final String SEPARATOR = "[/\\\\]";

    /**
     * An optional port after a host. The port may be empty, as in
     * {@code https://github.com:/acme/closed}, which a browser reads as the
     * host without a port.
     */
    private static final String PORT = "(?::[0-9]*)?";

    /**
     * A GitHub web or API host, with its optional port, up to the owner
     * segment. The API host may carry the {@code repos} segment before it.
     */
    private static final String HOST_PATH = HOST_START + "(?:(?:www\\.)?github\\.com" + PORT + SEPARATOR
            + "|api\\.github\\.com" + PORT + SEPARATOR + "(?:repos" + SEPARATOR + ")?)";

    /** A GitHub host followed by the colon of an SCP-like git remote. */
    private static final String SCP_HOST = HOST_START + "(?:www\\.|api\\.)?github\\.com:";

    /**
     * The start of a GitHub repository URL in any of its forms — web
     * ({@code https://github.com/}), API ({@code https://api.github.com/repos/})
     * and SSH ({@code git@github.com:}) — up to where the {@code owner/repo}
     * segments begin. An {@code https://} or {@code ssh://} URL may carry
     * userinfo before the host, as a credentialed git remote does
     * ({@code https://user:token@github.com/}). The GitHub host must stand
     * alone, so {@code notgithub.com} is not one, and must be the URL's host,
     * so {@code https://github.com@other.example/} is not one either. A
     * backslash separates path segments like a slash, since a browser reads one
     * in an http(s) URL as a slash: {@code https://github.com\acme\closed}
     * links to {@code acme/closed}. Only the API host carries the {@code repos}
     * segment before the owner, so on the web host {@code repos} is the owner:
     * {@code https://github.com/repos/acme} links to {@code repos/acme}. A host
     * followed by a colon and digits carries a port, so
     * {@code https://github.com:443/acme/closed} links to {@code acme/closed},
     * and an empty port is no port, so {@code https://github.com:/acme/closed}
     * links to {@code acme/closed} as well;
     * the colon separates the owner only in the SCP-like form of a git remote
     * ({@code git@github.com:acme/closed}). A regular expression fragment,
     * case-insensitive.
     */
    public static final String GITHUB_URL_PREFIX =
            "(?i:(?:(?:https?|ssh)://(?:[^/@\\s]+@)?)?" + HOST_PATH + "|(?:git@)?" + SCP_HOST + ")";

    /** A GitHub URL, capturing the owner and repository segments. */
    private static final Pattern GITHUB_URL = Pattern.compile(GITHUB_URL_PREFIX
            + "([A-Za-z0-9_.-]+)[/\\\\]([A-Za-z0-9_.-]+)[^\\s)\\]\"'<>`]*");

    /**
     * The repository part of a GitHub URL, ending after the {@code owner/repo}
     * segments so that a further GitHub URL embedded in the rest of it (a query
     * parameter, a fragment) is found as a reference of its own.
     */
    private static final Pattern GITHUB_REPOSITORY = Pattern.compile(GITHUB_URL_PREFIX
            + "([A-Za-z0-9_.-]+)[/\\\\]([A-Za-z0-9_.-]+)");

    /**
     * The path of a GitHub URL from its owner segment on, ending at a query, a
     * fragment or the end of the link.
     */
    private static final Pattern URL_PATH = Pattern.compile("[^\\s)\\]\"'<>`?#]*");

    /** The leading run of characters a GitHub owner or repository name may carry. */
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]*");

    /**
     * The punctuation that ends a sentence or a clause rather than a link when
     * it follows one, as a Markdown autolink reads it: {@code .}, {@code ,},
     * {@code ;}, {@code :} and {@code !}.
     */
    private static final String TRAILING_PUNCTUATION = ".,;:!";

    /**
     * A bare {@code owner/repo} slug. A repository given in any other shape that
     * is not a {@link #GITHUB_URL} (a URL on another host, a longer path) names
     * no GitHub repository and so is never private.
     */
    private static final Pattern SLUG = Pattern.compile("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+");

    /** An {@code owner/repo#N} issue or pull request reference, capturing the owner and repository. */
    private static final Pattern ISSUE_REFERENCE = Pattern.compile(
            "(?<![A-Za-z0-9_./-])([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)#\\d+(?![A-Za-z0-9_])");

    /** The message a refused write is answered with. */
    private static final String BLOCK_MESSAGE = "BLOCKED: this write names a private repository or"
            + " private product in a repository that is not itself private. Describe the change"
            + " in platform terms and remove the link or name; a public repository must never"
            + " point at a private one.";

    /** The configured product names, as written. */
    private final List<String> names;

    /** The configured private repositories, lower-cased {@code owner/repo}. */
    private final List<String> repositories;

    /** The whole-word pattern over every product name, or {@code null} when there are none. */
    private final Pattern namePattern;

    /**
     * The {@code owner/repo} slug patterns of every private repository: each
     * listed repository, and each repository named like a product under any owner.
     */
    private final List<Pattern> slugPatterns;

    /**
     * Creates a detector over explicit configuration.
     *
     * @param names        private product names; blank entries are ignored
     * @param repositories private repositories as {@code owner/repo}; blank entries are ignored
     */
    public PrivateReferenceDetector(Collection<String> names, Collection<String> repositories) {
        this.names = new ArrayList<>();
        for (String name : names) {
            if (name != null && !name.isBlank()) {
                this.names.add(name.strip());
            }
        }
        this.repositories = new ArrayList<>();
        for (String repository : repositories) {
            if (repository != null && !repository.isBlank()) {
                this.repositories.add(repository.strip().toLowerCase(Locale.ROOT));
            }
        }
        this.namePattern = compileNames(this.names);
        this.slugPatterns = compileSlugs(this.names, this.repositories);
    }

    /**
     * Creates a detector configured from {@value #NAMES_VARIABLE} and
     * {@value #REPOSITORIES_VARIABLE}.
     *
     * @return the detector; one that finds nothing when neither variable is set
     */
    public static PrivateReferenceDetector fromEnvironment() {
        return new PrivateReferenceDetector(parseList(System.getenv(NAMES_VARIABLE)),
                parseList(System.getenv(REPOSITORIES_VARIABLE)));
    }

    /**
     * Splits a comma-separated configuration value.
     *
     * @param raw the value, possibly {@code null}
     * @return the trimmed, non-blank entries
     */
    static List<String> parseList(String raw) {
        List<String> entries = new ArrayList<>();
        if (raw != null) {
            for (String entry : raw.split(",")) {
                if (!entry.isBlank()) {
                    entries.add(entry.strip());
                }
            }
        }
        return entries;
    }

    /**
     * Compiles the names into one whole-word pattern.
     *
     * @param names the product names
     * @return the pattern, or {@code null} when there are no names
     */
    private static Pattern compileNames(List<String> names) {
        if (names.isEmpty()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String name : names) {
            parts.add(name.equals(name.toLowerCase(Locale.ROOT))
                    ? "(?i:" + Pattern.quote(name) + ")" : Pattern.quote(name));
        }
        return Pattern.compile("(?<![A-Za-z0-9_])(?:" + String.join("|", parts) + ")(?![A-Za-z0-9_])");
    }

    /**
     * Compiles the slug patterns of every private repository.
     *
     * @param names        the product names; a repository named like one is private
     * @param repositories the listed private repositories, lower-cased
     * @return the patterns, those carrying an issue reference first so that
     *         redaction removes the reference whole
     */
    private static List<Pattern> compileSlugs(List<String> names, List<String> repositories) {
        List<Pattern> patterns = new ArrayList<>();
        List<String> owners = new ArrayList<>();
        for (String repository : repositories) {
            patterns.add(Pattern.compile("(?i)(?<![A-Za-z0-9_.-])" + Pattern.quote(repository)
                    + "(?![A-Za-z0-9_-])"));
            int slash = repository.indexOf('/');
            String owner = slash > 0 ? Pattern.quote(repository.substring(0, slash)) : null;
            if (owner != null && !owners.contains(owner)) {
                owners.add(owner);
            }
        }
        String start = "(?<![A-Za-z0-9_./-])";
        String anyOwner = "[A-Za-z0-9_.-]+/";
        String end = "(?![A-Za-z0-9_/-])";
        for (String name : names) {
            String quoted = Pattern.quote(name);
            patterns.add(Pattern.compile("(?i)" + start + anyOwner + quoted + "#\\d+(?![A-Za-z0-9_])"));
            if (!owners.isEmpty()) {
                patterns.add(Pattern.compile("(?i)" + start + "(?:" + String.join("|", owners) + ")/"
                        + quoted + end));
            }
            String asWritten = name.equals(name.toLowerCase(Locale.ROOT)) ? "(?i:" + quoted + ")" : quoted;
            patterns.add(Pattern.compile(start + anyOwner + asWritten + end));
        }
        return patterns;
    }

    /**
     * Returns the message a write refused by this detector is answered with.
     *
     * @return the block message; never {@code null}
     */
    public static String blockMessage() {
        return BLOCK_MESSAGE;
    }

    /**
     * Returns whether any product or repository is configured.
     *
     * @return {@code true} when the detector can find anything
     */
    public boolean isConfigured() {
        return !names.isEmpty() || !repositories.isEmpty();
    }

    /**
     * Returns whether {@code repository} is a private repository: listed in the
     * configuration, or named like a configured product. Anything that is
     * neither a GitHub URL nor a bare {@code owner/repo} slug — a URL on another
     * host, for instance — is not a private repository, so a write addressed to
     * it is still checked. The GitHub URL must start the target: a URL on
     * another host that merely embeds a GitHub URL in its path names no GitHub
     * repository.
     *
     * @param repository an {@code owner/repo} slug or a GitHub repository URL;
     *                   may be {@code null}
     * @return {@code true} when the repository is private
     */
    public boolean isPrivateRepository(String repository) {
        if (repository == null || repository.isBlank()) {
            return false;
        }
        String slug = repository.strip();
        Matcher url = GITHUB_URL.matcher(slug);
        if (url.lookingAt()) {
            slug = url.group(1) + "/" + url.group(2);
        }
        slug = withoutGitSuffix(slug).toLowerCase(Locale.ROOT);
        if (!SLUG.matcher(slug).matches()) {
            return false;
        }
        if (repositories.contains(slug)) {
            return true;
        }
        String name = slug.substring(slug.lastIndexOf('/') + 1);
        for (String product : names) {
            if (product.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the kinds of private reference {@code text} carries, deduplicated.
     * The text is {@linkplain PrivateLinkDetector#normalise normalised} first,
     * so an entity- or percent-encoded reference is found like a plain one.
     *
     * @param text the text to scan, possibly {@code null}
     * @return {@value #REPOSITORY_LINK} and/or {@value #PRODUCT_NAME}; empty when clean
     */
    public List<String> scan(String text) {
        List<String> hits = new ArrayList<>();
        if (text == null || text.isEmpty() || !isConfigured()) {
            return hits;
        }
        String normalised = PrivateLinkDetector.normalise(text);
        if (containsRepositoryReference(normalised)) {
            hits.add(REPOSITORY_LINK);
        }
        if (namePattern != null && namePattern.matcher(normalised).find()) {
            hits.add(PRODUCT_NAME);
        }
        return hits;
    }

    /**
     * Returns the kinds of private reference {@code text} carries when it is
     * written to {@code targetRepository}, which is nothing when the target is
     * itself a private repository.
     *
     * @param targetRepository the {@code owner/repo} the text is written to, or
     *                         {@code null} when unknown (the text is then checked)
     * @param text             the text to scan
     * @return the matched kinds; empty when clean or when the target is private
     */
    public List<String> scanFor(String targetRepository, String text) {
        return isPrivateRepository(targetRepository) ? new ArrayList<>() : scan(text);
    }

    /**
     * Returns {@code text} with every private reference replaced by
     * {@link #REDACTION}: private repository links and slugs first, then
     * product names.
     *
     * @param text the text to redact, possibly {@code null}
     * @return the redacted text; {@code ""} when {@code text} is {@code null}
     */
    public String redact(String text) {
        if (text == null) {
            return "";
        }
        if (!isConfigured() || scan(text).isEmpty()) {
            return text;
        }
        String result = PrivateLinkDetector.normalise(text);
        Matcher url = GITHUB_URL.matcher(result);
        StringBuilder sb = new StringBuilder();
        while (url.find()) {
            String replacement = linksPrivateRepository(url.group()) ? REDACTION : url.group();
            url.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        url.appendTail(sb);
        result = sb.toString();
        for (Pattern slug : slugPatterns) {
            result = slug.matcher(result).replaceAll(Matcher.quoteReplacement(REDACTION));
        }
        if (namePattern != null) {
            result = namePattern.matcher(result).replaceAll(Matcher.quoteReplacement(REDACTION));
        }
        return result;
    }

    /**
     * Returns {@code text} as it may be written to {@code targetRepository}:
     * unchanged when the target is itself a private repository, otherwise
     * {@linkplain #redact redacted}. This is the redacting counterpart of
     * {@link #scanFor}.
     *
     * @param targetRepository the {@code owner/repo} the text is written to, or
     *                         {@code null} when unknown (the text is then redacted)
     * @param text             the text to redact, possibly {@code null}
     * @return the text fit for the target; {@code ""} when {@code text} is {@code null}
     */
    public String redactFor(String targetRepository, String text) {
        if (isPrivateRepository(targetRepository)) {
            return text == null ? "" : text;
        }
        return redact(text);
    }

    /**
     * Returns every GitHub repository {@code text} points at, whatever its
     * visibility: each GitHub URL's {@code owner/repo}, and each
     * {@code owner/repo#N} issue or pull request reference. A bare
     * {@code owner/repo} without an issue number is not one, since a relative
     * path has the same shape. The text is
     * {@linkplain PrivateLinkDetector#normalise normalised} first.
     *
     * @param text the text to read, possibly {@code null}
     * @return the referenced repositories as lower-case {@code owner/repo}, in
     *         order of first appearance, without duplicates
     */
    public static Set<String> referencedRepositories(String text) {
        Set<String> repositories = new LinkedHashSet<>();
        if (text == null || text.isEmpty()) {
            return repositories;
        }
        String normalised = PrivateLinkDetector.normalise(text);
        SortedMap<Integer, List<String>> byOffset = new TreeMap<>();
        Matcher url = GITHUB_REPOSITORY.matcher(normalised);
        while (url.find()) {
            byOffset.putIfAbsent(url.start(), UrlPath.at(normalised, url.start(1)).repositories());
        }
        Matcher issue = ISSUE_REFERENCE.matcher(normalised);
        while (issue.find()) {
            byOffset.putIfAbsent(issue.start(), List.of(withoutGitSuffix(issue.group(1) + "/" + issue.group(2))));
        }
        for (List<String> named : byOffset.values()) {
            for (String repository : named) {
                repositories.add(repository.toLowerCase(Locale.ROOT));
            }
        }
        return repositories;
    }

    /**
     * Returns {@code repository} without a trailing {@code .git}.
     *
     * @param repository an {@code owner/repo} slug
     * @return the slug without the suffix
     */
    private static String withoutGitSuffix(String repository) {
        return repository.replaceAll("(?i)\\.git$", "");
    }

    /**
     * The path of one GitHub URL, from its owner segment to its query, fragment
     * or end, and the repositories it names. A path with {@code .} or {@code ..}
     * segments names both the {@code owner/repo} written first and the one the
     * path resolves to, since a client or server that resolves the dot segments
     * reaches the second: {@code public/repo/../../acme/closed} links to
     * {@code acme/closed}. A dot segment is never an owner or repository.
     * Segments are separated by {@code /} or {@code \}, since a browser reads a
     * backslash in an http(s) path as a slash: {@code public/repo/..\..\acme\closed}
     * also links to {@code acme/closed}. Punctuation that follows the link in
     * prose is not part of it, so {@code acme/closed,} and {@code acme/closed.}
     * name {@code acme/closed}, and a segment is read as a name only up to the
     * first character a name cannot carry.
     *
     * @param start        the offset of the owner segment in the text
     * @param end          the offset just past the path
     * @param dotted       whether the path has a {@code .} or {@code ..} segment
     * @param repositories the named {@code owner/repo} slugs, as written, without {@code .git}
     */
    private record UrlPath(int start, int end, boolean dotted, List<String> repositories) {

        /**
         * Reads the path of the GitHub URL whose owner segment starts at
         * {@code start}. A {@code ..} above the owner segment is dropped, so
         * such a path resolves to the repository it climbs to.
         *
         * @param text  the normalised text
         * @param start the offset of the owner segment
         * @return the path
         */
        static UrlPath at(String text, int start) {
            Matcher m = URL_PATH.matcher(text).region(start, text.length());
            int end = withoutTrailingPunctuation(text, start, m.lookingAt() ? m.end() : start);
            String[] segments = text.substring(start, end).split("[/\\\\]");
            List<String> resolved = new ArrayList<>();
            boolean dotted = false;
            for (String segment : segments) {
                boolean dot = isDot(segment);
                dotted |= dot;
                if (segment.equals("..") && !resolved.isEmpty()) {
                    resolved.remove(resolved.size() - 1);
                } else if (!dot && !segment.isEmpty()) {
                    resolved.add(segment);
                }
            }
            List<String> repositories = new ArrayList<>();
            if (segments.length >= 2 && !isDot(segments[0]) && !isDot(segments[1])) {
                String first = slug(segments[0], segments[1]);
                if (first != null) {
                    repositories.add(first);
                }
            }
            if (dotted && resolved.size() >= 2) {
                String target = slug(resolved.get(0), resolved.get(1));
                if (target != null && repositories.stream().noneMatch(target::equalsIgnoreCase)) {
                    repositories.add(target);
                }
            }
            return new UrlPath(start, end, dotted, repositories);
        }

        /**
         * Returns {@code end} moved back past the punctuation that closes the
         * prose around a link. A trailing {@code .} is kept when it belongs to
         * a {@code .} or {@code ..} segment, so {@code acme/closed/..} keeps
         * its dot segment while {@code acme/closed.} loses its full stop.
         *
         * @param text  the normalised text
         * @param start the offset of the owner segment
         * @param end   the offset just past the path as matched
         * @return the offset just past the link
         */
        private static int withoutTrailingPunctuation(String text, int start, int end) {
            while (end > start && TRAILING_PUNCTUATION.indexOf(text.charAt(end - 1)) >= 0) {
                if (text.charAt(end - 1) == '.') {
                    String[] segments = text.substring(start, end).split("[/\\\\]", -1);
                    if (isDot(segments[segments.length - 1])) {
                        break;
                    }
                }
                end--;
            }
            return end;
        }

        /**
         * Returns the {@code owner/repo} slug a pair of path segments names,
         * each read only up to the first character a name cannot carry and
         * without a {@code .git} suffix.
         *
         * @param owner the owner segment
         * @param repo  the repository segment
         * @return the slug, or {@code null} when either segment starts with no name
         */
        private static String slug(String owner, String repo) {
            String ownerName = leadingName(owner);
            String repoName = leadingName(repo);
            if (ownerName.isEmpty() || repoName.isEmpty()) {
                return null;
            }
            return withoutGitSuffix(ownerName + "/" + repoName);
        }

        /**
         * Returns the leading run of name characters of a path segment.
         *
         * @param segment the segment
         * @return the name it starts with; possibly empty
         */
        private static String leadingName(String segment) {
            Matcher m = NAME.matcher(segment);
            return m.lookingAt() ? m.group() : "";
        }

        /**
         * Returns whether a path segment is {@code .} or {@code ..}.
         *
         * @param segment the segment
         * @return {@code true} for a dot segment
         */
        private static boolean isDot(String segment) {
            return segment.equals(".") || segment.equals("..");
        }
    }

    /**
     * Returns {@code text} with the {@code owner/repo} of every repository it
     * {@linkplain #referencedRepositories references}, other than
     * {@code targetRepository}, replaced by {@link #REDACTION}. Unlike
     * {@link #redact}, which removes only configured repositories, this needs
     * no knowledge of which repositories are private, so it is how a refused
     * write whose private reference GitHub reported can still be logged
     * without naming that reference. The text is
     * {@linkplain PrivateLinkDetector#normalise normalised} first.
     *
     * @param targetRepository the {@code owner/repo} to keep, or {@code null} to keep none
     * @param text             the text to redact, possibly {@code null}
     * @return the redacted text; {@code ""} when {@code text} is {@code null}
     */
    public static String redactRepositoriesExcept(String targetRepository, String text) {
        if (text == null) {
            return "";
        }
        String result = PrivateLinkDetector.normalise(text);
        Matcher url = GITHUB_REPOSITORY.matcher(result);
        StringBuilder urls = new StringBuilder();
        int last = 0;
        while (url.find()) {
            UrlPath path = UrlPath.at(result, url.start(1));
            if (path.start() >= last
                    && path.repositories().stream().anyMatch(repository -> !repository.equalsIgnoreCase(targetRepository))) {
                urls.append(result, last, path.start()).append(REDACTION);
                last = path.dotted() ? path.end() : url.end(2);
            }
        }
        result = urls.append(result.substring(last)).toString();
        Matcher issue = ISSUE_REFERENCE.matcher(result);
        StringBuilder issues = new StringBuilder();
        last = 0;
        while (issue.find()) {
            String repository = withoutGitSuffix(issue.group(1) + "/" + issue.group(2));
            if (!repository.equalsIgnoreCase(targetRepository)) {
                issues.append(result, last, issue.start(1)).append(REDACTION);
                last = issue.end(2);
            }
        }
        return issues.append(result.substring(last)).toString();
    }

    /**
     * Returns whether normalised text links to, or names the slug of, a private
     * repository.
     *
     * @param normalised the normalised text
     * @return {@code true} when a private repository is referenced
     */
    private boolean containsRepositoryReference(String normalised) {
        return linksPrivateRepository(normalised)
                || slugPatterns.stream().anyMatch(slug -> slug.matcher(normalised).find());
    }

    /**
     * Returns whether {@code text} carries a GitHub URL of a private repository,
     * including one embedded in the query or fragment of another GitHub URL and
     * one reached through {@code ..} segments of another GitHub URL's path.
     *
     * @param text the normalised text, or one GitHub URL in it
     * @return {@code true} when a private repository is linked
     */
    private boolean linksPrivateRepository(String text) {
        Matcher url = GITHUB_REPOSITORY.matcher(text);
        while (url.find()) {
            if (UrlPath.at(text, url.start(1)).repositories().stream().anyMatch(this::isPrivateRepository)) {
                return true;
            }
        }
        return false;
    }
}
