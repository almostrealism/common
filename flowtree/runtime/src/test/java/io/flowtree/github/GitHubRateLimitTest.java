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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that GitHub's rate-limit headers reach the proxy envelope, so a caller
 * refused by GitHub can back off for as long as GitHub asked.
 */
public class GitHubRateLimitTest extends TestSuiteBase {

    /**
     * A secondary-limit refusal carries its {@code retry-after}, and a primary
     * limit its remaining count and reset time, into the envelope.
     */
    @Test(timeout = 10000)
    public void rateLimitHeadersAreCarriedIntoTheEnvelope() {
        Map<String, String> headers = Map.of(
                "Retry-After", "60", "X-RateLimit-Remaining", "0",
                "X-RateLimit-Reset", "1766246400");
        GitHubRateLimit limit = GitHubRateLimit.from(headers::get);
        byte[] body = "{\"message\":\"You have exceeded a secondary rate limit\"}"
                .getBytes(StandardCharsets.UTF_8);

        String json = new GitHubProxyEnvelope(403, null, body, "application/json", limit).toJson();

        assertTrue(json, json.contains("\"retryAfter\":\"60\""));
        assertTrue(json, json.contains("\"rateLimitRemaining\":\"0\""));
        assertTrue(json, json.contains("\"rateLimitReset\":\"1766246400\""));
        assertTrue(json, json.startsWith("{\"status\":403,"));
    }

    /**
     * A response without the headers adds no members, so the envelope of an
     * ordinary response is unchanged.
     */
    @Test(timeout = 10000)
    public void absentHeadersAddNothing() {
        GitHubRateLimit limit = GitHubRateLimit.from(name -> null);
        assertEquals(GitHubRateLimit.NONE, limit);
        String json = new GitHubProxyEnvelope(200, null, "{}".getBytes(StandardCharsets.UTF_8),
                "application/json", limit).toJson();
        assertFalse(json, json.contains("retryAfter"));
        assertEquals("{\"status\":200,\"link\":\"\",\"body\":{}}", json);
    }
}
