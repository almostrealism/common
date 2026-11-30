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

package org.almostrealism.studio;

import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Provider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Receptor;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Verifies the metering contract of {@link AudioMeter}: a sample outside the clip range is
 * counted, a silent sample accumulates silence duration, {@link AudioMeter#reset()} clears both,
 * forwarding passes the sample on, and a registered listener makes a push unsupported.
 */
public class AudioMeterTest extends TestSuiteBase {

	/**
	 * Builds a producer of a single-sample collection holding {@code value}, usable as the
	 * {@code protein} pushed through a meter.
	 *
	 * @param value the sample amplitude
	 * @return a producer over a one-element collection
	 */
	private Producer<PackedCollection> sample(double value) {
		PackedCollection c = new PackedCollection(shape(1));
		c.fill(value);
		return () -> new Provider<>(c);
	}

	/** A sample at or beyond the clip maximum is counted once per push, accumulating across pushes. */
	@Test(timeout = 60000)
	public void clippedSamplesAreCounted() {
		AudioMeter meter = new AudioMeter();
		Runnable push = meter.push(sample(2.0)).get();

		Assert.assertEquals("no clips before any push", 0, meter.getClipCount());
		push.run();
		Assert.assertEquals("a sample beyond the clip max is counted", 1, meter.getClipCount());
		push.run();
		Assert.assertEquals("clips accumulate across pushes", 2, meter.getClipCount());
	}

	/** A sample inside the clip range is not counted. */
	@Test(timeout = 60000)
	public void inRangeSampleIsNotCounted() {
		AudioMeter meter = new AudioMeter();
		meter.push(sample(0.25)).get().run();
		Assert.assertEquals("a sample inside [-1, 1] is not a clip", 0, meter.getClipCount());
	}

	/** Consecutive samples at or below the silence threshold accumulate silence duration. */
	@Test(timeout = 60000)
	public void silentSamplesAccumulateDuration() {
		AudioMeter meter = new AudioMeter();
		meter.setSilenceValue(1.0);
		Runnable quiet = meter.push(sample(0.5)).get();

		quiet.run();
		quiet.run();
		Assert.assertEquals("two silent samples give a silence duration of two",
				2, meter.getSilenceDuration());

		meter.push(sample(5.0)).get().run();
		Assert.assertEquals("an audible sample resets the silence duration",
				0, meter.getSilenceDuration());
	}

	/** {@link AudioMeter#reset()} clears both the clip count and the silence duration. */
	@Test(timeout = 60000)
	public void resetClearsAccumulatedCounters() {
		AudioMeter meter = new AudioMeter();
		meter.setSilenceValue(1.0);
		meter.push(sample(2.0)).get().run();
		meter.push(sample(0.0)).get().run();

		Assert.assertTrue("precondition: a clip was counted", meter.getClipCount() > 0);
		Assert.assertTrue("precondition: silence was accumulated", meter.getSilenceDuration() > 0);

		meter.reset();
		Assert.assertEquals("reset clears the clip count", 0, meter.getClipCount());
		Assert.assertEquals("reset clears the silence duration", 0, meter.getSilenceDuration());
	}

	/** A configured forwarding receptor receives the pushed sample; clearing it stops forwarding. */
	@Test(timeout = 60000)
	public void forwardingReceivesPushedSample() {
		AudioMeter meter = new AudioMeter();
		AtomicInteger forwarded = new AtomicInteger();
		Receptor<PackedCollection> downstream = protein -> () -> () -> forwarded.incrementAndGet();

		meter.setForwarding(downstream);
		Assert.assertSame(downstream, meter.getForwarding());
		Runnable push = meter.push(sample(0.1)).get();
		Assert.assertEquals("forwarding happens on execution, not construction", 0, forwarded.get());
		push.run();
		Assert.assertEquals("the sample is forwarded downstream when the push runs", 1, forwarded.get());

		meter.setForwarding(null);
		Assert.assertNull(meter.getForwarding());
		meter.push(sample(0.1)).get().run();
		Assert.assertEquals("clearing forwarding stops downstream delivery", 1, forwarded.get());
	}

	/** A registered listener makes a push unsupported; removing it restores a normal push. */
	@Test(timeout = 60000)
	public void listenerMakesPushUnsupportedUntilRemoved() {
		AudioMeter meter = new AudioMeter();
		Consumer<PackedCollection> listener = c -> { };
		meter.addListener(listener);

		try {
			meter.push(sample(0.1));
			Assert.fail("pushing with a registered listener must be unsupported");
		} catch (UnsupportedOperationException expected) {
			// listener notification is not yet implemented
		}

		meter.removeListener(listener);
		Supplier<Runnable> push = meter.push(sample(0.1));
		Assert.assertNotNull("removing the listener restores a normal push", push);
	}
}
