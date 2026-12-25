package org.almostrealism.ml;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.Layer;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Tests for diffusion model features including upsampling layers.
 *
 * @see DiffusionFeatures
 */
public class DiffusionFeaturesTests extends TestSuiteBase implements DiffusionFeatures, AttentionFeatures {

	/**
	 * Tests the upsampling layer for diffusion models.
	 * Verifies that a simple upsampling block can be set up and executed.
	 */
	@Test(timeout = 7 * 60000)
	public void upsample() {
		int batchSize = 4;
		int inputChannels = 56;
		int h = 14;
		int w = 14;

		PackedCollection input =
				new PackedCollection(shape(batchSize, inputChannels, h, w)).randFill();

		Cell.CaptureReceptor<PackedCollection> receptor =
				new Cell.CaptureReceptor<>();

		Block upsample = upsample(inputChannels, inputChannels).apply(input.getShape());
		upsample.getForward().setReceptor(receptor);

		OperationList op = new OperationList();
		op.add(upsample.setup());
		op.add(upsample.forward(cp(input)));
		op.run();

		receptor.getReceipt().evaluate().print();
	}

	/**
	 * Runs {@link #upsample()} under an operation profile and saves it to
	 * {@code results/upsample.xml} for inspection with the profile analyzer.
	 *
	 * <p>The forward convolution of that test compiles a kernel over 175,616 indices
	 * whose compile time is dominated by the {@code kernelSeries} stages of expression
	 * simplification. This profile records those stages per operation, so the cost of
	 * kernel series detection on the forward path can be read directly rather than
	 * inferred from wall-clock time.</p>
	 */
	@Test(timeout = 7 * 60000)
	public void upsampleProfile() throws IOException {
		OperationProfileNode profile = initKernelMetrics(new OperationProfileNode("upsample"));

		try {
			upsample();
		} finally {
			profile.save("results/upsample.xml");
		}

		Assert.assertFalse("No operations were recorded by the profile",
				profile.getChildren().isEmpty());
	}

	/**
	 * The factories that create randomly initialized weights and hand them to a PDSL layer, which
	 * borrows them, return a block that owns them: destroying it releases every one.
	 */
	@Test(timeout = 2 * 60000)
	public void destroyReleasesCreatedWeights() {
		TraversalPolicy map = shape(1, 4, 4, 4);
		Map<String, Block> blocks = Map.of(
				"timestepEmbeddings", timestepEmbeddings(4, 8),
				"upsample", upsample(4).apply(map),
				"downsample", downsample(4).apply(map),
				"linearAttention", linearAttention(1, 4, 2, 2, 4, 4, 4));

		blocks.forEach((name, block) -> {
			List<PackedCollection> weights = weights(block).collect(Collectors.toList());
			Assert.assertTrue(name + " reports too few weights", weights.size() >= 2);
			for (PackedCollection weight : weights) Assert.assertFalse(name, weight.isDestroyed());

			block.destroy();
			for (PackedCollection weight : weights) {
				Assert.assertTrue(name + " left a weight of " + weight.getShape(), weight.isDestroyed());
			}
		});
	}

	/**
	 * The weights of every layer placed in sequence within a block.
	 *
	 * @param block the block to search
	 * @return the weights of the block, or of its stages when it is a {@link SequentialBlock}
	 */
	private static Stream<PackedCollection> weights(Block block) {
		if (block instanceof SequentialBlock) {
			return ((SequentialBlock) block).getBlocks().stream().flatMap(DiffusionFeaturesTests::weights);
		}

		return block instanceof Layer ? ((Layer) block).getWeights().stream() : Stream.empty();
	}
}
