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

package org.almostrealism.ml.audio;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.jni.NativeCompiler;
import org.almostrealism.hardware.metal.MetalProgram;
import org.almostrealism.io.TimingMetric;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.MemoryPeakSampler;
import org.almostrealism.util.TestDepth;
import org.junit.Test;

import io.almostrealism.profile.OperationProfileNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Measures the published {@link RaveConfig configuration} of {@link RaveAutoEncoder} on one second
 * of audio with synthetic weights: the time to compile the encoder and the decoder, the number of
 * kernels each compiles, the time of a forward pass, and memory. The measurements are logged, and the
 * profiles saved to {@code results/}, not asserted on.
 *
 * <p><em>Tracked</em> memory is what the framework's memory providers account for, on every backend.
 * <em>Resident</em> memory is the peak of the whole process, which on a backend that computes in host
 * memory includes the tracked memory, and is read from {@code /proc} where that exists.</p>
 */
public class RaveAutoEncoderProfileTest extends RaveTestBase {

	/** One second of audio at the published sample rate. */
	private static final int SECOND = 48000;

	/**
	 * Compiles and runs both halves and logs the measurements.
	 *
	 * @throws IOException if a profile cannot be saved
	 */
	@Test(timeout = 1200000)
	@TestDepth(2)
	public void measuresOneSecond() throws IOException {
		RaveConfig config = RaveConfig.published();
		RaveAutoEncoder autoencoder = autoencoder(config, syntheticCheckpoint(config, 1));
		int samples = config.alignedAudioLength(SECOND);
		int frames = samples / config.getDownsamplingRatio();

		try (MemoryPeakSampler sampler = new MemoryPeakSampler()) {
			sampler.start();
			log("beforeCompileTrackedBytes=" + sampler.trackedBytes() + " resident=" + residentPeak());
			PackedCollection latent = measure("encoder", autoencoder.encoder(1, samples),
					noise(shape(1, 1, samples), 2), sampler);
			PackedCollection audio = measure("decoder",
					autoencoder.decoder(1, frames, cp(noise(config.excitationShape(1, frames), 3))),
					latent, sampler);
			assertEquals(samples, audio.getShape().getTotalSize());
		}
	}

	/**
	 * Compiles and runs one half and logs its measurements.
	 *
	 * @param name    the half
	 * @param block   its stages
	 * @param input   its input
	 * @param sampler the memory sampler
	 * @return its output
	 * @throws IOException if the profile cannot be saved
	 */
	private PackedCollection measure(String name, Block block, PackedCollection input,
									 MemoryPeakSampler sampler) throws IOException {
		OperationProfileNode profile = new OperationProfileNode("rave_" + name);
		Hardware.getLocalHardware().assignProfile(profile);
		sampler.resetPeaks();

		Model model = new Model(block.getInputShape());
		model.add(block);
		List<TimingMetric> compilers = List.of(NativeCompiler.compileTime, MetalProgram.compileTime);
		long kernels = compilers.stream().mapToLong(TimingMetric::getCount).sum();
		long start = System.nanoTime();
		CompiledModel compiled = model.compile(false, profile);

		try {
			long compileMillis = millisSince(start);
			start = System.nanoTime();
			compiled.forward(input);
			long firstMillis = millisSince(start);
			kernels = compilers.stream().mapToLong(TimingMetric::getCount).sum() - kernels;

			int passes = 5;
			start = System.nanoTime();
			for (int i = 0; i < passes; i++) {
				compiled.forward(input);
			}

			log("half=" + name + " compileMillis=" + compileMillis + " kernels=" + kernels
					+ " firstForwardMillis=" + firstMillis + " forwardMillis=" + millisSince(start) / passes
					+ " peakTrackedBytes=" + sampler.getPeakTracked() + " resident=" + residentPeak());
			return compiled.forward(input).clone();
		} finally {
			Hardware.getLocalHardware().clearProfile();
			compiled.destroy();
			Files.createDirectories(Path.of("results"));
			profile.save("results/rave_" + name + ".xml");
		}
	}

	/**
	 * Returns the time since a reading of the system timer.
	 *
	 * @param start the reading, in nanoseconds
	 * @return the time in milliseconds
	 */
	private long millisSince(long start) {
		return (System.nanoTime() - start) / 1000000;
	}

	/**
	 * Returns the peak resident memory of this process.
	 *
	 * @return the peak as the operating system formats it, or a note that it is unavailable
	 * @throws IOException if the status file exists but cannot be read
	 */
	private String residentPeak() throws IOException {
		Path status = Path.of("/proc/self/status");
		if (!Files.exists(status)) return "unavailable";
		return Files.readAllLines(status).stream().filter(line -> line.startsWith("VmHWM"))
				.map(line -> line.replaceAll("\\s+", " ")).findFirst().orElse("unavailable");
	}
}
