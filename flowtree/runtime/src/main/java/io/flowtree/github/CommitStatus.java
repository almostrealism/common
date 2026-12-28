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

import io.flowtree.JsonFieldExtractor;

/**
 * A GitHub commit status: a named context on a commit with a state and a
 * one-line description, as the {@code POST /repos/{owner}/{repo}/statuses/{sha}}
 * endpoint takes it.
 *
 * @param context     the status context, e.g. {@code remediation-outcome}
 * @param state       one of {@code error}, {@code failure}, {@code pending},
 *                    {@code success}
 * @param description the one-line description; shortened to
 *                    {@link #MAX_DESCRIPTION} characters when sent
 * @author Michael Murray
 * @see GitHubProxyHandler#setCommitStatus
 */
public record CommitStatus(String context, String state, String description) {

    /** The longest description GitHub accepts on a commit status. */
    public static final int MAX_DESCRIPTION = 140;

    /** The state of a status that records a failure. */
    public static final String FAILURE = "failure";

    /**
     * Returns the request body that sets this status, with the description
     * shortened to {@link #MAX_DESCRIPTION} characters (an ellipsis marks a cut).
     *
     * @return the JSON body
     */
    public String toJson() {
        String text = description == null ? "" : description.strip();
        if (text.length() > MAX_DESCRIPTION) {
            text = text.substring(0, MAX_DESCRIPTION - 1) + "…";
        }
        return "{\"state\":\"" + JsonFieldExtractor.escapeJson(state)
                + "\",\"context\":\"" + JsonFieldExtractor.escapeJson(context)
                + "\",\"description\":\"" + JsonFieldExtractor.escapeJson(text) + "\"}";
    }
}
