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

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * One commit on a branch, as GitHub's compare and pull-request-commits
 * endpoints report it: its SHA, its message, and its parents.
 *
 * @param sha     the commit SHA
 * @param message the full commit message; {@code ""} when it has none
 * @param parents the parent SHAs, first parent first; empty when unknown
 * @author Michael Murray
 */
public record BranchCommit(String sha, String message, List<String> parents) {

    /** Maximum length GitHub accepts for a pull request title. */
    private static final int MAX_TITLE_LENGTH = 256;

    /** The number of SHA characters shown in a pass record. */
    private static final int SHORT_SHA = 7;

    /**
     * Creates a commit, normalising a {@code null} message to {@code ""} and
     * copying the parents.
     *
     * @param sha     the commit SHA
     * @param message the commit message, possibly {@code null}
     * @param parents the parent SHAs, possibly {@code null}
     */
    public BranchCommit {
        message = message == null ? "" : message;
        parents = parents == null ? List.of() : List.copyOf(parents);
    }

    /**
     * Reads a commit from one element of GitHub's {@code commits} array.
     *
     * @param json the commit object
     * @return the commit
     */
    public static BranchCommit fromJson(JsonNode json) {
        List<String> parents = new ArrayList<>();
        json.path("parents").forEach(parent -> parents.add(parent.path("sha").asText("")));
        return new BranchCommit(json.path("sha").asText(""),
                json.path("commit").path("message").asText(""), parents);
    }

    /**
     * Returns whether this is a merge commit. With the parents known that is
     * "more than one parent"; with them unknown (a commit read without its
     * parents) a {@code Merge ...} subject is taken as the sign.
     *
     * @return {@code true} for a merge commit
     */
    public boolean isMerge() {
        return parents.isEmpty() ? subject().startsWith("Merge ") : parents.size() > 1;
    }

    /**
     * Returns the commit's subject line, bounded to what GitHub accepts as a
     * pull request title.
     *
     * @return the subject; {@code ""} when the message is blank
     */
    public String subject() {
        return title("");
    }

    /**
     * Derives a pull request title from the commit message.
     *
     * <p>The subject line of a commit message is written to be read on its own,
     * which is exactly what a title needs to be. Over-long subjects are
     * truncated to what GitHub accepts.</p>
     *
     * @param fallback title to use when no subject line can be derived
     * @return the pull request title
     */
    public String title(String fallback) {
        for (String line : message.split("\n", -1)) {
            String subject = line.trim();
            if (!subject.isEmpty()) {
                return subject.length() <= MAX_TITLE_LENGTH ? subject
                        : subject.substring(0, MAX_TITLE_LENGTH - 3) + "...";
            }
        }
        return fallback;
    }

    /**
     * Derives a pull request body from the commit message: everything after
     * the subject line, which is the explanation the agent wrote for the
     * change. When the message is a subject alone {@code fallback} is used
     * instead, so the pull request still says what kind of work produced it.
     *
     * @param fallback body to use when the message carries no explanation
     * @return the pull request body
     */
    public String explanation(String fallback) {
        String[] lines = message.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (!lines[i].trim().isEmpty()) {
                String body = String.join("\n", Arrays.copyOfRange(lines, i + 1, lines.length)).strip();
                return body.isEmpty() ? fallback : body;
            }
        }
        return fallback;
    }

    /**
     * Returns the abbreviated SHA shown in a pass record.
     *
     * @return the first seven characters of the SHA
     */
    public String shortSha() {
        return sha.length() <= SHORT_SHA ? sha : sha.substring(0, SHORT_SHA);
    }
}
