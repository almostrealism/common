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

package org.almostrealism.hardware.test;

import io.almostrealism.profile.OperationProfileNode;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryDataFeatures;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.benchmark.KernelBindingRecorder;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/**
 * Records the kernels that a selection of operations compiles, so that the kernels generated
 * with {@link MemoryDataFeatures#enableAssignmentCopy} on and off can be compared by running
 * this class under each setting.
 *
 * <p>Every test evicts the instruction cache, records the native compilations of its operation
 * with a {@link KernelBindingRecorder} and logs, for each kernel, a digest and the length of its
 * source (and the source itself for the copy kernels, which are short), together with the number
 * of dispatches, and saves the operation profile of the case. The recorder receives the source of
 * a Metal or CUDA compilation only. Each test asserts that its operation computes the expected
 * values, which holds under either setting.</p>
 */
public class AssignmentCopyKernelTest extends TestSuiteBase {
	/** Elements copied by each copy. */
	private static final int N = 4096;

	/** Directory where the profile of each case is written. */
	private static final Path PROFILES = Path.of("target/test-profiles");

	/** A copy between suppliers. */
	@Test(timeout = 120000)
	public void supplierCopy() {
		try (PackedCollection src = integers(0, N).evaluate();
			 PackedCollection dst = new PackedCollection(N)) {
			logCompiledKernels("supplierCopy", true,
					() -> copy("supplier copy", () -> src, () -> dst, N).get().run());
			Assert.assertArrayEquals(src.toArray(), dst.toArray(), 0.0);
		}
	}

	/** A copy between collections, as a test helper and a section of an arrangement make. */
	@Test(timeout = 120000)
	public void collectionCopy() {
		try (PackedCollection src = integers(0, N).evaluate();
			 PackedCollection dst = new PackedCollection(N)) {
			logCompiledKernels("collectionCopy", true,
					() -> copy("collection copy", p(src), p(dst), N).get().run());
			Assert.assertArrayEquals(src.toArray(), dst.toArray(), 0.0);
		}
	}

	/** A copy of a computed value into a collection, as an export of captured audio makes. */
	@Test(timeout = 120000)
	public void computedCopy() {
		try (PackedCollection src = integers(0, N).evaluate();
			 PackedCollection dst = new PackedCollection(N)) {
			logCompiledKernels("computedCopy", true,
					() -> copy("computed copy", cp(src).multiply(2.0), p(dst), N).get().run());
			Assert.assertEquals(2.0 * (N - 1), dst.toDouble(N - 1), 0.0);
		}
	}

	/** A copy between a computation that writes its source and one that reads its destination. */
	@Test(timeout = 120000)
	public void chainedCopy() {
		try (PackedCollection input = integers(0, N).evaluate();
			 PackedCollection src = new PackedCollection(N);
			 PackedCollection mid = new PackedCollection(N);
			 PackedCollection out = new PackedCollection(N)) {
			OperationList list = new OperationList("copy between computations");
			list.add(a(cp(src).each(), cp(input).each().add(1.0)));
			list.add(copy("chained copy", () -> src, () -> mid, N));
			list.add(a(cp(out).each(), cp(mid).each().multiply(3.0)));

			logCompiledKernels("chainedCopy", true, () -> list.get().run());
			Assert.assertEquals(3.0 * N, out.toDouble(N - 1), 0.0);
		}
	}

	/** A compiled model of dense layers, whose forward pass makes no copy through {@code copy}. */
	@Test(timeout = 120000)
	public void denseModel() {
		int width = 64;

		try (PackedCollection weights = new PackedCollection(shape(width, width)).fill(1.0 / width);
			 PackedCollection input = new PackedCollection(shape(1, width)).fill(0.5)) {
			Model model = new Model(shape(1, width));
			model.add(dense(weights));
			model.add(silu());
			model.add(dense(weights));

			CompiledModel[] compiled = new CompiledModel[1];
			PackedCollection[] output = new PackedCollection[1];

			try {
				logCompiledKernels("denseModel", false, () -> {
					compiled[0] = model.compile(false);
					output[0] = compiled[0].forward(input);
				});

				double silu = 0.5 / (1.0 + Math.exp(-0.5));
				Assert.assertEquals(silu, output[0].toDouble(width - 1), 1e-5);
			} finally {
				if (compiled[0] != null) compiled[0].destroy();
			}
		}
	}

	/**
	 * Evicts the instruction cache, runs the given work while recording what it compiles and
	 * dispatches, and logs each compiled kernel.
	 *
	 * @param label      the name of the case in the log
	 * @param withSource whether to log the source of each kernel as well as its digest
	 * @param work       the work to run, which also obtains the operation, so that anything
	 *                   compiled before its first run is recorded
	 */
	private void logCompiledKernels(String label, boolean withSource, Runnable work) {
		Hardware.getLocalHardware().getComputer().evictAllInstructions();

		KernelBindingRecorder recorder = new KernelBindingRecorder();
		OperationProfileNode profile = new OperationProfileNode(label);
		Hardware.getLocalHardware().assignProfile(profile);
		recorder.install();

		try {
			work.run();
			KernelBindingRecorder.Events events = recorder.drain();
			List<String> sources = events.getSources();

			long reused = events.getKernels().stream().filter(k -> !k.isCompiled()).count();
			log(label + " enableAssignmentCopy=" + enableAssignmentCopy
					+ " kernelsCompiled=" + sources.size() + " kernelsReused=" + reused
					+ " dispatches=" + events.getDispatches());
			for (int i = 0; i < sources.size(); i++) {
				String source = sources.get(i);
				log(label + " kernel=" + i + " sourceLength=" + source.length() + " sourceDigest=" + digest(source));
				if (withSource) log(label + " kernel=" + i + " source=\n" + source);
			}
		} finally {
			recorder.uninstall();
			Hardware.getLocalHardware().assignProfile(null);
			saveProfile(label, profile);
		}
	}

	/**
	 * Saves the profile of a case under {@code target/test-profiles}, named by the case and the
	 * setting of {@link MemoryDataFeatures#enableAssignmentCopy}, so that the operations of the two
	 * settings can be compared.
	 *
	 * @param label   the name of the case
	 * @param profile the profile of the case
	 */
	private void saveProfile(String label, OperationProfileNode profile) {
		try {
			Files.createDirectories(PROFILES);
			profile.save(PROFILES.resolve("assignment-copy-" + label + "-"
					+ (enableAssignmentCopy ? "on" : "off") + ".xml").toString());
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	/**
	 * Returns a short digest of the given source, so that kernels can be compared between runs.
	 * The numbers that end identifiers, such as the counters in the names of kernels and variables,
	 * differ from one run to the next without changing the kernel, so they are left out.
	 *
	 * @param source the generated source
	 * @return the first twelve hexadecimal digits of the SHA-256 digest of the source
	 */
	private String digest(String source) {
		String normalized = source.replaceAll("(?<=[A-Za-z_])[0-9]+", "#");

		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(normalized.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(hash).substring(0, 12);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
}
