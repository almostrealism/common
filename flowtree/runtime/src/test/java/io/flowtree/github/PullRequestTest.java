/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.flowtree.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.time.Instant;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests {@link PullRequest}'s URL parsers, which recover a pull request's
 * number and its repository's {@code owner/repo} from a pull-request URL when
 * no richer context (an auto-PR context, a listing's JSON) is available, and
 * how it tells a pull request from a fork apart from the listed repository's own.
 */
public class PullRequestTest extends TestSuiteBase {

    /** The pull-request number is read from the trailing {@code /pull/{n}}. */
    @Test(timeout = 30000)
    public void numberFromUrlReadsTrailingNumber() {
        assertEquals(123, PullRequest.numberFromUrl("https://github.com/acme/app/pull/123"));
        assertEquals(9, PullRequest.numberFromUrl("https://github.com/acme/app/pulls/9"));
        assertEquals(9, PullRequest.numberFromUrl("https://github.com/acme/app/pull/9/"));
    }

    /** A URL carrying no pull-request number yields {@code -1}, and so does {@code null}. */
    @Test(timeout = 30000)
    public void numberFromUrlRejectsUrlsWithoutANumber() {
        assertEquals(-1, PullRequest.numberFromUrl(null));
        assertEquals(-1, PullRequest.numberFromUrl("https://github.com/acme/app"));
        assertEquals(-1, PullRequest.numberFromUrl("https://github.com/acme/app/pull/x"));
    }

    /** The {@code owner/repo} is recovered from both the HTML and API PR URL forms. */
    @Test(timeout = 30000)
    public void ownerRepoFromUrlRecoversSlug() {
        assertEquals("acme/app", PullRequest.ownerRepoFromUrl("https://github.com/acme/app/pull/9"));
        assertEquals("acme/app", PullRequest.ownerRepoFromUrl("https://github.com/acme/app/pulls/123"));
        assertEquals("acme/app", PullRequest.ownerRepoFromUrl("https://github.com/acme/app/pull/9/"));
    }

    /**
     * A repository literally named {@code pull} is not confused with the
     * {@code /pull/{n}} separator: the last occurrence delimits the number.
     */
    @Test(timeout = 30000)
    public void ownerRepoFromUrlHandlesRepoNamedPull() {
        assertEquals("owner/pull", PullRequest.ownerRepoFromUrl("https://github.com/owner/pull/pull/9"));
    }

    /**
     * A non-GitHub host, a look-alike host, and a URL with no pull-request
     * number all yield {@code null} rather than a slug that would address an
     * unrelated repository.
     */
    @Test(timeout = 30000)
    public void ownerRepoFromUrlRejectsNonGitHubAndNumberlessUrls() {
        assertNull(PullRequest.ownerRepoFromUrl(null));
        assertNull(PullRequest.ownerRepoFromUrl("https://github.com/acme/app"));
        assertNull(PullRequest.ownerRepoFromUrl("https://gitlab.com/acme/app/pull/9"));
        assertNull(PullRequest.ownerRepoFromUrl("https://github.com.evil.example/acme/app/pull/9"));
    }

    /**
     * A pull request is from another repository only when its head repository
     * is present and differs, ignoring case; a deleted fork's pull request,
     * which has no head repository, is not.
     */
    @Test(timeout = 30000)
    public void isFromOtherRepositoryComparesHeadRepository() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PullRequest own = new PullRequest(mapper.readTree(
                "{\"head\":{\"ref\":\"feature\",\"repo\":{\"full_name\":\"Acme/App\"}}}"));
        PullRequest fork = new PullRequest(mapper.readTree(
                "{\"head\":{\"ref\":\"feature\",\"repo\":{\"full_name\":\"someone/app\"}}}"));
        PullRequest deletedFork = new PullRequest(mapper.readTree(
                "{\"head\":{\"ref\":\"feature\",\"repo\":null}}"));
        assertFalse(own.isFromOtherRepository("acme/app"));
        assertTrue(fork.isFromOtherRepository("acme/app"));
        assertFalse(deletedFork.isFromOtherRepository("acme/app"));
    }

    /**
     * {@link PullRequest#updatedAt()} parses GitHub's ISO-8601 {@code updated_at}
     * and yields {@code null} when it is absent, {@code null}, empty or malformed.
     */
    @Test(timeout = 30000)
    public void updatedAtParsesIsoInstantsAndRejectsTheRest() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        assertEquals(Instant.parse("2026-12-15T13:23:06Z"), new PullRequest(mapper.readTree(
                "{\"updated_at\":\"2026-12-15T13:23:06Z\"}")).updatedAt());
        assertNull(new PullRequest(mapper.readTree("{}")).updatedAt());
        assertNull(new PullRequest(mapper.readTree("{\"updated_at\":null}")).updatedAt());
        assertNull(new PullRequest(mapper.readTree("{\"updated_at\":\"\"}")).updatedAt());
        assertNull(new PullRequest(mapper.readTree("{\"updated_at\":\"yesterday\"}")).updatedAt());
    }

    /**
     * {@link PullRequest#hasReadableState()} accepts only {@code open} and
     * {@code closed}, exactly as GitHub spells them; an absent, {@code null},
     * empty, differently cased or unknown state is unreadable, and such a pull
     * request is neither open nor finished.
     */
    @Test(timeout = 30000)
    public void hasReadableStateAcceptsOnlyOpenAndClosed() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PullRequest open = new PullRequest(mapper.readTree("{\"state\":\"open\"}"));
        assertTrue(open.hasReadableState());
        assertTrue(open.isOpen());
        assertTrue(new PullRequest(mapper.readTree(
                "{\"state\":\"closed\",\"merged_at\":\"2026-01-01T00:00:00Z\"}")).hasReadableState());
        assertTrue(new PullRequest(mapper.readTree(
                "{\"state\":\"closed\",\"merged_at\":null}")).hasReadableState());

        for (String json : new String[] {"{}", "{\"state\":null}", "{\"state\":\"\"}",
                "{\"state\":\"OPEN\"}", "{\"state\":\"draft\"}", "{\"state\":1}"}) {
            PullRequest unreadable = new PullRequest(mapper.readTree(json));
            assertFalse(json, unreadable.hasReadableState());
            assertFalse(json, unreadable.isOpen());
        }
    }

    /**
     * A pull request is the same as another only when both carry the same
     * number in the same repository, read from their HTML URLs; the same
     * number in another repository is a different pull request.
     */
    @Test(timeout = 30000)
    public void isSamePullRequestComparesRepositoryAndNumber() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        PullRequest listed = new PullRequest(mapper.readTree(
                "{\"number\":42,\"state\":\"open\",\"html_url\":\"https://github.com/acme/app/pull/42\"}"));
        PullRequest event = new PullRequest(mapper.readTree(
                "{\"number\":42,\"merged\":true,\"html_url\":\"https://github.com/Acme/App/pull/42\"}"));
        PullRequest companion = new PullRequest(mapper.readTree(
                "{\"number\":42,\"html_url\":\"https://github.com/acme/companion/pull/42\"}"));
        PullRequest other = new PullRequest(mapper.readTree(
                "{\"number\":43,\"html_url\":\"https://github.com/acme/app/pull/43\"}"));
        PullRequest noUrl = new PullRequest(mapper.readTree("{\"number\":42}"));

        assertTrue(listed.isSamePullRequest(event));
        assertTrue(event.isSamePullRequest(listed));
        assertFalse(listed.isSamePullRequest(companion));
        assertFalse(listed.isSamePullRequest(other));
        assertFalse(listed.isSamePullRequest(null));
        assertFalse(noUrl.isSamePullRequest(noUrl));
    }
}
