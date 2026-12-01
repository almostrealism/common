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

package org.almostrealism.studio.arrange.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.music.arrange.ChannelSection;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.studio.arrange.SceneSection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Pins the pure arrangement bookkeeping of {@link SceneSection}: its factory invokes the
 * channel-section supplier exactly once per channel and stores the results in order, the
 * position and length are returned verbatim, {@link SceneSection#getChannelSection(ChannelInfo)}
 * indexes by the channel's pattern-channel number, and {@link SceneSection#destroy()} releases
 * every channel section it owns.
 *
 * <p>These are CPU-only assertions over object bookkeeping; no computation graph is evaluated.</p>
 */
public class SceneSectionTest extends TestSuiteBase {

	/**
	 * A minimal {@link ChannelSection} that records whether it has been destroyed and exposes a
	 * fixed identity, so a test can tell one channel's section from another and observe cleanup.
	 */
	private static class RecordingChannelSection implements ChannelSection {
		/** Identity used to distinguish sections within a {@link SceneSection}. */
		private final int id;

		/** Set by {@link #destroy()}; lets a test confirm the owning section released this one. */
		private boolean destroyed;

		/**
		 * Creates a recording channel section.
		 *
		 * @param id the identity of this section
		 */
		RecordingChannelSection(int id) { this.id = id; }

		/** Returns this section's identity. */
		int getId() { return id; }

		/** Returns {@code true} once {@link #destroy()} has been called. */
		boolean isDestroyed() { return destroyed; }

		@Override
		public int getPosition() { return 0; }

		@Override
		public int getLength() { return 0; }

		@Override
		public Supplier<Runnable> process(Producer<PackedCollection> destination,
										  Producer<PackedCollection> source) {
			return () -> () -> { };
		}

		@Override
		public void destroy() { destroyed = true; }
	}

	/**
	 * {@link SceneSection#createSection} must call the supplier once per channel and keep the
	 * returned sections in creation order, so that channel {@code n} maps to the {@code n}th supply.
	 */
	@Test(timeout = 60000)
	public void createSectionSuppliesOnePerChannel() {
		AtomicInteger counter = new AtomicInteger();
		SceneSection section = SceneSection.createSection(12, 4, 3,
				() -> new RecordingChannelSection(counter.getAndIncrement()));

		Assert.assertEquals("supplier must be invoked exactly once per channel",
				3, counter.get());
		Assert.assertEquals("position must be preserved", 12, section.getPosition());
		Assert.assertEquals("length must be preserved", 4, section.getLength());

		for (int ch = 0; ch < 3; ch++) {
			RecordingChannelSection cs =
					(RecordingChannelSection) section.getChannelSection(new ChannelInfo(ch));
			Assert.assertEquals("channel " + ch + " must map to the " + ch + "th supplied section",
					ch, cs.getId());
		}
	}

	/**
	 * A zero-channel section must not touch the supplier, and requesting any channel afterward
	 * must fail because there is no channel section list entry to return.
	 */
	@Test(timeout = 60000)
	public void createSectionWithNoChannels() {
		AtomicInteger counter = new AtomicInteger();
		SceneSection section = SceneSection.createSection(0, 1, 0,
				() -> new RecordingChannelSection(counter.getAndIncrement()));

		Assert.assertEquals("no channels means no supplies", 0, counter.get());
		try {
			section.getChannelSection(new ChannelInfo(0));
			Assert.fail("a zero-channel section has no channel section to return");
		} catch (IndexOutOfBoundsException expected) {
			// expected
		}
	}

	/**
	 * {@link SceneSection#getChannelSection(ChannelInfo)} must index strictly by the channel's
	 * {@link ChannelInfo#getPatternChannel()}, independent of voicing or stereo side.
	 */
	@Test(timeout = 60000)
	public void getChannelSectionIndexesByPatternChannel() {
		SceneSection section = SceneSection.createSection(0, 2, 4,
				new Supplier<>() {
					private int next;
					@Override
					public ChannelSection get() { return new RecordingChannelSection(next++); }
				});

		ChannelInfo wetRight = new ChannelInfo(2, ChannelInfo.Voicing.WET,
				ChannelInfo.StereoChannel.RIGHT);
		Assert.assertEquals("pattern channel 2 selects the third supplied section regardless of voicing/side",
				2, ((RecordingChannelSection) section.getChannelSection(wetRight)).getId());
	}

	/**
	 * {@link SceneSection#destroy()} must destroy every channel section it holds; a second
	 * {@code destroy()} must be safe (the channel list is released and not touched again).
	 */
	@Test(timeout = 60000)
	public void destroyReleasesEveryChannelSection() {
		List<RecordingChannelSection> created = new ArrayList<>();
		SceneSection section = SceneSection.createSection(0, 1, 2, () -> {
			RecordingChannelSection cs = new RecordingChannelSection(created.size());
			created.add(cs);
			return cs;
		});

		Assert.assertEquals(2, created.size());
		created.forEach(cs -> Assert.assertFalse("not destroyed before destroy()", cs.isDestroyed()));

		section.destroy();
		created.forEach(cs -> Assert.assertTrue("every channel section must be destroyed", cs.isDestroyed()));

		section.destroy();
		try {
			section.getChannelSection(new ChannelInfo(0));
			Assert.fail("channel list is released on destroy, so lookups no longer resolve");
		} catch (NullPointerException expected) {
			// expected
		}
	}
}
