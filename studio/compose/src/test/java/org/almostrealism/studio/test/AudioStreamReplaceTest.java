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

package org.almostrealism.studio.test;

import org.almostrealism.audio.line.DelegatedAudioLine;
import org.almostrealism.audio.line.LineUtilities;
import org.almostrealism.audio.line.MockOutputLine;
import org.almostrealism.audio.line.SourceDataOutputLine;
import org.almostrealism.studio.StreamingAudioPlayer;
import org.almostrealism.studio.stream.AudioStreamManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import javax.sound.sampled.SourceDataLine;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Checks that a stream can be rebuilt under the name it was created with, which
 * is what an application does when the user changes output devices: the old
 * stream is destroyed and a new one is created with the new devices. Streams
 * are created in {@link StreamingAudioPlayer.OutputMode#SHARED} mode so no audio
 * device is needed.
 */
public class AudioStreamReplaceTest extends TestSuiteBase {

	/** The stream name used by every test. */
	private static final String STREAM = "replace-test";

	/**
	 * The manager shared by the tests. Its server binds a free port chosen by the
	 * system, so the tests do not depend on the audio server's default port being
	 * free, and offers no way to release it, so one manager serves the class.
	 */
	private static AudioStreamManager shared;

	/**
	 * Returns the shared manager, creating it on first use.
	 *
	 * @return the manager
	 */
	private static synchronized AudioStreamManager manager() throws IOException {
		if (shared == null) {
			shared = new AudioStreamManager(0);
		}

		return shared;
	}

	/** Creating a stream under a name already in use replaces the earlier stream. */
	@Test(timeout = 120000)
	public void creatingAStreamAgainReplacesIt() throws IOException {
		AudioStreamManager manager = manager();
		try {
			StreamingAudioPlayer first = manager.createStream(STREAM, 2, null,
					StreamingAudioPlayer.OutputMode.SHARED);
			StreamingAudioPlayer second = manager.createStream(STREAM, 2, null,
					StreamingAudioPlayer.OutputMode.SHARED);

			Assert.assertNotSame(first, second);
			Assert.assertSame(second.getPlayer().getPlayer(), manager.getPlayer(STREAM));
			Assert.assertTrue(manager.getServer().containsStream(STREAM));
		} finally {
			manager.destroyStream(STREAM);
		}
	}

	/**
	 * A stream that records what it plays starts: its player's per-frame tick, with every
	 * channel's clock, is optimized together with the recording, and the loop that repeats
	 * the tick for each frame of a buffer is still built.
	 */
	@Test(timeout = 120000)
	public void aStreamThatRecordsWhatItPlaysStarts() throws IOException {
		AudioStreamManager manager = manager();
		try {
			StreamingAudioPlayer stream = manager.createStream(STREAM, 3, new MockOutputLine(),
					StreamingAudioPlayer.OutputMode.SHARED);
			Assert.assertTrue(manager.hasStream(STREAM));
			Assert.assertSame(stream.getPlayer().getPlayer(), manager.getPlayer(STREAM));
		} finally {
			manager.destroyStream(STREAM);
		}
	}

	/** Destroying a stream releases its name, and destroying it again reports nothing to destroy. */
	@Test(timeout = 120000)
	public void destroyingAStreamReleasesItsName() throws IOException {
		AudioStreamManager manager = manager();
		manager.createStream(STREAM, 2, null, StreamingAudioPlayer.OutputMode.SHARED);
		Assert.assertTrue(manager.hasStream(STREAM));

		Assert.assertTrue(manager.destroyStream(STREAM));
		Assert.assertFalse(manager.hasStream(STREAM));
		Assert.assertFalse(manager.getServer().containsStream(STREAM));
		Assert.assertFalse(manager.destroyStream(STREAM));

		StreamingAudioPlayer again = manager.createStream(STREAM, 2, null,
				StreamingAudioPlayer.OutputMode.SHARED);
		try {
			Assert.assertSame(again.getPlayer().getPlayer(), manager.getPlayer(STREAM));
		} finally {
			manager.destroyStream(STREAM);
		}
	}

	/**
	 * A multi-device stream owns the output lines of its device groups: destroying
	 * the stream closes them, so replacing the stream with one on new devices does
	 * not leave the old devices open.
	 */
	@Test(timeout = 120000)
	public void destroyingAMultiDeviceStreamClosesItsLines() throws IOException {
		AudioStreamManager manager = manager();
		ClosableLine first = new ClosableLine();
		ClosableLine second = new ClosableLine();

		Map<String, AudioStreamManager.DeviceGroup> groups = new LinkedHashMap<>();
		groups.put("first", new AudioStreamManager.DeviceGroup(first, new int[] { 0 }));
		groups.put("second", new AudioStreamManager.DeviceGroup(second, new int[] { 1 }));

		try {
			manager.createMultiDeviceStream(STREAM, 2, null,
					StreamingAudioPlayer.OutputMode.SHARED, groups);
			Assert.assertFalse(first.destroyed);
			Assert.assertFalse(second.destroyed);
		} finally {
			manager.destroyStream(STREAM);
		}

		Assert.assertTrue(first.destroyed);
		Assert.assertTrue(second.destroyed);
	}

	/**
	 * A multi-device stream that cannot be built closes the lines it was given and
	 * leaves nothing registered, so the devices are free for the next attempt.
	 */
	@Test(timeout = 120000)
	public void aMultiDeviceStreamThatFailsClosesItsLines() throws IOException {
		AudioStreamManager manager = manager();
		ClosableLine line = new ClosableLine();

		// The mixer has no channel 7 for the group to take
		Map<String, AudioStreamManager.DeviceGroup> groups = new LinkedHashMap<>();
		groups.put("first", new AudioStreamManager.DeviceGroup(line, new int[] { 7 }));

		Assert.assertThrows(RuntimeException.class, () -> manager.createMultiDeviceStream(STREAM, 2, null,
				StreamingAudioPlayer.OutputMode.SHARED, groups));
		Assert.assertTrue("the line is closed", line.destroyed);
		Assert.assertFalse("nothing is registered", manager.hasStream(STREAM));
		Assert.assertFalse(manager.getServer().containsStream(STREAM));
	}

	/**
	 * Lines opened for groups whose stream was never created can be closed, once
	 * each, although several groups may play through one device.
	 */
	@Test(timeout = 120000)
	public void linesWithNoStreamCanBeClosed() throws IOException {
		ClosableLine line = new ClosableLine();

		Map<String, AudioStreamManager.DeviceGroup> groups = new LinkedHashMap<>();
		groups.put("first", new AudioStreamManager.DeviceGroup(line, new int[] { 0 }));
		groups.put("second", new AudioStreamManager.DeviceGroup(line, new int[] { 1 }));

		manager().destroyDeviceLines(groups);
		Assert.assertTrue(line.destroyed);
	}

	/**
	 * Resetting a stream built on device lines resets each of those lines, which are
	 * the ones it plays through, and not in {@link StreamingAudioPlayer.OutputMode#SHARED}
	 * mode, where the client owns the output.
	 */
	@Test(timeout = 120000)
	public void resettingAMultiDeviceStreamResetsItsLines() {
		ClosableLine first = new ClosableLine();
		ClosableLine second = new ClosableLine();
		StreamingAudioPlayer stream = new StreamingAudioPlayer(null, new DelegatedAudioLine(), null,
				List.of(first, second)) {
			@Override
			public SourceDataOutputLine getOrCreateDirectOutput() {
				return new SourceDataOutputLine(silentLine(), 1024) {
					@Override
					public void reset() { Assert.fail("The stream does not play through this line"); }
				};
			}
		};

		stream.setDawMode();
		Assert.assertFalse(stream.resetOutputLine());
		Assert.assertEquals(0, first.resets);

		stream.setDirectMode();
		Assert.assertTrue(stream.resetOutputLine());
		Assert.assertEquals(1, first.resets);
		Assert.assertEquals(1, second.resets);
	}

	/** Returns a stereo line that plays nothing. */
	private static SourceDataLine silentLine() {
		return (SourceDataLine) Proxy.newProxyInstance(AudioStreamReplaceTest.class.getClassLoader(),
				new Class<?>[] { SourceDataLine.class }, (proxy, method, args) ->
						method.getName().equals("getFormat") ? LineUtilities.getDefaultFormat(2)
								: method.getReturnType() == boolean.class ? false : null);
	}

	/** A simulated output line that records its resets and whether it was destroyed. */
	private static final class ClosableLine extends MockOutputLine {
		/** Whether {@link #destroy()} was called. */
		private volatile boolean destroyed;

		/** How many times {@link #reset()} was called. */
		private volatile int resets;

		@Override
		public void reset() {
			resets++;
			super.reset();
		}

		@Override
		public void destroy() {
			destroyed = true;
			super.destroy();
		}
	}
}
