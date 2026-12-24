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

package org.almostrealism.time.test;

import io.almostrealism.error.Try;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.RatePopulation;
import org.almostrealism.model.TrajectoryModel;
import org.almostrealism.optimize.AdamOptimizer;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ModelOptimizer;
import org.almostrealism.optimize.TrainingResult;
import org.almostrealism.optimize.ValueTarget;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Trains a student {@link RatePopulation}'s gain and bias to a teacher population's readouts with
 * {@link AdamOptimizer}, through one {@link ModelOptimizer#optimize(int)} call on a
 * {@link TrajectoryModel}: {@code ModelOptimizer} owns the epochs and samples, and the model's
 * runners own the steps.
 */
public class TrajectoryModelTrainingTest extends TrajectoryTestBase {
	/** The horizon of every sample. */
	private static final int STEPS = 20;

	/** The readout interval. */
	private static final int INTERVAL = 5;

	/** The number of samples. */
	private static final int SAMPLES = 4;

	/**
	 * Returns {@code Σ |a_i − b_i|}.
	 *
	 * @param a the first collection
	 * @param b the second collection
	 * @return the distance
	 */
	private static double distance(PackedCollection a, PackedCollection b) {
		double[] x = a.toArray();
		double[] y = b.toArray();
		double sum = 0.0;
		for (int i = 0; i < x.length; i++) sum += Math.abs(x[i] - y[i]);
		return sum;
	}

	/**
	 * The loss falls by a factor of ten and the fitted gain and bias move at least halfway to the
	 * teacher's.
	 */
	@Test(timeout = 1200000)
	public void fitGainAndBiasToTeacher() {
		Random random = new Random(17);
		PackedCollection weights = uniform(random, -0.2, 0.2, N, N);
		PackedCollection tau = uniform(random, 0.2, 0.4, N);
		PackedCollection teacherGain = uniform(random, 0.8, 1.2, N);
		PackedCollection teacherBias = uniform(random, 0.0, 0.5, N);
		PackedCollection studentGain = uniform(random, 0.4, 0.6, N);
		PackedCollection studentBias = new PackedCollection(N);
		RatePopulation teacher = new RatePopulation(weights, null, teacherGain, teacherBias, tau, DT, RMAX);
		RatePopulation student = new RatePopulation(weights, null, studentGain, studentBias, tau, DT, RMAX);

		TrajectoryModel teacherModel = new TrajectoryModel(teacher, DT, STEPS, cp(teacher.getState()), INTERVAL);
		TrajectoryModel model = new TrajectoryModel(student, DT, STEPS, cp(student.getState()), INTERVAL);
		model.setParameterUpdate("gain", new AdamOptimizer(0.05, 0.9, 0.999));
		model.setParameterUpdate("bias", new AdamOptimizer(0.05, 0.9, 0.999));

		List<PackedCollection> owned = new ArrayList<>();
		List<ValueTarget<PackedCollection>> samples = new ArrayList<>();
		for (int s = 0; s < SAMPLES; s++) {
			PackedCollection drive = driveSequence(random, STEPS);
			PackedCollection initial = uniform(random, 0.0, 4.0, N);
			complete(teacherModel.submitForward(null, drive, initial));
			PackedCollection target = new PackedCollection(teacherModel.getOutputShape());
			cp(teacherModel.getOutput()).into(target).evaluate();
			owned.add(drive);
			owned.add(initial);
			owned.add(target);
			samples.add(ValueTarget.<PackedCollection>of(drive, target).withArguments(initial));
		}

		Dataset<PackedCollection> dataset = Dataset.of(samples);
		double gainBefore = distance(studentGain, teacherGain);
		double biasBefore = distance(studentBias, teacherBias);

		ModelOptimizer optimizer = new ModelOptimizer(model, () -> dataset);
		double lossBefore = optimizer.evaluate(dataset);
		TrainingResult result = optimizer.optimize(60);
		double lossAfter = optimizer.evaluate(dataset);
		double gainAfter = distance(studentGain, teacherGain);
		double biasAfter = distance(studentBias, teacherBias);

		log("loss " + lossBefore + " -> " + lossAfter + " gain " + gainBefore + " -> " + gainAfter
				+ " bias " + biasBefore + " -> " + biasAfter + " epochs=" + result.getTrainLossHistory().size());
		Assert.assertTrue("loss fell from " + lossBefore + " only to " + lossAfter, lossAfter < lossBefore / 10.0);
		Assert.assertTrue("gain moved from " + gainBefore + " only to " + gainAfter, gainAfter < gainBefore / 2.0);
		Assert.assertTrue("bias moved from " + biasBefore + " only to " + biasAfter, biasAfter < biasBefore / 2.0);

		List<Runnable> releases = new ArrayList<>();
		releases.add(optimizer::destroy);
		releases.add(model::destroy);
		releases.add(teacherModel::destroy);
		releases.add(teacher::destroy);
		releases.add(student::destroy);
		owned.forEach(c -> releases.add(c::destroy));
		for (PackedCollection c : List.of(weights, tau, teacherGain, teacherBias, studentGain, studentBias)) {
			releases.add(c::destroy);
		}

		Try.runAll(releases);
	}
}
