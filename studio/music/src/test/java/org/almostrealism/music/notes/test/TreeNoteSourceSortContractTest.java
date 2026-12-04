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

package org.almostrealism.music.notes.test;

import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.notes.NoteAudio;
import org.almostrealism.audio.notes.NoteAudioProvider;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.music.notes.TreeNoteSource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Pins the ordering contract of {@link TreeNoteSource}'s provider sort.
 *
 * <p>Building the provider list sorts it by each provider's content identifier.
 * For a file provider that identifier is computed lazily and can be absent
 * (while the file is still being written, as when a batch of new files has just
 * been copied into a watched library folder and background analysis is running)
 * and then present once the file can be read. Reading it live during every
 * comparison lets one provider's sort key change in the middle of the sort,
 * which violates the ordering contract {@link java.util.List#sort} requires and
 * intermittently raises {@link IllegalArgumentException}. The sort must snapshot
 * each key once so the comparison stays consistent and the result deterministic.</p>
 */
public class TreeNoteSourceSortContractTest extends TestSuiteBase {

	/**
	 * Enough providers that an inconsistent comparator is detected: a list sorted
	 * with fewer than {@code MIN_MERGE} (32) elements uses a binary insertion sort
	 * that does not check the ordering contract.
	 */
	private static final int PROVIDER_COUNT = 128;

	/**
	 * A file provider whose content identifier is not yet settled: the first read
	 * reports it absent (the file cannot be read yet), and successive later reads
	 * need not agree with one another. This stands in for the window while a
	 * watched library is analysed in the background — a file still being written
	 * reads as absent and then present, and the unsynchronized identifier cache
	 * can hand back different answers to interleaved readers. A sort that reads
	 * the identifier live during every comparison therefore sees a key that
	 * changes underneath it.
	 */
	private static class ResolvingProvider extends FileWaveDataProvider {
		/** The number of times the identifier has been read. */
		private int reads;

		/**
		 * Creates a provider for the given (fictional) file path.
		 *
		 * @param path the file path
		 */
		ResolvingProvider(String path) {
			super(path);
		}

		@Override
		public String getIdentifier() {
			if (reads++ == 0) {
				return null;
			}

			return "unsettled-" + reads;
		}
	}

	/**
	 * A file provider whose content identifier is settled and shared with every
	 * other such provider — forcing the sort onto the location tie-break — and
	 * which counts, across all instances, how many times its
	 * {@linkplain #getKey() location} is read. A sort that snapshots the location
	 * reads each provider's value once; a sort that reads it live during every
	 * comparison reads it {@code O(n log n)} times, which the test detects.
	 */
	private static class CountingLocationProvider extends FileWaveDataProvider {
		/** How many times any instance's location has been read. */
		private static final AtomicInteger reads = new AtomicInteger();

		/**
		 * Creates a provider for the given (fictional) file path.
		 *
		 * @param path the file path
		 */
		CountingLocationProvider(String path) {
			super(path);
		}

		@Override
		public String getIdentifier() { return "shared-identifier"; }

		@Override
		public String getKey() {
			reads.incrementAndGet();
			return super.getKey();
		}
	}

	/**
	 * A tree node that is either a root holding the given leaf nodes or a leaf
	 * supplying a single provider, standing in for a directory of wave files
	 * without touching the filesystem.
	 */
	private static class TestNode extends FileWaveDataProviderNode {
		/** The provider this leaf supplies, or {@code null} for the root. */
		private final FileWaveDataProvider provider;

		/** The child nodes of the root, empty for a leaf. */
		private final List<TestNode> children;

		/**
		 * Creates a leaf node supplying the given provider.
		 *
		 * @param provider the provider this leaf supplies
		 */
		TestNode(FileWaveDataProvider provider) {
			super(new File("leaf"));
			this.provider = provider;
			this.children = List.of();
		}

		/**
		 * Creates a root node holding the given leaf nodes.
		 *
		 * @param children the leaf nodes under this root
		 */
		TestNode(List<TestNode> children) {
			super(new File("root"));
			this.provider = null;
			this.children = children;
		}

		@Override
		public FileWaveDataProvider get() { return provider; }

		@Override
		public Collection<FileWaveDataProviderNode> getChildren() {
			return new ArrayList<FileWaveDataProviderNode>(children);
		}

		@Override
		public String signature() { return "test-tree"; }
	}

	/**
	 * Reverses the low seven bits of {@code i}, giving a deterministic
	 * permutation of {@code 0..127} with no long ascending or descending runs,
	 * so a sort over it cannot be reduced to a near-linear pass by run detection.
	 *
	 * @param i the index in {@code [0, PROVIDER_COUNT)}
	 * @return the scrambled index
	 */
	private static int scramble(int i) {
		int reversed = 0;
		for (int bit = 0; bit < 7; bit++) {
			reversed |= ((i >> bit) & 1) << (6 - bit);
		}
		return reversed;
	}

	/** The location key of the provider backing the given note. */
	private String keyOf(NoteAudio note) {
		return ((NoteAudioProvider) note).getProvider().getKey();
	}

	/**
	 * Builds a source whose tree holds the given leaves presented in reverse
	 * order, then returns the location keys of its notes in the order the source
	 * sorted them.
	 *
	 * @param leaves the leaf nodes, in ascending location order
	 * @return the resulting location keys in sorted order
	 */
	private List<String> sortedLocations(List<TestNode> leaves) {
		List<TestNode> reversed = new ArrayList<>(leaves);
		Collections.reverse(reversed);

		FileWaveDataProviderNode root = new TestNode(reversed);
		TreeNoteSource source = new TreeNoteSource(root, WesternChromatic.C1);

		return source.getNotes().stream().map(this::keyOf).collect(Collectors.toList());
	}

	/**
	 * Asserts that {@code keys} are in ascending order, which — given leaves
	 * presented to the source in reverse — can only hold if the sort imposed a
	 * deterministic order rather than preserving the input order.
	 *
	 * @param keys the location keys in the order the source sorted them
	 */
	private void assertOrderedByLocation(List<String> keys) {
		List<String> ascending = new ArrayList<>(keys);
		Collections.sort(ascending);
		Assert.assertEquals("providers are ordered by the location tie-break",
				ascending, keys);
	}

	/**
	 * Building providers whose identifier resolves mid-sort completes without
	 * raising {@link IllegalArgumentException}, and the resulting order is
	 * deterministic. The paths are presented to the source in reverse order and
	 * every identifier is reported absent on its first (snapshot) read, so the
	 * stable sort must fall back to the location tie-break and return the
	 * providers ordered by path.
	 */
	@Test(timeout = 60000)
	public void identifierResolvingMidSortKeepsAConsistentOrder() {
		List<TestNode> leaves = IntStream.range(0, PROVIDER_COUNT)
				.mapToObj(i -> String.format("/library/sample_%03d.wav", i))
				.map(path -> new TestNode(new ResolvingProvider(path)))
				.collect(Collectors.toList());

		List<String> keys = sortedLocations(leaves);

		Assert.assertEquals("every provider is retained through the sort",
				PROVIDER_COUNT, keys.size());
		assertOrderedByLocation(keys);
	}

	/**
	 * Providers whose identifiers are all equal are ordered deterministically by
	 * their location, independent of the order they were presented in. The leaves
	 * are presented in reverse path order; the stable sort must still return them
	 * ordered by path, which it can only do by breaking identifier ties on the
	 * location rather than preserving the input order.
	 */
	@Test(timeout = 60000)
	public void equalIdentifiersAreBrokenByLocation() {
		List<TestNode> leaves = IntStream.range(0, PROVIDER_COUNT)
				.mapToObj(i -> String.format("/library/take_%03d.wav", i))
				.map(path -> new TestNode(new FileWaveDataProvider(path) {
					@Override
					public String getIdentifier() { return "shared-identifier"; }
				}))
				.collect(Collectors.toList());

		assertOrderedByLocation(sortedLocations(leaves));
	}

	/**
	 * The location tie-break is read once per provider, snapshotted before the
	 * sort — not live on every comparison. The location delegates to a mutable
	 * resource path ({@code setResourcePath} is public), so a provider retargeted
	 * during the sort would otherwise change a comparison key after the sort had
	 * begun and reintroduce the ordering-contract failure the identifier snapshot
	 * already guards against. With every provider sharing one identifier, the
	 * sort falls entirely to the location tie-break; a snapshot reads each
	 * provider's location a single time, whereas a live read during an
	 * {@code O(n log n)} sort reads it far more than a small multiple of the
	 * provider count.
	 */
	@Test(timeout = 60000)
	public void locationTieBreakIsSnapshottedBeforeSorting() {
		List<TestNode> leaves = IntStream.range(0, PROVIDER_COUNT)
				.map(TreeNoteSourceSortContractTest::scramble)
				.mapToObj(i -> String.format("/library/moving_%03d.wav", i))
				.map(path -> new TestNode(new CountingLocationProvider(path)))
				.collect(Collectors.toList());

		CountingLocationProvider.reads.set(0);
		TreeNoteSource source = new TreeNoteSource(new TestNode(leaves), WesternChromatic.C1);
		Assert.assertEquals("every provider is retained through the sort",
				PROVIDER_COUNT, source.getNotes().size());

		int locationReads = CountingLocationProvider.reads.get();
		Assert.assertTrue("location read " + locationReads + " times building "
						+ PROVIDER_COUNT + " providers; a per-provider snapshot reads it "
						+ "a bounded multiple of the count, a live read O(n log n) times",
				locationReads <= 4 * PROVIDER_COUNT);
	}

	/**
	 * Rebuilding the provider list from several threads at once completes without
	 * raising. Each rebuild builds and sorts its providers in a local list and
	 * publishes it in a single assignment, so concurrent rebuilds never mutate or
	 * sort the same list, and a concurrent reader never observes a half-built one.
	 *
	 * <p>This reproduces the field being handed a single new file while background
	 * analysis is running: the pattern system reacts by rebuilding the source on
	 * one thread while others read its notes. A rebuild that filled and sorted the
	 * shared field in place let two rebuilds mutate the same list at once, raising
	 * {@link java.util.ConcurrentModificationException} from the sort or the add.</p>
	 */
	@Test(timeout = 60000)
	public void concurrentRebuildsDoNotCorruptTheProviderList() throws InterruptedException {
		List<TestNode> leaves = IntStream.range(0, PROVIDER_COUNT)
				.mapToObj(i -> String.format("/library/concurrent_%03d.wav", i))
				.map(path -> new TestNode(new FileWaveDataProvider(path)))
				.collect(Collectors.toList());

		TreeNoteSource source = new TreeNoteSource(new TestNode(leaves), WesternChromatic.C1);

		int threads = 8;
		int iterationsPerThread = 300;
		CountDownLatch start = new CountDownLatch(1);
		List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());
		List<Thread> workers = new ArrayList<>();

		for (int t = 0; t < threads; t++) {
			boolean reader = (t % 4 == 0);
			Thread worker = new Thread(() -> {
				try {
					start.await();
					for (int i = 0; i < iterationsPerThread; i++) {
						if (reader) {
							source.getNotes().forEach(note -> { });
						} else {
							source.refresh();
						}
					}
				} catch (Throwable e) {
					failures.add(e);
				}
			});
			workers.add(worker);
			worker.start();
		}

		start.countDown();
		for (Thread worker : workers) {
			worker.join();
		}

		Assert.assertTrue("concurrent rebuilds raised " + failures, failures.isEmpty());
	}
}
