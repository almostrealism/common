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

import org.almostrealism.audio.line.MockOutputLine;
import org.almostrealism.studio.StreamingAudioPlayer;
import org.almostrealism.studio.stream.AudioStreamManager;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.net.BindException;
import java.util.LinkedHashMap;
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
	 * The manager shared by the tests. Its server binds the audio server port when
	 * it is created and offers no way to release it, so one manager serves the class.
	 */
	private static AudioStreamManager shared;

	/**
	 * Returns the shared manager, creating it on first use, and skips the test when
	 * the server port is already taken by another process on this machine.
	 *
	 * @return the manager
	 */
	private static synchronized AudioStreamManager manager() throws IOException {
		if (shared == null) {
			try {
				shared = new AudioStreamManager();
			} catch (BindException e) {
				Assume.assumeNoException("The audio server port is in use", e);
			}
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

	/** A simulated output line that records whether it was destroyed. */
	private static final class ClosableLine extends MockOutputLine {
		/** Whether {@link #destroy()} was called. */
		private volatile boolean destroyed;

		@Override
		public void destroy() {
			destroyed = true;
			super.destroy();
		}
	}
}
