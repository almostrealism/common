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

package org.almostrealism.graph.test;

import io.almostrealism.lifecycle.Owned;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.AdjustableDelayCell;
import org.almostrealism.graph.LeakyIntegrateAndFirePopulation;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.layers.LoRALinear;
import org.almostrealism.layers.LoRAVariantLinear;
import org.almostrealism.layers.LowRankAdapter;
import org.almostrealism.layers.SequenceTopKRoutingBlock;
import org.almostrealism.layers.TopKRoutingBlock;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.List;

/**
 * Destroys graph state holders whose own memory is declared {@link Owned} and checks that the
 * memory they created is released, that a second destroy is harmless, and that whatever the
 * caller supplied (weights, routers, masks) is left intact and readable.
 */
public class OwnedStateReleaseTest extends TestSuiteBase implements AllocationTestFeatures {

	/** The ring buffer and cursors of a delay cell are released with the cell. */
	@Test(timeout = 60000)
	public void delayCellReleasesBufferAndCursors() {
		AdjustableDelayCell cell = new AdjustableDelayCell(100, c(0.1), c(1.0), 64);
		MemoryData buffer = cell.getBuffer();
		PackedCollection cursors = cell.getCursors();
		assertFalse(buffer.isDestroyed());
		assertFalse(cursors.isDestroyed());

		cell.destroy();
		cell.destroy();

		assertTrue(buffer.isDestroyed());
		assertTrue(cursors.isDestroyed());
	}

	/**
	 * The state of a leaky integrate-and-fire population is released with it, and the input-set
	 * mask of its Poisson drive, which the caller supplied, still reads its values.
	 */
	@Test(timeout = 60000)
	public void integrateAndFireReleasesStateAndKeepsMask() {
		PackedCollection mask = pack(1.0, 0.0, 1.0);
		LeakyIntegrateAndFirePopulation population = new LeakyIntegrateAndFirePopulation(
				3, 0.1, 10.0, 5.0, -65.0, -70.0, -50.0, 1.0, 2, 1);
		population.setPoissonDrive(10.0, mask, 7);

		List<PackedCollection> state = List.of(population.getMembrane(), population.getConductance(),
				population.getRefractory(), population.getSpikes(), population.getRing(),
				population.getWriteIndex());
		state.forEach(s -> assertFalse(s.isDestroyed()));

		population.destroy();
		population.destroy();

		state.forEach(s -> assertTrue(s.isDestroyed()));
		assertFalse(mask.isDestroyed());
		assertEquals(1.0, mask.toDouble(2), 0.0);
		mask.destroy();
	}

	/**
	 * A time cell has no accessor for its counter or its reset slots, so their release is
	 * measured: destroying the cell releases at least every byte that creating it allocated. The
	 * release is compared against what the cell allocated rather than against the reading taken
	 * before it existed, because the reading covers the whole process and an unrelated release
	 * landing meanwhile would otherwise fail a cell that released everything.
	 */
	@Test(timeout = 60000)
	public void timeCellReleasesCounterAndResets() {
		long before = allocatedMemory();
		TimeCell cell = new TimeCell(1024);
		long during = allocatedMemory();
		long allocated = during - before;

		cell.destroy();
		cell.destroy();

		long after = settledAllocatedMemory(during - allocated, 2000);
		log("allocated before=" + before + " during=" + during + " after=" + after);
		assertTrue("The time cell allocated no memory to measure", allocated > 0);
		assertTrue("Destroying released " + (during - after) + " of " + allocated + " bytes",
				during - after >= allocated);
	}

	/**
	 * Destroying a LoRA layer releases the adapter matrices it created, and the frozen base
	 * weights and bias the caller supplied still read their values.
	 */
	@Test(timeout = 60000)
	public void loraReleasesAdapterAndKeepsBase() {
		PackedCollection baseWeights = pack(0.1, 0.2, 0.3, 0.4, 0.5, 0.6).reshape(shape(2, 3));
		PackedCollection baseBias = pack(0.7, 0.8);
		LoRALinear lora = new LoRALinear(shape(3), baseWeights, baseBias, 2, 4.0);
		PackedCollection loraA = lora.getLoraA();
		PackedCollection loraB = lora.getLoraB();
		double lastWeight = baseWeights.toDouble(5);
		double lastBias = baseBias.toDouble(1);

		lora.destroy();
		lora.destroy();

		assertTrue(loraA.isDestroyed());
		assertTrue(loraB.isDestroyed());
		assertFalse(baseWeights.isDestroyed());
		assertFalse(baseBias.isDestroyed());
		assertEquals(lastWeight, baseWeights.toDouble(5), 0.0);
		assertEquals(lastBias, baseBias.toDouble(1), 0.0);
		baseWeights.destroy();
		baseBias.destroy();
	}

	/**
	 * Destroying a LoRA-variant layer releases, through its owned delegate, the factors it trains
	 * (the projections and row magnitude of DoRA, the core and magnitudes of BoRA-XS) and the
	 * LoRA-XS bases it created, while the base weight and bias the caller supplied still read
	 * their values. A second destroy is harmless.
	 */
	@Test(timeout = 60000)
	public void loraVariantReleasesFactorsAndOwnedBases() {
		PackedCollection baseWeights = pack(0.1, 0.2, 0.3, 0.4, 0.5, 0.6).reshape(shape(2, 3));
		PackedCollection baseBias = pack(0.7, 0.8);
		double lastWeight = baseWeights.toDouble(5);
		double lastBias = baseBias.toDouble(1);

		LoRAVariantLinear dora = new LoRAVariantLinear(shape(3), baseWeights, baseBias,
				LowRankAdapter.Type.DORA_ROWS, 2, 4.0, null, null);
		LowRankAdapter doraAdapter = dora.getAdapter();
		dora.destroy();
		dora.destroy();
		assertTrue(doraAdapter.getDown().isDestroyed());
		assertTrue(doraAdapter.getUp().isDestroyed());
		assertTrue(doraAdapter.getRowMagnitude().isDestroyed());

		LoRAVariantLinear bora = new LoRAVariantLinear(shape(3), baseWeights, baseBias,
				LowRankAdapter.Type.BORA_XS, 2, 4.0, null, null);
		LowRankAdapter boraAdapter = bora.getAdapter();
		bora.destroy();
		bora.destroy();
		assertTrue(boraAdapter.getCore().isDestroyed());
		assertTrue(boraAdapter.getRowMagnitude().isDestroyed());
		assertTrue(boraAdapter.getColumnMagnitude().isDestroyed());
		assertTrue(boraAdapter.getDown().isDestroyed());
		assertTrue(boraAdapter.getUp().isDestroyed());

		assertFalse(baseWeights.isDestroyed());
		assertFalse(baseBias.isDestroyed());
		assertEquals(lastWeight, baseWeights.toDouble(5), 0.0);
		assertEquals(lastBias, baseBias.toDouble(1), 0.0);
		baseWeights.destroy();
		baseBias.destroy();
	}

	/**
	 * LoRA-XS bases the caller supplies are borrowed: destroying the layer releases its core but
	 * leaves both bases intact and readable.
	 */
	@Test(timeout = 60000)
	public void loraVariantKeepsSuppliedBases() {
		PackedCollection baseWeights = pack(0.1, 0.2, 0.3, 0.4, 0.5, 0.6).reshape(shape(2, 3));
		PackedCollection down = pack(0.9, 0.8, 0.7, 0.6, 0.5, 0.4).reshape(shape(2, 3));
		PackedCollection up = pack(0.3, 0.2, 0.1, 0.05).reshape(shape(2, 2));

		LoRAVariantLinear xs = new LoRAVariantLinear(shape(3), baseWeights, null,
				LowRankAdapter.Type.LORA_XS, 2, 4.0, down, up);
		PackedCollection core = xs.getAdapter().getCore();
		double lastDown = down.toDouble(5);
		double lastUp = up.toDouble(3);
		xs.destroy();

		assertTrue(core.isDestroyed());
		assertFalse(down.isDestroyed());
		assertFalse(up.isDestroyed());
		assertFalse(baseWeights.isDestroyed());
		assertEquals(lastDown, down.toDouble(5), 0.0);
		assertEquals(lastUp, up.toDouble(3), 0.0);
		down.destroy();
		up.destroy();
		baseWeights.destroy();
	}

	/**
	 * The routing decisions of both top-k routing stages are released with the stage, and the
	 * router weights, which belong to the caller, still read their values.
	 */
	@Test(timeout = 60000)
	public void routingStagesReleaseDecisionAndKeepRouter() {
		PackedCollection router = pack(0.1, 0.2, 0.3, 0.4, 0.5, 0.6, 0.7, 0.8).reshape(shape(4, 2));
		double lastWeight = router.toDouble(7);

		TopKRoutingBlock single = new TopKRoutingBlock(shape(2), router, 2, true);
		PackedCollection chosen = single.getChosen();
		PackedCollection gates = single.getGates();
		single.destroy();
		single.destroy();
		assertTrue(chosen.isDestroyed());
		assertTrue(gates.isDestroyed());

		SequenceTopKRoutingBlock sequence = new SequenceTopKRoutingBlock(shape(3, 2), router, 2, true);
		PackedCollection sequenceGates = sequence.getGates();
		sequence.destroy();
		sequence.destroy();
		assertTrue(sequenceGates.isDestroyed());

		assertFalse(router.isDestroyed());
		assertEquals(lastWeight, router.toDouble(7), 0.0);
		router.destroy();
	}
}
