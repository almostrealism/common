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

package org.almostrealism.studio.persistence.test.support;

import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveTagProvider;
import org.almostrealism.audio.data.WaveTags;
import org.almostrealism.ml.clap.Clap2Config;

import java.util.Map;

/**
 * A tag provider with the input-length behaviour of the CLAP tagger, for tests exercising
 * how short audio is tagged without loading the tagging model's weights.
 *
 * <p>The CLAP tagger resamples a clip to {@link Clap2Config#SAMPLE_RATE} and its audio
 * encoder rejects a clip of fewer than {@link Clap2Config#MIN_CLIP_SAMPLES} samples there,
 * so a tag provider over it writes no tags for such a clip. This stand-in does the same:
 * it computes the clip's length at the tagger's rate and, when that is below one analysis
 * window, returns {@code false} without writing tags or logging anything. Otherwise it
 * writes one fixed tag under its version.</p>
 *
 * <p>It declares {@link Clap2Config#minimumClipFrames(int)} as its
 * {@link #getMinimumAnalysisFrames(int) minimum}, which is what lets the factory pad a
 * shorter clip so that it is tagged once.</p>
 */
public class ClapLengthTagProvider implements WaveTagProvider {

	/** The version every tag set from this provider is keyed by. */
	private final TagModelVersion version;

	/** Number of times {@link #tag(WaveDetails)} has been asked to score a clip. */
	private int calls;

	/**
	 * Creates a stand-in tagger writing tags under the given version.
	 *
	 * @param version the tag version
	 */
	public ClapLengthTagProvider(TagModelVersion version) {
		this.version = version;
	}

	/** Returns how many times {@link #tag(WaveDetails)} has been called. */
	public int getCalls() { return calls; }

	@Override
	public TagModelVersion getTagVersion() { return version; }

	@Override
	public int getMinimumAnalysisFrames(int sampleRate) {
		return Clap2Config.minimumClipFrames(sampleRate);
	}

	@Override
	public boolean tag(WaveDetails details) {
		return tag(details, details.getWaveData());
	}

	@Override
	public boolean tag(WaveDetails details, WaveData audio) {
		calls++;

		int frames = audio.getFrameCount();
		long resampled = (long) frames * Clap2Config.SAMPLE_RATE / audio.getSampleRate();
		if (resampled < Clap2Config.MIN_CLIP_SAMPLES) return false;

		details.putTags(new WaveTags(version, Map.of("sound", 1.0)));
		return true;
	}
}
