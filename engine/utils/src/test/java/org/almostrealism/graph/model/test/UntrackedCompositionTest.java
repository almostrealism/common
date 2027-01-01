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

package org.almostrealism.graph.model.test;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.Layer;
import org.almostrealism.layers.LayerRoutingFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Checks that a composed layer refuses a gradient when {@link Layer#ioTracking} is disabled, since it
 * then has no record of its operands. The setting is fixed when {@link Layer} is loaded, so the layer
 * is exercised by the {@link #main(String[]) main method} of this class, in a process of its own.
 */
public class UntrackedCompositionTest extends TestSuiteBase {
	/**
	 * A gradient pushed into the layer is refused with a message that names the setting.
	 *
	 * @throws Exception if the process cannot be run
	 */
	@Test(timeout = 2 * 60000)
	public void gradientIsRefused() throws Exception {
		assertExit("disabled", 1, "IllegalStateException: composed cannot propagate a gradient: "
				+ "AR_GRAPH_IO_TRACKING is disabled");
	}

	/**
	 * The same gradient is accepted when the operands are recorded.
	 *
	 * @throws Exception if the process cannot be run
	 */
	@Test(timeout = 2 * 60000)
	public void gradientIsAcceptedWithTracking() throws Exception {
		assertExit("enabled", 0, "");
	}

	/**
	 * Runs {@link #main(String[])} in a new process and checks how it ends.
	 *
	 * @param tracking the value of {@code AR_GRAPH_IO_TRACKING}
	 * @param status   the exit status expected
	 * @param message  what the output of the process must contain
	 * @throws IOException          if the process cannot be started or read
	 * @throws InterruptedException if this thread is interrupted
	 */
	private static void assertExit(String tracking, int status, String message)
			throws IOException, InterruptedException {
		Process process = new ProcessBuilder(
				Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-cp", System.getProperty("java.class.path"),
				"-DAR_GRAPH_IO_TRACKING=" + tracking,
				UntrackedCompositionTest.class.getName()).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		Assert.assertEquals(output, status, process.waitFor());
		Assert.assertTrue(output, output.contains(message));
	}

	/**
	 * Pushes a gradient into a layer composed with a branch. The exception the layer refuses it with
	 * ends the process with status 1 and is printed by the virtual machine.
	 *
	 * @param args not used
	 */
	public static void main(String[] args) {
		LayerRoutingFeatures features = new LayerRoutingFeatures() { };
		SequentialBlock block = new SequentialBlock(features.shape(3));
		Block branch = block.branch();
		block.add(features.compose("composed", branch, (a, b) -> features.multiply(a, b)));

		try (PackedCollection gradient = new PackedCollection(features.shape(3))) {
			block.getBackward().push(features.cp(gradient));
		}
	}
}
