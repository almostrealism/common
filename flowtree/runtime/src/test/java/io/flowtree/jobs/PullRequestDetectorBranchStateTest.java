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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies that {@link PullRequestDetector#classifyBranchState(String)} maps a
 * {@code GET /pulls?head=...&state=all} response body to the right
 * {@link PullRequestDetector.BranchPullRequestState}: an open pull request wins
 * outright, the newest otherwise decides merged-versus-closed, an empty listing
 * is none, and an unreachable query is unknown.
 */
public class PullRequestDetectorBranchStateTest extends TestSuiteBase {

    /** The detector under test; {@code classifyBranchState} touches no network. */
    private final PullRequestDetector detector = new PullRequestDetector();

    /** A null body is a failed query, which must be reported as UNKNOWN. */
    @Test(timeout = 30000)
    public void nullBodyIsUnknown() {
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.UNKNOWN,
                detector.classifyBranchState(null));
    }

    /** An empty array means no pull request has ever named the branch. */
    @Test(timeout = 30000)
    public void emptyArrayIsNone() {
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.NONE,
                detector.classifyBranchState("[]"));
    }

    /** Any open pull request makes the branch OPEN regardless of order. */
    @Test(timeout = 30000)
    public void anyOpenIsOpen() {
        String body = "[{\"state\":\"closed\",\"merged_at\":\"2026-11-27T00:00:00Z\"},"
                + "{\"state\":\"open\"}]";
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.OPEN,
                detector.classifyBranchState(body));
    }

    /** With none open, a newest entry carrying a merge time is MERGED. */
    @Test(timeout = 30000)
    public void newestMergedIsMerged() {
        String body = "[{\"state\":\"closed\",\"merged_at\":\"2026-11-27T00:00:00Z\"}]";
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.MERGED,
                detector.classifyBranchState(body));
    }

    /** With none open and no merge time, the newest entry is CLOSED. */
    @Test(timeout = 30000)
    public void newestClosedUnmergedIsClosed() {
        String body = "[{\"state\":\"closed\",\"merged_at\":null}]";
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.CLOSED,
                detector.classifyBranchState(body));
    }

    /** The newest pull request (GitHub lists newest-first) decides merged-versus-closed. */
    @Test(timeout = 30000)
    public void newestEntryDecidesWhenNoneOpen() {
        String body = "[{\"state\":\"closed\",\"merged_at\":null},"
                + "{\"state\":\"closed\",\"merged_at\":\"2026-11-20T00:00:00Z\"}]";
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.CLOSED,
                detector.classifyBranchState(body));
    }

    /**
     * A listing sorted by last update may put an older pull request first (a
     * comment on it moves it up); the newest is still the one that decides.
     */
    @Test(timeout = 30000)
    public void newestIsTheHighestNumberWhateverTheOrder() {
        String body = "[{\"number\":7,\"state\":\"closed\",\"merged_at\":null},"
                + "{\"number\":9,\"state\":\"closed\",\"merged_at\":\"2026-11-20T00:00:00Z\"}]";
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.MERGED,
                detector.classifyBranchState(body));
    }

    /** A body that does not parse as JSON is reported as UNKNOWN, not misclassified. */
    @Test(timeout = 30000)
    public void unparseableBodyIsUnknown() {
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.UNKNOWN,
                detector.classifyBranchState("not json"));
    }

    /**
     * A well-formed but non-array body — a proxy or GitHub error object — is not
     * evidence that no pull request exists, so it must be UNKNOWN rather than NONE;
     * reporting NONE could reset a branch behind its base and discard work.
     */
    @Test(timeout = 30000)
    public void errorObjectBodyIsUnknown() {
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.UNKNOWN,
                detector.classifyBranchState("{\"message\":\"Not Found\"}"));
    }

    /** A JSON {@code null} literal is also non-array, hence UNKNOWN, not NONE. */
    @Test(timeout = 30000)
    public void jsonNullLiteralIsUnknown() {
        Assert.assertEquals(PullRequestDetector.BranchPullRequestState.UNKNOWN,
                detector.classifyBranchState("null"));
    }

    /**
     * The branch segment of the pull-request query path is URL-encoded, so a ref
     * containing {@code &} or {@code #} cannot be read as query syntax or a
     * fragment once the controller proxy decodes the outer url parameter. The
     * {@code owner:} separator stays literal so GitHub still parses the head filter.
     */
    @Test(timeout = 30000)
    public void queryPathEncodesBranchButNotSeparator() {
        String path = PullRequestDetector.pullsHeadQueryPath(
                "octo/repo", "octo", "feature/a&b#c", "all", 100);
        Assert.assertEquals(
                "/repos/octo/repo/pulls?head=octo:feature%2Fa%26b%23c&state=all&per_page=100",
                path);
    }
}
