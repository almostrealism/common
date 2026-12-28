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

package org.almostrealism.audio;

import io.almostrealism.relation.Producer;
import org.almostrealism.audio.data.PolymorphicAudioData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.temporal.CollectionTemporalCellAdapter;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Verifies the routing contract of {@link AudioCellChoiceAdapter} through its two
 * concrete forms: {@link PolymorphicAudioCell}, which runs only the choice the
 * decision selects, and {@link DynamicAudioCell}, which runs every choice and
 * forwards only the selected output.
 *
 * <p>Each choice is a {@link ConstantCell} that writes a fixed value into its cached
 * state when pushed, so which choices ran, and which value reached the adapter's
 * receptor, can be read back directly. A decision {@code d} over {@code n} choices
 * selects the first choice {@code i} with {@code d <= (i + 1) / n}.</p>
 */
public class AudioCellChoiceAdapterTest extends TestSuiteBase implements CellFeatures {

	/**
	 * A choice cell that writes a constant into its cached state on every push and
	 * counts how often it is reset.
	 */
	private static class ConstantCell extends CollectionTemporalCellAdapter {
		/** The value written on every push. */
		private final double value;

		/** The number of times {@link #reset()} has been called. */
		private int resets;

		/**
		 * Creates a cell that writes the given value on every push.
		 *
		 * @param value the value to write
		 */
		ConstantCell(double value) {
			this.value = value;
		}

		@Override
		public Supplier<Runnable> push(Producer<PackedCollection> protein) {
			return assign(p(getCachedValue()), c(value));
		}

		@Override
		public void reset() {
			super.reset();
			resets++;
		}

		/** Returns the value currently held in this cell's cached state. */
		double cached() {
			return getCachedValue().toDouble(0);
		}
	}

	/**
	 * Runs one push, one tick and a second push, so that the value each choice
	 * produced in the first frame has reached the adapter's storage and been
	 * forwarded to its receptor.
	 *
	 * @param cell the adapter to drive
	 * @param out  the collection the adapter's receptor writes into
	 * @return the value the receptor received on the second push
	 */
	private double routeOneFrame(AudioCellChoiceAdapter cell, PackedCollection out) {
		cell.setReceptor(a(p(out)));
		cell.setup().get().run();
		Runnable push = cell.push(c(0.0)).get();
		Runnable tick = cell.tick().get();

		push.run();
		tick.run();
		push.run();
		return out.toDouble(0);
	}

	/**
	 * In sequential mode only the selected choice is pushed: the unselected cell's
	 * state is never written, and the selected value reaches the receptor once the
	 * cell has ticked it into the shared storage.
	 */
	@Test(timeout = 60000)
	public void polymorphicCellRunsOnlyTheSelectedChoice() {
		ConstantCell first = new ConstantCell(10.0);
		ConstantCell second = new ConstantCell(20.0);
		List<CollectionTemporalCellAdapter> choices = List.of(first, second);
		PolymorphicAudioCell cell = new PolymorphicAudioCell(c(0.75), choices);
		PackedCollection out = new PackedCollection(1);

		cell.setReceptor(a(p(out)));
		cell.setup().get().run();
		Runnable push = cell.push(c(0.0)).get();
		Runnable tick = cell.tick().get();

		push.run();
		Assert.assertEquals("unselected choice must not be pushed", 0.0, first.cached(), 0.0);
		Assert.assertEquals("selected choice is pushed", 20.0, second.cached(), 0.0);
		Assert.assertEquals("storage is written only on tick", 0.0, out.toDouble(0), 0.0);

		tick.run();
		Assert.assertEquals("tick hands the cached value on and clears it", 0.0, second.cached(), 0.0);

		push.run();
		Assert.assertEquals("selected value reaches the receptor", 20.0, out.toDouble(0), 0.0);
		Assert.assertEquals("unselected choice is still untouched", 0.0, first.cached(), 0.0);
	}

	/** A decision in the lower half of the range selects the first of two choices. */
	@Test(timeout = 60000)
	public void polymorphicCellLowDecisionSelectsFirstChoice() {
		ConstantCell first = new ConstantCell(10.0);
		ConstantCell second = new ConstantCell(20.0);
		PolymorphicAudioCell cell = new PolymorphicAudioCell(c(0.25), List.of(first, second));

		Assert.assertEquals(10.0, routeOneFrame(cell, new PackedCollection(1)), 0.0);
	}

	/**
	 * Every choice function of a {@link PolymorphicAudioCell} receives the same
	 * shared data instance, and the cells it builds are the ones the decision
	 * selects between.
	 */
	@Test(timeout = 60000)
	public void polymorphicCellSharesOneDataInstance() {
		PolymorphicAudioData shared = new PolymorphicAudioData();
		List<PolymorphicAudioData> received = new ArrayList<>();
		Function<PolymorphicAudioData, ConstantCell> low = d -> {
			received.add(d);
			return new ConstantCell(3.0);
		};
		Function<PolymorphicAudioData, ConstantCell> high = d -> {
			received.add(d);
			return new ConstantCell(7.0);
		};

		PolymorphicAudioCell cell = new PolymorphicAudioCell(shared, c(1.0), low, high);

		Assert.assertEquals(2, received.size());
		Assert.assertSame(shared, received.get(0));
		Assert.assertSame(shared, received.get(1));
		Assert.assertEquals("a decision of 1.0 selects the last choice",
				7.0, routeOneFrame(cell, new PackedCollection(1)), 0.0);
	}

	/**
	 * In parallel mode every choice is pushed each frame, and the decision only
	 * selects which stored output is forwarded.
	 */
	@Test(timeout = 60000)
	public void dynamicCellRunsEveryChoiceAndForwardsTheSelectedOne() {
		ConstantCell first = new ConstantCell(10.0);
		ConstantCell second = new ConstantCell(20.0);
		List<Function<PolymorphicAudioData, ? extends CollectionTemporalCellAdapter>> choices =
				List.of(d -> first, d -> second);
		DynamicAudioCell cell = new DynamicAudioCell(c(0.25), choices);
		PackedCollection out = new PackedCollection(1);

		cell.setReceptor(a(p(out)));
		cell.setup().get().run();
		Runnable push = cell.push(c(0.0)).get();
		Runnable tick = cell.tick().get();

		push.run();
		Assert.assertEquals("first choice is pushed", 10.0, first.cached(), 0.0);
		Assert.assertEquals("second choice is pushed too", 20.0, second.cached(), 0.0);

		tick.run();
		Assert.assertEquals(0.0, first.cached(), 0.0);
		Assert.assertEquals(0.0, second.cached(), 0.0);

		push.run();
		Assert.assertEquals("only the selected output is forwarded", 10.0, out.toDouble(0), 0.0);
	}

	/** A decision in the upper half forwards the second of two parallel choices. */
	@Test(timeout = 60000)
	public void dynamicCellHighDecisionForwardsSecondChoice() {
		List<Function<PolymorphicAudioData, ? extends CollectionTemporalCellAdapter>> choices =
				List.of(d -> new ConstantCell(10.0), d -> new ConstantCell(20.0));
		DynamicAudioCell cell = new DynamicAudioCell(c(0.75), choices);

		Assert.assertEquals(20.0, routeOneFrame(cell, new PackedCollection(1)), 0.0);
	}

	/**
	 * A {@link DynamicAudioCell} gives each choice its own slice of the data bank,
	 * laid out one after another, rather than a shared instance.
	 */
	@Test(timeout = 60000)
	public void dynamicCellGivesEachChoiceItsOwnBankSlice() {
		PackedCollection bank = PolymorphicAudioData.bank(3);
		List<PolymorphicAudioData> received = new ArrayList<>();
		Function<PolymorphicAudioData, ConstantCell> choice = d -> {
			received.add(d);
			return new ConstantCell(1.0);
		};

		new DynamicAudioCell(bank, c(0.0), List.of(choice, choice, choice));

		Assert.assertEquals(3, received.size());
		for (int i = 0; i < 3; i++) {
			Assert.assertSame(bank, received.get(i).getDelegate());
			Assert.assertEquals(i * PolymorphicAudioData.SIZE * 2, received.get(i).getOffset());
		}
	}

	/**
	 * A cell listed for several choices is treated as one cell: it is set up,
	 * pushed and reset once, and its output is routed to every slot it occupies.
	 */
	@Test(timeout = 60000)
	public void repeatedChoiceIsDeduplicatedAndFillsEverySlot() {
		ConstantCell repeated = new ConstantCell(10.0);
		ConstantCell other = new ConstantCell(20.0);
		AudioCellChoiceAdapter cell = new AudioCellChoiceAdapter(c(0.5),
				List.of(other, repeated, repeated), true) { };

		Assert.assertEquals(2, cell.getCellSet().size());
		Assert.assertTrue(cell.getCellSet().contains(repeated));
		Assert.assertTrue(cell.getCellSet().contains(other));

		Assert.assertEquals("decision 0.5 of three selects the middle slot",
				10.0, routeOneFrame(cell, new PackedCollection(1)), 0.0);

		cell.reset();
		Assert.assertEquals("a repeated cell is reset once", 1, repeated.resets);
		Assert.assertEquals(1, other.resets);
	}

	/** The last slot occupied by a repeated cell also receives its output. */
	@Test(timeout = 60000)
	public void repeatedChoiceFillsItsLastSlot() {
		ConstantCell repeated = new ConstantCell(10.0);
		ConstantCell other = new ConstantCell(20.0);
		AudioCellChoiceAdapter cell = new AudioCellChoiceAdapter(c(1.0),
				List.of(other, repeated, repeated), true) { };

		Assert.assertEquals(10.0, routeOneFrame(cell, new PackedCollection(1)), 0.0);
	}

	/**
	 * {@link AudioCellChoiceAdapter#setDecision} replaces the decision used by
	 * operations built afterwards.
	 */
	@Test(timeout = 60000)
	public void setDecisionChangesTheSelectedChoice() {
		ConstantCell first = new ConstantCell(10.0);
		ConstantCell second = new ConstantCell(20.0);
		PolymorphicAudioCell cell = new PolymorphicAudioCell(c(0.25), List.of(first, second));

		cell.setDecision(c(0.75));

		Assert.assertEquals(20.0, routeOneFrame(cell, new PackedCollection(1)), 0.0);
		Assert.assertEquals("the formerly selected choice is never pushed", 0.0, first.cached(), 0.0);
	}
}
