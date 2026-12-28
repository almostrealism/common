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

package io.flowtree.jobs;

import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.List;

/**
 * What a {@link CodingAgentJob} was submitted to deliver, declared by its
 * submitter and checked against what the job actually published.
 *
 * <p>Without a declaration a job that exits cleanly is a success whatever it
 * produced, so a research job that kept eighty minutes of output under an
 * ignored directory and committed nothing was reported as having succeeded.
 * With one, a job that ends without its deliverable is
 * {@link JobCompletionEvent.Status#FAILED}, with a message beginning
 * {@code deliverableMissing=<deliverable>} (see
 * {@link JobWorkOutcome#describeMissing(JobDeliverable)}).</p>
 *
 * <p>The wire form is one of:</p>
 * <ul>
 *   <li>{@code commit} — at least one commit pushed to the target branch;</li>
 *   <li>{@code commit:<glob>} — a pushed commit that touches a file matching
 *       the glob (for example {@code commit:docs/research/hpc/**}), which is how a
 *       research or planning job is told where its output must land;</li>
 *   <li>{@code report} — the job is expected to change nothing; its result is
 *       what it reports, so nothing is checked.</li>
 * </ul>
 *
 * @param kind     what has to be delivered
 * @param pathGlob for {@link Kind#COMMIT}, the glob a committed file must
 *                 match, or {@code null} for any file
 * @author Michael Murray
 */
public record JobDeliverable(Kind kind, String pathGlob) {

    /** The kinds of deliverable a submission may declare. */
    public enum Kind {
        /** A pushed commit, optionally restricted to paths matching a glob. */
        COMMIT("commit"),

        /** Nothing to publish; the job's report is its result. */
        REPORT("report");

        /** The wire name of this kind. */
        private final String wireName;

        /**
         * Creates a kind with its wire name.
         *
         * @param wireName the name used in the wire form
         */
        Kind(String wireName) {
            this.wireName = wireName;
        }

        /**
         * Returns the name used in the wire form.
         *
         * @return the wire name
         */
        public String wireName() {
            return wireName;
        }
    }

    /** The accepted wire forms, for error messages. */
    public static final String FORMS = "'commit', 'commit:<path-glob>' or 'report'";

    /**
     * Parses a deliverable from its wire form.
     *
     * @param wire the wire form, as described on this class
     * @return the deliverable
     * @throws IllegalArgumentException when {@code wire} is not one of {@link #FORMS}
     */
    public static JobDeliverable parse(String wire) {
        String value = wire == null ? "" : wire.trim();
        if (Kind.REPORT.wireName().equals(value)) {
            return new JobDeliverable(Kind.REPORT, null);
        }
        if (Kind.COMMIT.wireName().equals(value)) {
            return new JobDeliverable(Kind.COMMIT, null);
        }
        String prefix = Kind.COMMIT.wireName() + ":";
        if (value.startsWith(prefix) && value.length() > prefix.length()) {
            String glob = value.substring(prefix.length());
            FileSystems.getDefault().getPathMatcher("glob:" + glob);
            return new JobDeliverable(Kind.COMMIT, glob);
        }
        throw new IllegalArgumentException(
                "deliverable must be " + FORMS + ", got: '" + value + "'");
    }

    /**
     * Returns the wire form of this deliverable, the inverse of {@link #parse(String)}.
     *
     * @return the wire form
     */
    public String toWire() {
        return pathGlob == null ? kind.wireName() : kind.wireName() + ":" + pathGlob;
    }

    /**
     * Describes in prose what this deliverable requires of a job.
     *
     * @param targetBranch the branch the job publishes to
     * @return for example {@code a commit on feature/x touching docs/**}
     */
    public String describe(String targetBranch) {
        if (kind == Kind.REPORT) return "a report";
        String commit = "a commit on " + targetBranch;
        return pathGlob == null ? commit : commit + " touching " + pathGlob;
    }

    /**
     * Returns whether a job's published result delivers this.
     *
     * @param published      whether the job pushed a commit to its target branch
     * @param committedFiles the repository-relative paths that commit carried
     * @return {@code true} when nothing is missing
     */
    public boolean isMetBy(boolean published, List<String> committedFiles) {
        if (kind == Kind.REPORT) return true;
        if (!published) return false;
        if (pathGlob == null) return true;
        PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + pathGlob);
        return committedFiles.stream().anyMatch(file -> matcher.matches(Path.of(file)));
    }
}
