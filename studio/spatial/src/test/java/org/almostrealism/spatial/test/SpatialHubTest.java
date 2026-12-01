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

package org.almostrealism.spatial.test;

import org.almostrealism.spatial.SoundData;
import org.almostrealism.spatial.SoundDataHub;
import org.almostrealism.spatial.SoundDataListener;
import org.almostrealism.spatial.SpatialData;
import org.almostrealism.spatial.SpatialDataHub;
import org.almostrealism.spatial.SpatialDataListener;
import org.almostrealism.spatial.SpatialSelectionListener;
import org.almostrealism.spatial.SpatialTimeseries;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Behavioral tests for the publish/subscribe hubs {@link SpatialDataHub} and
 * {@link SoundDataHub}, and the {@link SoundDataListener} factory and defaults.
 *
 * <p>These tests use the directly-constructed (synchronous) hubs so that
 * notifications are observed on the calling thread; the asynchronous proxy
 * returned by {@code getCurrent()} is only exercised where its synchronous
 * contract (singleton identity) is deterministic.</p>
 */
public class SpatialHubTest extends TestSuiteBase {

	/**
	 * A recording {@link SpatialDataListener} capturing the most recent event.
	 */
	private static final class RecordingDataListener implements SpatialDataListener<StubSpatialTimeseries> {
		/** The most recently published payload. */
		private SpatialData<StubSpatialTimeseries> lastPublished;
		/** The most recent scan time, or null if scan was never called. */
		private Double lastScan;

		@Override
		public void published(SpatialData<StubSpatialTimeseries> data) { this.lastPublished = data; }

		@Override
		public void scan(double time) { this.lastScan = time; }
	}

	/**
	 * {@link SpatialDataHub} forwards publish and scan events to a registered
	 * data listener and stops once it is removed.
	 */
	@Test(timeout = 30000)
	public void spatialDataHubPublishScanAndRemove() {
		SpatialDataHub hub = new SpatialDataHub();
		RecordingDataListener listener = new RecordingDataListener();
		hub.addDataListener(listener);

		StubSpatialTimeseries ts = new StubSpatialTimeseries("k");
		SpatialData<StubSpatialTimeseries> data = new SpatialData<>(2, ts);
		hub.publish(data);
		Assert.assertSame(data, listener.lastPublished);

		hub.scan(12.5);
		Assert.assertEquals(12.5, listener.lastScan, 1e-9);

		hub.removeDataListener(listener);
		listener.lastPublished = null;
		hub.publish(new SpatialData<>(9, ts));
		Assert.assertNull("removed listener must not be notified", listener.lastPublished);
	}

	/**
	 * {@link SpatialDataHub#unpublish(int)} publishes a payload carrying the
	 * requested index and a null timeseries.
	 */
	@Test(timeout = 30000)
	public void spatialDataHubUnpublishSignalsNullTimeseries() {
		SpatialDataHub hub = new SpatialDataHub();
		RecordingDataListener listener = new RecordingDataListener();
		hub.addDataListener(listener);

		hub.unpublish(7);
		Assert.assertNotNull(listener.lastPublished);
		Assert.assertEquals(7, listener.lastPublished.getIndex());
		Assert.assertNull(listener.lastPublished.getTimeseries());
	}

	/**
	 * {@link SpatialDataHub#selected} invokes selection listeners, and a listener
	 * that throws does not prevent a later listener from being notified.
	 */
	@Test(timeout = 30000)
	public void spatialDataHubSelectedSwallowsListenerFailure() {
		SpatialDataHub hub = new SpatialDataHub();
		AtomicReference<SpatialTimeseries> received = new AtomicReference<>();

		SpatialSelectionListener<StubSpatialTimeseries> throwing = info -> {
			throw new IllegalStateException("listener failure");
		};
		SpatialSelectionListener<StubSpatialTimeseries> recording = received::set;
		hub.addSelectionListener(throwing);
		hub.addSelectionListener(recording);

		StubSpatialTimeseries ts = new StubSpatialTimeseries("sel");
		hub.selected(ts);
		Assert.assertSame("later listener still runs despite earlier failure",
				ts, received.get());

		hub.removeSelectionListener(recording);
		received.set(null);
		hub.selected(ts);
		Assert.assertNull(received.get());
	}

	/**
	 * A {@link SpatialDataListener} that implements only {@code published} still
	 * receives publications, and the hub's {@code scan} reaches it through the
	 * no-op default without error.
	 */
	@Test(timeout = 30000)
	public void spatialDataHubScanUsesListenerDefault() {
		SpatialDataHub hub = new SpatialDataHub();
		AtomicReference<SpatialData<StubSpatialTimeseries>> received = new AtomicReference<>();
		SpatialDataListener<StubSpatialTimeseries> publishOnly = received::set;
		hub.addDataListener(publishOnly);

		hub.scan(3.0);
		Assert.assertNull("default scan is a no-op", received.get());

		SpatialData<StubSpatialTimeseries> data = new SpatialData<>(1, new StubSpatialTimeseries("k"));
		hub.publish(data);
		Assert.assertSame(data, received.get());
	}

	/**
	 * {@link SpatialDataHub#getCurrent()} returns a stable singleton instance.
	 */
	@Test(timeout = 30000)
	public void spatialDataHubCurrentIsSingleton() {
		SpatialDataHub current = SpatialDataHub.getCurrent();
		Assert.assertNotNull(current);
		Assert.assertSame(current, SpatialDataHub.getCurrent());
	}

	/**
	 * A recording {@link SoundDataListener} tracking which callbacks fired.
	 */
	private static final class RecordingSoundListener implements SoundDataListener {
		/** The most recently selected sound data. */
		private SoundData selected;
		/** The index of the most recent publication, or -1 if none. */
		private int publishedIndex = -1;
		/** The most recently published sound data. */
		private SoundData published;
		/** The most recent channel name list. */
		private List<String> channels;
		/** The most recently set play mode. */
		private SoundDataListener.PlayMode mode;
		/** The number of play() calls received. */
		private final AtomicInteger plays = new AtomicInteger();
		/** The number of pause() calls received. */
		private final AtomicInteger pauses = new AtomicInteger();
		/** The number of togglePlay() calls received. */
		private final AtomicInteger toggles = new AtomicInteger();
		/** The most recent seek time, or null if seek was never called. */
		private Double seekTime;

		@Override
		public void updatedChannels(List<String> channelNames) { this.channels = channelNames; }

		@Override
		public void selected(SoundData d) { this.selected = d; }

		@Override
		public void published(int index, SoundData d) {
			this.publishedIndex = index;
			this.published = d;
		}

		@Override
		public void setPlayMode(PlayMode mode) { this.mode = mode; }

		@Override
		public void play() { plays.incrementAndGet(); }

		@Override
		public void pause() { pauses.incrementAndGet(); }

		@Override
		public void seek(double time) { this.seekTime = time; }

		@Override
		public void togglePlay() { toggles.incrementAndGet(); }
	}

	/**
	 * The synchronous {@link SoundDataHub} dispatches every event type to a
	 * registered listener and records the last play mode set.
	 */
	@Test(timeout = 30000)
	public void soundDataHubDispatchesEvents() {
		SoundDataHub hub = new SoundDataHub();
		RecordingSoundListener listener = new RecordingSoundListener();
		hub.addListener(listener);

		SoundData selected = new SoundData("/a.wav");
		hub.selected(selected);
		Assert.assertSame(selected, listener.selected);

		SoundData published = new SoundData("/b.wav");
		hub.published(4, published);
		Assert.assertEquals(4, listener.publishedIndex);
		Assert.assertSame(published, listener.published);

		List<String> channels = List.of("left", "right");
		hub.updateChannels(channels);
		Assert.assertEquals(channels, listener.channels);

		hub.setPlayMode(SoundDataListener.PlayMode.SELECTED);
		Assert.assertEquals(SoundDataListener.PlayMode.SELECTED, listener.mode);
		Assert.assertEquals(SoundDataListener.PlayMode.SELECTED, hub.getPlayMode());

		hub.play();
		hub.pause();
		hub.togglePlay();
		hub.seek(42.0);
		Assert.assertEquals(1, listener.plays.get());
		Assert.assertEquals(1, listener.pauses.get());
		Assert.assertEquals(1, listener.toggles.get());
		Assert.assertEquals(42.0, listener.seekTime, 1e-9);
	}

	/**
	 * {@link SoundDataHub#addListener(SoundDataListener)} rejects null, and a
	 * removed listener stops receiving events.
	 */
	@Test(timeout = 30000)
	public void soundDataHubRejectsNullAndRemoves() {
		SoundDataHub hub = new SoundDataHub();
		try {
			hub.addListener(null);
			Assert.fail("null listener should be rejected");
		} catch (IllegalArgumentException expected) {
			// expected
		}

		RecordingSoundListener listener = new RecordingSoundListener();
		hub.addListener(listener);
		hub.removeListener(listener);
		hub.selected(new SoundData("/c.wav"));
		Assert.assertNull("removed listener must not be notified", listener.selected);
	}

	/**
	 * {@link SoundDataListener#onSelected} forwards selection to the consumer and
	 * leaves the default callbacks as harmless no-ops.
	 */
	@Test(timeout = 30000)
	public void soundDataListenerOnSelectedFactory() {
		AtomicReference<SoundData> captured = new AtomicReference<>();
		SoundDataListener listener = SoundDataListener.onSelected(captured::set);

		SoundData data = new SoundData("/d.wav");
		listener.selected(data);
		Assert.assertSame(data, captured.get());

		// Default/no-op methods must not throw and must not affect selection.
		listener.published(0, new SoundData("/e.wav"));
		listener.updatedChannels(List.of("mono"));
		listener.setPlayMode(SoundDataListener.PlayMode.ALL);
		listener.play();
		listener.pause();
		listener.seek(1.0);
		listener.togglePlay();
		Assert.assertSame(data, captured.get());
	}

	/**
	 * The {@code getCurrent()} proxy delivers every event through its executor to
	 * the underlying singleton's listeners, and {@code getPlayMode()} reads the
	 * mode back synchronously.
	 */
	@Test(timeout = 30000)
	public void soundDataHubCurrentDispatchesAsynchronously() throws InterruptedException {
		SoundDataHub hub = SoundDataHub.getCurrent();

		CountDownLatch latch = new CountDownLatch(8);
		AtomicReference<SoundData> selectedRef = new AtomicReference<>();
		AtomicInteger publishedIndex = new AtomicInteger(-1);

		SoundDataListener listener = new SoundDataListener() {
			@Override
			public void selected(SoundData d) { selectedRef.set(d); latch.countDown(); }

			@Override
			public void published(int index, SoundData d) { publishedIndex.set(index); latch.countDown(); }

			@Override
			public void updatedChannels(List<String> channelNames) { latch.countDown(); }

			@Override
			public void setPlayMode(PlayMode mode) { latch.countDown(); }

			@Override
			public void play() { latch.countDown(); }

			@Override
			public void pause() { latch.countDown(); }

			@Override
			public void seek(double time) { latch.countDown(); }

			@Override
			public void togglePlay() { latch.countDown(); }
		};

		hub.addListener(listener);
		try {
			SoundData data = new SoundData("/async.wav");
			hub.selected(data);
			hub.published(1, new SoundData("/async-published.wav"));
			hub.updateChannels(List.of("c"));
			hub.setPlayMode(SoundDataListener.PlayMode.ALL);
			hub.play();
			hub.pause();
			hub.seek(5.0);
			hub.togglePlay();

			Assert.assertTrue("all async callbacks should run",
					latch.await(10, TimeUnit.SECONDS));
			Assert.assertSame(data, selectedRef.get());
			Assert.assertEquals(1, publishedIndex.get());
			Assert.assertEquals(SoundDataListener.PlayMode.ALL, hub.getPlayMode());
		} finally {
			hub.removeListener(listener);
		}
	}

	/**
	 * The {@code getCurrent()} proxy delivers callbacks on a daemon thread other
	 * than the caller's, so the hub's executor never keeps the JVM alive.
	 */
	@Test(timeout = 30000)
	public void soundDataHubCurrentUsesDaemonThread() throws InterruptedException {
		SoundDataHub hub = SoundDataHub.getCurrent();

		CountDownLatch latch = new CountDownLatch(1);
		AtomicReference<Thread> callbackThread = new AtomicReference<>();
		SoundDataListener listener = SoundDataListener.onSelected(d -> {
			callbackThread.set(Thread.currentThread());
			latch.countDown();
		});

		hub.addListener(listener);
		try {
			hub.selected(new SoundData("/daemon.wav"));
			Assert.assertTrue("async callback should run", latch.await(10, TimeUnit.SECONDS));
			Assert.assertNotSame(Thread.currentThread(), callbackThread.get());
			Assert.assertTrue("hub executor thread must be a daemon",
					callbackThread.get().isDaemon());
		} finally {
			hub.removeListener(listener);
		}
	}

	/**
	 * {@link SoundDataListener.PlayMode} exposes exactly the two documented modes.
	 */
	@Test(timeout = 30000)
	public void playModeValues() {
		Assert.assertEquals(2, SoundDataListener.PlayMode.values().length);
		Assert.assertEquals(SoundDataListener.PlayMode.ALL,
				SoundDataListener.PlayMode.valueOf("ALL"));
		Assert.assertEquals(SoundDataListener.PlayMode.SELECTED,
				SoundDataListener.PlayMode.valueOf("SELECTED"));
	}
}
