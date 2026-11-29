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

import org.almostrealism.graph.SummationCell;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Iterator;
import java.util.Map;

/**
 * Verifies the channel wiring and output-group bookkeeping of {@link Mixer}: channel count,
 * group registration and validation, and the group accessors a multi-device delivery relies on.
 */
public class MixerTest extends TestSuiteBase {

	/** The no-arg constructor builds the documented 24-channel mixer with a single default sum. */
	@Test(timeout = 20000)
	public void defaultMixerHas24ChannelsAndNoGroups() {
		Mixer mixer = new Mixer();
		Assert.assertEquals(24, mixer.getChannelCount());
		Assert.assertFalse("a fresh mixer has no output groups", mixer.hasOutputGroups());
		Assert.assertTrue("a fresh mixer's output groups are empty", mixer.getOutputGroups().isEmpty());
		Assert.assertNotNull("the default sum output cell exists", mixer.getOutput());
	}

	/** Each channel index maps to a distinct summation cell, and the output is the single sum. */
	@Test(timeout = 20000)
	public void channelAccessorsReturnDistinctCells() {
		Mixer mixer = new Mixer(4);
		Assert.assertEquals(4, mixer.getChannelCount());

		SummationCell zero = (SummationCell) mixer.getChannel(0);
		SummationCell one = (SummationCell) mixer.getChannel(1);
		Assert.assertNotNull(zero);
		Assert.assertNotSame("distinct channels are distinct cells", zero, one);
		Assert.assertSame("getChannel is stable across calls", zero, mixer.getChannel(0));
		Assert.assertEquals("the un-grouped output is the single summed cell list head",
				1, mixer.getCells().size());
	}

	/** Registering two output groups records them, in insertion order, and reports their presence. */
	@Test(timeout = 20000)
	public void addOutputGroupRecordsGroupsInInsertionOrder() {
		Mixer mixer = new Mixer(4);
		Mixer.OutputGroup left = mixer.addOutputGroup("left", 0, 1);
		Mixer.OutputGroup right = mixer.addOutputGroup("right", 2, 3);

		Assert.assertTrue(mixer.hasOutputGroups());
		Assert.assertSame("the group is retrievable by name", left, mixer.getOutputGroup("left"));
		Assert.assertArrayEquals(new int[] { 2, 3 }, right.channelIndices());

		Iterator<Map.Entry<String, Mixer.OutputGroup>> it = mixer.getOutputGroups().entrySet().iterator();
		Assert.assertEquals("insertion order is preserved", "left", it.next().getKey());
		Assert.assertEquals("insertion order is preserved", "right", it.next().getKey());
	}

	/** A duplicate group name is rejected rather than silently overwriting the first group. */
	@Test(timeout = 20000)
	public void addOutputGroupRejectsDuplicateName() {
		Mixer mixer = new Mixer(4);
		mixer.addOutputGroup("main", 0, 1);
		try {
			mixer.addOutputGroup("main", 2, 3);
			Assert.fail("a duplicate group name must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("already exists"));
		}
	}

	/** The returned output-group map is an unmodifiable view, so callers cannot corrupt the wiring. */
	@Test(timeout = 20000)
	public void getOutputGroupsIsUnmodifiable() {
		Mixer mixer = new Mixer(2);
		mixer.addOutputGroup("only", 0, 1);
		try {
			mixer.getOutputGroups().clear();
			Assert.fail("the output-group view must be unmodifiable");
		} catch (UnsupportedOperationException expected) {
			// the view is read-only
		}
	}

	/** Applying groups rewires the cell list to one head cell per group, over the channel requirements. */
	@Test(timeout = 20000)
	public void applyOutputGroupsRebuildsCellListPerGroup() {
		Mixer mixer = new Mixer(4);
		mixer.addOutputGroup("a", 0, 1);
		mixer.addOutputGroup("b", 2, 3);
		mixer.applyOutputGroups();

		Assert.assertEquals("the rebuilt cell list has one head cell per group",
				2, mixer.getCells().size());

		Mixer.OutputGroup groupA = mixer.getOutputGroup("a");
		Mixer.OutputGroup groupB = mixer.getOutputGroup("b");
		Assert.assertSame("getGroupCells head is the group's summation cell",
				groupA.groupOutput(), mixer.getGroupCells("a").get(0));

		Assert.assertSame("channel 0 is wired to group a's summation cell",
				groupA.groupOutput(), mixer.getChannel(0).getReceptor());
		Assert.assertSame("channel 1 is wired to group a's summation cell",
				groupA.groupOutput(), mixer.getChannel(1).getReceptor());
		Assert.assertSame("channel 2 is wired to group b's summation cell",
				groupB.groupOutput(), mixer.getChannel(2).getReceptor());
		Assert.assertSame("channel 3 is wired to group b's summation cell",
				groupB.groupOutput(), mixer.getChannel(3).getReceptor());
	}

	/** Applying groups with no groups configured is a no-op that leaves the default sum in place. */
	@Test(timeout = 20000)
	public void applyOutputGroupsWithNoGroupsKeepsDefaultSum() {
		Mixer mixer = new Mixer(3);
		mixer.applyOutputGroups();
		Assert.assertEquals("the default single-sum output is retained", 1, mixer.getCells().size());
	}

	/** An out-of-range channel index is rejected when the groups are applied. */
	@Test(timeout = 20000)
	public void applyOutputGroupsRejectsOutOfRangeChannel() {
		Mixer mixer = new Mixer(2);
		mixer.addOutputGroup("bad", 0, 5);
		try {
			mixer.applyOutputGroups();
			Assert.fail("an out-of-range channel index must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("out of range"));
		}
	}

	/** A channel assigned to more than one group is rejected when the groups are applied. */
	@Test(timeout = 20000)
	public void applyOutputGroupsRejectsChannelInMultipleGroups() {
		Mixer mixer = new Mixer(4);
		mixer.addOutputGroup("a", 0, 1);
		mixer.addOutputGroup("b", 1, 2);
		try {
			mixer.applyOutputGroups();
			Assert.fail("a channel in two groups must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("more than one output group"));
		}
	}

	/** Requesting cells for an unknown group is rejected rather than returning an empty pipeline. */
	@Test(timeout = 20000)
	public void getGroupCellsRejectsUnknownGroup() {
		Mixer mixer = new Mixer(2);
		try {
			mixer.getGroupCells("missing");
			Assert.fail("an unknown group must be rejected");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("No output group"));
		}
		Assert.assertNull("an unknown group resolves to null", mixer.getOutputGroup("missing"));
	}
}
