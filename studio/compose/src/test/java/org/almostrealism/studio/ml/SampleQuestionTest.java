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

package org.almostrealism.studio.ml;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests the parts of {@link SampleQuestion} that do not need a captioner checkpoint: the number
 * of samples a question may be about, how much of each is heard, and the command line's rejection of malformed options
 * before any checkpoint is loaded.
 */
public class SampleQuestionTest extends TestSuiteBase {

	/** A question keeps its text and its samples in the order given. */
	@Test(timeout = 60000)
	public void questionKeepsSamplesInOrder() {
		SampleQuestion question = new SampleQuestion("Which is louder?",
				List.of(new File("b.wav"), new File("a.wav")));
		Assert.assertEquals("Which is louder?", question.getQuestion());
		Assert.assertEquals(List.of(new File("b.wav"), new File("a.wav")), question.getSamples());
	}

	/** A question about no sample, or about more than two, is refused. */
	@Test(timeout = 60000)
	public void questionNeedsOneOrTwoSamples() {
		for (List<File> samples : List.of(List.<File>of(),
				List.of(new File("a.wav"), new File("b.wav"), new File("c.wav")))) {
			try {
				new SampleQuestion("Which is louder?", samples);
				Assert.fail("A question about " + samples.size() + " samples was accepted");
			} catch (IllegalArgumentException expected) {
				Assert.assertEquals("A question is about one to 2 samples, not " + samples.size(),
						expected.getMessage());
			}
		}
	}

	/**
	 * A sample is heard for the same length alone as beside another: one of the two equal shares of
	 * the longest clip. A shorter sample is heard whole.
	 */
	@Test(timeout = 60000)
	public void aSampleIsHeardForItsShareWhateverTheirNumber() throws IOException {
		int rate = 16000;
		File file = File.createTempFile("sample-question", ".wav");
		WaveData audio = new WaveData(1, 3 * rate, rate);
		List<WaveData> loaded = new ArrayList<>();
		try {
			Assert.assertTrue(audio.save(file));
			for (List<File> samples : List.of(List.of(file), List.of(file, file))) {
				SampleQuestion question = new SampleQuestion("Which is louder?", samples);
				List<PackedCollection> clips = question.clips(rate, 4 * rate, loaded);
				Assert.assertEquals(samples.size(), clips.size());
				for (PackedCollection clip : clips) {
					Assert.assertEquals(2 * rate, clip.getShape().getTotalSize());
				}
			}

			PackedCollection whole = new SampleQuestion(null, List.of(file)).clips(rate, 8 * rate, loaded).get(0);
			Assert.assertEquals(3 * rate, whole.getShape().getTotalSize());
		} finally {
			Destroyable.destroy(loaded);
			audio.destroy();
			Files.deleteIfExists(file.toPath());
		}
	}

	/** An option without a value, or an unknown option, is rejected before any checkpoint is loaded. */
	@Test(timeout = 60000)
	public void mainRejectsMalformedOptions() throws IOException {
		assertMainRejects("Option --tokens has no value",
				"checkpoint", "Which is louder?", "a.wav", "--tokens");
		assertMainRejects("Unknown option --count",
				"checkpoint", "Which is louder?", "a.wav", "b.wav", "--count", "3");
		assertMainRejects("A question is about one to 2 samples, not 3",
				"checkpoint", "Which is louder?", "a.wav", "b.wav", "c.wav");
	}

	/**
	 * Asserts that {@link SampleQuestion#main(String[])} rejects its arguments with an
	 * {@link IllegalArgumentException} of the given message.
	 *
	 * @param message the message expected
	 * @param args    the command line
	 * @throws IOException if the command unexpectedly reaches the checkpoint and fails to read it
	 */
	private static void assertMainRejects(String message, String... args) throws IOException {
		try {
			SampleQuestion.main(args);
		} catch (IllegalArgumentException e) {
			Assert.assertEquals(message, e.getMessage());
			return;
		}

		Assert.fail("SampleQuestion accepted " + String.join(" ", args));
	}
}
