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

package org.almostrealism.audio.data;

/**
 * Computes descriptive tags for an audio sample, keyed by the version of the
 * tagging model and vocabulary that produced them.
 *
 * <p>This is the tagging counterpart of {@link WaveDataFeatureProvider}: where a
 * feature provider computes a per-model feature vector, a tag provider computes a
 * {@link WaveTags} keyed by a {@link TagModelVersion}. It is registered on a
 * {@link WaveDetailsFactory#setTagProvider(WaveTagProvider) factory} so that
 * {@link WaveDetailsFactory#forExisting(WaveDetails)} tags each sample on the same
 * background analysis pass that computes its features — the factory computes tags
 * only when the sample does not already carry them under the current version, so a
 * sample is tagged once per version and a changed version is recomputed exactly as
 * a changed feature model is.</p>
 *
 * <p>The implementation lives in the application (over the native tagging model and
 * a bundled vocabulary); this interface is the seam the framework uses to drive it,
 * mirroring the way {@link WaveDataFeatureProvider} lets the framework drive the
 * application's feature model.</p>
 *
 * @see WaveTags
 * @see TagModelVersion
 * @see WaveDetailsFactory#setTagProvider(WaveTagProvider)
 */
public interface WaveTagProvider {

	/**
	 * Returns the {@code (tagging model, vocabulary version)} key this provider
	 * writes on every tag set it computes, and under which the factory and library
	 * decide whether a sample is already tagged.
	 *
	 * @return the current tag version; never {@code null}
	 */
	TagModelVersion getTagVersion();

	/**
	 * Returns the fewest audio frames, at {@code sampleRate}, that {@link #tag(WaveDetails, WaveData)}
	 * needs to score a clip. A tagging model whose analysis window spans more than a single
	 * sample (for example an STFT front end that rejects a clip shorter than one window)
	 * reports that span here, converted to the given rate.
	 *
	 * <p>{@link WaveDetailsFactory#forExisting(WaveDetails)} pads a shorter clip with trailing
	 * silence up to this length and hands the padded audio to {@link #tag(WaveDetails, WaveData)},
	 * so a very short sound is tagged once rather than skipped, left incomplete and re-analysed at
	 * every launch. The default is {@code 1}: a provider with no minimum is given any non-empty
	 * clip as it is. Overriding this is only effective together with
	 * {@link #tag(WaveDetails, WaveData)}: the inherited default of that method ignores the padded
	 * audio, so a provider that cannot itself score the handed clip gains nothing from declaring a
	 * minimum.</p>
	 *
	 * <p>A CLAP-based tag provider has a real minimum and must override this: its audio
	 * encoder rejects a clip of fewer than a fixed number of samples, so without the override
	 * the default of {@code 1} leaves short clips untagged and endlessly re-analysed. Such a
	 * provider returns the encoder's minimum clip length converted to {@code sampleRate} —
	 * {@code Clap2Config.minimumClipFrames(sampleRate)} for the CLAP configuration in
	 * {@code ar-ml} — and overrides {@link #tag(WaveDetails, WaveData)} to score the padded clip.</p>
	 *
	 * @param sampleRate the sample rate of the audio the factory will pass, in Hz
	 * @return the minimum analysis length in frames at that rate, at least one
	 */
	default int getMinimumAnalysisFrames(int sampleRate) {
		return 1;
	}

	/**
	 * Computes the tags for the given sample from its own audio
	 * ({@link WaveDetails#getWaveData()}) and stores them on it under
	 * {@link #getTagVersion() the current version}. The factory only tags a sample when it has
	 * audio to score and does not already carry tags under that version, so an implementation
	 * need not repeat those checks, though it may.
	 *
	 * <p>This is the method every tag provider implements. The factory does not call it
	 * directly — it calls {@link #tag(WaveDetails, WaveData)} so that a short clip can be scored
	 * from a padded copy — but the default of that overload delegates here, so a provider that
	 * does not override it tags from the sample's own audio.</p>
	 *
	 * @param details the sample to tag, holding its audio waveform (modified in place)
	 * @return {@code true} if a tag set was written, {@code false} otherwise
	 */
	boolean tag(WaveDetails details);

	/**
	 * Computes the tags for the given sample from the audio it is handed, which the factory has
	 * padded with trailing silence to at least {@link #getMinimumAnalysisFrames(int)} frames when
	 * the sample's own clip is shorter. A provider whose tagging model has a real minimum (a CLAP
	 * tagger that rejects a clip shorter than one analysis window) overrides this together with
	 * {@link #getMinimumAnalysisFrames(int)} to score the padded {@code audio}, so a very short
	 * sound is tagged once rather than skipped, left incomplete and re-analysed at every launch.
	 * Such a provider reads its clip from {@code audio}, not from the sample.
	 *
	 * <p>The default ignores {@code audio} and tags from the sample's own stored audio
	 * ({@link #tag(WaveDetails)}). It deliberately does not swap the padded buffer into the shared
	 * sample: a concurrent reader of the same {@link WaveDetails} would then observe a frame count
	 * and buffer the factory destroys as soon as this returns. A provider that does not override
	 * this therefore tags a short clip exactly as it would without padding — from the clip's own
	 * frames — which leaves a clip below the provider's minimum untagged, the same behaviour that
	 * provider had before. A provider that can make use of padded audio overrides both methods.</p>
	 *
	 * @param details the sample to tag, whose tag set is written in place
	 * @param audio   the audio to score, padded to at least the analysis minimum
	 * @return {@code true} if a tag set was written, {@code false} otherwise
	 */
	default boolean tag(WaveDetails details, WaveData audio) {
		return tag(details);
	}
}
