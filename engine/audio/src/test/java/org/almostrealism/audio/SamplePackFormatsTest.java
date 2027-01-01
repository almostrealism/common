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

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.format.test.AudioFormatFixtures;
import org.almostrealism.io.archive.ArchiveReport.Entry;
import org.almostrealism.io.archive.ArchiveReport.Outcome;
import org.almostrealism.io.archive.ArchiveReport.Reason;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.almostrealism.audio.SamplePackArchiveTest.hasReason;
import static org.almostrealism.audio.SamplePackArchiveTest.newArchive;
import static org.almostrealism.audio.SamplePackArchiveTest.newRoot;

/**
 * Verifies that {@link SamplePackArchive} imports every audio format the library
 * reads, not only WAV: AIFF, FLAC and MP3 members are imported rather than
 * skipped as unsupported, and a member named with one of those extensions but
 * holding other bytes is rejected as invalid content. Archives are built with the
 * helpers of {@link SamplePackArchiveTest} from the clips of {@link AudioFormatFixtures}.
 */
public class SamplePackFormatsTest extends TestSuiteBase {

	/**
	 * A pack mixing every supported audio format imports all of them: WAV, AIFF,
	 * FLAC and MP3 are imported and analysed, only the genuinely non-audio member
	 * and OS metadata are skipped (no audio is reported as an unsupported format),
	 * and nothing is rejected.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void mixedFormatPackImportsEveryAudioFormat() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/tone.wav", fixture(AudioFormatFixtures.STEREO_WAV));
			entries.put("Pack/tone.aiff", fixture(AudioFormatFixtures.MONO_AIFF));
			entries.put("Pack/tone.flac", fixture(AudioFormatFixtures.MONO_FLAC));
			entries.put("Pack/tone.mp3", fixture(AudioFormatFixtures.STEREO_MP3));
			entries.put("Pack/readme.txt", "hello".getBytes(StandardCharsets.UTF_8));
			entries.put("__MACOSX/Pack/._tone.flac", new byte[] {1, 2, 3});

			Path archive = newArchive("formats", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(4, report.imported().size());
			Assert.assertTrue("nothing should be rejected: " + report.rejected(), report.rejected().isEmpty());
			Assert.assertEquals(1, report.skipped().stream()
					.filter(e -> e.reason() == Reason.UNSUPPORTED_FORMAT).count());
			Assert.assertTrue(report.skipped().stream()
					.filter(e -> e.reason() == Reason.UNSUPPORTED_FORMAT)
					.allMatch(e -> e.name().endsWith("readme.txt")));

			report.analysis().join();
			for (Entry entry : report.imported()) {
				WaveDetails details = library.getDetailsForFileAwait(entry.file().toString(), false);
				Assert.assertNotNull("record missing after analysis for " + entry.file(), details);
				Assert.assertTrue(details.getFrameCount() > 0);
			}
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A member named with a supported non-WAV extension but holding garbage is
	 * streamed (it is no longer an unsupported format) and then rejected as
	 * invalid content, beside a real member that imports.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void garbageWithAudioExtensionRejected() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			byte[] garbage = "this is not audio".getBytes(StandardCharsets.UTF_8);
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/broken.aiff", garbage);
			entries.put("Pack/broken.flac", garbage);
			entries.put("Pack/broken.mp3", garbage);
			entries.put("Pack/real.flac", fixture(AudioFormatFixtures.STEREO_FLAC));

			Path archive = newArchive("garbage", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(1, report.imported().size());
			Assert.assertEquals(3, report.rejected().stream()
					.filter(e -> e.reason() == Reason.INVALID_CONTENT).count());
			Assert.assertFalse(hasReason(report.skipped(), Reason.UNSUPPORTED_FORMAT));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * A member whose header reads but whose payload is truncated is rejected as
	 * invalid content at import, because validation decodes the whole payload,
	 * rather than being imported and failing later during analysis.
	 *
	 * @throws Exception if the fixture or import fails
	 */
	@Test(timeout = 180000)
	public void truncatedPayloadRejectedAtImport() throws Exception {
		File root = newRoot();
		AudioLibrary library = new AudioLibrary(root, 44100);
		try {
			byte[] flac = fixture(AudioFormatFixtures.STEREO_FLAC);
			Map<String, byte[]> entries = new LinkedHashMap<>();
			entries.put("Pack/truncated.flac", Arrays.copyOf(flac, flac.length * 2 / 3));
			entries.put("Pack/real.flac", flac);

			Path archive = newArchive("truncated", entries, StandardCharsets.UTF_8);
			Path dest = root.toPath().resolve("incoming");

			PackImportReport report = new SamplePackArchive(archive).importInto(library, dest);

			Assert.assertEquals(Outcome.COMPLETED, report.outcome());
			Assert.assertEquals(1, report.imported().size());
			Assert.assertTrue(report.imported().get(0).name().endsWith("real.flac"));
			Assert.assertEquals(1, report.rejected().size());
			Assert.assertEquals(Reason.INVALID_CONTENT, report.rejected().get(0).reason());
			Assert.assertTrue(report.rejected().get(0).name().endsWith("truncated.flac"));
		} finally {
			library.stop(5);
		}
	}

	/**
	 * Returns the bytes of a generated audio-format fixture.
	 *
	 * @param name the fixture's file name
	 * @return its bytes
	 * @throws IOException if it cannot be read
	 */
	private static byte[] fixture(String name) throws IOException {
		return Files.readAllBytes(AudioFormatFixtures.file(name).toPath());
	}
}
