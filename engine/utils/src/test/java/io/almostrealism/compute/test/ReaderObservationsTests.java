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

package io.almostrealism.compute.test;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessReaders;
import io.almostrealism.compute.ReaderObservations;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks how {@link ReaderObservations} record the answers of
 * {@link ProcessReaders#hasSingleReader(Process)} and decide whether a later pass agrees with
 * them.
 *
 * <p>The graphs are built over a reduction {@code total} of an input {@code x}: in the
 * consumer {@code x * total} the reduction has one reader, and in the shared graph
 * {@code x * total + x / total} it has two.</p>
 */
public class ReaderObservationsTests extends TestSuiteBase {
	/** The input of every graph. */
	private final PackedCollection x = new PackedCollection(shape(4, 3, 1));

	/** The reduction whose reader count differs between the graphs. */
	private final CollectionProducer total = cp(x).sum(1).reshape(4, 1, 1);

	/** The graph in which {@link #total} has one reader. */
	private final CollectionProducer consumer = cp(x).multiply(total);

	/** The graph in which {@link #total} has two readers. */
	private final CollectionProducer shared = consumer.add(cp(x).divide(total));

	/** Returns the reader counts of a pass that starts at the given root. */
	private ProcessReaders readersOf(CollectionProducer root) {
		return ProcessReaders.of(Process.asProcess(root));
	}

	/** Returns observations of the given reader counts holding their answer for {@link #total}. */
	private ReaderObservations observeTotal(ProcessReaders readers) {
		try (ReaderObservations observations = readers.observe()) {
			readers.hasSingleReader(Process.asProcess(total));
			return observations;
		}
	}

	/** The graphs give {@link #total} the reader counts the tests below rely on. */
	@Test(timeout = 60000)
	public void readerCountsOfTheGraphs() {
		Assert.assertTrue(readersOf(consumer).hasSingleReader(Process.asProcess(total)));
		Assert.assertFalse(readersOf(shared).hasSingleReader(Process.asProcess(total)));
		Assert.assertTrue(readersOf(consumer).isKnown());
		Assert.assertFalse(ProcessReaders.unknown().isKnown());
	}

	/** A pass that gives the same answer agrees, and one that gives another answer does not. */
	@Test(timeout = 60000)
	public void agreeOnlyWithTheSameAnswers() {
		ReaderObservations single = observeTotal(readersOf(consumer));
		Assert.assertTrue(single.agreeWith(readersOf(consumer)));
		Assert.assertFalse(single.agreeWith(readersOf(shared)));

		ReaderObservations several = observeTotal(readersOf(shared));
		Assert.assertTrue(several.agreeWith(readersOf(shared)));
		Assert.assertFalse(several.agreeWith(readersOf(consumer)));
	}

	/**
	 * Observations of counts that cover a graph never agree with a pass that covers none,
	 * even though both answer that {@link #total} does not have a single reader, and the
	 * other way around.
	 */
	@Test(timeout = 60000)
	public void knownAndUnknownCountsDoNotAgree() {
		Assert.assertFalse(ProcessReaders.unknown().hasSingleReader(Process.asProcess(total)));

		ReaderObservations known = observeTotal(readersOf(shared));
		Assert.assertFalse(known.agreeWith(ProcessReaders.unknown()));

		ReaderObservations unknown = observeTotal(ProcessReaders.unknown());
		Assert.assertFalse(unknown.agreeWith(readersOf(shared)));
		Assert.assertTrue(unknown.agreeWith(ProcessReaders.unknown()));
	}

	/** Observations that recorded nothing agree with every pass, known or not. */
	@Test(timeout = 60000)
	public void emptyObservationsAgreeWithEveryPass() {
		ReaderObservations empty;
		try (ReaderObservations observations = readersOf(consumer).observe()) {
			empty = observations;
		}

		Assert.assertTrue(empty.agreeWith(readersOf(consumer)));
		Assert.assertTrue(empty.agreeWith(readersOf(shared)));
		Assert.assertTrue(empty.agreeWith(ProcessReaders.unknown()));
	}

	/** Closing nested observations adds what they observed to the ones that enclose them. */
	@Test(timeout = 60000)
	public void nestedObservationsAppendToEnclosing() {
		ProcessReaders readers = readersOf(shared);
		ReaderObservations outer;

		try (ReaderObservations enclosing = readers.observe()) {
			outer = enclosing;
			try (ReaderObservations inner = readers.observe()) {
				readers.hasSingleReader(Process.asProcess(total));
			}
		}

		Assert.assertTrue(outer.agreeWith(readersOf(shared)));
		Assert.assertFalse(outer.agreeWith(readersOf(consumer)));
	}

	/**
	 * An answer about an optimized copy, including a copy of a copy, is recorded for the
	 * process the copies replace, so that a later pass over the original graph, which knows
	 * nothing of the copies, can agree with it.
	 */
	@Test(timeout = 60000)
	public void answersAboutCopiesAreRecordedForTheOriginal() {
		ProcessReaders readers = readersOf(consumer);
		Process<?, ?> copy = Process.asProcess(cp(x).sum(1).reshape(4, 1, 1));
		Process<?, ?> copyOfCopy = Process.asProcess(cp(x).sum(1).reshape(4, 1, 1));
		readers.recordOptimized(Process.asProcess(total), copy);
		readers.recordOptimized(copy, copyOfCopy);

		ReaderObservations observations;
		try (ReaderObservations open = readers.observe()) {
			observations = open;
			Assert.assertTrue(readers.hasSingleReader(copyOfCopy));
		}

		Assert.assertFalse(readersOf(consumer).hasSingleReader(copyOfCopy));
		Assert.assertTrue(observations.agreeWith(readersOf(consumer)));
		Assert.assertFalse(observations.agreeWith(readersOf(shared)));
	}

	/**
	 * Observations are kept by the reader counts of their pass, so an answer given by the
	 * reader counts of another pass while they are open is not recorded by them.
	 */
	@Test(timeout = 60000)
	public void answersOfAnotherPassAreNotRecorded() {
		ProcessReaders readers = readersOf(consumer);
		ReaderObservations observations;

		try (ReaderObservations open = readers.observe()) {
			observations = open;
			Assert.assertFalse(readersOf(shared).hasSingleReader(Process.asProcess(total)));
		}

		Assert.assertTrue(observations.agreeWith(readersOf(consumer)));
		Assert.assertTrue(observations.agreeWith(readersOf(shared)));
		Assert.assertTrue(observations.agreeWith(ProcessReaders.unknown()));
	}

	/**
	 * Closing observations that are not the innermost open ones is refused, and leaves the
	 * open observations in place so they can still be closed in order.
	 */
	@Test(timeout = 60000)
	public void closingOutOfOrderIsRefused() {
		ProcessReaders readers = readersOf(consumer);
		ReaderObservations outer = readers.observe();
		ReaderObservations inner = readers.observe();

		try {
			outer.close();
			Assert.fail("Closing the enclosing observations first must be refused");
		} catch (IllegalStateException expected) {
			// The open observations are unchanged
		} finally {
			inner.close();
			outer.close();
		}
	}

	/**
	 * When the decisions nested observations cover end in an exception, try-with-resources
	 * closes the observations innermost first: the exception that ended them is the one that
	 * propagates, what the nested ones observed reaches the enclosing ones, and the reader
	 * counts of the pass keep no observations open, so a later answer is recorded by neither.
	 *
	 * <p>The pass is over a graph that, like {@link #shared}, gives {@link #total} two readers,
	 * and also has a quotient with a single reader that {@link #shared} does not contain. An
	 * observation still open when the quotient is asked about would record that answer and no
	 * longer agree with {@link #shared}.</p>
	 */
	@Test(timeout = 60000)
	public void observationsEndedByAnExceptionCloseInOrder() {
		CollectionProducer quotient = cp(x).divide(total);
		ProcessReaders readers = readersOf(consumer.add(quotient));
		IllegalArgumentException failure = new IllegalArgumentException("optimization failed");
		ReaderObservations[] opened = new ReaderObservations[2];

		try (ReaderObservations outer = readers.observe()) {
			opened[0] = outer;
			try (ReaderObservations inner = readers.observe()) {
				opened[1] = inner;
				readers.hasSingleReader(Process.asProcess(total));
				throw failure;
			}
		} catch (IllegalArgumentException e) {
			Assert.assertSame(failure, e);
			Assert.assertEquals(0, e.getSuppressed().length);
		}

		Assert.assertFalse(opened[0].agreeWith(readersOf(consumer)));
		Assert.assertTrue(readers.hasSingleReader(Process.asProcess(quotient)));
		Assert.assertTrue(opened[0].agreeWith(readersOf(shared)));
		Assert.assertTrue(opened[1].agreeWith(readersOf(shared)));
	}

	/**
	 * Closed observations record nothing further, and closing them again does nothing, even
	 * after the reader counts of their pass have opened and closed other observations.
	 */
	@Test(timeout = 60000)
	public void closedObservationsStopRecording() {
		ProcessReaders readers = readersOf(shared);
		ReaderObservations closed = readers.observe();
		closed.close();

		Assert.assertFalse(readers.hasSingleReader(Process.asProcess(total)));
		Assert.assertTrue(closed.agreeWith(readersOf(consumer)));

		ReaderObservations later = readers.observe();
		closed.close();
		readers.hasSingleReader(Process.asProcess(total));
		later.close();

		Assert.assertTrue(closed.agreeWith(readersOf(consumer)));
		Assert.assertFalse(later.agreeWith(readersOf(consumer)));
		Assert.assertTrue(later.agreeWith(readersOf(shared)));
	}
}
