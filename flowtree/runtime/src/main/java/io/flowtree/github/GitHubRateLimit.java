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

import java.util.function.Function;

/**
 * The rate-limit headers of one GitHub response, carried through the proxy so
 * a caller can back off for as long as GitHub asked instead of retrying blind.
 *
 * <p>GitHub signals a primary limit with {@code x-ratelimit-remaining: 0} and
 * the epoch second the window resets in {@code x-ratelimit-reset}, and a
 * secondary limit with a {@code retry-after} header (in seconds). Each value is
 * kept exactly as GitHub sent it, or {@code null} when the header was absent.</p>
 *
 * @param retryAfter the {@code retry-after} header, or {@code null}
 * @param remaining  the {@code x-ratelimit-remaining} header, or {@code null}
 * @param reset      the {@code x-ratelimit-reset} header, or {@code null}
 */
public record GitHubRateLimit(String retryAfter, String remaining, String reset) {

    /** A response that carried none of the headers. */
    public static final GitHubRateLimit NONE = new GitHubRateLimit(null, null, null);

    /**
     * Reads the rate-limit headers through a header lookup.
     *
     * @param header returns a response header's value by name, or {@code null}
     * @return the headers found
     */
    public static GitHubRateLimit from(Function<String, String> header) {
        return new GitHubRateLimit(header.apply("Retry-After"),
                header.apply("X-RateLimit-Remaining"), header.apply("X-RateLimit-Reset"));
    }

    /**
     * Appends the headers that were present to a JSON object under construction,
     * each as {@code ,"name":"value"}.
     *
     * @param json the JSON being built, positioned after at least one member
     */
    public void appendTo(StringBuilder json) {
        append(json, "retryAfter", retryAfter);
        append(json, "rateLimitRemaining", remaining);
        append(json, "rateLimitReset", reset);
    }

    /**
     * Appends one string member when its value is present.
     *
     * @param json  the JSON being built
     * @param name  the member name
     * @param value the value, or {@code null} to append nothing
     */
    private static void append(StringBuilder json, String name, String value) {
        if (value == null || value.isEmpty()) return;
        json.append(",\"").append(name).append("\":\"")
                .append(JsonFieldExtractor.escapeJson(value)).append("\"");
    }
}
