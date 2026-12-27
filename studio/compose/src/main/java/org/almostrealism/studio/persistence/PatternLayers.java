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

package org.almostrealism.studio.persistence;

import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.music.pattern.PatternElement;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Note patterns and the audio rendered from them, held as related
 * {@link Audio.AudioLayer}s of one {@link Audio.AudioLayerGroup}.
 *
 * <p>A <em>pattern layer</em> carries a {@link Audio.PatternData} as its content and a
 * {@link Audio.TransformInfo.TransformKind#GENERATE GENERATE} transform recording the
 * parameter values the pattern was produced from. A pattern made as a variation of
 * another names that pattern layer in its {@code derived_from}; a pattern made from
 * parameters alone names none. A pattern layer whose pattern is unknown keeps the
 * transform and has no content, so the provenance survives without the elements.</p>
 *
 * <p>A <em>rendering layer</em> references the rendered audio by its content identifier
 * ({@code audio_ref}, see {@link FileWaveDataProvider#computeIdentifier(File)}) and carries a
 * {@link Audio.TransformInfo.TransformKind#RENDER RENDER} transform holding the
 * {@link Audio.RenderSettings} and the time the render took. Its {@code derived_from} names
 * the pattern layer it was rendered from. A group is meant to move between machines, so
 * the rendered audio is never recorded by path: whoever reads the group finds the audio by
 * its identifier, wherever that reader keeps audio.</p>
 *
 * <p>The static methods build such layers. An instance indexes a group so the
 * derivation can be followed: {@link #roots()}, {@link #variations(String)} and
 * {@link #rendering(String)}, each in the order the layers appear in the group.</p>
 */
public final class PatternLayers {
	/** Pattern layers with no parent, in group order. */
	private final List<Audio.AudioLayer> roots;

	/** Pattern layers by the {@code layer_id} of the pattern they are variations of, in group order. */
	private final Map<String, List<Audio.AudioLayer>> variations;

	/** The first rendering layer of each pattern layer, by the pattern layer's {@code layer_id}. */
	private final Map<String, Audio.AudioLayer> renderings;

	/**
	 * Indexes the pattern and rendering layers of a group. Layers of any other kind
	 * are ignored.
	 *
	 * <p>A {@code layer_id} is unique within a group, and the index keeps that so the
	 * derivation stays a forest even when the group is corrupt: a layer whose id an
	 * earlier layer of the group already has (see
	 * {@link AudioLayerGroupPersistence#indexByLayerId(Audio.AudioLayerGroup)}), and a
	 * layer naming its own id in {@code derived_from}, are ignored. Following
	 * {@link #variations(String)} down from
	 * {@link #roots()} therefore reaches each pattern layer at most once and always
	 * ends.</p>
	 *
	 * @param group the group to index
	 */
	public PatternLayers(Audio.AudioLayerGroup group) {
		this.roots = new ArrayList<>();
		this.variations = new HashMap<>();
		this.renderings = new HashMap<>();

		for (Audio.AudioLayer layer : AudioLayerGroupPersistence.indexByLayerId(group).values()) {
			String parent = layer.getDerivedFromCount() == 0 ? null : layer.getDerivedFrom(0).getLayerId();
			if (layer.getLayerId().equals(parent)) continue;

			if (isPattern(layer)) {
				if (parent == null) {
					roots.add(layer);
				} else {
					variations.computeIfAbsent(parent, k -> new ArrayList<>()).add(layer);
				}
			} else if (isRendering(layer) && parent != null) {
				renderings.putIfAbsent(parent, layer);
			}
		}
	}

	/** Returns the pattern layers made from parameters alone, in group order. */
	public List<Audio.AudioLayer> roots() {
		return Collections.unmodifiableList(roots);
	}

	/**
	 * Returns the pattern layers made as variations of a pattern layer, in group order.
	 *
	 * @param patternLayerId the {@code layer_id} of the pattern layer
	 * @return the variations, empty when there are none
	 */
	public List<Audio.AudioLayer> variations(String patternLayerId) {
		return Collections.unmodifiableList(variations.getOrDefault(patternLayerId, List.of()));
	}

	/**
	 * Returns the layer holding the audio rendered from a pattern layer.
	 *
	 * @param patternLayerId the {@code layer_id} of the pattern layer
	 * @return the first rendering layer naming it, if any
	 */
	public Optional<Audio.AudioLayer> rendering(String patternLayerId) {
		return Optional.ofNullable(renderings.get(patternLayerId));
	}

	/**
	 * Builds a pattern layer: the pattern as content and a
	 * {@link Audio.TransformInfo.TransformKind#GENERATE GENERATE} transform.
	 *
	 * @param layerId    the layer's id, unique within its group
	 * @param pattern    the pattern, or {@code null} when it is not known (the layer then
	 *                   has no content)
	 * @param parameters the values the pattern was produced from, or {@code null}
	 * @param parentId   the {@code layer_id} of the pattern this one is a variation of, or
	 *                   {@code null} when it was made from the parameters alone
	 * @return the layer, still open for further fields
	 */
	public static Audio.AudioLayer.Builder pattern(String layerId, Audio.PatternData pattern,
												   List<Double> parameters, String parentId) {
		Audio.TransformInfo.Builder transform = Audio.TransformInfo.newBuilder()
				.setTransformKind(Audio.TransformInfo.TransformKind.GENERATE);
		if (parameters != null) transform.addAllParameters(parameters);

		Audio.AudioLayer.Builder layer = layer(layerId, transform, parentId);
		if (pattern != null) layer.setPattern(pattern);
		return layer;
	}

	/**
	 * Builds a pattern layer from pattern elements; see
	 * {@link #pattern(String, Audio.PatternData, List, String)}.
	 *
	 * @param layerId    the layer's id, unique within its group
	 * @param elements   the elements, encoded with {@link PatternElementPersistence}
	 * @param parameters the values the pattern was produced from, or {@code null}
	 * @param parentId   the pattern this one is a variation of, or {@code null}
	 * @return the layer, still open for further fields
	 */
	public static Audio.AudioLayer.Builder pattern(String layerId, List<PatternElement> elements,
												   List<Double> parameters, String parentId) {
		return pattern(layerId, PatternElementPersistence.toPatternData(elements), parameters, parentId);
	}

	/**
	 * Builds a rendering layer: the rendered audio, referenced by its content identifier,
	 * as content and a {@link Audio.TransformInfo.TransformKind#RENDER RENDER} transform
	 * deriving it from a pattern layer.
	 *
	 * @param layerId        the layer's id, unique within its group
	 * @param patternLayerId the {@code layer_id} of the pattern layer that was rendered
	 * @param audioRef       the content identifier of the rendered audio (as
	 *                       {@link FileWaveDataProvider#computeIdentifier(File)} computes it),
	 *                       or {@code null} when it is not known (the layer then has no content)
	 * @param settings       the settings the render used
	 * @param elapsedMillis  the milliseconds the render took, or {@code null} when not
	 *                       recorded
	 * @return the layer, still open for further fields
	 */
	public static Audio.AudioLayer.Builder rendering(String layerId, String patternLayerId, String audioRef,
													 Audio.RenderSettings settings, Long elapsedMillis) {
		Audio.TransformInfo.Builder transform = Audio.TransformInfo.newBuilder()
				.setTransformKind(Audio.TransformInfo.TransformKind.RENDER)
				.setRender(settings);
		if (elapsedMillis != null) transform.setElapsedMillis(elapsedMillis);

		Audio.AudioLayer.Builder layer = layer(layerId, transform, patternLayerId);
		if (audioRef != null && !audioRef.isEmpty()) layer.setAudioRef(audioRef);
		return layer;
	}

	/** Builds a layer with an id, a transform and at most one parent. */
	private static Audio.AudioLayer.Builder layer(String layerId, Audio.TransformInfo.Builder transform,
												  String parentId) {
		Audio.AudioLayer.Builder layer = Audio.AudioLayer.newBuilder()
				.setLayerId(layerId)
				.setTransform(transform);
		if (parentId != null) layer.addDerivedFrom(Audio.LayerRef.newBuilder().setLayerId(parentId));
		return layer;
	}

	/**
	 * Returns whether a layer is a pattern layer: it carries a pattern, or it was
	 * produced by a {@link Audio.TransformInfo.TransformKind#GENERATE GENERATE} transform.
	 */
	public static boolean isPattern(Audio.AudioLayer layer) {
		return layer.getContentCase() == Audio.AudioLayer.ContentCase.PATTERN
				|| kind(layer) == Audio.TransformInfo.TransformKind.GENERATE;
	}

	/**
	 * Returns whether a layer was produced by a
	 * {@link Audio.TransformInfo.TransformKind#RENDER RENDER} transform.
	 */
	public static boolean isRendering(Audio.AudioLayer layer) {
		return kind(layer) == Audio.TransformInfo.TransformKind.RENDER;
	}

	/** Returns the kind of the transform that produced a layer, or {@code null} when none is recorded. */
	private static Audio.TransformInfo.TransformKind kind(Audio.AudioLayer layer) {
		return layer.hasTransform() && layer.getTransform().hasTransformKind()
				? layer.getTransform().getTransformKind() : null;
	}

	/**
	 * Decodes the elements of a pattern layer. Each call returns fresh instances.
	 *
	 * @param layer the layer
	 * @return the elements, or an empty list when the layer carries no pattern
	 */
	public static List<PatternElement> elements(Audio.AudioLayer layer) {
		return layer.hasPattern()
				? PatternElementPersistence.fromPatternData(layer.getPattern())
				: new ArrayList<>();
	}
}
