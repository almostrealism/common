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

package org.almostrealism.spatial.test;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.spatial.SoundData;
import org.almostrealism.spatial.SpatialTimeseries;
import org.almostrealism.spatial.series.SoundDataTimeseries;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks the sound a {@link SpatialTimeseries} reports through
 * {@link SpatialTimeseries#getSoundData()}.
 */
public class SpatialTimeseriesSoundTest extends TestSuiteBase {

	/** A timeseries with a key describes the audio file the key names. */
	@Test(timeout = 30000)
	public void keyedTimeseriesDescribesItsKeysFile() {
		SoundData sound = new StubSpatialTimeseries("/samples/kick.wav").getSoundData();

		Assert.assertNotNull(sound);
		Assert.assertEquals("/samples/kick.wav", sound.getFile());
	}

	/** A timeseries without a key describes no playable sound. */
	@Test(timeout = 30000)
	public void timeseriesWithoutKeyHasNoSound() {
		Assert.assertNull(new StubSpatialTimeseries(null).getSoundData());
	}

	/** A sound data timeseries reports the very sound it was created with. */
	@Test(timeout = 30000)
	public void soundDataTimeseriesReportsItsOwnSound() {
		SoundData sound = new SoundData("/samples/snare.wav");
		SpatialTimeseries timeseries = new SoundDataTimeseries(sound, new WaveDetails("snare"));

		Assert.assertSame(sound, timeseries.getSoundData());
	}
}
