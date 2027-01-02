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

package org.almostrealism.graph.model.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.ModelFeatures;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.NegativeLogLikelihood;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.texture.GraphicsConverter;
import org.almostrealism.util.ModelTestFeatures;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Tests for convolution model training including dataset generation, optimization, and validation.
 */
public class ConvolutionModelTrainingTest extends TestSuiteBase implements ModelFeatures, ModelTestFeatures {
	/**
	 * Whether to use large model dimensions.
	 */
	static boolean large = true;
	/**
	 * Batch size for training.
	 */
	static int batchSize;
	/**
	 * Dimensions for rows and columns.
	 */
	static int rows, cols;

	static {
		batchSize = 1;

		if (large) {
			rows = 54;
			cols = 54;
		} else {
			rows = 30;
			cols = 30;
		}
	}

	/**
	 * Generates a synthetic dataset of circles and squares.
	 *
	 * @param outShape Output shape for the dataset
	 * @return List of value targets
	 */
	public List<ValueTarget<PackedCollection>> generateDataset(TraversalPolicy outShape) {
		List<ValueTarget<PackedCollection>> data = new ArrayList<>();
		PackedCollection scale = pack(cols, rows, rows / 4.0);

		log("Adding circles...");
		for (int i = 0; i < 500; i++) {
			PackedCollection input = syntheticShape(scale, true);

			if (outShape.getTotalSize() == 2) {
				data.add(ValueTarget.of(input, PackedCollection.of(1.0, 0.0)));
			} else {
				data.add(ValueTarget.of(input, alternating(outShape, 0)));
			}
		}

		log("Adding squares...");
		for (int i = 0; i < 500; i++) {
			PackedCollection input = syntheticShape(scale, false);

			if (outShape.getTotalSize() == 2) {
				data.add(ValueTarget.of(input, PackedCollection.of(0.0, 1.0)));
			} else {
				data.add(ValueTarget.of(input, alternating(outShape, 1)));
			}
		}

		return data;
	}

	/**
	 * Computes one synthetic image of shape {@code (batchSize, rows, cols)} in a single kernel. The
	 * parameters {@code (x, y, r)} are drawn uniformly and scaled by {@code scale}, and each element
	 * is one when its offsets {@code dx = row - x} and {@code dy = batch - y} fall inside the shape:
	 * {@code dx^2 + dy^2 < r^2} for a circle, {@code |dx| < r} and {@code |dy| < r} for a square.
	 * The offsets are measured along the same axes the position-function fill this replaces used,
	 * so the generated images are unchanged.
	 *
	 * @param scale  the factors {@code (cols, rows, rows / 4)} applied to the uniform draws
	 * @param circle whether to draw a circle rather than a square
	 * @return the generated image
	 */
	private PackedCollection syntheticShape(PackedCollection scale, boolean circle) {
		CollectionProducer params = rand(shape(3)).multiply(cp(scale));
		CollectionProducer index = integers(0, batchSize * rows * cols);
		CollectionProducer batch = floor(index.divide(rows * cols));
		CollectionProducer row = floor(index.divide(cols)).mod(rows);
		CollectionProducer dx = row.subtract(c(params, 0));
		CollectionProducer dy = batch.subtract(c(params, 1));
		CollectionProducer r = c(params, 2);
		CollectionProducer inside = circle
				? lessThan(dx.multiply(dx).add(dy.multiply(dy)), r.multiply(r))
				: lessThan(dx.abs(), r).multiply(lessThan(dy.abs(), r));
		return inside.reshape(shape(batchSize, rows, cols)).evaluate();
	}

	/**
	 * Loads dataset from image files in a directory.
	 *
	 * @param imagesDir Directory containing image files
	 * @param outShape Output shape for the dataset
	 * @return List of value targets
	 * @throws IOException If loading fails
	 */
	public List<ValueTarget<PackedCollection>> loadDataset(File imagesDir, TraversalPolicy outShape) throws IOException {
		List<ValueTarget<PackedCollection>> data = new ArrayList<>();

		for (File file : imagesDir.listFiles()) {
			if (file.getName().endsWith(".png")) {
				PackedCollection input = GraphicsConverter.loadGrayscale(file);

				boolean circle = file.getName().contains("circle");

				if (outShape.getTotalSize() == 2) {
					data.add(ValueTarget.of(input,
							circle ? PackedCollection.of(1.0, 0.0) :
									PackedCollection.of(0.0, 1.0)));
				} else {
					int v = circle ? 0 : 1;

					data.add(ValueTarget.of(input,
							alternating(outShape, v)));
				}
			}
		}

		return data;
	}

	/**
	 * Tests convolution model training with circles vs squares dataset.
	 *
	 * @throws IOException If training fails
	 */
	@Test(timeout = 120000)
	@TestDepth(10)
	public void train() throws IOException {
		int runs = 1; // 10;
		int epochs = 10;

		Model model = convolution2dModel(
				batchSize, 1, rows, cols,
				3, 6, large ? 3 : 2,
				4, 4, true);
		model.setParameterUpdate(ParameterUpdate.scaled(c(0.001)));

		List<ValueTarget<PackedCollection>> data;

		File imagesDir = new File("generated_images");
		if (!imagesDir.exists()) {
			log("Generated images not available");
			data = generateDataset(model.getOutputShape().item());
		} else {
			log("Loading generated images...");
			data = loadDataset(imagesDir, model.getOutputShape().item());
		}

		OperationProfileNode profile = initKernelMetrics(new OperationProfileNode("CNN " + cols + "x" + rows));
		CompiledModel compiled = model.compile(profile);

		StringBuilder results = new StringBuilder();
		append(results, IntStream.range(0, epochs).toArray());

		try {
			for (int i = 0; i < runs; i++) {
				if (i > 0) compiled.reset();

				Collections.shuffle(data);
				Dataset<PackedCollection> all = Dataset.of(data).batch(batchSize, true);
				List<Dataset<PackedCollection>> split = all.split(0.8);

				double[] accuracy =
						optimize("convolution2d_" + rows * cols, compiled,
								() -> split.get(0), () -> split.get(1),
								10, data.size(), 0.05);
				append(results, accuracy);
			}
		} finally {
			logKernelMetrics(profile);
			profile.save("results/logs/cnn_" + cols + "x" + rows +
					"_" + ScopeSettings.shortDesc() + ".xml");
		}

		log("");
		log(String.valueOf(results));
	}

	/**
	 * Optimizes the model for multiple epochs.
	 *
	 * @param name Optimization run name
	 * @param model Compiled model to optimize
	 * @param trainData Training data supplier
	 * @param testData Test data supplier
	 * @param epochs Number of epochs
	 * @param steps Number of steps per epoch
	 * @param lossTarget Target loss value
	 * @return Array of accuracy values per epoch
	 * @throws IOException If optimization fails
	 */
	public double[] optimize(String name, CompiledModel model,
							 Supplier<Dataset<?>> trainData,
							 Supplier<Dataset<?>> testData,
							 int epochs, int steps, double lossTarget) throws IOException {
		double[] accuracy = new double[epochs];

		ModelOptimizer optimizer = new ModelOptimizer(model, trainData);
		optimizer.setLossFunction(new NegativeLogLikelihood());

		for (int i = 0; i < epochs; i++) {
			train(name, optimizer, 1, steps, lossTarget);
			accuracy[i] = validate(model, testData);
		}

		return accuracy;
	}

	/**
	 * Validates the model accuracy on test data.
	 *
	 * @param model Compiled model to validate
	 * @param data Test data supplier
	 * @return Accuracy value
	 */
	public double validate(CompiledModel model, Supplier<Dataset<?>> data) {
		ModelOptimizer optimizer = new ModelOptimizer(model, data);
		TraversalPolicy outputShape = model.getOutputShape();
		Evaluable<? extends PackedCollection> agreement = Process.optimized(
				sameMaximumPosition(v(outputShape, 0), v(outputShape, 1))).get();
		double accuracy = optimizer.accuracy((expected, actual) ->
				agreement.evaluate(expected, actual).toDouble(0) == 1.0);
		log("Accuracy: " + accuracy);
		return accuracy;
	}

	/**
	 * Appends integer values to a string buffer.
	 *
	 * @param buf String buffer to append to
	 * @param values Values to append
	 */
	protected static void append(StringBuilder buf, int[] values) {
		for (int i = 0; i < values.length; i++) {
			buf.append(values[i]);
			buf.append(",");
		}
		buf.append("\n");
	}

	/**
	 * Appends double values to a string buffer.
	 *
	 * @param buf String buffer to append to
	 * @param values Values to append
	 */
	protected static void append(StringBuilder buf, double[] values) {
		for (int i = 0; i < values.length; i++) {
			buf.append(values[i]);
			buf.append(",");
		}
		buf.append("\n");
	}

	/**
	 * Builds a classification target whose value alternates with the index along the
	 * outermost axis of the given shape.
	 *
	 * @param outShape the target shape
	 * @param v the parity that receives 1.0; the other parity receives 0.0
	 * @return the target collection
	 */
	private PackedCollection alternating(TraversalPolicy outShape, int v) {
		int stride = outShape.getTotalSize() / outShape.length(0);
		return equals(floor(integers(0, outShape.getTotalSize()).divide(stride)).mod(2.0),
					c(v), c(1.0), c(0.0))
				.evaluate().reshape(outShape);
	}

}
