/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.algebra.computations.test;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.Computation;
import io.almostrealism.kernel.DefaultKernelStructureContext;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.computations.Switch;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedOperation;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests for the Switch computation.
 */
public class SwitchTest extends TestSuiteBase {

	/**
	 * Creates a Switch computation with the given output and decision variables.
	 *
	 * @param output Output collection
	 * @param decision Decision collection
	 * @param multiplier Multiplier collection
	 * @return Switch computation
	 */
	public Switch choice(PackedCollection output, PackedCollection decision, PackedCollection multiplier) {
		return choice(output, p(decision), p(multiplier));
	}

	/**
	 * Creates a Switch computation with producer-based decision and multiplier.
	 *
	 * @param output Output collection
	 * @param decision Decision producer
	 * @param multiplier Multiplier producer
	 * @return Switch computation
	 */
	public Switch choice(PackedCollection output, Producer<PackedCollection> decision, Producer<PackedCollection> multiplier) {
		Computation<Void> firstChoice = a(1, p(output), multiply(multiplier, c(2.0)));
		Computation<Void> secondChoice = a(1, p(output), multiply(multiplier, c(4.0)));
		Computation<Void> thirdChoice = a(1, p(output), multiply(multiplier, c(8.0)));
		return new Switch(decision, Arrays.asList(firstChoice, secondChoice, thirdChoice));
	}

	/**
	 * Tests three choice switch operation.
	 */
	@Test(timeout = 10000)
	public void threeChoices() {
		PackedCollection output = new PackedCollection(1);
		PackedCollection decision = pack(0.4);

		Switch choice = choice(output, decision, pack(1.0));

		verboseLog(() -> {
			AcceleratedOperation op = (AcceleratedOperation) choice.get();
			op.run();
		});

		log("chosen = " + output.toDouble(0));
		assertEquals(4.0, output);
	}


	/**
	 * Tests choice list with multiple decisions.
	 */
	@Test(timeout = 10000)
	public void choiceList() {
		PackedCollection output1 = new PackedCollection(1);
		PackedCollection decision1 = pack(0.4);
		PackedCollection output2 = new PackedCollection(1);
		PackedCollection decision2 = pack(0.8);

		OperationList list = new OperationList("Choice List");
		list.add(choice(output1, decision1, pack(1.0)));
		list.add(choice(output2, decision2, pack(1.0)));

		verboseLog(() -> {
			AcceleratedOperation op = (AcceleratedOperation) list.get();
			op.run();
		});

		log("first choice = " + output1.toDouble(0));
		log("second choice = " + output2.toDouble(0));

		assertEquals(4.0, output1);
		assertEquals(8.0, output2);
	}

	/**
	 * Tests nested choice list with embedded operation lists.
	 */
	@Test(timeout = 10000)
	public void nestedChoiceList() {
		Producer<PackedCollection> multiplier = c(2.0);

		PackedCollection output1a = new PackedCollection(1);
		PackedCollection output1b = new PackedCollection(1);
		Producer<PackedCollection> decisionA = c(0.4);
		PackedCollection output2a = new PackedCollection(1);
		PackedCollection output2b = new PackedCollection(1);
		Producer<PackedCollection> decisionB = multiply(c(0.4), multiplier);

		OperationList embeddedList = new OperationList("Embedded Choice List");
		embeddedList.add(choice(output2a, decisionA, multiplier));
		embeddedList.add(choice(output2b, decisionB, c(1.0)));

		OperationList list = new OperationList("Choice List");
		list.add(choice(output1a, decisionA, c(1.0)));
		list.add(choice(output1b, decisionB, multiplier));
		list.add(embeddedList);

		AcceleratedOperation op = (AcceleratedOperation) list.get();
		op.run();

		log("first choice A = " + output1a.toDouble(0));
		log("first choice B = " + output1b.toDouble(0));
		log("second choice A = " + output2a.toDouble(0));
		log("second choice B = " + output2b.toDouble(0));

		assertEquals(4.0, output1a);
		assertEquals(16.0, output1b);
		assertEquals(8.0, output2a);
		assertEquals(8.0, output2b);
	}

	/**
	 * Preparing nested switches, each of which has the switch beneath it for both of its choices,
	 * prepares the innermost computation once for each choice that refers to it directly, rather
	 * than once for each of the paths that lead to it from the outermost switch.
	 */
	@Test(timeout = 10000)
	public void sharedChoiceIsPreparedOncePerReader() {
		AtomicInteger prepared = new AtomicInteger();
		Producer<PackedCollection> decision = p(pack(0.4));

		Computation<?> choice = new Switch(decision, List.of()) {
			@Override
			public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
				prepared.incrementAndGet();
			}
		};

		for (int i = 0; i < 16; i++) {
			choice = new Switch(decision, List.of(choice, choice));
		}

		choice.prepareScope(MemoryDataArgumentMap.create(null, null), new DefaultKernelStructureContext());
		Assert.assertEquals(2, prepared.get());
	}
}
