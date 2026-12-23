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
 * values).
 *
 * <p>Obtained from {@code AudioSceneRealtimeRunner.traceMixdown}. A trace is not a playback
 * build: producing one records nothing into the scene's {@link MixdownRoutingState} (so none of its listeners hear of it),
 * never reports a runtime failure to {@link MixdownRoutingResolver}, and releases every block and
 * argument collection it built before it is returned. Its blocks are therefore never evaluated;
 * the trace carries shapes and structure, not audio.</p>
 *
 * <p>A trace is <em>not available</em> when the mixdown is not built from a routing document at
 * all — the PDSL mixdown is switched off ({@link org.almostrealism.studio.arrange.MixdownManager#enablePdslMixdown})
 * or the channel selection is one it does not support
 * ({@link org.almostrealism.studio.arrange.MixdownManager#supportsPdslMixdown}) — and then carries
 * only the reason.</p>
 *
 * <p>An application that embeds the visualiser wraps {@link #getTrace()} in the shared
 * visualisation envelope (the tools module's {@code PdslTraceEnvelope.wrap}) and attaches
 * {@link #getChannelAttrs()} to the channel nodes it draws.</p>
 */
public final class MixdownTrace {
	/** Annotation key: the scene channel index. */
	public static final String ATTR_CHANNEL = "channel";

	/** Annotation key: the scene's name for the channel, or {@code null} when it has none. */
	public static final String ATTR_CHANNEL_NAME = "channelName";

	/** Annotation key: whether the channel feeds the effects bus. */
	public static final String ATTR_EFFECTS_SEND = "effectsSend";

	/** Annotation key: whether the channel feeds the reverb. */
	public static final String ATTR_REVERB_SEND = "reverbSend";

	/** Annotation key: whether the scene's routing fell back to the bundled default. */
	public static final String ATTR_ROUTING_FALLBACK = "routingFallback";

	/** The channel selection traced. */
	private final List<Integer> channels;

	/** Why no trace is available, or {@code null} when one is. */
	private final String unavailableReason;

	/** The mixdown layer traced, or {@code null} when not available. */
	private final String layerName;

	/** The recorded trace, or {@code null} when not available. */
	private final PdslTrace trace;

	/** The routing resolution the traced program came from, or {@code null} when not available. */
	private final MixdownRoutingResolution resolution;

	/** Whether the scene's routing fell back to the bundled default. */
	private final boolean routingFallback;

	/** One annotation per traced channel, in selection order. */
	private final List<Map<String, Object>> channelAttrs;

	/**
	 * Holds a trace or the reason there is none.
	 *
	 * @param channels          the channel selection
	 * @param unavailableReason the reason, or {@code null} when a trace is available
	 * @param layerName         the traced layer, or {@code null}
	 * @param trace             the trace, or {@code null}
	 * @param resolution        the traced resolution, or {@code null}
	 * @param routingFallback   whether the scene's routing fell back
	 * @param channelAttrs      the per-channel annotations
	 */
	private MixdownTrace(List<Integer> channels, String unavailableReason, String layerName,
						 PdslTrace trace, MixdownRoutingResolution resolution, boolean routingFallback,
						 List<Map<String, Object>> channelAttrs) {
		this.channels = List.copyOf(channels);
		this.unavailableReason = unavailableReason;
		this.layerName = layerName;
		this.trace = trace;
		this.resolution = resolution;
		this.routingFallback = routingFallback;
		List<Map<String, Object>> attrs = new ArrayList<>();
		for (Map<String, Object> a : channelAttrs) attrs.add(Collections.unmodifiableMap(a));
		this.channelAttrs = Collections.unmodifiableList(attrs);
	}

	/**
	 * Returns a trace that is not available for a channel selection.
	 *
	 * @param channels the channel selection
	 * @param reason   why the mixdown is not built from a routing document
	 * @return the unavailable trace
	 */
	public static MixdownTrace notAvailable(List<Integer> channels, String reason) {
		return new MixdownTrace(channels, Objects.requireNonNull(reason), null, null, null,
				false, List.of());
	}

	/**
	 * Returns an available trace.
	 *
	 * @param channels        the channel selection traced
	 * @param layerName       the mixdown layer traced
	 * @param trace           the recorded trace (possibly carrying a build error)
	 * @param resolution      the resolution the traced program came from
	 * @param routingFallback whether the scene's routing fell back to the bundled default
	 * @param channelAttrs    one annotation per channel, in selection order
	 * @return the trace
	 */
	public static MixdownTrace of(List<Integer> channels, String layerName, PdslTrace trace,
								  MixdownRoutingResolution resolution, boolean routingFallback,
								  List<Map<String, Object>> channelAttrs) {
		return new MixdownTrace(channels, null, Objects.requireNonNull(layerName),
				Objects.requireNonNull(trace), Objects.requireNonNull(resolution), routingFallback,
				channelAttrs);
	}

	/**
	 * Builds one channel's annotation in the visualiser's node {@code attrs} form.
	 *
	 * @param channel         the scene channel index
	 * @param channelName     the scene's name for it, or {@code null}
	 * @param effectsSend     whether it feeds the effects bus
	 * @param reverbSend      whether it feeds the reverb
	 * @param routingFallback whether the scene's routing fell back to the bundled default
	 * @return the annotation
	 */
	public static Map<String, Object> channelAttrs(int channel, String channelName, boolean effectsSend,
												   boolean reverbSend, boolean routingFallback) {
		Map<String, Object> attrs = new LinkedHashMap<>();
		attrs.put(ATTR_CHANNEL, channel);
		attrs.put(ATTR_CHANNEL_NAME, channelName);
		attrs.put(ATTR_EFFECTS_SEND, effectsSend);
		attrs.put(ATTR_REVERB_SEND, reverbSend);
		attrs.put(ATTR_ROUTING_FALLBACK, routingFallback);
		return attrs;
	}

	/** Returns whether a trace is available. */
	public boolean isAvailable() { return unavailableReason == null; }

	/** Returns why no trace is available, or {@code null} when one is. */
	public String getUnavailableReason() { return unavailableReason; }

	/** Returns the channel selection traced. */
	public List<Integer> getChannels() { return channels; }

	/** Returns the mixdown layer traced, or {@code null} when not available. */
	public String getLayerName() { return layerName; }

	/**
	 * Returns the recorded trace, or {@code null} when not available. Its built blocks have been
	 * released; read the shapes and structure it recorded, never the blocks themselves. A failed
	 * build is recorded in the trace ({@link PdslTrace#getError()}) rather than thrown.
	 */
	public PdslTrace getTrace() { return trace; }

	/** Returns the routing resolution the traced program came from, or {@code null}. */
	public MixdownRoutingResolution getResolution() { return resolution; }

	/** Returns whether the scene's routing fell back to the bundled default. */
	public boolean isRoutingFallback() { return routingFallback; }

	/** Returns one annotation per traced channel, in selection order; empty when not available. */
	public List<Map<String, Object>> getChannelAttrs() { return channelAttrs; }
}
