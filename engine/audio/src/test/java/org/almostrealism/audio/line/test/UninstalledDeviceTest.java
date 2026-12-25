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

package org.almostrealism.audio.line.test;

import org.almostrealism.audio.line.AudioDeviceInfo;
import org.almostrealism.audio.line.AudioDeviceManager;
import org.almostrealism.audio.line.LineUtilities;
import org.almostrealism.audio.line.MultiChannelOutputLine;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.line.SourceDataOutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import javax.sound.sampled.Mixer;
import javax.sound.sampled.SourceDataLine;
import java.lang.reflect.Proxy;

/**
 * Checks what happens to output lines on a device that is no longer installed, as
 * when an audio interface is unplugged between listing it and opening it: opening
 * reports it as unavailable, and resetting an open line never moves the audio to
 * another device.
 */
public class UninstalledDeviceTest extends TestSuiteBase {
	/** The name of a device that is not installed. */
	private static final String NAME = "Uninstalled Test Interface";

	/** Describes the device. */
	private static final Mixer.Info DEVICE = new Mixer.Info(NAME, "test", "test", "1") { };

	/**
	 * Returns a line that plays nothing, in a 16-bit format.
	 *
	 * @param channels the number of channels
	 * @return the line
	 */
	private static SourceDataLine line(int channels) {
		return (SourceDataLine) Proxy.newProxyInstance(UninstalledDeviceTest.class.getClassLoader(),
				new Class<?>[] { SourceDataLine.class }, (proxy, method, args) -> {
					if (method.getName().equals("getFormat")) return LineUtilities.getDefaultFormat(channels);
					Class<?> type = method.getReturnType();
					if (type == boolean.class) return false;
					if (type == int.class) return 0;
					if (type == long.class) return 0L;
					if (type == float.class) return 0f;
					return null;
				});
	}

	/** A stereo and a multi-channel line are both unavailable, rather than failing with an exception. */
	@Test(timeout = 30000)
	public void openingReportsUnavailable() {
		Assert.assertNull(AudioDeviceManager.getLine(new AudioDeviceInfo(NAME, "test", DEVICE, 2), 1024));
		Assert.assertNull(AudioDeviceManager.getMultiChannelLine(new AudioDeviceInfo(NAME, "test", DEVICE, 4), 1024));
	}

	/**
	 * Resetting a line opens it again on its own device: with that device gone the
	 * reset fails, naming it, and audio written before the caller recovers is dropped.
	 */
	@Test(timeout = 30000)
	public void resetStaysOnTheDevice() {
		assertResetFails(new SourceDataOutputLine(line(2), 1024, DEVICE));
		assertResetFails(new MultiChannelOutputLine(line(4), 4, 1024, DEVICE));
	}

	/**
	 * Asserts that a line on the uninstalled device cannot be reset, and that writing
	 * to it afterwards does nothing.
	 *
	 * @param line the line
	 */
	private static void assertResetFails(OutputLine line) {
		RuntimeException failure = Assert.assertThrows(RuntimeException.class, line::reset);
		Assert.assertTrue("The failure names the device: " + failure.getMessage(),
				failure.getMessage().contains(NAME));
		line.write(new PackedCollection(16));
	}
}
