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

import io.almostrealism.collect.CollectionVariable;
import io.almostrealism.compute.Process;
import io.almostrealism.scope.ArrayVariable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.arguments.ProcessArgumentMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Tests that {@link ProcessArgumentMap} positions the arguments of a scope without walking
 * every path through a graph whose intermediate results have several consumers.
 *
 * <p>Each level of the graph reads the level below twice, so the graph has {@code 2^depth}
 * root-to-leaf paths. When the intermediate results are arguments of the scope (as the
 * outputs of isolated computations are), the scope reads them as a whole, and the map must
 * stop at them: the only positions it records are the two reads of the level just below the
 * root. A traversal that descended through every argument would record a position for each of
 * the thousands of paths to the arguments below.</p>
 */
public class ProcessArgumentMapSharingTest extends TestSuiteBase {

	/**
	 * Builds a 12-level graph in which every level reads the previous one twice, makes every
	 * intermediate level an argument, and checks that the map positions exactly the two reads
	 * beneath the root and accepts substitutions from the same tree.
	 */
	@Test(timeout = 60000)
	public void sharedArgumentsArePositionedWithoutWalkingEveryPath() {
		int depth = 12;
		CollectionProducer level = cp(new PackedCollection(shape(4)));
		List<ArrayVariable<?>> arguments = new ArrayList<>();
		for (int i = 0; i < depth; i++) {
			arguments.add(CollectionVariable.create("level" + i, (Supplier) level));
			level = level.multiply(2.0).add(level.add(1.0));
		}

		Process<?, ?> root = (Process<?, ?>) level;
		ProcessArgumentMap map = new ProcessArgumentMap(root, arguments);

		assertEquals("only the two reads of the level below the root are positioned",
				2, map.getArgumentsByPosition().size());
		assertTrue("the positioned argument is the level below the root",
				map.getPositionsForArguments().containsKey(arguments.get(depth - 1)));

		map.putSubstitutions(root);
		map.verifySubstitutions("sharedArgumentProbe");
	}
}
