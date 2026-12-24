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

package org.almostrealism.music.pattern;

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.data.WaveDataProvider;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.notes.NoteAudioProvider;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.KeyboardTuning;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.music.data.ParameterSet;
import org.almostrealism.music.filter.ParameterizedEnvelopeLayers;
import org.almostrealism.music.filter.ParameterizedFilterEnvelope;
import org.almostrealism.music.filter.ParameterizedVolumeEnvelope;
import org.almostrealism.music.notes.PatternNote;
import org.almostrealism.music.notes.PatternNoteAudio;
import org.almostrealism.music.notes.SimplePatternNote;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.function.DoubleFunction;

/**
 * Verifies that {@link BatchedNoteInputs#from} supplies the RAW (un-resampled)
 * channel — a cached {@code getChannelData(channel, 1.0)} lookup shared by every
 * note using the sample — together with the per-note effective resample ratio, so
 * the batched kernel performs the resample once for the whole batch instead of
 * paying a per-note {@code getChannelData(rate)} interpolation. The note here is
 * shifted one octave DOWN (target C1, sample root C2 → ratio 0.5), so the effective
 * ratio is below unity.
 */
public class BatchedNoteInputsResampleTest extends TestSuiteBase implements AudioTestFeatures {

	/** Number of note-audio layers exercised in this test. */
	private static final int LAYERS = 3;

	/** Length of the raw source buffer used to fit wave data for comparison. */
	private static final int SOURCE_LENGTH = 2048;

	/**
	 * Creates a {@link NoteAudioProvider} for a named test WAV rooted at C2 under the
	 * default tuning.
	 */
	private NoteAudioProvider provider(String name, double freq) {
		return provider(name, freq, new DefaultKeyboardTuning());
	}

	/**
	 * Creates a {@link NoteAudioProvider} for a named test WAV rooted at C2 under the
	 * given tuning.
	 *
	 * @param name   the logical WAV name
	 * @param freq   the WAV fundamental frequency
	 * @param tuning the tuning to install, or {@code null} for none
	 * @return the provider
	 */
	private NoteAudioProvider provider(String name, double freq, KeyboardTuning tuning) {
		return NoteAudioProvider.create(getNamedTestWavPath(name, freq, 2.0, false),
				WesternChromatic.C2, tuning);
	}

	/**
	 * Copies up to {@link #SOURCE_LENGTH} samples from {@code raw} into a new
	 * fixed-length {@link PackedCollection} for deterministic comparison.
	 */
	private PackedCollection fit(PackedCollection raw) {
		PackedCollection out = new PackedCollection(SOURCE_LENGTH);
		out.setFrom(0, raw, 0, Math.min(raw.getMemLength(), SOURCE_LENGTH));
		return out;
	}

	/**
	 * Verifies that {@link BatchedNoteInputs#from} returns the un-resampled raw
	 * channel data together with the correct per-note effective resample ratio for a
	 * note pitched one octave below the sample root (ratio &lt; 1.0).
	 */
	@Test(timeout = 120000)
	@TestDepth(2)
	public void gatherSuppliesRawSourceAndEffectiveRatio() {
		NoteAudioProvider[] providers = {
				provider("rs_a.wav", 261.6), provider("rs_b.wav", 196.0), provider("rs_c.wav", 329.6) };

		// Target one octave below the C2 sample root → pitch-down ratio ~0.5.
		WesternChromatic target = WesternChromatic.C1;

		BatchedNoteInputs in = melodicInputs(providers, target);
		Assert.assertNotNull("gather should succeed for the melodic-SSS note", in);

		DefaultKeyboardTuning tuning = new DefaultKeyboardTuning();
		double ratio = tuning.getTone(target).asHertz() / tuning.getTone(WesternChromatic.C2).asHertz();
		Assert.assertTrue("expected a pitch-down ratio (< 1)", ratio < 1.0);

		for (int l = 0; l < LAYERS; l++) {
			WaveDataProvider wave = providers[l].getProvider();
			// The gather supplies the per-note effective resample ratio; the kernel resamples.
			Assert.assertEquals("layer " + l + " effective ratio",
					effectiveRatio(providers[l], ratio),
					in.getScalar(BatchedNoteInputs.ratioIndex(l)), 1e-12);

			// ...and the RAW (un-resampled) channel — a cached lookup, not a per-note resample.
			PackedCollection expected = fit(wave.getChannelData(0, 1.0));
			PackedCollection actual = in.getSources()[l];
			for (int i = 0; i < SOURCE_LENGTH; i++) {
				Assert.assertEquals("layer " + l + " sample " + i,
						expected.toDouble(i), actual.toDouble(i), 1e-9);
			}
		}
	}

	/**
	 * The source read length of a gathered note is the widest raw-frame span any layer's
	 * resample reads for the window, computed independently here from each layer's ratio,
	 * and a {@link RenderedNoteAudio} carrying those inputs reports the same length at the
	 * sampling offset its window implies. The span follows the window width and ratio, so a
	 * window deep into the note reads no more than one at its start (within rounding).
	 */
	@Test(timeout = 120000)
	@TestDepth(2)
	public void sourceReadLengthIsTheWidestLayerSpan() {
		NoteAudioProvider[] providers = {
				provider("rs_rl_a.wav", 261.6), provider("rs_rl_b.wav", 196.0),
				provider("rs_rl_c.wav", 329.6) };
		BatchedNoteInputs in = melodicInputs(providers, WesternChromatic.C1);
		Assert.assertNotNull("gather should succeed for the melodic-SSS note", in);

		int width = 1024;
		int[] offsets = { 0, 1, 100, 5000, 40000 };
		for (int offset : offsets) {
			int expected = 0;
			for (int l = 0; l < LAYERS; l++) {
				double ratio = in.getScalar(BatchedNoteInputs.ratioIndex(l));
				int start = Math.max(0, (int) Math.floor(offset * ratio) - 1);
				int end = (int) Math.ceil((offset + width) * ratio) + 2;
				expected = Math.max(expected, end - start);
			}
			Assert.assertEquals("read length at offset " + offset,
					expected, in.sourceReadLength(offset, width));
		}

		double maxRatio = 0;
		for (int l = 0; l < LAYERS; l++) {
			maxRatio = Math.max(maxRatio, in.getScalar(BatchedNoteInputs.ratioIndex(l)));
		}
		int bound = (int) Math.ceil(width * maxRatio) + 5;
		Assert.assertTrue("a deep window reads a width-bounded span",
				in.sourceReadLength(40000, width) <= bound);

		RenderedNoteAudio note = new RenderedNoteAudio(2000, 48000);
		note.setBatchedInputs(in);
		Assert.assertEquals("a window before the note reads from its start",
				in.sourceReadLength(0, width), note.sourceReadLength(0, width));
		Assert.assertEquals("a window inside the note reads from its within-note offset",
				in.sourceReadLength(5000, width), note.sourceReadLength(7000, width));
	}

	/**
	 * Builds the production melodic three-layer SSS note from the given layer providers
	 * and gathers it into a {@link BatchedNoteInputs} for {@code target}.
	 *
	 * @param providers the three layer sample providers
	 * @param target    the target key position, or {@code null} for unity pitch
	 * @return the gathered batched inputs
	 */
	private BatchedNoteInputs melodicInputs(NoteAudioProvider[] providers, KeyPosition<?> target) {
		List<PatternNoteAudio> choices = Arrays.asList(
				new SimplePatternNote(providers[0]),
				new SimplePatternNote(providers[1]),
				new SimplePatternNote(providers[2]));
		DoubleFunction<PatternNoteAudio> audioSelection =
				d -> choices.get(Math.min(LAYERS - 1, (int) (d * LAYERS)));

		PatternNoteFactory factory = new PatternNoteFactory();
		factory.setLayerEnvelopes(ParameterizedEnvelopeLayers.random(LAYERS));
		factory.setVolumeEnvelope(
				ParameterizedVolumeEnvelope.random(ParameterizedVolumeEnvelope.Mode.NOTE_LAYER));
		factory.setFilterEnvelope(
				ParameterizedFilterEnvelope.random(ParameterizedFilterEnvelope.Mode.NOTE_LAYER));

		ParameterSet params = ParameterSet.random();
		PatternNote inner = factory.apply(params, ChannelInfo.Voicing.MAIN, true, 0.1, 0.4, 0.7);
		PatternNote mid = factory.getFilterEnvelope().apply(params, ChannelInfo.Voicing.MAIN, inner);
		PatternNote outer = factory.getVolumeEnvelope().apply(params, ChannelInfo.Voicing.MAIN, mid);

		return BatchedNoteInputs.from(outer, target, 0, 0.02, 0.5, audioSelection, SOURCE_LENGTH);
	}

	/**
	 * Returns the effective resample ratio the batched path records for a provider at
	 * the given pitch ratio: the pitch ratio folded by any source-to-output sample-rate
	 * conversion, exactly as {@link BatchedNoteInputs} computes it.
	 *
	 * @param provider  the layer provider
	 * @param pitchRatio the target-to-root pitch ratio
	 * @return the expected effective ratio stored in the gathered inputs
	 */
	private double effectiveRatio(NoteAudioProvider provider, double pitchRatio) {
		WaveDataProvider wave = provider.getProvider();
		if (wave.getSampleRate() != OutputLine.sampleRate) {
			return pitchRatio * wave.getSampleRate() / (double) OutputLine.sampleRate;
		}
		return pitchRatio;
	}

	/**
	 * A provider without a tuning records a unity pitch ratio in the batched path, so
	 * the batched renderer plays the note unaltered — matching the per-note
	 * {@link NoteAudioProvider#getPitchRatio} path for a null tuning.
	 */
	@Test(timeout = 120000)
	@TestDepth(2)
	public void batchedUnityRatioForNullTuning() {
		NoteAudioProvider[] providers = {
				provider("rs_nt_a.wav", 261.6, null),
				provider("rs_nt_b.wav", 196.0, null),
				provider("rs_nt_c.wav", 329.6, null) };

		BatchedNoteInputs in = melodicInputs(providers, WesternChromatic.C1);
		Assert.assertNotNull("gather should succeed for the melodic-SSS note", in);

		for (int l = 0; l < LAYERS; l++) {
			Assert.assertEquals(1.0, providers[l].getPitchRatio(WesternChromatic.C1), 1e-12);
			Assert.assertEquals("layer " + l + " effective ratio",
					effectiveRatio(providers[l], 1.0),
					in.getScalar(BatchedNoteInputs.ratioIndex(l)), 1e-12);
		}
	}

	/**
	 * A provider without a root records a unity pitch ratio in the batched path: there is
	 * nothing to transpose relative to, so the note plays unaltered in the batched
	 * renderer just as it does per-note.
	 */
	@Test(timeout = 120000)
	@TestDepth(2)
	public void batchedUnityRatioForNullRoot() {
		NoteAudioProvider[] providers = {
				provider("rs_nr_a.wav", 261.6), provider("rs_nr_b.wav", 196.0),
				provider("rs_nr_c.wav", 329.6) };
		for (NoteAudioProvider provider : providers) {
			provider.setRoot(null);
		}

		BatchedNoteInputs in = melodicInputs(providers, WesternChromatic.C1);
		Assert.assertNotNull("gather should succeed for the melodic-SSS note", in);

		for (int l = 0; l < LAYERS; l++) {
			Assert.assertEquals(1.0, providers[l].getPitchRatio(WesternChromatic.C1), 1e-12);
			Assert.assertEquals("layer " + l + " effective ratio",
					effectiveRatio(providers[l], 1.0),
					in.getScalar(BatchedNoteInputs.ratioIndex(l)), 1e-12);
		}
	}
}
