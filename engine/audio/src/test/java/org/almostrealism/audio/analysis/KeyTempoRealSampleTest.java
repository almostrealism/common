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

package org.almostrealism.audio.analysis;

import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.WesternKeyNaming;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.util.TestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Runs the key and tempo estimators against the committed real-sample tier under
 * {@code src/test/resources/key-tempo/}, asserting each clip listed in {@code manifest.csv} against
 * its expected tonic, mode and tempo.
 *
 * <p>The test is always present and always runs. When the resource directory holds no clips (only
 * the manifest header), it finds nothing to assert, logs that the committed tier is absent, and
 * passes: it is never a JUnit skip, it never fails merely because clips are absent, and when clips
 * <em>are</em> present it asserts every one of them.</p>
 */
public class KeyTempoRealSampleTest extends TestSuiteBase implements TestFeatures {

	/** The accuracy-1 tempo tolerance: an estimate within this fraction of the truth is correct. */
	private static final double TEMPO_TOLERANCE = 0.02;

	/**
	 * The manifest's tonic vocabulary, indexed by Western chromatic pitch class (0 = C). A manifest
	 * row's {@code tonic} column names one of these; its index is the expected
	 * {@link MusicalKey#tonicClass()}.
	 */
	private static final List<String> TONIC_NAMES = Arrays.asList(
			"C", "C_SHARP", "D", "D_SHARP", "E", "F", "F_SHARP", "G", "G_SHARP", "A", "A_SHARP", "B");

	/**
	 * Asserts every clip in the committed manifest against its expected key and tempo, or logs the
	 * tier as absent when no clips are supplied.
	 */
	@Test(timeout = 600000)
	public void committedClipsMatchTheirTargets() throws Exception {
		InputStream manifest = getClass().getResourceAsStream("/key-tempo/manifest.csv");
		if (manifest == null) {
			log("Committed real-sample tier absent: no key-tempo/manifest.csv on the test classpath");
			return;
		}

		List<String[]> rows = new ArrayList<>();
		File directory;
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(manifest, StandardCharsets.UTF_8))) {
			directory = new File(getClass().getResource("/key-tempo/manifest.csv").toURI()).getParentFile();
			String line = reader.readLine();
			while ((line = reader.readLine()) != null) {
				if (!line.trim().isEmpty()) rows.add(line.split(",", -1));
			}
		}

		if (rows.isEmpty()) {
			log("Committed real-sample tier absent: manifest.csv lists no clips");
			return;
		}

		int misses = 0;
		for (String[] row : rows) {
			misses += check(directory, row) ? 0 : 1;
		}

		assertTrue(misses + " committed clip(s) missed their target", misses == 0);
	}

	/**
	 * Checks one manifest row, logging the outcome.
	 *
	 * @param directory the manifest's directory
	 * @param row       the manifest columns: file, tonic, mode, bpm, loop, license, provenance
	 * @return true if the clip's key and tempo match the row's expectations
	 */
	private boolean check(File directory, String[] row) throws Exception {
		String file = row[0].trim();
		try (WaveData data = WaveData.load(new File(directory, file))) {
			KeyEstimator keyEstimator = new KeyEstimator(data.getSampleRate());
			TempoEstimator tempoEstimator = new TempoEstimator(data.getSampleRate());

			boolean keyOk = keyMatches(keyEstimator.estimate(data), row[1].trim(), row[2].trim());
			boolean tempoOk = tempoMatches(tempoEstimator.estimate(data), row[3].trim());
			if (!keyOk || !tempoOk) {
				log("missed clip=" + file + " keyOk=" + keyOk + " tempoOk=" + tempoOk);
			}

			return keyOk && tempoOk;
		}
	}

	/**
	 * Returns whether an estimated key matches the expected tonic and mode, where {@code none} means
	 * no key is expected.
	 *
	 * @param key           the estimated key, or {@code null}
	 * @param expectedTonic the expected tonic name with sharp spelling ({@code C}, {@code C#} or
	 *                      {@code C_SHARP}), or {@code none}
	 * @param expectedMode  the expected mode name, or {@code none}
	 * @return true if the estimate matches
	 */
	private boolean keyMatches(MusicalKey key, String expectedTonic, String expectedMode) {
		if ("none".equalsIgnoreCase(expectedTonic)) {
			return key == null;
		}

		return key != null
				&& new WesternKeyNaming().noteName(key.system(), key.tonicClass())
						.equals(expectedTonic.toUpperCase().replace("_SHARP", "#"))
				&& key.scaleShape() != null
				&& key.scaleShape().equals(WesternScales.shapeForName(expectedMode.toLowerCase()));
	}

	/**
	 * Returns whether an estimated tempo matches the expected BPM within the accuracy-1 tolerance,
	 * where {@code none} means no tempo is expected.
	 *
	 * @param tempo       the estimated tempo, or {@code null}
	 * @param expectedBpm the expected BPM, or {@code none}
	 * @return true if the estimate matches
	 */
	private boolean tempoMatches(Tempo tempo, String expectedBpm) {
		if ("none".equalsIgnoreCase(expectedBpm)) {
			return tempo == null;
		}

		double expected = Double.parseDouble(expectedBpm);
		return tempo != null && Math.abs(tempo.bpm() - expected) <= TEMPO_TOLERANCE * expected;
	}
}
