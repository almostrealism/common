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
	 * Computes the tags for the given sample and stores them on it under
	 * {@link #getTagVersion() the current version}. The factory only calls this when
	 * the sample has audio to score and does not already carry tags under that
	 * version, so an implementation need not repeat those checks, though it may.
	 *
	 * @param details the sample to tag, holding its audio waveform (modified in place)
	 * @return {@code true} if a tag set was written, {@code false} otherwise
	 */
	boolean tag(WaveDetails details);
}
