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
	 * Returns the fewest audio frames, at {@code sampleRate}, that {@link #tag(WaveDetails)}
	 * needs to score a clip. A tagging model whose analysis window spans more than a single
	 * sample (for example an STFT front end that rejects a clip shorter than one window)
	 * reports that span here, converted to the given rate.
	 *
	 * <p>{@link WaveDetailsFactory#forExisting(WaveDetails)} pads a shorter clip with trailing
	 * silence up to this length and hands the padded audio to {@link #tag(WaveDetails, WaveData)},
	 * so a very short sound is tagged once rather than skipped, left incomplete and re-analysed at
	 * every launch. The default is {@code 1}: a provider with no minimum is given any non-empty
	 * clip as it is.</p>
	 *
	 * <p>A CLAP-based tag provider has a real minimum and must override this: its audio
	 * encoder rejects a clip of fewer than a fixed number of samples, so without the override
	 * the default of {@code 1} leaves short clips untagged and endlessly re-analysed. Such a
	 * provider returns the encoder's minimum clip length converted to {@code sampleRate} —
	 * {@code Clap2Config.minimumClipFrames(sampleRate)} for the CLAP configuration in
	 * {@code ar-ml}.</p>
	 *
	 * @param sampleRate the sample rate of the audio the factory will pass, in Hz
	 * @return the minimum analysis length in frames at that rate, at least one
	 */
	default int getMinimumAnalysisFrames(int sampleRate) {
		return 1;
	}

	/**
	 * Computes the tags for the given sample from the supplied audio and stores them on it
	 * under {@link #getTagVersion() the current version}. The factory only calls this when
	 * the sample has audio to score and does not already carry tags under that version, so an
	 * implementation need not repeat those checks, though it may.
	 *
	 * <p>The {@code audio} passed here is what the provider must score: it holds at least
	 * {@link #getMinimumAnalysisFrames(int)} frames, a shorter clip having been padded with
	 * trailing silence for this call. The sample's own stored audio
	 * ({@link WaveDetails#getData()}) is left untouched, so a concurrent reader of the sample
	 * never observes the padded buffer — which the factory destroys as soon as this returns.
	 * A provider with a real minimum (a CLAP tagger) reads its clip from {@code audio}, not
	 * from the sample.</p>
	 *
	 * @param details the sample to tag, whose tag set is written in place
	 * @param audio   the audio to score, padded to at least the analysis minimum
	 * @return {@code true} if a tag set was written, {@code false} otherwise
	 */
	boolean tag(WaveDetails details, WaveData audio);

	/**
	 * Tags the sample from its own audio ({@link WaveDetails#getWaveData()}). This is the
	 * common case for a direct caller whose clip already meets the analysis minimum; the
	 * factory instead calls {@link #tag(WaveDetails, WaveData)} with a padded copy so that a
	 * short clip is tagged without the sample's stored audio being swapped out.
	 *
	 * @param details the sample to tag, holding its audio waveform (modified in place)
	 * @return {@code true} if a tag set was written, {@code false} otherwise
	 */
	default boolean tag(WaveDetails details) {
		return tag(details, details.getWaveData());
	}
}
