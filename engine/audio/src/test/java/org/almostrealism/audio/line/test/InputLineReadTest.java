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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.audio.line.BufferDefaults;
import org.almostrealism.audio.line.DelegatedAudioLine;
import org.almostrealism.audio.line.InputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

		// Releasing the previous line's operation leaves the destination they share usable
		delegated.setInputDelegate(new OperationOnlyLine(-0.25, 0.125));
		read.run();
		assertEquals(-0.25, destination.toDouble(0));
		assertEquals(0.125, destination.toDouble(1));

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

	/**
	 * The operation of an input delegate is destroyed once when the delegate is replaced or
	 * removed, or when the operation that runs it is destroyed, and not before.
	 */
	@Test(timeout = 30000)
	public void delegatedReadReleasesTheOperationsItCompiled() {
		TrackedLine first = new TrackedLine();
		TrackedLine second = new TrackedLine();
		DelegatedAudioLine delegated = new DelegatedAudioLine(first, null, BufferDefaults.defaultBufferSize);

		OperationList operations = new OperationList("Delegated Read");
		operations.add(delegated.read(p(new PackedCollection(2))));
		operations.add(() -> () -> { });
		Runnable read = operations.get();

		read.run();
		read.run();
		Assert.assertEquals("An operation in use is kept", 0, first.destroyed);

		delegated.setInputDelegate(second);
		read.run();
		Assert.assertEquals("The replaced operation is released", 1, first.destroyed);
		Assert.assertEquals(0, second.destroyed);

		delegated.setInputDelegate(null);
		read.run();
		Assert.assertEquals("The removed operation is released", 1, second.destroyed);

		delegated.setInputDelegate(first);
		read.run();
		Assert.assertEquals(1, first.destroyed);

		Destroyable.destroy(read);
		Assert.assertEquals("Destroying the composed operation releases the last one", 2, first.destroyed);

		Destroyable.destroy(read);
		Assert.assertEquals(2, first.destroyed);
		Assert.assertEquals(1, second.destroyed);
	}

	/** When the operation of a new delegate cannot be compiled, the previous one is not released. */
	@Test(timeout = 30000)
	public void failedReplacementKeepsThePreviousOperation() {
		TrackedLine line = new TrackedLine();
		DelegatedAudioLine delegated = new DelegatedAudioLine(line, null, BufferDefaults.defaultBufferSize);
		Runnable read = delegated.read(p(new PackedCollection(2))).get();

		delegated.setInputDelegate(new InputLine() {
			@Override
			public Supplier<Runnable> read(Producer<PackedCollection> destination) {
				throw new IllegalStateException("cannot be read");
			}
		});
		Assert.assertThrows(IllegalStateException.class, read::run);
		Assert.assertEquals(0, line.destroyed);

		delegated.setInputDelegate(line);
		read.run();
		Assert.assertEquals("The previous operation is still in use", 1, line.compiled);
		Assert.assertEquals(1, line.ran.getCount());
	}

	/** A thread that runs the operation repeatedly follows delegates set by another thread. */
	@Test(timeout = 30000)
	public void delegateSetByAnotherThreadIsRead() throws InterruptedException {
		TrackedLine first = new TrackedLine();
		TrackedLine second = new TrackedLine();
		DelegatedAudioLine delegated = new DelegatedAudioLine();
		Runnable read = delegated.read(p(new PackedCollection(2))).get();

		AtomicBoolean stopped = new AtomicBoolean();
		Thread reader = new Thread(() -> {
			while (!stopped.get()) read.run();
		}, "InputLineReadTest reader");
		reader.start();

		try {
			delegated.setInputDelegate(first);
			Assert.assertTrue("The first delegate is read", first.ran.await(10, TimeUnit.SECONDS));
			delegated.setInputDelegate(second);
			Assert.assertTrue("Its replacement is read", second.ran.await(10, TimeUnit.SECONDS));
		} finally {
			stopped.set(true);
			reader.join(10000);
		}

		Assert.assertFalse("The reader ended", reader.isAlive());
		Assert.assertEquals(1, first.destroyed);
		Assert.assertEquals(0, second.destroyed);
	}

	/** A line whose operation does nothing but record when it is compiled, run and destroyed. */
	private static class TrackedLine implements InputLine {
		/** Reaches zero once an operation of this line has been run twice. */
		private final CountDownLatch ran = new CountDownLatch(2);

		/** How many operations of this line were compiled, and how many were destroyed. */
		private int compiled, destroyed;

		@Override
		public Supplier<Runnable> read(Producer<PackedCollection> destination) {
			return () -> {
				compiled++;
				return new TrackedRead();
			};
		}

		/** The recording operation of a {@link TrackedLine}. */
		private class TrackedRead implements Runnable, Destroyable {
			@Override
			public void run() { ran.countDown(); }

			@Override
			public void destroy() {
				destroyed++;
				Destroyable.super.destroy();
			}
		}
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
