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

package org.almostrealism.hardware.mem;

/**
 * The garbage collections a memory provider requests to reclaim unreachable memory, shared by
 * every thread that needs one at the same time.
 *
 * <p>A pass runs the collection it was created with and then waits for the releases that
 * collection causes. Only one pass runs at a time: a thread that asks for a pass while another
 * is running {@link #join(long) joins} it and returns when it completes, so that concurrent
 * reclaimers do not multiply the number of full collections requested. A thread that needs a
 * pass to follow memory it released just now asks for the {@link #next(long) next} one
 * instead.</p>
 *
 * @see HardwareMemoryProvider
 */
class CollectionPasses {
	/** The collection each pass runs. */
	private final Runnable collect;

	/** Guards {@link #running} and {@link #completed}, and is waited on by joining threads. */
	private final Object lock = new Object();

	/** Whether a thread is currently running a pass. */
	private boolean running;

	/** How many passes have completed; lets a joining thread see its pass finish. */
	private long completed;

	/**
	 * Creates the passes of one provider.
	 *
	 * @param collect the collection each pass runs
	 */
	CollectionPasses(Runnable collect) {
		this.collect = collect;
	}

	/**
	 * Waits for one pass. When another thread is already running a pass, this joins it and
	 * returns when it completes rather than starting another; otherwise this thread runs the
	 * collection and then sleeps for {@code waitMs}.
	 *
	 * <p>A joined pass may have started before memory released just now became unreachable. A
	 * caller that retries after every pass finds such a release in the next one; requiring a fresh
	 * pass instead would make callers arriving at different times alternate passes rather than
	 * share them.</p>
	 *
	 * @param waitMs how long a pass this thread runs waits for releases after collecting
	 * @return {@code false} if the thread was interrupted while waiting
	 */
	boolean join(long waitMs) {
		synchronized (lock) {
			if (running) return awaitCurrent();
			running = true;
		}

		try {
			collect.run();
			Thread.sleep(waitMs);
			return true;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		} finally {
			synchronized (lock) {
				running = false;
				completed++;
				lock.notifyAll();
			}
		}
	}

	/**
	 * Waits for one pass that starts after this call: a pass already running is allowed to finish,
	 * and the next is then run or joined. It is for a caller that must not count a collection
	 * made before memory it released just now became unreachable.
	 *
	 * @param waitMs how long a pass this thread runs waits for releases after collecting
	 * @return {@code false} if the thread was interrupted while waiting
	 */
	boolean next(long waitMs) {
		return awaitCurrent() && join(waitMs);
	}

	/**
	 * Returns how many passes have completed.
	 *
	 * @return the completed passes
	 */
	long getCompleted() {
		synchronized (lock) {
			return completed;
		}
	}

	/**
	 * Waits for the pass that is running now, if there is one, to complete.
	 *
	 * @return {@code false} if the thread was interrupted while waiting
	 */
	private boolean awaitCurrent() {
		synchronized (lock) {
			long pass = completed;

			try {
				while (running && completed == pass) {
					lock.wait();
				}

				return true;
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return false;
			}
		}
	}
}
