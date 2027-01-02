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
import org.almostrealism.audio.line.BufferDefaults;
import org.almostrealism.audio.line.DelegatedAudioLine;
import org.almostrealism.audio.line.InputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Checks the two ways an {@link InputLine} can supply audio: an immediate read, which the
 * default {@link InputLine#read(Producer)} uses, or only an operation, in which case the
 * immediate read is refused. Also checks that a {@link DelegatedAudioLine} passes both on.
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
		InputLine line = new OperationOnlyLine(0.75, 0.5);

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

	/** A {@link DelegatedAudioLine} forwards the operation of a delegate that has no immediate read. */
	@Test(timeout = 30000)
	public void delegatedLineForwardsTheOperation() {
		OperationOnlyLine line = new OperationOnlyLine(0.75, 0.5);
		DelegatedAudioLine delegated = new DelegatedAudioLine(line, null, BufferDefaults.defaultBufferSize);

		PackedCollection destination = new PackedCollection(2);
		Runnable read = delegated.read(p(destination)).get();
		Assert.assertEquals("Compiled before the first run", 1, line.reads);

		for (int i = 0; i < 3; i++) {
			destination.setFrom(0, PackedCollection.of(0.0, 0.0));
			read.run();
			assertEquals(0.75, destination.toDouble(0));
			assertEquals(0.5, destination.toDouble(1));
		}

		Assert.assertEquals("Compiled once for every run", 1, line.reads);
	}

	/**
	 * An operation obtained from a {@link DelegatedAudioLine} before it has an input delegate
	 * follows the delegate as it is set, replaced (by either kind of line) and removed.
	 */
	@Test(timeout = 30000)
	public void delegatedOperationFollowsTheInputDelegate() {
		DelegatedAudioLine delegated = new DelegatedAudioLine();
		PackedCollection destination = PackedCollection.of(0.1, 0.2);
		Runnable read = delegated.read(p(destination)).get();

		read.run();
		assertEquals(0.1, destination.toDouble(0));
		assertEquals(0.2, destination.toDouble(1));

		delegated.setInputDelegate(new OperationOnlyLine(0.75, 0.5));
		read.run();
		assertEquals(0.75, destination.toDouble(0));
		assertEquals(0.5, destination.toDouble(1));

		delegated.setInputDelegate(new InputLine() {
			@Override
			public void read(PackedCollection sample) { sample.setFrom(0, PackedCollection.of(0.25, -0.5)); }
		});
		read.run();
		assertEquals(0.25, destination.toDouble(0));
		assertEquals(-0.5, destination.toDouble(1));

		delegated.setInputDelegate(null);
		destination.setFrom(0, PackedCollection.of(0.3, 0.4));
		read.run();
		assertEquals(0.3, destination.toDouble(0));
		assertEquals(0.4, destination.toDouble(1));
	}

	/** A line that assigns two fixed values in its operation and has no immediate read. */
	private class OperationOnlyLine implements InputLine {
		/** The values assigned by every run of the operation. */
		private final double first, second;

		/** How many operations this line has been asked for. */
		private int reads;

		/**
		 * Creates a line that reads the given values.
		 *
		 * @param first  the first sample
		 * @param second the second sample
		 */
		private OperationOnlyLine(double first, double second) {
			this.first = first;
			this.second = second;
		}

		@Override
		public Supplier<Runnable> read(Producer<PackedCollection> destination) {
			reads++;
			return a(c(destination).each(), c(first, second).each());
		}
	}
}
