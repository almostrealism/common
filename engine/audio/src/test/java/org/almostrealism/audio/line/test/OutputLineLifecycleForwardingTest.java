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

package org.almostrealism.audio.line.test;

import org.almostrealism.audio.line.DelegatedAudioLine;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.line.OutputLineGroup;
import org.almostrealism.audio.line.SilenceDetectionOutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Checks that {@link OutputLine} implementations which wrap another line
 * forward {@link OutputLine#start()}, {@link OutputLine#stop()} and
 * {@link OutputLine#flush()} to it, so that a scheduler writing through the
 * wrapper (for example {@code BufferedOutputScheduler#suspendAndDiscard()})
 * reaches the queue of the line behind it.
 */
public class OutputLineLifecycleForwardingTest extends TestSuiteBase {

	/** {@link SilenceDetectionOutputLine} forwards the lifecycle to its delegate. */
	@Test(timeout = 30000)
	public void silenceDetectionForwardsLifecycle() {
		assertForwardsLifecycle(SilenceDetectionOutputLine::new);
	}

	/** {@link DelegatedAudioLine} forwards the lifecycle to its output delegate. */
	@Test(timeout = 30000)
	public void delegatedAudioLineForwardsLifecycle() {
		assertForwardsLifecycle(out -> new DelegatedAudioLine(null, out, 1024));
	}

	/** {@link OutputLineGroup} forwards the lifecycle to its members. */
	@Test(timeout = 30000)
	public void outputLineGroupForwardsLifecycle() {
		assertForwardsLifecycle(out -> new OutputLineGroup(List.of(out)));
	}

	/**
	 * Every wrapper forwards {@link OutputLine#reset()} to the line it wraps,
	 * so a device-recovery reset routed through it reaches the hardware line.
	 */
	@Test(timeout = 30000)
	public void wrappersForwardReset() {
		List<Function<OutputLine, OutputLine>> wrappers = List.of(
				SilenceDetectionOutputLine::new,
				out -> new DelegatedAudioLine(null, out, 1024),
				out -> new OutputLineGroup(List.of(out)));

		for (Function<OutputLine, OutputLine> wrap : wrappers) {
			RecordingOutputLine inner = new RecordingOutputLine();
			OutputLine wrapper = wrap.apply(inner);
			wrapper.reset();
			Assert.assertEquals(wrapper.getClass().getSimpleName() + " must forward reset",
					List.of("reset"), inner.calls);
		}
	}

	/**
	 * Wraps a recording line with {@code wrap}, drives the wrapper through
	 * stop, flush and start, and asserts the recording line saw exactly those
	 * calls in that order.
	 *
	 * @param wrap builds the wrapper around the line it is given
	 */
	private static void assertForwardsLifecycle(Function<OutputLine, OutputLine> wrap) {
		RecordingOutputLine inner = new RecordingOutputLine();
		OutputLine wrapper = wrap.apply(inner);

		wrapper.stop();
		wrapper.flush();
		wrapper.start();

		Assert.assertEquals(List.of("stop", "flush", "start"), inner.calls);
	}

	/** An {@link OutputLine} that records the lifecycle calls it receives. */
	private static final class RecordingOutputLine implements OutputLine {
		/** The lifecycle calls received, in order. */
		private final List<String> calls = new ArrayList<>();

		@Override
		public void write(PackedCollection sample) { }

		@Override
		public void start() { calls.add("start"); }

		@Override
		public void stop() { calls.add("stop"); }

		@Override
		public void flush() { calls.add("flush"); }

		@Override
		public void reset() { calls.add("reset"); }
	}
}
