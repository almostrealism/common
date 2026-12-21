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

package org.almostrealism.audio.test;

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.expression.Expression;
import io.almostrealism.relation.Producer;
import io.almostrealism.kernel.DefaultKernelStructureContext;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.CellList;
import org.almostrealism.audio.WaveOutput;
import org.almostrealism.audio.computations.DefaultEnvelopeComputation;
import org.almostrealism.audio.sources.SineWaveCell;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.computations.Loop;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.junit.Assert;
import org.junit.Test;
import org.almostrealism.util.TestSuiteBase;

/**
 * Verifies that an audio cell driven by a compiled {@link Loop} over its
 * {@link CellList} tick (the root push followed by the temporal tick) renders the
 * same signal as the same cell driven one frame at a time from Java.
 */
public class CompiledCellLoopTest extends TestSuiteBase implements CellFeatures {
	/** Number of frames rendered by each variant. */
	private static final int FRAMES = 2048;

	/** Tolerance for frame-by-frame comparison of the two renders. */
	private static final double TOLERANCE = 1e-5;

	/**
	 * Creates a sine cell whose note is audible for the whole render.
	 *
	 * @return the configured cell
	 */
	private SineWaveCell sine() {
		SineWaveCell cell = new SineWaveCell();
		cell.setFreq(440.0);
		cell.setNoteLength(1000);
		cell.setAmplitude(1.0);
		cell.setEnvelope(DefaultEnvelopeComputation::new);
		return cell;
	}

	/**
	 * Renders {@link #FRAMES} frames of a {@link #sine()} cell into a {@link WaveOutput},
	 * either through the compiled loop that {@link #iter(org.almostrealism.time.Temporal, int, boolean)}
	 * builds or through a Java loop of the per-frame tick.
	 *
	 * @param compiled whether to drive the cell with the compiled loop
	 * @return the rendered frames
	 */
	private double[] render(boolean compiled) {
		WaveOutput out = new WaveOutput(FRAMES);
		SineWaveCell cell = sine();
		cell.setReceptor(out.getWriter(0));
		CellList cells = cells(cell);

		try {
			if (compiled) {
				iter(cells, FRAMES, false).get().run();
			} else {
				cells.setup().get().run();
				Runnable tick = cells.tick().get();
				for (int i = 0; i < FRAMES; i++) {
					tick.run();
				}
			}

			Assert.assertEquals("every frame must be written", FRAMES,
					(int) out.getCursor(0).toDouble(0));
			PackedCollection data = (PackedCollection) out.getChannelData(0).evaluate();
			return data.toArray(0, FRAMES);
		} finally {
			out.destroy();
		}
	}

	/**
	 * The compiled loop over a sine cell's tick must produce an audible signal that
	 * matches the frame-by-frame Java render.
	 */
	@Test(timeout = 120000)
	public void compiledLoopMatchesJavaLoop() {
		double[] expected = render(false);
		double[] actual = render(true);

		double expectedPeak = 0.0;
		double actualPeak = 0.0;
		for (int i = 0; i < FRAMES; i++) {
			expectedPeak = Math.max(expectedPeak, Math.abs(expected[i]));
			actualPeak = Math.max(actualPeak, Math.abs(actual[i]));
		}

		Assert.assertTrue("the Java render must be audible (peak " + expectedPeak + ")",
				expectedPeak > 0.1);
		Assert.assertTrue("the compiled render must be audible (peak " + actualPeak + ")",
				actualPeak > 0.1);

		for (int i = 0; i < FRAMES; i++) {
			Assert.assertEquals("frame " + i, expected[i], actual[i], TOLERANCE);
		}
	}

	/**
	 * Prepares the given reshape for a fresh single-work-item kernel, as compiling a kernel
	 * that reads it does.
	 *
	 * @param reshape the reshape to prepare
	 */
	private static void prepare(ReshapeProducer reshape) {
		prepare(reshape, 1);
	}

	/**
	 * Prepares the given reshape for a fresh kernel of the given number of work items.
	 *
	 * @param reshape the reshape to prepare
	 * @param workItems the number of work items of the kernel
	 */
	private static void prepare(ReshapeProducer reshape, long workItems) {
		MemoryDataArgumentMap arguments = MemoryDataArgumentMap.create(
				Hardware.getLocalHardware().getComputeContext(), null);
		reshape.prepareScope(arguments, new DefaultKernelStructureContext(workItems));
	}

	/**
	 * A reshape of a computation that has no inline expression, prepared for a kernel of
	 * several work items, remains an argument read from memory: each work item would
	 * otherwise compute a different part of the computation than the one it reads.
	 */
	@Test(timeout = 60000)
	public void reshapeOfComputationInParallelKernelRemainsArgument() {
		DefaultEnvelopeComputation envelope = new DefaultEnvelopeComputation(cp(pack(0.5)));
		ReshapeProducer reshape = new ReshapeProducer(new TraversalPolicy(1).traverse(1), envelope);

		prepare(reshape, 4);

		Assert.assertFalse("a reshape prepared for a parallel kernel must not be traversable",
				reshape.isTraversable());
		Assert.assertNull("a reshape prepared for a parallel kernel has no inline value",
				reshape.getValueAt(e(0)));
	}

	/**
	 * A reshape whose producer the optimizer has isolated keeps that isolation: an isolated
	 * process is not a {@link io.almostrealism.code.Computation}, so even when prepared for a
	 * single-work-item kernel the reshape does not read the wrapped computation's output
	 * variable, and the isolated producer remains an argument evaluated in a kernel of its own.
	 */
	@Test(timeout = 60000)
	public void reshapeOfIsolatedComputationRemainsArgument() {
		DefaultEnvelopeComputation envelope = new DefaultEnvelopeComputation(cp(pack(0.5)));
		Process<?, ?> isolated = envelope.isolate();
		Assert.assertNotSame("the envelope must be isolable", envelope, isolated);

		ReshapeProducer reshape = new ReshapeProducer(new TraversalPolicy(1).traverse(1),
				(Producer<PackedCollection>) isolated);

		prepare(reshape);

		Assert.assertFalse("a reshape of an isolated computation must not be traversable",
				reshape.isTraversable());
		Assert.assertNull("a reshape of an isolated computation has no inline value",
				reshape.getValueAt(e(0)));
	}

	/**
	 * A reshape of a computation that has no inline expression, such as the envelope, is
	 * read from memory until it is prepared for a kernel. Once prepared it is traversable and
	 * reads the computation's output variable at the same flat index, so that the computation
	 * is computed in the kernel that reads it. Resetting its arguments returns it to the
	 * unprepared state.
	 */
	@Test(timeout = 60000)
	public void reshapeOfComputationReadsOutputVariableOnlyWhilePrepared() {
		DefaultEnvelopeComputation envelope = new DefaultEnvelopeComputation(cp(pack(0.5)));
		ReshapeProducer reshape = new ReshapeProducer(new TraversalPolicy(1).traverse(1), envelope);

		Assert.assertFalse("an unprepared reshape of a computation must not be traversable",
				reshape.isTraversable());
		Assert.assertNull("an unprepared reshape of a computation has no inline value",
				reshape.getValueAt(e(0)));

		prepare(reshape);

		Assert.assertTrue("a prepared reshape of a computation must be traversable",
				reshape.isTraversable());
		Expression<Double> expected =
				((TraversableExpression<Double>) envelope.getOutputVariable()).getValueAt(e(0));
		Assert.assertEquals("the reshape must read the computation's output variable",
				expected, reshape.getValueAt(e(0)));

		reshape.resetArguments();

		Assert.assertFalse("a reset reshape of a computation must not be traversable",
				reshape.isTraversable());
		Assert.assertNull("a reset reshape of a computation has no inline value",
				reshape.getValueAt(e(0)));
	}

	/**
	 * A reshape of a traversable computation keeps reading the computation's own expression
	 * after preparation; it does not substitute the computation's output variable.
	 */
	@Test(timeout = 60000)
	public void reshapeOfTraversableComputationKeepsInlineValue() {
		PackedCollection input = pack(1.0, 2.0, 3.0);
		ReshapeProducer reshape = new ReshapeProducer(new TraversalPolicy(3).traverse(1),
				cp(input).add(1.0));
		Assert.assertTrue(reshape.isTraversable());

		prepare(reshape);

		Assert.assertTrue(reshape.isTraversable());
		Expression<Double> value = reshape.getValueAt(e(1));
		Assert.assertNotNull(value);
		Assert.assertFalse("a traversable computation must not be read through its output variable",
				value.isVariableReference());
	}
}
