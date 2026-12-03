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

import java.io.File;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * The one definition, for the FlowTree Java code, of whether a path is marked
 * as not requiring review by a {@code .ftignore} marker file.
 *
 * <p>A directory that contains a file named {@value #MARKER_FILE_NAME} is
 * marked, recursively: that directory and everything beneath it is ignored.
 * Presence of the marker is what matters — the contents of the marker file are
 * not interpreted. A purely generated or bookkeeping directory (the
 * vendor-promotion inventory, for one) carries the marker so that a commit
 * touching only such directories counts as "no change that requires review"
 * everywhere FlowTree or CI asks whether something changed.</p>
 *
 * <p>The matching algorithm is shared with the Python implementation in
 * {@code tools/ci/ftignore.py}; both are driven by the same fixtures in
 * {@code tools/ci/testdata/ftignore-cases.json} so they cannot drift apart.
 * "Ignored" means: some ancestor directory of the path (the repository root
 * included) contains the marker file. The path's own basename is never treated
 * as a directory, so a marker only ignores paths strictly beneath its
 * directory, and the marker file itself is ignored because it sits inside the
 * directory it marks.</p>
 *
 * <p><b>Trust.</b> Deciding whether a change needs no review is a trust
 * question, so the marker directories must be resolved from the trusted
 * base/parent tree the change is measured against, never from the changed tree
 * itself: otherwise a single change could add {@code src/.ftignore} beside
 * {@code src/Changed.java} and exempt its own code from review. The callers
 * therefore resolve markers with {@link #markerDirectories(Collection)} over a
 * listing of the trusted ref and decide exemption with
 * {@link #allIgnored(Set, Collection)}. That method also treats a marker file
 * as a reviewable change in its own right ({@link #isMarkerFile(String)}): a
 * change that adds, edits or removes a {@code .ftignore} is never exempt, which
 * is what makes resolving from the base tree safe — the marker's introduction
 * is always reviewed before any later change relies on it.</p>
 */
public final class FtignoreMatcher {

    /** The name of the marker file whose presence marks a directory. */
    public static final String MARKER_FILE_NAME = ".ftignore";

    /** This class is a holder of static matching methods; it is not instantiated. */
    private FtignoreMatcher() { }

    /**
     * Returns whether {@code repoRelativePath} is ignored given the set of
     * directories that contain a {@value #MARKER_FILE_NAME} marker.
     *
     * <p>This is the pure form of the rule, with no filesystem access, used by
     * the shared fixtures. A marker directory is repository-relative and
     * {@code '/'}-separated, with the empty string denoting the repository
     * root; a trailing slash is tolerated.</p>
     *
     * @param markerDirectories the directories holding a marker
     * @param repoRelativePath  the repository-relative path to test
     * @return {@code true} when an ancestor directory of the path is marked
     */
    public static boolean isIgnored(Set<String> markerDirectories, String repoRelativePath) {
        if (markerDirectories == null || markerDirectories.isEmpty()) {
            return false;
        }
        Set<String> normalized = normalizeMarkers(markerDirectories);
        String[] directories = ancestorDirectories(repoRelativePath);
        if (directories == null) {
            return false;
        }
        for (String directory : directories) {
            if (normalized.contains(directory)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the marker directories present among a set of tracked paths,
     * repository-relative and {@code '/'}-separated (the empty string denotes a
     * root marker). A path is a marker when its basename is exactly
     * {@value #MARKER_FILE_NAME}, so a file such as {@code foo.ftignore} is not
     * one. This is how a caller resolves the marker set from a trusted ref's
     * file listing (see the class javadoc on trust).
     *
     * @param trackedPaths the tracked repository-relative paths
     * @return the directories holding a marker; never {@code null}
     */
    public static Set<String> markerDirectories(Collection<String> trackedPaths) {
        Set<String> markers = new HashSet<>();
        if (trackedPaths == null) {
            return markers;
        }
        for (String path : trackedPaths) {
            String normalized = canonicalPath(path);
            if (normalized == null || !isMarkerFile(normalized)) {
                continue;
            }
            int slash = normalized.lastIndexOf('/');
            markers.add(slash < 0 ? "" : normalized.substring(0, slash));
        }
        return markers;
    }

    /**
     * Returns whether {@code repoRelativePath} is itself a {@value #MARKER_FILE_NAME}
     * marker file (by basename). Such a path is always a reviewable change, so a
     * change that adds, edits or removes a marker is never exempt from review.
     *
     * @param repoRelativePath the repository-relative path to test
     * @return {@code true} when the path's basename is {@value #MARKER_FILE_NAME}
     */
    public static boolean isMarkerFile(String repoRelativePath) {
        String normalized = canonicalPath(repoRelativePath);
        if (normalized == null) {
            return false;
        }
        int slash = normalized.lastIndexOf('/');
        String basename = slash < 0 ? normalized : normalized.substring(slash + 1);
        return MARKER_FILE_NAME.equals(basename);
    }

    /**
     * Returns whether {@code paths} is non-empty and every entry is exempt from
     * review given the directories marked in the trusted base/parent tree. An
     * entry is exempt when it lies under a marked directory and is not itself a
     * marker file. A marker introduced in the same change is not among
     * {@code markerDirectories} (which come from the trusted tree) and so cannot
     * exempt its siblings; and a marker file in the change set makes the change
     * reviewable. An empty collection is not "all ignored".
     *
     * @param markerDirectories the directories marked in the trusted base tree
     * @param paths             the repository-relative paths the change touched
     * @return {@code true} when there is at least one path and all are exempt
     */
    public static boolean allIgnored(Set<String> markerDirectories, Collection<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (String path : paths) {
            if (isMarkerFile(path) || !isIgnored(markerDirectories, path)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Normalises marker directories the way the Python twin does: backslashes to
     * forward slashes and any trailing slash removed, so a marker written
     * {@code docs/} matches the same paths as {@code docs}.
     *
     * @param markerDirectories the raw marker directories
     * @return the normalised marker directories
     */
    private static Set<String> normalizeMarkers(Set<String> markerDirectories) {
        Set<String> normalized = new HashSet<>();
        for (String marker : markerDirectories) {
            if (marker == null) {
                continue;
            }
            String value = marker.replace('\\', '/');
            while (value.endsWith("/")) {
                value = value.substring(0, value.length() - 1);
            }
            normalized.add(value);
        }
        return normalized;
    }

    /**
     * Returns {@code repoRelativePath} with backslashes normalised, any leading
     * {@code ./} or {@code /} stripped and trailing slashes removed, or
     * {@code null} when it is null or empty after normalisation.
     *
     * @param repoRelativePath the repository-relative path
     * @return the canonical form, or {@code null}
     */
    private static String canonicalPath(String repoRelativePath) {
        if (repoRelativePath == null) {
            return null;
        }
        String normalized = repoRelativePath.replace('\\', '/').trim();
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized.isEmpty() ? null : normalized;
    }

    /**
     * Returns whether {@code repoRelativePath} is ignored under the working
     * tree rooted at {@code workingDirectory}, reading marker files from disk.
     *
     * @param workingDirectory the repository working tree root
     * @param repoRelativePath the repository-relative path to test
     * @return {@code true} when an ancestor directory of the path holds a marker
     */
    public static boolean isIgnored(File workingDirectory, String repoRelativePath) {
        if (workingDirectory == null) {
            return false;
        }
        String[] directories = ancestorDirectories(repoRelativePath);
        if (directories == null) {
            return false;
        }
        for (String directory : directories) {
            File marker = directory.isEmpty()
                    ? new File(workingDirectory, MARKER_FILE_NAME)
                    : new File(new File(workingDirectory, directory), MARKER_FILE_NAME);
            if (marker.isFile()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns whether {@code paths} is non-empty and every one of its entries
     * is ignored under {@code workingDirectory}. An empty collection is not
     * "all ignored": a job that changed nothing has its own settled handling
     * and must not be reported as an ignored-only change.
     *
     * @param workingDirectory the repository working tree root
     * @param paths            the repository-relative paths to test
     * @return {@code true} when there is at least one path and all are ignored
     */
    public static boolean allIgnored(File workingDirectory, Collection<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (String path : paths) {
            if (!isIgnored(workingDirectory, path)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the ancestor directories of {@code repoRelativePath}, repository
     * root first, as repository-relative {@code '/'}-separated strings (the
     * root is the empty string). The path's own final segment is treated as the
     * file name and is never returned as a directory.
     *
     * @param repoRelativePath the repository-relative path
     * @return the ancestor directories, or {@code null} when the path is empty
     */
    private static String[] ancestorDirectories(String repoRelativePath) {
        if (repoRelativePath == null) {
            return null;
        }
        String normalized = repoRelativePath.replace('\\', '/').trim();
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        while (normalized.startsWith("/")) {
            normalized = normalized.substring(1);
        }
        if (normalized.isEmpty()) {
            return null;
        }
        String[] segments = normalized.split("/");
        // One entry per ancestor directory: the root (empty string) plus the
        // parent directory of each segment except the final one (the file name).
        String[] directories = new String[segments.length];
        directories[0] = "";
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < segments.length - 1; i++) {
            if (current.length() > 0) {
                current.append('/');
            }
            current.append(segments[i]);
            directories[i + 1] = current.toString();
        }
        return directories;
    }
}
