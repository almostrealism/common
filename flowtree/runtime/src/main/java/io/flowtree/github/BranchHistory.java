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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The commits a branch carries beyond its base, oldest first, as GitHub lists
 * them for a comparison or a pull request.
 *
 * <p>The list includes commits a merge brought in from another branch. What
 * <em>this</em> branch's own passes were is the {@linkplain #firstParentChain
 * first-parent chain} from its head: each job that pushed added one commit to
 * that chain, and a merge (from the base or from another branch) is one link
 * in it, while the merged-in commits hang off its second parent.</p>
 *
 * @param commits the commits, oldest first
 * @author Michael Murray
 */
public record BranchHistory(List<BranchCommit> commits) {

    /**
     * Creates a history, copying the commits.
     *
     * @param commits the commits, oldest first; {@code null} reads as none
     */
    public BranchHistory {
        commits = commits == null ? List.of() : List.copyOf(commits);
    }

    /**
     * Reads a history from a GitHub {@code commits} array.
     *
     * @param array the array of commit objects
     * @return the history; empty when {@code array} is not an array
     */
    public static BranchHistory fromJson(JsonNode array) {
        List<BranchCommit> commits = new ArrayList<>();
        if (array != null && array.isArray()) {
            array.forEach(node -> commits.add(BranchCommit.fromJson(node)));
        }
        return new BranchHistory(commits);
    }

    /**
     * Returns whether the history holds no commits.
     *
     * @return {@code true} when empty
     */
    public boolean isEmpty() {
        return commits.isEmpty();
    }

    /**
     * Returns the branch's own commits: the first-parent chain from
     * {@code headSha} back to the base, oldest first. When {@code headSha} is
     * not in the history the newest commit stands in for the head.
     *
     * @param headSha the branch head, possibly {@code null}
     * @return the chain; empty when the history is
     */
    public List<BranchCommit> firstParentChain(String headSha) {
        if (commits.isEmpty()) {
            return List.of();
        }
        Map<String, BranchCommit> bySha = new HashMap<>();
        for (BranchCommit commit : commits) {
            bySha.put(commit.sha(), commit);
        }
        BranchCommit current = headSha != null && bySha.containsKey(headSha)
                ? bySha.get(headSha) : commits.get(commits.size() - 1);
        List<BranchCommit> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        while (current != null && seen.add(current.sha())) {
            chain.add(current);
            current = current.parents().isEmpty() ? null : bySha.get(current.parents().get(0));
        }
        Collections.reverse(chain);
        return chain;
    }

    /**
     * Returns the commit that describes what the branch as a whole does: the
     * oldest non-merge commit on its first-parent chain. A later review, fix or
     * merge pass never displaces it.
     *
     * @param headSha the branch head, possibly {@code null}
     * @return the original change, or {@code null} when the chain has no
     *         non-merge commit with a message
     */
    public BranchCommit originalChange(String headSha) {
        for (BranchCommit commit : firstParentChain(headSha)) {
            if (!commit.isMerge() && !commit.subject().isEmpty()) {
                return commit;
            }
        }
        return null;
    }

    /**
     * Returns whether the history holds the commit {@code sha}.
     *
     * @param sha the commit SHA
     * @return {@code true} when some commit has that SHA
     */
    public boolean contains(String sha) {
        return commits.stream().anyMatch(commit -> commit.sha().equals(sha));
    }

    /**
     * Returns whether {@code title} and {@code body} are, together, the pull
     * request description the harness derives from one commit in the history:
     * its {@linkplain BranchCommit#title title} and its
     * {@linkplain BranchCommit#explanation explanation}.
     *
     * @param title    the pull request title
     * @param body     the pull request body
     * @param fallback the title or explanation of a commit that yields none
     * @return {@code true} when one commit yields both
     */
    public boolean hasDescription(String title, String body, String fallback) {
        return commits.stream().anyMatch(commit -> commit.title(fallback).equals(title)
                && commit.explanation(fallback).equals(body));
    }
}
