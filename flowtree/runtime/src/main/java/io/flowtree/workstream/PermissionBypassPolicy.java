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

package io.flowtree.workstream;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A workstream's policy for which branches' jobs may bypass the agent
 * runtime's interactive permission prompts: a list of branch-name prefixes.
 * Empty means no branch may, which is the default, because the grant lets a
 * session write the guardrails it runs under.
 *
 * <p>The policy is the workstream's own. Repositories have their own
 * conventions for which branches are allowed to change their tooling — one
 * names them {@code ci/}, another {@code infra/}, another has no such branch
 * at all — and a platform that hard-coded any one of them would force every
 * repository onto it. FlowTree supplies the mechanism and each workstream
 * states the policy. {@link Workstream} holds one and delegates its
 * {@code agentPermissionBypassBranches} accessors to it, so its public API is
 * unchanged.</p>
 *
 * @see Workstream#permitsAgentPermissionBypass(String)
 */
final class PermissionBypassPolicy {

    /** The branch-name prefixes, trimmed and never blank. */
    private List<String> prefixes = new ArrayList<>();

    /**
     * Returns the branch-name prefixes whose jobs may bypass the prompts.
     *
     * @return the prefixes, unmodifiable; empty when no branch is permitted
     */
    List<String> getPrefixes() {
        return Collections.unmodifiableList(prefixes);
    }

    /**
     * Sets the branch-name prefixes.
     *
     * <p>Blank entries are dropped rather than stored. An empty prefix is a
     * prefix of every branch name, so keeping one would turn a typo or a
     * trailing comma into a silent grant for the whole workstream — the one
     * mistake this list must not be able to make.</p>
     *
     * @param branchPrefixes the prefixes, or {@code null} for none
     */
    void setPrefixes(List<String> branchPrefixes) {
        List<String> copy = new ArrayList<>();
        if (branchPrefixes != null) {
            for (String prefix : branchPrefixes) {
                if (prefix == null) continue;
                String trimmed = prefix.trim();
                if (!trimmed.isEmpty()) copy.add(trimmed);
            }
        }
        this.prefixes = copy;
    }

    /**
     * Returns whether a job targeting {@code branch} may bypass the prompts:
     * {@code branch} starts with a configured prefix. A job with no target
     * branch is never permitted: the grant is scoped to work that lands
     * somewhere reviewable, and a branchless job has nowhere for the change
     * to be reviewed.
     *
     * @param branch the job's target branch; may be {@code null}
     * @return {@code true} when the bypass applies to this branch
     */
    boolean permits(String branch) {
        if (branch == null || branch.isEmpty()) return false;
        for (String prefix : prefixes) {
            if (branch.startsWith(prefix)) return true;
        }
        return false;
    }
}
