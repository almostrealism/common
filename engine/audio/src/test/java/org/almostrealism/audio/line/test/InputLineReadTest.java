/*
 * Copyright 2027 Michael Murray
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

package org.almostrealism.audio.line.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.audio.line.InputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Checks the two ways an {@link InputLine} can supply audio: an immediate read, which the
 * default {@link InputLine#read(Producer)} uses, or only an operation, in which case the
 * immediate read is refused.
 */
public class InputLineReadTest extends TestSuiteBase {

	/** The operation of a line that implements the immediate read fills the destination with it. */
	@Test(timeout = 30000)
	public void operationUsesTheImmediateRead() {
		InputLine line = new InputLine() {
			@Override
			public void read(PackedCollection sample) { sample.setFrom(0, PackedCollection.of(0.25, -0.5)); }
		};

		PackedCollection destination = new PackedCollection(2);
		line.read(p(destination)).get().run();
		assertEquals(0.25, destination.toDouble(0));
		assertEquals(-0.5, destination.toDouble(1));
	}

	/** A line that only contributes an operation works through it and refuses an immediate read. */
	@Test(timeout = 30000)
	public void operationOnlyLineRefusesTheImmediateRead() {
		InputLine line = new InputLine() {
			@Override
			public Supplier<Runnable> read(Producer<PackedCollection> destination) {
				return a(c(destination).each(), c(0.75, 0.5).each());
			}
		};

		PackedCollection destination = new PackedCollection(2);
		line.read(p(destination)).get().run();
		assertEquals(0.75, destination.toDouble(0));
		assertEquals(0.5, destination.toDouble(1));

		try {
			line.read(destination);
		} catch (UnsupportedOperationException expected) {
			return;
		}

		throw new AssertionError("Expected UnsupportedOperationException");
	}
}
