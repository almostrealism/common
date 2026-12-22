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

package org.almostrealism.audio;

import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.io.archive.ArchiveLimits;
import org.almostrealism.io.archive.ArchiveReport.Entry;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.almostrealism.audio.SamplePackArchiveTest.newArchive;
import static org.almostrealism.audio.SamplePackArchiveTest.newRoot;
import static org.almostrealism.audio.SamplePackArchiveTest.wavBytes;

/**
 * Verifies that {@link SamplePackArchive#importInto(AudioLibrary, Path, SampleOrigin, ArchiveLimits)}
 * records the pack's origin on every imported and already-present sample, fills in the
 * pack name from the archive, records nothing without a source, and adds nothing when
 * the same pack is imported again.
 */
public class SamplePackArchiveOriginTest extends TestSuiteBase {

	/** Frames in each fixture WAV. */
	private static final int FRAMES = 4410;

	/**
	 * Every imported sample carries the source with the archive's name as pack name, and
	 * re-importing the same archive adds no second origin.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void importRecordsPackOriginOnEverySample() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Path archive = newArchive("Deep Kicks", entries(0.1, 0.2), StandardCharsets.UTF_8);
			SampleOrigin source = new SampleOrigin("store.example", null, "https://store.example/deep-kicks");
			SampleOrigin expected = new SampleOrigin("store.example", "Deep Kicks", "https://store.example/deep-kicks");

			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, root.toPath().resolve("Deep Kicks"), source, ArchiveLimits.DEFAULT);
			report.analysis().join();
			Assert.assertEquals(2, report.imported().size());
			assertOrigins(library, report.imported(), List.of(expected));

			PackImportReport again = new SamplePackArchive(archive)
					.importInto(library, root.toPath().resolve("Deep Kicks"), source, ArchiveLimits.DEFAULT);
			again.analysis().join();
			Assert.assertTrue(again.imported().isEmpty());
			assertOrigins(library, report.imported(), List.of(expected));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A sample already present from an earlier pack keeps that pack's origin first and
	 * gains the second pack's, so it is found under either pack.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void alreadyPresentSampleGainsSecondPackOrigin() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			PackImportReport first = new SamplePackArchive(newArchive("Pack A", entries(0.3), StandardCharsets.UTF_8))
					.importInto(library, root.toPath().resolve("A"), new SampleOrigin(null, null, null), ArchiveLimits.DEFAULT);
			first.analysis().join();

			PackImportReport second = new SamplePackArchive(newArchive("Pack B", entries(0.3), StandardCharsets.UTF_8))
					.importInto(library, root.toPath().resolve("B"), new SampleOrigin("store.example", null, null), ArchiveLimits.DEFAULT);
			second.analysis().join();
			Assert.assertTrue("the same content is not written twice", second.imported().isEmpty());

			assertOrigins(library, first.imported(), List.of(
					new SampleOrigin(null, "Pack A", null),
					new SampleOrigin("store.example", "Pack B", null)));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A sample whose origin cannot be recorded is reported as unrecorded rather than
	 * silently analysed without it, while the other samples are still recorded; importing
	 * the same archive again finds the sample already present and records its origin.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void failedOriginIsReportedAndRecoveredOnRetry() throws Exception {
		File root = newRoot();
		AtomicReference<String> failing = new AtomicReference<>();
		AudioLibrary library = new AudioLibrary(root, 44100) {
			@Override
			public LibraryOrigins getOrigins() {
				LibraryOrigins origins = super.getOrigins();
				return new LibraryOrigins() {
					@Override
					public boolean record(String identifier, SampleOrigin origin) {
						if (failing.compareAndSet(null, identifier)) {
							throw new IllegalStateException("simulated persistence failure");
						}
						return origins.record(identifier, origin);
					}

					@Override
					public List<SampleOrigin> pending(String identifier) {
						return origins.pending(identifier);
					}
				};
			}
		};
		try {
			Path archive = newArchive("Snares", entries(0.5, 0.6), StandardCharsets.UTF_8);
			SampleOrigin source = new SampleOrigin("store.example", null, null);
			SampleOrigin expected = new SampleOrigin("store.example", "Snares", null);

			PackImportReport report = new SamplePackArchive(archive)
					.importInto(library, root.toPath().resolve("Snares"), source, ArchiveLimits.DEFAULT);
			report.analysis().join();
			Assert.assertEquals(2, report.imported().size());
			Assert.assertFalse(report.originsRecorded());
			Assert.assertEquals(1, report.unrecorded().size());

			Entry unrecorded = report.unrecorded().get(0);
			Assert.assertEquals(failing.get(), unrecorded.identifier());
			Entry recorded = report.imported().stream()
					.filter(e -> !e.identifier().equals(unrecorded.identifier()))
					.findFirst().orElseThrow();
			assertOrigins(library, List.of(recorded), List.of(expected));

			PackImportReport retry = new SamplePackArchive(archive)
					.importInto(library, root.toPath().resolve("Snares"), source, ArchiveLimits.DEFAULT);
			retry.analysis().join();
			Assert.assertTrue(retry.originsRecorded());
			assertOrigins(library, report.imported(), List.of(expected));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * The overloads without a source record no origin.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void importWithoutSourceRecordsNothing() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			PackImportReport report = new SamplePackArchive(newArchive("plain", entries(0.4), StandardCharsets.UTF_8))
					.importInto(library, root.toPath().resolve("plain"));
			report.analysis().join();
			assertOrigins(library, report.imported(), List.of());
		} finally {
			library.stop(5);
		}
	}

	/** Builds an archive's entries: one WAV per value. */
	private static Map<String, byte[]> entries(double... values) throws Exception {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		for (int i = 0; i < values.length; i++) {
			entries.put("Sounds/s" + i + ".wav", wavBytes(values[i], FRAMES));
		}
		return entries;
	}

	/** Asserts that every listed sample's record carries exactly the expected origins. */
	private static void assertOrigins(AudioLibrary library, List<Entry> samples, List<SampleOrigin> expected) {
		for (Entry entry : samples) {
			WaveDetails details = library.getDetailsForFileAwait(entry.file().toString(), false);
			Assert.assertNotNull(details);
			Assert.assertEquals(entry.file().toString(), expected, details.getOrigins().all());
		}
	}
}
