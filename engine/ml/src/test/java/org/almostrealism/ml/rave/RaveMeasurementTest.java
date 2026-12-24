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

package org.almostrealism.ml.rave;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.util.CompilationMeasurement;
import org.almostrealism.util.CompilationMeasurementFeatures;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.junit.Test;

import java.util.Random;
import java.util.function.Supplier;

/**
 * Compile time, kernel count and peak device memory of the published RAVE configuration
 * ({@link RaveConfig#v1()}) on synthetic weights, for one second of audio: 45056 samples, the
 * smallest whole number of 2048-sample latent frames (22) covering one second at 44.1 kHz. Each
 * half is compiled cold, run once, and its output checked to be finite.
 */
public class RaveMeasurementTest extends RaveTestBase implements CompilationMeasurementFeatures {

	/** One second at 44.1 kHz, rounded up to whole latent frames. */
	private static final int SAMPLES = 45056;

	/**
	 * Measures the encoder and the decoder of the published configuration.
	 */
	@Test(timeout = 2400000)
	@TestDepth(2)
	public void measuresTheFirstConfigurationOnOneSecond() {
		RaveConfig config = RaveConfig.v1();
		PackedCollection bank = bank(config);
		StateDictionary weights = syntheticWeights(config, bank, 31);
		Rave rave = new Rave(config, weights);
		int frames = rave.latentFrames(SAMPLES);
		assertEquals(22, frames);

		PackedCollection audio = uniform(new Random(32), -0.5, 0.5, 1, 1, SAMPLES);
		PackedCollection latent = uniform(new Random(33), -1, 1, 1, config.getLatentSize(), frames);

		MemoryPeakSampler sampler = new MemoryPeakSampler().start();
		try {
			report("encoder", sampler, () -> forward(rave.encoder(1, SAMPLES), audio));
			report("decoder", sampler, () -> forward(rave.decoder(1, frames,
					rave.uniformNoise(1, frames, new Random(34))), latent));
		} finally {
			sampler.stop();
		}
	}

	/**
	 * Measures one cold compilation and run, logs the compile time, kernel count and peak tracked
	 * device memory, and checks the output.
	 *
	 * @param label    the half measured
	 * @param sampler  the memory sampler
	 * @param workload builds, compiles and runs the half
	 */
	private void report(String label, MemoryPeakSampler sampler, Supplier<PackedCollection> workload) {
		sampler.resetPeaks();
		PackedCollection[] output = new PackedCollection[1];
		CompilationMeasurement measurement = measureCompilation(label, () -> {
			output[0] = workload.get();
			return output[0];
		});
		sampler.sampleTracked();
		log(label + " wallSeconds=" + measurement.getWallNanos() / 1e9
				+ " compileSeconds=" + measurement.getCompileNanos() / 1e9
				+ " kernels=" + measurement.getKernels()
				+ " peakTrackedMB=" + sampler.getPeakTracked() / MemoryPeakSampler.MB
				+ " peakPhysicalMB=" + sampler.getPeakPhysical() / MemoryPeakSampler.MB
				+ " output=" + output[0].getShape());
		assertTrue(label + " compiled no kernels", measurement.getKernels() > 0);
		assertAllFinite(label + " output", output[0]);
	}
}
