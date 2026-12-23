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

package org.almostrealism.util;

import com.sun.management.GarbageCollectionNotificationInfo;

import javax.management.ListenerNotFoundException;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The heap high-water marks of a period of this JVM's execution, from its opening to
 * {@link #close()}.
 *
 * <p>Two figures are kept, because neither alone describes the peak reliably:</p>
 * <ul>
 *   <li>{@link #getPeakUsedBytes()}: the sum over the heap memory pools of each pool's peak
 *       usage, which the pools record continuously. It includes garbage not yet collected, so it
 *       depends on when the collector happened to run, and since the pools may peak at different
 *       times the sum can exceed the heap that was ever in use at one moment.</li>
 *   <li>{@link #getPeakLiveBytes()}: the largest heap occupancy left by any garbage collection
 *       during the period. That is reachable data, but it is only sampled when a collection runs,
 *       so a short period with no collection reports nothing ({@link #getCollections()} is then
 *       zero).</li>
 * </ul>
 *
 * <p>Opening the period requests a garbage collection, so that the period starts from a
 * settled heap. The mark registers itself as the {@link NotificationListener} of every collector
 * that emits notifications, and removes itself again on {@link #close()}.</p>
 */
public class HeapHighWaterMark implements AutoCloseable, NotificationListener {
	/** The heap memory pools of this JVM. */
	private final List<MemoryPoolMXBean> pools;

	/** Names of the heap memory pools, used to sum only heap usage in collection notifications. */
	private final Set<String> poolNames;

	/** The collectors this mark listens to, with the listener registered on each. */
	private final List<NotificationEmitter> emitters;

	/** Largest heap occupancy after a collection during the period. */
	private final AtomicLong peakLive;

	/** Number of collections during the period. */
	private final AtomicLong collections;

	/** Sum of the peak usage of the heap pools, recorded at {@link #close()}. */
	private long peakUsed;

	/**
	 * Starts a period: settles the heap, resets the peak usage of every heap pool and starts listening for
	 * collections.
	 */
	public HeapHighWaterMark() {
		this.pools = new ArrayList<>();
		this.poolNames = new HashSet<>();
		this.emitters = new ArrayList<>();
		this.peakLive = new AtomicLong();
		this.collections = new AtomicLong();

		System.gc();

		for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
			if (pool.getType() != MemoryType.HEAP) continue;
			pool.resetPeakUsage();
			pools.add(pool);
			poolNames.add(pool.getName());
		}

		for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
			if (gc instanceof NotificationEmitter) {
				((NotificationEmitter) gc).addNotificationListener(this, null, null);
				emitters.add((NotificationEmitter) gc);
			}
		}
	}

	/**
	 * Records the heap occupancy left by one garbage collection: the usage after the collection of
	 * the heap pools only, since a notification also reports non-heap pools such as metaspace.
	 *
	 * @param notification the collector's notification
	 * @param handback     unused
	 */
	@Override
	public void handleNotification(Notification notification, Object handback) {
		if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
			return;
		}

		GarbageCollectionNotificationInfo info =
				GarbageCollectionNotificationInfo.from((CompositeData) notification.getUserData());
		long used = 0;
		for (Map.Entry<String, MemoryUsage> usage : info.getGcInfo().getMemoryUsageAfterGc().entrySet()) {
			if (poolNames.contains(usage.getKey())) used += usage.getValue().getUsed();
		}

		collections.incrementAndGet();
		peakLive.accumulateAndGet(used, Math::max);
	}

	/**
	 * Returns the sum of the peak usage of every heap pool during the period.
	 *
	 * @return bytes
	 */
	public long getPeakUsedBytes() { return peakUsed; }

	/**
	 * Returns the largest heap occupancy any collection left during the period, or zero if no
	 * collection ran. Collections the JVM performs in the background are included.
	 *
	 * @return bytes
	 */
	public long getPeakLiveBytes() { return peakLive.get(); }

	/**
	 * Returns the number of garbage collections during the period.
	 *
	 * @return the count
	 */
	public long getCollections() { return collections.get(); }

	/**
	 * Ends the period: records the peak usage of the heap pools and stops listening for
	 * collections.
	 */
	@Override
	public void close() {
		peakUsed = pools.stream().mapToLong(p -> p.getPeakUsage().getUsed()).sum();

		for (NotificationEmitter emitter : emitters) {
			try {
				emitter.removeNotificationListener(this);
			} catch (ListenerNotFoundException e) {
				// Already removed; nothing remains registered.
			}
		}
	}
}
