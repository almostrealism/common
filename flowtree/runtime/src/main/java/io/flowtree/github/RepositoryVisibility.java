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

import java.time.Duration;
import java.util.Comparator;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * The real public/private status of GitHub repositories, as GitHub reports it,
 * cached so a write that names the same repository again costs no request.
 *
 * <p>The status comes from a lookup of {@code GET /repos/{owner}/{repo}} (see
 * {@link GitHubProxyHandler}), which answers {@code private: true} or
 * {@code false}. A repository the lookup cannot see — one that does not exist,
 * one no configured token can read, or one asked about while GitHub is
 * unreachable — has an unknown status, which {@link #isPrivate} reports as not
 * private; the configured lists of {@link io.flowtree.PrivateReferenceDetector}
 * still apply to it. A known status is remembered for {@link #DEFAULT_TTL}; an
 * unknown one is asked again next time.</p>
 *
 * <p>The repositories asked about come from the text of writes, so the cache is
 * bounded: it holds at most {@link #DEFAULT_MAX_ENTRIES} statuses, an expired
 * entry is dropped when it is read, and storing a new repository in a full
 * cache first drops every expired entry and then, while it is still full, the
 * oldest. Dropping an entry costs only a lookup the next time.</p>
 *
 * @author Michael Murray
 * @see GitHubWriteGuard
 */
public class RepositoryVisibility {

    /** How long a known status is trusted before it is asked again. */
    public static final Duration DEFAULT_TTL = Duration.ofHours(1);

    /** How many repository statuses the cache holds at most. */
    public static final int DEFAULT_MAX_ENTRIES = 10_000;

    /** One {@code owner/repo} segment pair; a segment of only dots names no repository. */
    private static final Pattern SLUG = Pattern.compile("(?!\\.+/)[a-z0-9_.-]+/(?!\\.+$)[a-z0-9_.-]+");

    /** Asks GitHub for a repository's status: private, public, or empty when unknown. */
    private final Function<String, Optional<Boolean>> lookup;

    /** How long a known status is trusted, in nanoseconds. */
    private final long ttlNanos;

    /** The monotonic clock the cache ages entries by. */
    private final LongSupplier clock;

    /** How many statuses the cache holds at most. */
    private final int maxEntries;

    /** Known statuses by lower-case {@code owner/repo}. */
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    /**
     * Creates a cache over {@code lookup} with the default lifetime and size.
     *
     * @param lookup answers a lower-case {@code owner/repo}'s status: {@code true}
     *               for private, {@code false} for public, empty when unknown
     */
    public RepositoryVisibility(Function<String, Optional<Boolean>> lookup) {
        this(lookup, DEFAULT_TTL, System::nanoTime, DEFAULT_MAX_ENTRIES);
    }

    /**
     * Creates a cache over {@code lookup} with an explicit lifetime, clock and size.
     *
     * @param lookup     answers a lower-case {@code owner/repo}'s status
     * @param ttl        how long a known status is trusted
     * @param clock      a monotonic nanosecond clock
     * @param maxEntries how many statuses the cache holds at most; at least one
     */
    RepositoryVisibility(Function<String, Optional<Boolean>> lookup, Duration ttl,
                         LongSupplier clock, int maxEntries) {
        if (maxEntries < 1) {
            throw new IllegalArgumentException("maxEntries must be at least 1: " + maxEntries);
        }
        this.lookup = lookup;
        this.ttlNanos = ttl.toNanos();
        this.clock = clock;
        this.maxEntries = maxEntries;
    }

    /**
     * Returns whether GitHub reports {@code repository} as private.
     *
     * <p>Lookups for the same repository may run concurrently. The answer kept,
     * and returned, is the one from the lookup that started last, and an
     * unknown answer removes only the expired entry its own lookup replaced,
     * never a newer one another lookup stored meanwhile.</p>
     *
     * @param repository an {@code owner/repo} slug, in any case, possibly ending
     *                   in {@code .git}; may be {@code null}
     * @return {@code true} only when the repository is known to be private
     */
    public boolean isPrivate(String repository) {
        String slug = slugOf(repository);
        if (slug == null) {
            return false;
        }
        long now = clock.getAsLong();
        Entry entry = cache.get(slug);
        if (isFresh(entry, now)) {
            return entry.isPrivate();
        }
        Optional<Boolean> status = lookup.apply(slug);
        if (status.isEmpty()) {
            if (entry != null) {
                cache.remove(slug, entry);
            }
            return false;
        }
        return remember(slug, new Entry(status.get(), now)).isPrivate();
    }

    /**
     * Returns the answer {@link #isPrivate} would give for {@code repository}
     * without asking GitHub: the cached status while it is fresh, and
     * {@code false} for something that names no repository. It is empty when
     * answering would cost a lookup, because the status is not cached, has
     * expired, or was unknown. A caller that bounds the requests one operation
     * may make reads the cache once through this method and counts a lookup
     * only when it is empty, so an entry expiring between that read and the
     * lookup cannot cost an uncounted request.
     *
     * @param repository an {@code owner/repo} slug, as {@link #isPrivate} accepts it
     * @return the status known without a lookup, or empty when one is needed
     */
    public Optional<Boolean> cachedStatus(String repository) {
        String slug = slugOf(repository);
        if (slug == null) {
            return Optional.of(false);
        }
        Entry entry = cache.get(slug);
        if (isFresh(entry, clock.getAsLong())) {
            return Optional.of(entry.isPrivate());
        }
        if (entry != null) {
            cache.remove(slug, entry);
        }
        return Optional.empty();
    }

    /**
     * Stores {@code entry} for {@code slug}, keeping a newer entry already
     * stored, and first makes room when {@code slug} is new and the cache is full.
     *
     * <p>This is the only way an entry enters the cache, and it is synchronized
     * so the size check, the eviction and the store happen as one step: two
     * threads storing different repositories into a nearly full cache cannot
     * both see room and leave it holding more than its size. Removals elsewhere
     * only shrink the cache, so they need no lock.</p>
     *
     * @param slug  the cache key
     * @param entry the status a lookup just produced
     * @return the entry kept for {@code slug}
     */
    private synchronized Entry remember(String slug, Entry entry) {
        if (!cache.containsKey(slug) && cache.size() >= maxEntries) {
            evict(entry.checkedAt());
        }
        return cache.merge(slug, entry, Entry::newer);
    }

    /**
     * Drops every expired entry and then, while the cache is still full, the
     * entry learned longest ago.
     *
     * @param now the current clock reading
     */
    private void evict(long now) {
        cache.values().removeIf(entry -> !isFresh(entry, now));
        while (cache.size() >= maxEntries) {
            cache.entrySet().stream()
                    .max(Comparator.comparingLong(e -> now - e.getValue().checkedAt()))
                    .ifPresent(oldest -> cache.remove(oldest.getKey(), oldest.getValue()));
        }
    }

    /**
     * Returns whether {@code entry} is present and still within its lifetime.
     *
     * @param entry the cached entry, possibly {@code null}
     * @param now   the current clock reading
     * @return {@code true} when the entry may be trusted
     */
    private boolean isFresh(Entry entry, long now) {
        return entry != null && now - entry.checkedAt() < ttlNanos;
    }

    /**
     * Returns the cache key for {@code repository}: lower case, without a
     * trailing {@code .git}.
     *
     * @param repository an {@code owner/repo} slug, possibly {@code null}
     * @return the key, or {@code null} when it names no repository
     */
    private static String slugOf(String repository) {
        if (repository == null) {
            return null;
        }
        String slug = repository.strip().toLowerCase(Locale.ROOT).replaceAll("\\.git$", "");
        return SLUG.matcher(slug).matches() ? slug : null;
    }

    /**
     * A known status and when it was learned.
     *
     * @param isPrivate whether the repository is private
     * @param checkedAt the clock reading when GitHub answered
     */
    private record Entry(boolean isPrivate, long checkedAt) {

        /**
         * Returns whichever of this entry and {@code other} comes from the
         * lookup that started later, so a slow lookup finishing after a newer
         * one never replaces its answer; a tie keeps this entry.
         *
         * @param other the entry a lookup just produced
         * @return the entry to keep
         */
        Entry newer(Entry other) {
            return other.checkedAt() - checkedAt > 0 ? other : this;
        }
    }
}
