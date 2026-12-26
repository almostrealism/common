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

package org.almostrealism.studio.stream;

import org.almostrealism.studio.AudioScene;
import org.almostrealism.studio.BufferedAudioPlayer;
import org.almostrealism.studio.Mixer;
import org.almostrealism.studio.SampleMixer;
import org.almostrealism.studio.ScheduledOutputAudioPlayer;
import org.almostrealism.studio.StreamingAudioPlayer;
import org.almostrealism.audio.line.AudioLine;
import org.almostrealism.audio.line.BufferedOutputScheduler;
import org.almostrealism.audio.line.DelegatedAudioLine;
import org.almostrealism.audio.line.BufferDefaults;
import org.almostrealism.audio.line.ChannelPairView;
import org.almostrealism.audio.line.MultiChannelOutputLine;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.line.OutputLineGroup;
import org.almostrealism.audio.line.SourceDataOutputLine;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Manages audio playback channels and their associated {@link BufferedAudioPlayer} instances.
 * This class provides unified infrastructure for both DAW integration mode (streaming to
 * external applications) and direct hardware playback mode.
 * <p>
 * Each channel is identified by a string key and is associated with:
 * <ul>
 *   <li>A {@link BufferedAudioPlayer} that handles audio mixing and playback control</li>
 *   <li>A {@link BufferedOutputScheduler} that manages timing and buffered writes</li>
 *   <li>An output line - either {@link DelegatedAudioLine} for streaming or
 *       {@link SourceDataOutputLine} for direct hardware playback</li>
 * </ul>
 * <p>
 * Usage example for DAW integration:
 * <pre>{@code
 * AudioStreamManager manager = new AudioStreamManager();
 * manager.start();
 *
 * // Add a player for the "live" channel with 4 player slots
 * BufferedAudioPlayer player = manager.addPlayer("live", 4, recordingLine);
 *
 * // Load audio and control playback
 * player.load(0, "sample.wav");
 * player.play();
 * }</pre>
 *
 * @see BufferedAudioPlayer for the player implementation
 * @see BufferedOutputScheduler for the scheduling mechanism
 * @see AudioServer for the streaming server
 * @see DelegatedAudioLine for streaming/DAW integration output
 * @see SourceDataOutputLine for direct hardware playback output
 */
// TODO  AudioStreamManager really no longer needs to support separate named channels
// TODO  since one will surely be sufficient for all normal playback
public class AudioStreamManager implements ConsoleFeatures {
	/** Default HTTP port used by the {@link AudioServer}. */
	public static final int PORT = 7799;

	/** Default live-stream buffer duration in seconds. */
	public static double defaultLiveDuration = 180.0;

	/** Map from channel name to its active streaming player. */
	private final Map<String, StreamingAudioPlayer> audioStreams;

	/** HTTP audio server used for DAW and streaming client connections. */
	public AudioServer server;

	/**
	 * Creates an audio stream manager and starts an {@link AudioServer} on the default port.
	 *
	 * @throws IOException if the server cannot bind to the port
	 */
	public AudioStreamManager() throws IOException {
		this(PORT);
	}

	/**
	 * Creates an audio stream manager whose {@link AudioServer} binds the given port.
	 * Port {@code 0} binds a free port chosen by the system, which is what a caller
	 * that never serves a DAW (a test, for one) uses so it does not depend on
	 * {@link #PORT} being free on the host.
	 *
	 * @param port the TCP port for the server, or {@code 0} for any free port
	 * @throws IOException if the server cannot bind to the port
	 */
	public AudioStreamManager(int port) throws IOException {
		this.audioStreams = new HashMap<>();
		this.server = new AudioServer(port);
	}

	/** Starts the underlying {@link AudioServer} to accept client connections. */
	public void start() throws IOException { server.start(); }

	/** Returns the underlying {@link AudioServer}. */
	public AudioServer getServer() { return server; }

	/**
	 * Returns the {@link SampleMixer} for the given named stream, or {@code null}
	 * if the stream does not exist.
	 *
	 * @param stream the stream channel name
	 * @return the sample mixer, or {@code null}
	 */
	public SampleMixer getMixer(String stream) {
		BufferedAudioPlayer player = getPlayer(stream);
		if (player == null) return null;

		return player.getMixer();
	}

	/**
	 * Returns the {@link BufferedAudioPlayer} for the given named channel.
	 *
	 * @param channel the channel name
	 * @return the buffered audio player
	 */
	public BufferedAudioPlayer getPlayer(String channel) {
		return audioStreams.get(channel).getPlayer().getPlayer();
	}

	/**
	 * Creates a player for the given named channel, registers it with the server,
	 * and returns the underlying {@link BufferedAudioPlayer}.
	 *
	 * @param channel     the stream channel name
	 * @param playerCount the number of audio sources the player can mix
	 * @param inputRecord optional output line for recording the mixed audio
	 * @return the buffered audio player
	 */
	public BufferedAudioPlayer addPlayer(String channel, int playerCount,
										 OutputLine inputRecord) {
		DelegatedAudioLine line = new DelegatedAudioLine();
		server.addStream(channel, new AudioLineDelegationHandler(line));
		return addPlayer(playerCount, line, inputRecord);
	}

	/**
	 * Creates a player delivering audio to the given output line and returns the
	 * underlying {@link BufferedAudioPlayer}.
	 *
	 * @param playerCount the number of audio sources the player can mix
	 * @param out         the audio output line
	 * @param inputRecord optional output line for recording the mixed audio
	 * @return the buffered audio player
	 */
	public BufferedAudioPlayer addPlayer(int playerCount,
										 AudioLine out, OutputLine inputRecord) {
		int maxFrames = (int) (out.getSampleRate() * defaultLiveDuration);

		// Ensure that the player buffer size is a multiple
		// of the size of the OutputLine buffer
		maxFrames = maxFrames / out.getBufferSize();
		maxFrames *= out.getBufferSize();

		if (maxFrames % out.getBufferSize() != 0) {
			throw new IllegalArgumentException();
		}

		BufferedAudioPlayer player = new BufferedAudioPlayer(playerCount, out.getSampleRate(), maxFrames);
		BufferedOutputScheduler scheduler = player.deliver(out, inputRecord);
		scheduler.start();
		return player;
	}

	/**
	 * Creates a unified player that supports switching between Direct and DAW modes
	 * without recreating the player. The player uses a single {@link DelegatedAudioLine}
	 * whose output delegate can be switched based on the active mode.
	 *
	 * <p>The created player starts in the specified initial mode. Use
	 * {@link StreamingAudioPlayer#setDirectMode()} and {@link StreamingAudioPlayer#setDawMode()}
	 * to switch modes at runtime.</p>
	 *
	 * <p>For DAW mode, this also registers the channel with the {@link AudioServer} so that
	 * DAW clients can connect via {@link org.almostrealism.studio.stream.AudioLineDelegationHandler}.</p>
	 *
	 * @param channel The channel name for DAW registration
	 * @param playerCount Number of audio sources this player can mix
	 * @param inputRecord Optional output line for recording the mixed output
	 * @param initialMode The initial output mode (DIRECT or DAW)
	 * @return The unified player configuration
	 */
	public StreamingAudioPlayer createStream(String channel, int playerCount,
											 OutputLine inputRecord,
											 StreamingAudioPlayer.OutputMode initialMode) {
		// Create a DelegatedAudioLine that will switch between outputs
		DelegatedAudioLine delegatedLine = new DelegatedAudioLine();

		// Calculate buffer parameters based on default settings
		int bufferSize = delegatedLine.getBufferSize();
		int maxFrames = (int) (OutputLine.sampleRate * defaultLiveDuration);
		maxFrames = (maxFrames / bufferSize) * bufferSize;

		// Create the player and wrap with scheduled output
		BufferedAudioPlayer player = new BufferedAudioPlayer(playerCount,
				OutputLine.sampleRate, maxFrames);
		ScheduledOutputAudioPlayer scheduledPlayer =
				new ScheduledOutputAudioPlayer(player, delegatedLine, inputRecord);

		// Create the unified config
		StreamingAudioPlayer config =
				new StreamingAudioPlayer(scheduledPlayer, delegatedLine, inputRecord, List.of());
		return register(channel, config, initialMode);
	}

	/**
	 * Registers a newly built stream under the given channel name, replacing (and
	 * destroying) any stream already registered there, sets its initial output mode
	 * and starts its schedulers. The stream is registered with the
	 * {@link AudioServer} so DAW clients can connect via
	 * {@link AudioLineDelegationHandler}.
	 *
	 * <p>If the initial mode cannot be set (for example, no output line can be
	 * opened for {@link StreamingAudioPlayer.OutputMode#DIRECT}), the stream is
	 * destroyed and unregistered before the exception is rethrown, so a later
	 * attempt with the same channel name starts from a clean state.</p>
	 *
	 * @param channel     the channel name
	 * @param config      the stream to register
	 * @param initialMode the initial output mode
	 * @return {@code config}
	 */
	private StreamingAudioPlayer register(String channel, StreamingAudioPlayer config,
										  StreamingAudioPlayer.OutputMode initialMode) {
		destroyStream(channel);

		server.addStream(channel,
				new AudioLineDelegationHandler(config.getOutputLine(), config));
		audioStreams.put(channel, config);

		try {
			// Set initial mode (this will set the appropriate output delegate)
			if (initialMode == StreamingAudioPlayer.OutputMode.DIRECT) {
				config.setDirectMode();
			} else {
				config.setDawMode();
			}

			config.getPlayer().start();
		} catch (RuntimeException e) {
			destroyStream(channel);
			throw e;
		}

		return config;
	}

	/**
	 * Stops and destroys the stream registered under the given channel name, if any,
	 * and releases the name, so that a stream with new output devices can be created
	 * under it with {@link #createStream} or {@link #createMultiDeviceStream}.
	 *
	 * <p>The output lines supplied in {@link DeviceGroup}s to
	 * {@link #createMultiDeviceStream} are closed with the stream, which owns them.</p>
	 *
	 * @param channel the channel name
	 * @return {@code true} if a stream was registered under the name
	 */
	public boolean destroyStream(String channel) {
		StreamingAudioPlayer existing = audioStreams.remove(channel);
		boolean registered = server.removeStream(channel);

		if (existing != null) {
			try {
				existing.destroy();
			} catch (RuntimeException e) {
				warn("Error destroying stream " + channel, e);
			}
		}

		return existing != null || registered;
	}

	/**
	 * Returns whether a stream is registered under the given channel name.
	 *
	 * @param channel the channel name
	 * @return {@code true} if {@link #createStream} or {@link #createMultiDeviceStream}
	 *         registered a stream there that has not been destroyed
	 */
	public boolean hasStream(String channel) {
		return audioStreams.containsKey(channel);
	}

	/**
	 * Creates a multi-device stream where different channels are routed to
	 * different output devices. Each entry in the {@code deviceGroups} map
	 * assigns a set of channel indices to an {@link OutputLine} for a
	 * specific device.
	 *
	 * <p>The underlying {@link Mixer} is configured with output groups so
	 * that channel rendering happens exactly once. Each group's summed
	 * output is delivered to its device via a separate
	 * {@link BufferedOutputScheduler}.</p>
	 *
	 * <p><b>Note:</b> In multi-device mode the {@link org.almostrealism.studio.StreamingAudioPlayer.OutputMode}
	 * switching ({@code setDirectMode}/{@code setDawMode}) does not affect
	 * where audio is actually delivered, because each scheduler writes
	 * directly to its assigned device output line. OutputMode only controls
	 * DAW registration for single-device streams.</p>
	 *
	 * <p>The stream takes ownership of the groups' output lines (for a
	 * {@link ChannelPairView}, of its parent {@link MultiChannelOutputLine}): they
	 * are closed when the stream is destroyed, and when this method fails.</p>
	 *
	 * @param channel      the channel name for DAW registration
	 * @param playerCount  number of audio sources this player can mix
	 * @param inputRecord  optional output line for recording the mixed output
	 * @param initialMode  the initial output mode (DIRECT or DAW)
	 * @param deviceGroups map from device/group name to (output line, channel indices)
	 * @return the unified player configuration
	 */
	public StreamingAudioPlayer createMultiDeviceStream(
			String channel, int playerCount,
			OutputLine inputRecord,
			StreamingAudioPlayer.OutputMode initialMode,
			Map<String, DeviceGroup> deviceGroups) {
		List<OutputLine> deviceLines = deviceLines(deviceGroups);

		try {
			return register(channel, buildMultiDeviceStream(playerCount, inputRecord,
					deviceGroups, deviceLines), initialMode);
		} catch (RuntimeException e) {
			// A stream that was built and registered closed the lines when register
			// destroyed it; closing them again is harmless, and covers a failure before
			destroyDeviceLines(deviceGroups);
			throw e;
		}
	}

	/**
	 * Closes the device lines behind a set of device groups. For the lines of groups
	 * that no stream owns: {@link #createMultiDeviceStream} calls it when it fails,
	 * and a caller that opened some of its groups' lines but cannot open the rest
	 * calls it so the devices are free for the next attempt.
	 *
	 * @param deviceGroups the device groups
	 */
	public void destroyDeviceLines(Map<String, DeviceGroup> deviceGroups) {
		for (OutputLine line : deviceLines(deviceGroups)) {
			try {
				line.destroy();
			} catch (RuntimeException e) {
				warn("Could not close a device output line", e);
			}
		}
	}

	/**
	 * Builds the stream {@link #createMultiDeviceStream} describes, without
	 * registering it.
	 *
	 * @param playerCount  number of audio sources this player can mix
	 * @param inputRecord  optional output line for recording the mixed output
	 * @param deviceGroups map from device/group name to (output line, channel indices)
	 * @param deviceLines  the device lines behind the groups, which the stream owns
	 * @return the stream
	 */
	private StreamingAudioPlayer buildMultiDeviceStream(int playerCount, OutputLine inputRecord,
														Map<String, DeviceGroup> deviceGroups,
														List<OutputLine> deviceLines) {
		int bufferSize = BufferDefaults.defaultBufferSize;
		int maxFrames = (int) (OutputLine.sampleRate * defaultLiveDuration);
		maxFrames = (maxFrames / bufferSize) * bufferSize;

		BufferedAudioPlayer player = new BufferedAudioPlayer(playerCount,
				OutputLine.sampleRate, maxFrames);

		// Configure output groups on the Mixer
		Mixer mixer = player.getMixer().getChannelMixer();
		for (Map.Entry<String, DeviceGroup> entry : deviceGroups.entrySet()) {
			mixer.addOutputGroup(entry.getKey(), entry.getValue().channelIndices());
		}
		mixer.applyOutputGroups();

		// Detect if all groups share a single MultiChannelOutputLine
		MultiChannelOutputLine sharedMcLine = findSharedMultiChannelLine(deviceGroups);

		ScheduledOutputAudioPlayer scheduledPlayer;
		DelegatedAudioLine delegatedLine = new DelegatedAudioLine();

		if (sharedMcLine != null) {
			// Single device, multi-channel: ONE scheduler, multi-channel output
			Map<String, Integer> groupPairMap = new LinkedHashMap<>();
			for (Map.Entry<String, DeviceGroup> entry : deviceGroups.entrySet()) {
				OutputLine line = entry.getValue().outputLine();
				int pairIndex = (line instanceof ChannelPairView cpv)
						? cpv.getPairIndex() : 0;
				groupPairMap.put(entry.getKey(), pairIndex);
			}

			BufferedOutputScheduler scheduler =
					player.deliverMultiChannel(sharedMcLine, groupPairMap);
			scheduledPlayer = new ScheduledOutputAudioPlayer(player,
					Map.of("multi-channel", scheduler));
		} else {
			// Multiple devices: per-group schedulers
			Map<String, OutputLine> groupLines = new LinkedHashMap<>();
			for (Map.Entry<String, DeviceGroup> entry : deviceGroups.entrySet()) {
				groupLines.put(entry.getKey(), entry.getValue().outputLine());
			}
			Map<String, BufferedOutputScheduler> schedulers =
					player.deliverGroups(groupLines);
			scheduledPlayer = new ScheduledOutputAudioPlayer(player, schedulers);
		}

		return new StreamingAudioPlayer(scheduledPlayer, delegatedLine, inputRecord, deviceLines);
	}

	/**
	 * Returns the device lines behind a set of device groups, each once: the parent
	 * {@link MultiChannelOutputLine} of a {@link ChannelPairView} (a view does not
	 * own its parent, so destroying the view would leave the device open), and any
	 * other group's line itself.
	 *
	 * @param deviceGroups the device groups
	 * @return the distinct device lines, in group order
	 */
	private static List<OutputLine> deviceLines(Map<String, DeviceGroup> deviceGroups) {
		Set<OutputLine> lines = Collections.newSetFromMap(new IdentityHashMap<>());
		List<OutputLine> ordered = new ArrayList<>();

		for (DeviceGroup group : deviceGroups.values()) {
			OutputLine line = group.outputLine() instanceof ChannelPairView view
					? view.getParent() : group.outputLine();
			if (line != null && lines.add(line)) ordered.add(line);
		}

		return ordered;
	}

	/**
	 * Checks if all device groups share the same {@link MultiChannelOutputLine}
	 * (i.e., all groups are {@link ChannelPairView} instances with the same parent).
	 *
	 * @return the shared line, or null if groups use different devices
	 */
	private MultiChannelOutputLine findSharedMultiChannelLine(
			Map<String, DeviceGroup> deviceGroups) {
		MultiChannelOutputLine shared = null;
		for (DeviceGroup group : deviceGroups.values()) {
			if (group.outputLine() instanceof ChannelPairView cpv) {
				if (shared == null) {
					shared = cpv.getParent();
				} else if (shared != cpv.getParent()) {
					return null; // Different parents = different devices
				}
			} else {
				return null; // Not a ChannelPairView = not multi-channel
			}
		}
		return shared;
	}

	/**
	 * Describes a device output group: an output line for a specific device
	 * and the channel indices that should be routed to it.
	 *
	 * @param outputLine     the output line for this device
	 * @param channelIndices the channel indices (0-based) assigned to this device
	 */
	public record DeviceGroup(OutputLine outputLine, int[] channelIndices) {
	}

	@Override
	public Console console() { return AudioScene.console; }
}
