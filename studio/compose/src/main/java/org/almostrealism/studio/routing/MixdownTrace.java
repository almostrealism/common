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

package org.almostrealism.studio.routing;

import org.almostrealism.dsl.PdslTrace;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The structure of the mixdown an audio scene uses, as a {@link PdslTrace} of one stereo side's
 * uncompiled build from the scene's resolved {@link MixdownRouting}, together with one annotation
 * per rendered channel in the visualiser's node {@code attrs} form (a flat map of plain JSON
 * values). Whether the traced routing fell back to the bundled default describes the whole trace
 * and is read from {@link #getResolution()}, not repeated on each channel.
 *
 * <p>Obtained from {@code AudioSceneRealtimeRunner.traceMixdown}. A trace is not a playback
 * build: producing one records nothing into the scene's {@link MixdownRoutingState} (so none of
 * its listeners hear of it), never reports a runtime failure to
 * {@link MixdownRoutingResolver}, and releases the block and every argument collection it built
 * (see {@link MixdownRoutingResolver#dryRun}) before it is returned. Its blocks are therefore
 * never evaluated; the trace carries shapes and structure, not audio.</p>
 *
 * <p>A trace is <em>not available</em> when the mixdown is not built from a routing document at
 * all — the PDSL mixdown is switched off ({@link org.almostrealism.studio.arrange.MixdownManager#enablePdslMixdown})
 * or the channel selection is one it does not support
 * ({@link org.almostrealism.studio.arrange.MixdownManager#supportsPdslMixdown}) — and then carries
 * only the reason.</p>
 *
 * <p>An application that embeds the visualiser wraps {@link #getTrace()} in the shared
 * visualisation envelope (the tools module's {@code PdslTraceEnvelope.wrap}) and attaches
 * {@link #getChannelAttrs()} to channel nodes of its own. They describe scene channels, not nodes of
 * the trace: a {@code for each channel} statement is one block over every channel, whose body may
 * have been built once for all of them.</p>
 */
public final class MixdownTrace {
	/** Annotation key: the scene channel index. */
	public static final String ATTR_CHANNEL = "channel";

	/** Annotation key: the scene's name for the channel, or {@code null} when it has none. */
	public static final String ATTR_CHANNEL_NAME = "channelName";

	/** Annotation key: whether the traced layer sends the channel through the effects. */
	public static final String ATTR_EFFECTS_SEND = "effectsSend";

	/** Annotation key: whether the traced layer sends the channel to its reverb bus. */
	public static final String ATTR_REVERB_SEND = "reverbSend";

	/** Why no trace is available, or {@code null} when one is. */
	private final String unavailableReason;

	/** The mixdown layer traced, or {@code null} when not available. */
	private final String layerName;

	/** The recorded trace, or {@code null} when not available. */
	private final PdslTrace trace;

	/** The routing resolution the traced program came from, or {@code null} when not available. */
	private final MixdownRoutingResolution resolution;

	/** Whether the traced layer was built with the effects on; {@code false} when not available. */
	private final boolean effects;

	/** One annotation per traced channel, in selection order. */
	private final List<Map<String, Object>> channelAttrs;

	/**
	 * Holds a trace or the reason there is none.
	 *
	 * @param unavailableReason the reason, or {@code null} when a trace is available
	 * @param layerName         the traced layer, or {@code null}
	 * @param trace             the trace, or {@code null}
	 * @param resolution        the traced resolution, or {@code null}
	 * @param effects           whether the traced layer was built with the effects on
	 * @param channelAttrs      the per-channel annotations
	 */
	private MixdownTrace(String unavailableReason, String layerName,
						 PdslTrace trace, MixdownRoutingResolution resolution, boolean effects,
						 List<Map<String, Object>> channelAttrs) {
		this.unavailableReason = unavailableReason;
		this.layerName = layerName;
		this.trace = trace;
		this.resolution = resolution;
		this.effects = effects;
		List<Map<String, Object>> attrs = new ArrayList<>();
		for (Map<String, Object> a : channelAttrs) attrs.add(Collections.unmodifiableMap(a));
		this.channelAttrs = Collections.unmodifiableList(attrs);
	}

	/**
	 * Returns a trace that is not available.
	 *
	 * @param reason why the mixdown is not built from a routing document
	 * @return the unavailable trace
	 */
	public static MixdownTrace notAvailable(String reason) {
		return new MixdownTrace(Objects.requireNonNull(reason), null, null, null, false, List.of());
	}

	/**
	 * Returns an available trace.
	 *
	 * @param layerName       the mixdown layer traced
	 * @param trace           the recorded trace (possibly carrying a build error)
	 * @param resolution      the resolution the traced program came from
	 * @param effects         whether the traced layer was built with the effects on
	 * @param channelAttrs    one annotation per channel, in selection order
	 * @return the trace
	 */
	public static MixdownTrace of(String layerName, PdslTrace trace,
								  MixdownRoutingResolution resolution, boolean effects,
								  List<Map<String, Object>> channelAttrs) {
		return new MixdownTrace(null, Objects.requireNonNull(layerName),
				Objects.requireNonNull(trace), Objects.requireNonNull(resolution), effects, channelAttrs);
	}

	/**
	 * Builds one channel's annotation in the visualiser's node {@code attrs} form.
	 *
	 * @param channel         the scene channel index
	 * @param channelName     the scene's name for it, or {@code null}
	 * @param effectsSend     whether it is sent through the effects
	 * @param reverbSend      whether it is sent to the reverb
	 * @return the annotation
	 */
	public static Map<String, Object> channelAttrs(int channel, String channelName, boolean effectsSend,
												   boolean reverbSend) {
		Map<String, Object> attrs = new LinkedHashMap<>();
		attrs.put(ATTR_CHANNEL, channel);
		attrs.put(ATTR_CHANNEL_NAME, channelName);
		attrs.put(ATTR_EFFECTS_SEND, effectsSend);
		attrs.put(ATTR_REVERB_SEND, reverbSend);
		return attrs;
	}

	/** Returns whether a trace is available. */
	public boolean isAvailable() { return unavailableReason == null; }

	/** Returns why no trace is available, or {@code null} when one is. */
	public String getUnavailableReason() { return unavailableReason; }

	/** Returns the mixdown layer traced, or {@code null} when not available. */
	public String getLayerName() { return layerName; }

	/**
	 * Returns the recorded trace, or {@code null} when not available. Its built blocks have been
	 * released and the trace {@link PdslTrace#detachBlocks() detached} from them, so it carries
	 * the shapes and structure it recorded and no block. A failed build is recorded in the trace
	 * ({@link PdslTrace#getError()}) rather than thrown.
	 */
	public PdslTrace getTrace() { return trace; }

	/** Returns the routing resolution the traced program came from, or {@code null}. */
	public MixdownRoutingResolution getResolution() { return resolution; }

	/**
	 * Returns whether the traced layer was built with the effects on: the
	 * {@link org.almostrealism.studio.arrange.MixdownManager#enableEfx} setting read once for the
	 * whole trace, so it always agrees with {@link #getLayerName()}, the traced input shape and the
	 * channels' effects sends. {@code false} when no trace is available.
	 *
	 * @return true when the effects were on for the traced build
	 */
	public boolean isEffects() { return effects; }

	/** Returns one annotation per traced channel, in selection order; empty when not available. */
	public List<Map<String, Object>> getChannelAttrs() { return channelAttrs; }
}
