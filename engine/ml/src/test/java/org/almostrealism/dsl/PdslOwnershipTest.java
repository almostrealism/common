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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.model.Block;
import org.almostrealism.model.Model;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/**
 * Destroying a block or model built by a PDSL program leaves alive everything the caller supplied
 * to the program: weight arguments, which the built-in layers borrow, and block arguments, which
 * the result borrows as stages unless they are given to it as owned. A build that fails, or an attempt the interpreter abandons,
 * releases what it had built.
 */
public class PdslOwnershipTest extends TestSuiteBase {
	/** The width of every layer. */
	private static final int SIZE = 4;

	/** The program whose layers take a caller's weight and a caller's block as arguments. */
	private static final String FIXTURE = "/pdsl/test_ownership.pdsl";

	/**
	 * A weight passed to a PDSL program belongs to the caller: destroying the built block leaves
	 * it alive.
	 */
	@Test(timeout = 60000)
	public void destroyLeavesWeightArgumentAlive() {
		PackedCollection weight = weight();
		Map<String, Object> args = new HashMap<>();
		args.put("w", weight);

		Block block = build("project", args);
		block.destroy();
		Assert.assertFalse("the caller's weight was released", weight.isDestroyed());
		weight.destroy();
	}

	/**
	 * A block passed to a PDSL program belongs to the caller: destroying the built block leaves it
	 * and its weights alive, and the caller's own release of it still releases its weights.
	 */
	@Test(timeout = 60000)
	public void destroyLeavesBlockArgumentAlive() {
		assertBlockArgumentOutlives("staged", args -> args);
	}

	/** A block the caller supplied as an entry of a record argument belongs to the caller too. */
	@Test(timeout = 60000)
	public void destroyLeavesBlockInRecordArgumentAlive() {
		assertBlockArgumentOutlives("staged_record", entries -> Map.of("parts", entries));
	}

	/**
	 * Builds {@code layer} from a caller's block and weight, destroys the result, and checks that
	 * both are still alive and that the caller's own release of the block releases its weights.
	 *
	 * @param layer     the layer that places the block as a stage
	 * @param arguments forms the arguments of the layer from the {@code features} block and the
	 *                  weight {@code w}
	 */
	private void assertBlockArgumentOutlives(String layer, UnaryOperator<Map<String, Object>> arguments) {
		CellularLayer features = dense(SIZE, SIZE, false, false).apply(shape(SIZE));
		PackedCollection featureWeight = features.getWeights().get(0);
		PackedCollection projection = weight();

		Map<String, Object> args = new HashMap<>();
		args.put("features", features);
		args.put("w", projection);

		Block block = build(layer, arguments.apply(args));
		block.destroy();
		Assert.assertFalse("the caller's block was released", featureWeight.isDestroyed());
		Assert.assertFalse("the caller's weight was released", projection.isDestroyed());

		features.destroy();
		Assert.assertTrue("the caller's block did not own its weight", featureWeight.isDestroyed());
		projection.destroy();
	}

	/** A block argument placed as a stage of a model belongs to the caller, as it does in a layer. */
	@Test(timeout = 60000)
	public void destroyLeavesBlockArgumentOfModelAlive() {
		CellularLayer features = dense(SIZE, SIZE, false, false).apply(shape(SIZE));
		PackedCollection featureWeight = features.getWeights().get(0);
		PackedCollection projection = weight();

		Map<String, Object> args = new HashMap<>();
		args.put("features", features);
		args.put("w", projection);

		PdslLoader loader = new PdslLoader();
		Model model = loader.buildModel(loader.parseResource(FIXTURE), "staged_model", shape(SIZE), args);
		Assert.assertEquals("stages of the model", 2, model.getBlocks().size());
		model.destroy();
		Assert.assertFalse("the caller's block was released", featureWeight.isDestroyed());
		Assert.assertFalse("the caller's weight was released", projection.isDestroyed());

		features.destroy();
		projection.destroy();
	}

	/**
	 * A block given to the program with {@link PdslLoader#owned} belongs to what the build returns:
	 * destroying the layer or the model releases it, with the weights it owns.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesOwnedBlockArgument() {
		PdslLoader loader = new PdslLoader();
		PackedCollection projection = weight();

		for (boolean model : new boolean[] { false, true }) {
			CellularLayer features = dense(SIZE, SIZE, false, false).apply(shape(SIZE));
			PackedCollection featureWeight = features.getWeights().get(0);
			Map<String, Object> args = new HashMap<>();
			args.put("features", PdslLoader.owned(features));
			args.put("w", projection);

			Destroyable built = model ?
					loader.buildModel(loader.parseResource(FIXTURE), "staged_model", shape(SIZE), args) :
					build("staged", args);
			Assert.assertFalse("the block was released before its owner", featureWeight.isDestroyed());
			built.destroy();
			Assert.assertTrue("the block was not released", featureWeight.isDestroyed());
			Assert.assertFalse("the caller's weight was released", projection.isDestroyed());
		}

		projection.destroy();
	}

	/**
	 * A block given away with {@link PdslLoader#owned} can be placed once: a second placement would
	 * wire one block into two positions that both release it, so it is refused.
	 */
	@Test(timeout = 60000)
	public void ownedBlockArgumentIsPlacedOnce() {
		try (CellularLayer features = dense(SIZE, SIZE, false, false).apply(shape(SIZE))) {
			Function<TraversalPolicy, Block> given = PdslLoader.owned(features);
			Assert.assertSame(features, given.apply(shape(SIZE)));
			Assert.assertThrows(IllegalStateException.class, () -> given.apply(shape(SIZE)));
		}
	}

	/**
	 * A build that fails before it reaches the stage of a block given to it with
	 * {@link PdslLoader#owned} releases the block: when the definition does not exist, when an
	 * argument is missing, and when the block is an entry of a record. A block supplied directly
	 * still belongs to the caller.
	 */
	@Test(timeout = 60000)
	public void failedBuildReleasesUnplacedOwnedBlocks() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(FIXTURE);

		for (String name : List.of("absent_layer", "staged", "staged_record", "absent_model", "staged_model")) {
			for (boolean owned : new boolean[] { true, false }) {
				CellularLayer features = dense(SIZE, SIZE, false, false).apply(shape(SIZE));
				PackedCollection featureWeight = features.getWeights().get(0);

				Object argument = owned ? PdslLoader.owned(features) : features;
				Map<String, Object> args = new HashMap<>();
				args.put(name.equals("staged_record") ? "other" : "features",
						name.equals("staged_record") ? Map.of("features", argument) : argument);

				Assert.assertThrows(name, PdslParseException.class, () -> {
					if (name.endsWith("_model")) {
						loader.buildModel(program, name, shape(SIZE), args);
					} else {
						loader.buildLayer(program, name, shape(SIZE), args);
					}
				});

				Assert.assertEquals(name + " owned=" + owned, owned, featureWeight.isDestroyed());
				if (!owned) features.destroy();
			}
		}
	}

	/**
	 * A weight created through the block {@link PdslLoader#buildLayer(PdslNode.Program, String,
	 * TraversalPolicy, java.util.function.BiConsumer)} hands to its bindings belongs to the block
	 * returned: it is alive while the block is, and released when the block is destroyed.
	 */
	@Test(timeout = 60000)
	public void createdWeightBelongsToBuiltBlock() {
		List<PackedCollection> created = new ArrayList<>();
		Block block = buildWithCreatedWeight("project", created);

		Assert.assertEquals("weights created", 1, created.size());
		Assert.assertFalse("the created weight was released with the block alive", created.get(0).isDestroyed());
		block.destroy();
		Assert.assertTrue("the created weight outlived its block", created.get(0).isDestroyed());
	}

	/** When the layer cannot be built, the weights already created for it are released. */
	@Test(timeout = 60000)
	public void failedBuildReleasesCreatedWeights() {
		List<PackedCollection> created = new ArrayList<>();
		Assert.assertThrows(PdslParseException.class, () -> buildWithCreatedWeight("absent_layer", created));

		Assert.assertEquals("weights created", 1, created.size());
		Assert.assertTrue("the weight created for a failed build was kept", created.get(0).isDestroyed());
	}

	/**
	 * Builds {@code layer} of the {@link #FIXTURE} program with its weight argument {@code w}
	 * created by the block the loader builds the layer in.
	 *
	 * @param layer   the layer name
	 * @param created receives the created weight
	 * @return the built block
	 */
	private Block buildWithCreatedWeight(String layer, List<PackedCollection> created) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FIXTURE), layer, shape(SIZE), (block, args) -> {
			PackedCollection w = block.weight(shape(SIZE, SIZE), weight -> new OperationList());
			created.add(w);
			args.put("w", w);
		});
	}

	/**
	 * Storage a program allocates with {@code zeros} is zero-filled and belongs to what the build
	 * returns, whether the layer that allocates it is built directly, called from another layer or
	 * placed in a model.
	 */
	@Test(timeout = 60000)
	public void allocatedStorageBelongsToResult() {
		for (String name : List.of("stateful", "nested_state", "stateful_model")) {
			List<PackedCollection> stored = new ArrayList<>();
			PdslInterpreter interpreter = storingInterpreter(stored);
			Destroyable built = name.endsWith("_model") ?
					interpreter.buildModel(name, shape(SIZE), new HashMap<>()) :
					interpreter.buildLayer(name, shape(SIZE), new HashMap<>());

			Assert.assertEquals("allocations of " + name, 1, stored.size());
			PackedCollection storage = stored.get(0);
			Assert.assertFalse(name + " released its storage early", storage.isDestroyed());
			Assert.assertArrayEquals(name, new double[SIZE], storage.toArray(), 0.0);
			built.destroy();
			Assert.assertTrue(name + " kept its storage", storage.isDestroyed());
		}
	}

	/** Storage allocated by a build that then fails is released before the failure propagates. */
	@Test(timeout = 60000)
	public void failedBuildReleasesAllocatedStorage() {
		for (String name : List.of("failing_state", "failing_state_model")) {
			List<PackedCollection> stored = new ArrayList<>();
			PdslInterpreter interpreter = storingInterpreter(stored);

			Assert.assertThrows(name, PdslParseException.class, () -> {
				if (name.endsWith("_model")) {
					interpreter.buildModel(name, shape(SIZE), new HashMap<>());
				} else {
					interpreter.buildLayer(name, shape(SIZE), new HashMap<>());
				}
			});

			Assert.assertEquals("allocations of " + name, 1, stored.size());
			Assert.assertTrue(name + " kept its storage", stored.get(0).isDestroyed());
		}
	}

	/** Evaluating a {@code config} builds nothing that could own storage, so it cannot allocate any. */
	@Test(timeout = 60000)
	public void storageWithoutOwnerIsRejected() {
		Assert.assertThrows(PdslParseException.class,
				() -> storingInterpreter(new ArrayList<>()).evaluateConfig("loose_state"));
	}

	/**
	 * An interpreter of the {@link #FIXTURE} program whose {@code stored(storage)} primitive builds
	 * an empty stage and reports the collection it was given.
	 *
	 * @param stored receives every collection given to {@code stored()}
	 * @return the interpreter
	 */
	private PdslInterpreter storingInterpreter(List<PackedCollection> stored) {
		PdslInterpreter interpreter = recordingInterpreter(new ArrayList<>());
		interpreter.<Function<TraversalPolicy, Block>>registerPrimitive("stored", (args, ctx) -> {
			stored.add((PackedCollection) args.get(0));
			return SequentialBlock::new;
		});
		return interpreter;
	}

	/** A build that fails releases every block it had built, wherever it had placed it. */
	@Test(timeout = 60000)
	public void failedBuildReleasesBuiltBlocks() {
		for (String layer : List.of("rejected_stage", "rejected_branch", "rejected_factor")) {
			List<RecordedBlock> built = new ArrayList<>();

			try {
				recordingInterpreter(built).buildLayer(layer, shape(SIZE), new HashMap<>());
				Assert.fail(layer + " was built");
			} catch (PdslParseException expected) {
				Assert.assertEquals(layer, "rejected", expected.getMessage());
			}

			Assert.assertEquals("blocks built by " + layer, 1, built.size());
			Assert.assertTrue(layer + " kept a block it had built", built.get(0).destroyed);
		}
	}

	/** A block that was built but does not fit where the program places it is released. */
	@Test(timeout = 60000)
	public void misfitBlockIsReleased() {
		for (String name : List.of("misfit_stage", "misfit_return", "misfit_accum", "misfit_model")) {
			List<RecordedBlock> built = new ArrayList<>();
			PdslInterpreter interpreter = recordingInterpreter(built);

			Assert.assertThrows(name, IllegalArgumentException.class, () -> {
				if (name.equals("misfit_model")) {
					interpreter.buildModel(name, shape(SIZE), new HashMap<>());
				} else {
					interpreter.buildLayer(name, shape(SIZE), new HashMap<>());
				}
			});

			Assert.assertEquals("blocks built by " + name, 1, built.size());
			Assert.assertTrue(name + " kept the block it could not place", built.get(0).destroyed);
		}
	}

	/**
	 * A signal with an axis between its channels and its samples fits neither the bank a
	 * {@code for each channel} body builds nor its channels combined, so both are released.
	 */
	@Test(timeout = 60000)
	public void misfitBankIsReleased() {
		List<RecordedBlock> built = new ArrayList<>();
		Map<String, Object> args = new HashMap<>();
		args.put("channels", 2);

		Assert.assertThrows(IllegalArgumentException.class, () ->
				recordingInterpreter(built).buildLayer("bank", shape(2, 3, SIZE), args));
		Assert.assertEquals("the bank and one block per channel", 3, built.size());
		built.forEach(block -> Assert.assertTrue("a block that was not placed was kept", block.destroyed));
	}

	/**
	 * When a {@code for each channel} body has no form for the whole bank, the block built while
	 * attempting one is released at once, and the blocks built per channel belong to the result.
	 */
	@Test(timeout = 60000)
	public void rejectedBankAttemptIsReleased() {
		List<RecordedBlock> built = new ArrayList<>();
		Map<String, Object> args = new HashMap<>();
		args.put("channels", 2);

		Block block = recordingInterpreter(built).buildLayer("per_channel", shape(2, SIZE), args);
		Assert.assertEquals("the bank attempt and one block per channel", 3, built.size());
		Assert.assertTrue("the rejected bank attempt was kept", built.get(0).destroyed);
		Assert.assertFalse("a channel's block was released", built.get(1).destroyed);
		Assert.assertFalse("a channel's block was released", built.get(2).destroyed);

		block.destroy();
		Assert.assertTrue("a channel's block was kept", built.get(1).destroyed);
		Assert.assertTrue("a channel's block was kept", built.get(2).destroyed);
	}

	/**
	 * An interpreter of the {@link #FIXTURE} program with the primitives its failing layers use.
	 * The channels of a {@code for each channel} are combined by a block that owns them.
	 *
	 * @param built receives every block the {@code recorded()} and {@code misfit()} primitives build
	 * @return the interpreter
	 */
	private PdslInterpreter recordingInterpreter(List<RecordedBlock> built) {
		PdslInterpreter interpreter = new PdslInterpreter(new PdslLoader().parseResource(FIXTURE));
		interpreter.<Function<TraversalPolicy, Block>>registerPrimitive("recorded", (args, ctx) -> inputShape -> {
			RecordedBlock block = new RecordedBlock(inputShape);
			built.add(block);
			return block;
		});
		interpreter.<Block>registerPrimitive("misfit", (args, ctx) -> {
			RecordedBlock block = new RecordedBlock(shape(SIZE + 1));
			built.add(block);
			return block;
		});
		interpreter.registerPrimitive("rejected", (args, ctx) -> {
			throw new PdslParseException("rejected");
		});
		interpreter.<Function<TraversalPolicy, Block>>registerPrimitive("single_channel", (args, ctx) -> inputShape -> {
			if (inputShape.length(0) != 1) throw new PdslParseException("one channel at a time");
			return new SequentialBlock(inputShape);
		});
		interpreter.setMultiChannelDispatcher((blocks, channels, signalSize) -> {
			SequentialBlock combined = new SequentialBlock(shape(channels, signalSize));
			blocks.forEach(channel -> combined.add(new RecordedBlock(combined.getOutputShape(), channel)));
			return combined;
		});
		return interpreter;
	}

	/** A block that records whether it was destroyed, and may own another. */
	private static final class RecordedBlock extends SequentialBlock {
		/** A block released with this one, or {@code null}. */
		private final Block owned;
		/** Whether this block has been destroyed. */
		private boolean destroyed;

		/**
		 * Creates a block that owns nothing else.
		 *
		 * @param shape the input and output shape
		 */
		private RecordedBlock(TraversalPolicy shape) { this(shape, null); }

		/**
		 * Creates a block.
		 *
		 * @param shape the input and output shape
		 * @param owned a block released with this one, or {@code null}
		 */
		private RecordedBlock(TraversalPolicy shape, Block owned) {
			super(shape);
			this.owned = owned;
		}

		@Override
		public void destroy() {
			super.destroy();
			if (owned != null) owned.destroy();
			destroyed = true;
		}
	}

	/**
	 * Builds a layer of the {@link #FIXTURE} program.
	 *
	 * @param layer the layer name
	 * @param args  the arguments of the layer
	 * @return the built block
	 */
	private Block build(String layer, Map<String, Object> args) {
		PdslLoader loader = new PdslLoader();
		return loader.buildLayer(loader.parseResource(FIXTURE), layer, shape(SIZE), args);
	}

	/**
	 * A square weight matrix for one dense layer.
	 *
	 * @return a {@code [SIZE, SIZE]} matrix of small values
	 */
	private PackedCollection weight() {
		PackedCollection weight = new PackedCollection(shape(SIZE, SIZE));
		cos(integers(0, SIZE * SIZE)).multiply(0.1).into(weight.traverseEach()).evaluate();
		return weight;
	}
}
