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

package org.almostrealism.layers.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Tests that {@link DefaultBlock#setup()} drives the right setup operation. The only path
 * {@link Model#setup()} drives is each block's {@link org.almostrealism.model.Block#setup()}; the
 * forward entry cell's own {@code setup()} is never collected by the model or the compiler. So a
 * templated block (one built through the cell-free constructor) that overrides
 * {@link DefaultBlock#forwardSetup()} must have that hook reached through the block-level
 * {@code setup()}, otherwise its initialization is silently skipped. The same path runs the
 * operations a {@link SequentialBlock} was given for its own setup.
 */
public class DefaultBlockSetupTest extends TestSuiteBase implements ModelTestFeatures {
	/** The input and output size of the blocks under test. */
	private static final int SIZE = 4;

	/** The block-level setup of a templated block runs its overridden {@link DefaultBlock#forwardSetup()}. */
	@Test(timeout = 60000)
	public void templatedSetupRunsForwardSetupHook() {
		AtomicInteger setups = new AtomicInteger();
		DefaultBlock block = new TemplatedBlock(setups);

		Assert.assertEquals(0, setups.get());
		block.setup().get().run();
		Assert.assertEquals(1, setups.get());
	}

	/** A model drives the templated block's forward setup through its block-level setup path. */
	@Test(timeout = 60000)
	public void modelSetupDrivesTemplatedForwardSetup() {
		AtomicInteger setups = new AtomicInteger();
		Model model = new Model(shape(SIZE));
		model.add(new TemplatedBlock(setups));

		model.setup().get().run();
		Assert.assertEquals(1, setups.get());
	}

	/** A cell-wrapping block still returns the setup supplied at construction, not the forward hook. */
	@Test(timeout = 60000)
	public void cellWrappingSetupRunsConstructorSetup() {
		AtomicInteger setups = new AtomicInteger();
		DefaultBlock block = new DefaultBlock(shape(SIZE), shape(SIZE), null, null,
				() -> setups::incrementAndGet);

		block.setup().get().run();
		Assert.assertEquals(1, setups.get());
	}

	/**
	 * An operation given to {@link SequentialBlock#addSetup} runs when the model is set up, not when
	 * it is added, and before the setup of the block's children even if it was added after them.
	 */
	@Test(timeout = 60000)
	public void sequentialSetupRunsAddedOperationsBeforeChildren() {
		List<String> order = new ArrayList<>();
		SequentialBlock block = new SequentialBlock(shape(SIZE));
		block.add(new DefaultBlock(shape(SIZE), shape(SIZE), null, null,
				() -> () -> order.add("child")));
		block.addSetup(() -> () -> order.add("added"));

		Model model = new Model(shape(SIZE));
		model.add(block);
		Assert.assertEquals(List.of(), order);

		model.setup().get().run();
		Assert.assertEquals(List.of("added", "child"), order);
	}

	/**
	 * A templated {@link DefaultBlock} whose forward setup increments a counter. Its forward pass is
	 * the default pass-through, so it can be added to a {@link Model} unchanged.
	 */
	private static class TemplatedBlock extends DefaultBlock {
		/** Counter incremented each time this block's forward setup runs. */
		private final AtomicInteger setups;

		/**
		 * Creates a templated block mapping {@link #SIZE} inputs to {@link #SIZE} outputs.
		 *
		 * @param setups counter incremented each time this block's forward setup runs
		 */
		TemplatedBlock(AtomicInteger setups) {
			super(new TraversalPolicy(SIZE), new TraversalPolicy(SIZE));
			this.setups = setups;
		}

		/** {@inheritDoc} */
		@Override
		protected Supplier<Runnable> forwardSetup() {
			OperationList setup = new OperationList();
			setup.add(() -> setups::incrementAndGet);
			return setup;
		}
	}
}
