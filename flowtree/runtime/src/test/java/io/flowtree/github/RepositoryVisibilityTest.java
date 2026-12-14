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
import org.junit.Assert;
import org.junit.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Tests that {@link RepositoryVisibility} caches what GitHub reports, for a
 * limited time, and never caches an unknown answer.
 */
public class RepositoryVisibilityTest extends TestSuiteBase {

    /** A known status is asked once and then served from the cache, in any case. */
    @Test(timeout = 10000)
    public void knownStatusIsCached() {
        List<String> lookups = new ArrayList<>();
        RepositoryVisibility visibility = new RepositoryVisibility(repository -> {
            lookups.add(repository);
            return Optional.of(true);
        });
        assertTrue(visibility.isPrivate("example-org/closed-app"));
        assertTrue(visibility.isPrivate("Example-Org/Closed-App.git"));
        Assert.assertEquals(List.of("example-org/closed-app"), lookups);
    }

    /** A known status is asked again once its lifetime has passed. */
    @Test(timeout = 10000)
    public void knownStatusExpires() {
        AtomicLong now = new AtomicLong();
        List<Boolean> answers = new ArrayList<>(List.of(true, false));
        RepositoryVisibility visibility = new RepositoryVisibility(
                repository -> Optional.of(answers.remove(0)), Duration.ofMinutes(5), now::get,
                RepositoryVisibility.DEFAULT_MAX_ENTRIES);
        assertTrue(visibility.isPrivate("example-org/flipped"));
        now.addAndGet(Duration.ofMinutes(4).toNanos());
        assertTrue("still within its lifetime", visibility.isPrivate("example-org/flipped"));
        now.addAndGet(Duration.ofMinutes(2).toNanos());
        assertFalse("asked again after its lifetime", visibility.isPrivate("example-org/flipped"));
    }

    /** An unknown status is not private and is asked again next time. */
    @Test(timeout = 10000)
    public void unknownStatusIsNotCached() {
        List<String> lookups = new ArrayList<>();
        RepositoryVisibility visibility = new RepositoryVisibility(repository -> {
            lookups.add(repository);
            return Optional.empty();
        });
        assertFalse(visibility.isPrivate("example-org/vanished"));
        assertFalse(visibility.isPrivate("example-org/vanished"));
        Assert.assertEquals(2, lookups.size());
    }

    /** Something that is not an {@code owner/repo} slug is never looked up. */
    @Test(timeout = 10000)
    public void nonSlugsAreNotLookedUp() {
        List<String> lookups = new ArrayList<>();
        RepositoryVisibility visibility = new RepositoryVisibility(repository -> {
            lookups.add(repository);
            return Optional.of(true);
        });
        assertFalse(visibility.isPrivate(null));
        assertFalse(visibility.isPrivate("../.."));
        assertFalse(visibility.isPrivate("example-org"));
        assertFalse(visibility.isPrivate("a/b/c"));
        assertTrue(lookups.isEmpty());
    }

    /**
     * The cached status is returned for a fresh entry (in any case or with
     * {@code .git}) and {@code false} for a non-slug; it is empty for an
     * uncached, expired or unknown status, which would cost a lookup.
     */
    @Test(timeout = 10000)
    public void cachedStatusTracksTheCache() {
        AtomicLong now = new AtomicLong();
        List<String> lookups = new ArrayList<>();
        RepositoryVisibility visibility = new RepositoryVisibility(repository -> {
            lookups.add(repository);
            return repository.endsWith("vanished") ? Optional.empty() : Optional.of(true);
        }, Duration.ofMinutes(5), now::get, RepositoryVisibility.DEFAULT_MAX_ENTRIES);
        Assert.assertEquals(Optional.empty(), visibility.cachedStatus("example-org/known"));
        assertTrue(visibility.isPrivate("example-org/known"));
        Assert.assertEquals(Optional.of(true), visibility.cachedStatus("example-org/known"));
        Assert.assertEquals(Optional.of(true), visibility.cachedStatus("Example-Org/Known.git"));
        now.addAndGet(Duration.ofMinutes(6).toNanos());
        Assert.assertEquals("an expired status needs asking again",
                Optional.empty(), visibility.cachedStatus("example-org/known"));
        assertFalse(visibility.isPrivate("example-org/vanished"));
        Assert.assertEquals("an unknown status is never cached",
                Optional.empty(), visibility.cachedStatus("example-org/vanished"));
        Assert.assertEquals(Optional.of(false), visibility.cachedStatus(null));
        Assert.assertEquals(Optional.of(false), visibility.cachedStatus("a/b/c"));
        Assert.assertEquals("reading the cache never asks GitHub",
                List.of("example-org/known", "example-org/vanished"), lookups);
    }

    /**
     * A full cache makes room for a new repository by dropping the status
     * learned longest ago, so the cache never holds more than its size; a
     * repository already cached is refreshed in place without dropping another.
     */
    @Test(timeout = 10000)
    public void fullCacheDropsTheOldestStatus() {
        AtomicLong now = new AtomicLong();
        List<String> lookups = new ArrayList<>();
        RepositoryVisibility visibility = new RepositoryVisibility(repository -> {
            lookups.add(repository);
            return Optional.of(true);
        }, Duration.ofMinutes(5), now::get, 2);
        assertTrue(visibility.isPrivate("example-org/first"));
        now.addAndGet(Duration.ofSeconds(1).toNanos());
        assertTrue(visibility.isPrivate("example-org/second"));
        now.addAndGet(Duration.ofSeconds(1).toNanos());
        assertTrue(visibility.isPrivate("example-org/third"));

        Assert.assertEquals("the oldest status was dropped",
                Optional.empty(), visibility.cachedStatus("example-org/first"));
        Assert.assertEquals(Optional.of(true), visibility.cachedStatus("example-org/second"));
        Assert.assertEquals(Optional.of(true), visibility.cachedStatus("example-org/third"));
        assertTrue("a dropped status is asked again", visibility.isPrivate("example-org/first"));
        Assert.assertEquals(List.of("example-org/first", "example-org/second",
                "example-org/third", "example-org/first"), lookups);
        Assert.assertEquals("asking again dropped the next oldest",
                Optional.empty(), visibility.cachedStatus("example-org/second"));
    }

    /**
     * Making room drops expired statuses before any fresh one, so a fresh
     * status survives even when expired ones outnumber it.
     */
    @Test(timeout = 10000)
    public void fullCacheDropsExpiredStatusesBeforeFreshOnes() {
        AtomicLong now = new AtomicLong();
        RepositoryVisibility visibility = new RepositoryVisibility(
                repository -> Optional.of(false), Duration.ofMinutes(5), now::get, 3);
        assertFalse(visibility.isPrivate("example-org/stale-one"));
        assertFalse(visibility.isPrivate("example-org/stale-two"));
        now.addAndGet(Duration.ofMinutes(4).toNanos());
        assertFalse(visibility.isPrivate("example-org/fresh"));
        now.addAndGet(Duration.ofMinutes(2).toNanos());
        assertFalse(visibility.isPrivate("example-org/new-one"));
        assertFalse(visibility.isPrivate("example-org/new-two"));

        Assert.assertEquals("the fresh status survives both additions",
                Optional.of(false), visibility.cachedStatus("example-org/fresh"));
        Assert.assertEquals(Optional.of(false), visibility.cachedStatus("example-org/new-one"));
        Assert.assertEquals(Optional.of(false), visibility.cachedStatus("example-org/new-two"));
        Assert.assertEquals(Optional.empty(), visibility.cachedStatus("example-org/stale-one"));
        Assert.assertEquals(Optional.empty(), visibility.cachedStatus("example-org/stale-two"));
    }

    /**
     * Threads storing different repositories at the same moment never leave
     * the cache holding more than its size: every lookup is held until all of
     * them have finished, so the stores race, and afterwards at most
     * {@code size} of the repositories are still cached.
     */
    @Test(timeout = 30000)
    public void concurrentStoresStayWithinTheSize() throws Exception {
        int size = 4;
        int threads = 16;
        CyclicBarrier released = new CyclicBarrier(threads);
        RepositoryVisibility visibility = new RepositoryVisibility(repository -> {
            try {
                released.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return Optional.of(true);
        }, Duration.ofMinutes(5), () -> 0L, size);

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> answers = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                String repository = "example-org/concurrent-" + i;
                answers.add(pool.submit(() -> visibility.isPrivate(repository)));
            }
            for (Future<Boolean> answer : answers) {
                assertTrue(answer.get(20, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        int cached = 0;
        for (int i = 0; i < threads; i++) {
            if (visibility.cachedStatus("example-org/concurrent-" + i).isPresent()) {
                cached++;
            }
        }
        Assert.assertEquals("the cache is full but holds no more than its size", size, cached);
    }

    /** A cache that can hold nothing is refused. */
    @Test(timeout = 10000)
    public void cacheSizeMustBePositive() {
        try {
            new RepositoryVisibility(repository -> Optional.of(true), Duration.ofMinutes(5), System::nanoTime, 0);
            Assert.fail("a cache size of zero was accepted");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("maxEntries"));
        }
    }

    /**
     * A lookup that started earlier but finishes after a newer one does not
     * replace the newer answer, and the slower caller is given the newer answer.
     * The interleaving is made deterministic by asking again from inside the
     * first lookup, with the clock moved on.
     */
    @Test(timeout = 10000)
    public void slowerOlderLookupDoesNotReplaceANewerAnswer() {
        AtomicLong now = new AtomicLong();
        List<Boolean> answers = new ArrayList<>(List.of(true, false));
        List<Boolean> nested = new ArrayList<>();
        RepositoryVisibility[] visibility = new RepositoryVisibility[1];
        visibility[0] = new RepositoryVisibility(repository -> {
            Boolean answer = answers.remove(0);
            if (answer) {
                now.addAndGet(Duration.ofSeconds(1).toNanos());
                nested.add(visibility[0].isPrivate(repository));
            }
            return Optional.of(answer);
        }, Duration.ofMinutes(5), now::get, RepositoryVisibility.DEFAULT_MAX_ENTRIES);

        assertFalse("the slower caller gets the newer answer", visibility[0].isPrivate("example-org/flipped"));
        Assert.assertEquals(List.of(false), nested);
        Assert.assertEquals(Optional.of(false), visibility[0].cachedStatus("example-org/flipped"));
        assertFalse("the newer answer stays cached", visibility[0].isPrivate("example-org/flipped"));
        assertTrue(answers.isEmpty());
    }

    /**
     * An unknown answer from a lookup of an expired entry does not remove a
     * fresh answer another lookup stored while it was running.
     */
    @Test(timeout = 10000)
    public void unknownAnswerDoesNotRemoveANewerOne() {
        AtomicLong now = new AtomicLong();
        List<Optional<Boolean>> answers = new ArrayList<>(
                List.of(Optional.of(true), Optional.empty(), Optional.of(false)));
        RepositoryVisibility[] visibility = new RepositoryVisibility[1];
        visibility[0] = new RepositoryVisibility(repository -> {
            Optional<Boolean> answer = answers.remove(0);
            if (answer.isEmpty()) {
                now.addAndGet(Duration.ofSeconds(1).toNanos());
                assertFalse(visibility[0].isPrivate(repository));
            }
            return answer;
        }, Duration.ofMinutes(5), now::get, RepositoryVisibility.DEFAULT_MAX_ENTRIES);

        assertTrue(visibility[0].isPrivate("example-org/flipped"));
        now.addAndGet(Duration.ofMinutes(6).toNanos());
        assertFalse("an unknown answer is not private", visibility[0].isPrivate("example-org/flipped"));
        Assert.assertEquals("the newer answer survives the unknown one",
                Optional.of(false), visibility[0].cachedStatus("example-org/flipped"));
        assertFalse(visibility[0].isPrivate("example-org/flipped"));
        assertTrue(answers.isEmpty());
    }
}
