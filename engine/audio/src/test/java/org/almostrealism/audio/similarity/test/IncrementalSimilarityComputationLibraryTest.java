/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.audio.similarity.test;

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.similarity.IncrementalSimilarityComputation;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/**
 * Verifies {@link IncrementalSimilarityComputation#IncrementalSimilarityComputation(AudioLibrary, double)}:
 * the computation covers every sample the library holds, honours the threshold it is
 * given, preserves similarities that are already present, and computes the missing ones
 * with the library's own factory.
 */
public class IncrementalSimilarityComputationLibraryTest extends TestSuiteBase {

	/** Number of feature frames of every sample, and its feature frames per second. */
	private static final int FEATURE_FRAMES = 4;

	/** A library with no samples has no pairs to compare. */
	@Test(timeout = 60000)
	public void emptyLibraryHasNoPairs() throws IOException {
		AudioLibrary library = new AudioLibrary(newRoot(), 44100);

		try {
			IncrementalSimilarityComputation.Result result =
					new IncrementalSimilarityComputation(library, 0.3).compute();
			Assert.assertEquals(0, result.totalPairs());
			Assert.assertEquals(0, result.exactPairs());
			Assert.assertEquals(0.0, result.reductionPercent(), 0.0);
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Every pair of the library's samples is counted, and pairs whose similarity is
	 * already present are not recomputed.
	 */
	@Test(timeout = 60000)
	public void countsLibrarySamplesAndPreservesExistingSimilarities() throws IOException {
		AudioLibrary library = new AudioLibrary(newRoot(), 44100);

		try {
			PackedCollection features = features();
			WaveDetails a = details("id-A", features);
			WaveDetails b = details("id-B", features);
			WaveDetails c = details("id-C", features);
			a.getSimilarities().put("id-B", 0.25);
			b.getSimilarities().put("id-A", 0.25);
			a.getSimilarities().put("id-C", 0.5);
			c.getSimilarities().put("id-A", 0.5);
			b.getSimilarities().put("id-C", 0.75);
			c.getSimilarities().put("id-B", 0.75);

			library.include(a);
			library.include(b);
			library.include(c);

			IncrementalSimilarityComputation.Result result =
					new IncrementalSimilarityComputation(library, 0.3).compute();
			Assert.assertEquals(3, result.totalPairs());
			Assert.assertEquals(0, result.exactPairs());
			Assert.assertEquals(3, result.skippedPairs());

			WaveDetails storedA = library.allDetails()
					.filter(d -> "id-A".equals(d.getIdentifier())).findFirst().orElseThrow();
			Assert.assertEquals(0.25, storedA.getSimilarities().get("id-B"), 0.0);
			Assert.assertEquals(0.5, storedA.getSimilarities().get("id-C"), 0.0);
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A threshold above the largest possible cosine similarity excludes every pair,
	 * so no similarity is computed even though none is present.
	 */
	@Test(timeout = 60000)
	public void thresholdIsHonoured() throws IOException {
		AudioLibrary library = new AudioLibrary(newRoot(), 44100);

		try {
			PackedCollection features = features();
			library.include(details("id-A", features));
			library.include(details("id-B", features));

			IncrementalSimilarityComputation.Result result =
					new IncrementalSimilarityComputation(library, 1.5).compute();
			Assert.assertEquals(1, result.totalPairs());
			Assert.assertEquals(0, result.exactPairs());
			Assert.assertEquals(100.0, result.reductionPercent(), 1e-9);
			library.allDetails().forEach(d -> Assert.assertTrue(d.getSimilarities().isEmpty()));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A missing similarity between two samples with identical features is computed
	 * exactly, recorded on both samples, and is the cosine similarity of identical
	 * vectors.
	 */
	@Test(timeout = 120000)
	public void missingSimilarityIsComputedWithLibraryFactory() throws IOException {
		AudioLibrary library = new AudioLibrary(newRoot(), 44100);

		try {
			PackedCollection features = features();
			library.include(details("id-A", features));
			library.include(details("id-B", features));

			IncrementalSimilarityComputation.Result result =
					new IncrementalSimilarityComputation(library, 0.3).compute();
			Assert.assertEquals(1, result.totalPairs());
			Assert.assertEquals(1, result.exactPairs());

			WaveDetails storedA = library.allDetails()
					.filter(d -> "id-A".equals(d.getIdentifier())).findFirst().orElseThrow();
			WaveDetails storedB = library.allDetails()
					.filter(d -> "id-B".equals(d.getIdentifier())).findFirst().orElseThrow();
			Assert.assertEquals(1.0, storedA.getSimilarities().get("id-B"), 1e-3);
			Assert.assertEquals(storedA.getSimilarities().get("id-B"),
					storedB.getSimilarities().get("id-A"), 0.0);
		} finally {
			library.stop(5);
		}
	}

	/** Creates feature data of shape (frames, bins, 1) with varying, non-zero values. */
	private static PackedCollection features() {
		return new PackedCollection(FEATURE_FRAMES, 8, 1).fill(1.0, 2.0, 3.0, 4.0, 5.0);
	}

	/**
	 * Creates details with the given identifier and feature data that are complete for a
	 * library with no feature provider (frame count, frequency data and a legacy feature
	 * slot), so that {@link AudioLibrary#allDetails()} lists them. The sample lasts one
	 * second at a feature rate of {@link #FEATURE_FRAMES} per second, so every feature
	 * frame is sounding.
	 */
	private static WaveDetails details(String identifier, PackedCollection features) {
		WaveDetails details = new WaveDetails(identifier, 44100);
		details.setFrameCount(44100);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureData(features);
		details.setFeatureFrameCount(FEATURE_FRAMES);
		details.setFeatureSampleRate(FEATURE_FRAMES);
		return details;
	}

	/** Creates an empty library root that is deleted on exit. */
	private static File newRoot() throws IOException {
		File root = Files.createTempDirectory("incremental-similarity-test").toFile();
		root.deleteOnExit();
		return root;
	}
}
