/*
 * Copyright 2024 Michael Murray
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

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.expression.Product;
import io.almostrealism.relation.Evaluable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.Ops;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.PassThroughProducer;
import org.almostrealism.hardware.ctx.ContextSpecific;
import org.almostrealism.hardware.ctx.DefaultContextSpecific;
import org.almostrealism.time.computations.Interpolate;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Abstract base class for WaveDataProvider implementations with caching and interpolation.
 *
 * <p>WaveDataProviderAdapter provides common functionality for wave data providers including
 * context-specific caching of loaded data and automatic interpolation for playback rate
 * adjustments. Subclasses only need to implement the {@link #load()} method.</p>
 *
 * <h2>Features</h2>
 * <ul>
 *   <li>Automatic caching per hardware context</li>
 *   <li>Time-stretching via interpolation for playback rate changes</li>
 *   <li>Duration and frame count calculations</li>
 * </ul>
 *
 * @see WaveDataProvider
 * @see FileWaveDataProvider
 */
public abstract class WaveDataProviderAdapter implements WaveDataProvider, CodeFeatures {
	/** Cache of loaded WaveData instances keyed by provider key, scoped to the current context. */
	private static final Map<String, ContextSpecific<WaveData>> loaded;

	/** Compiled interpolation evaluable for resampling audio at non-native playback rates. */
	private static final ContextSpecific<Evaluable<PackedCollection>> interpolate;

	static {
		loaded = new ConcurrentHashMap<>();
		interpolate = new DefaultContextSpecific<>(() ->
				new Interpolate(
						new PassThroughProducer<>(Ops.o().shape(1), 0),
						new PassThroughProducer<>(Ops.o().shape(-1), 1),
						new PassThroughProducer<>(Ops.o().shape(1), 2),
						v -> Product.of(v, ExpressionFeatures.getInstance().e(1.0 / OutputLine.sampleRate)),
						v -> Product.of(v, ExpressionFeatures.getInstance().e(OutputLine.sampleRate))).get());
	}

	/**
	 * Removes the cached WaveData entry for the given key, forcing a reload on next access.
	 * Static because the cache is shared by every provider with the same key, so a
	 * subclass can evict a key it no longer has a provider instance for.
	 *
	 * @param key the provider key to evict from the cache
	 */
	protected static void clearKey(String key) {
		loaded.remove(key);
	}

	/**
	 * Loads and returns the audio data from the underlying source.
	 * Implementations should not cache internally; caching is handled by this adapter.
	 *
	 * @return freshly loaded WaveData
	 */
	protected abstract WaveData load();

	protected void unload() { clearKey(getKey()); }

	@Override
	public double getDuration(double playbackRate) {
		return getDuration() / playbackRate;
	}

	@Override
	public int getCount(double playbackRate) {
		return (int) (getCount() / playbackRate);
	}

	/**
	 * Returns the channel data, resampled when the playback rate is not 1.0.
	 *
	 * @throws IllegalStateException if no audio can be loaded for this provider (for
	 *         example a file that could not be read), naming the provider's key rather
	 *         than failing on the absent data. A later access returns {@code null} once
	 *         the source is marked unreadable; the first access instead propagates the
	 *         load failure, which is wrapped here so both report the provider key.
	 */
	@Override
	public PackedCollection getChannelData(int channel, double playbackRate) {
		WaveData original;

		try {
			original = get();
		} catch (RuntimeException e) {
			throw new IllegalStateException("No audio could be loaded for " + getKey(), e);
		}

		if (original == null) {
			throw new IllegalStateException("No audio could be loaded for " + getKey());
		}

		if (playbackRate == 1.0) return original.getChannelData(channel);

		PackedCollection rate = PackedCollection.factory().apply(1);
		rate.fill(playbackRate);

		PackedCollection audio = original.getChannelData(channel);
		int len = (int) (audio.getMemLength() / playbackRate);
		PackedCollection dest = new PackedCollection(len);

		// TODO  This can use CollectionFeatures::integers instead of taking a timeline argument
		PackedCollection timeline = WaveOutput.timeline.getValue();

		interpolate.getValue().into(dest.traverse(1))
				.evaluate(audio.traverse(0),
						timeline.range(shape(dest.getMemLength())).traverseEach(),
						rate.traverse(0));
		return dest.traverse(1);
	}

	/**
	 * Returns the cached {@link WaveData} for this provider's key, loading it on first
	 * access.
	 *
	 * <p>The entry is obtained from the shared cache exactly once per call via
	 * {@link Map#computeIfAbsent}, which creates and initialises the
	 * {@link ContextSpecific} atomically so no two threads can build or {@link
	 * ContextSpecific#init() init} competing entries for the same key. The entry is held
	 * in a local reference before {@link ContextSpecific#getValue()} is read from it, so a
	 * concurrent {@link #clearKey(String)} that removes the mapping cannot turn this into a
	 * null lookup: the call still returns the value this thread loaded (or reloads through
	 * the entry's validity predicate).</p>
	 *
	 * @return the loaded audio data for the current context
	 */
	@Override
	public WaveData get() {
		ContextSpecific<WaveData> specific = loaded.computeIfAbsent(getKey(), key -> {
			DefaultContextSpecific<WaveData> created = new DefaultContextSpecific<>(this::load);
			created.setValid(w -> w.getData() != null && !w.getData().isDestroyed());
			created.init();
			return created;
		});

		return specific.getValue();
	}
}
