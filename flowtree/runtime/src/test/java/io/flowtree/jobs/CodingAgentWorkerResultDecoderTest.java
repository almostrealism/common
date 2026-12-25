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

package io.flowtree.jobs;

import io.flowtree.node.WorkerResult;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Exercises {@link CodingAgentWorkerResultDecoder} through the platform's
 * {@link WorkerResult#parseLine(String)}, which finds it through its service registration:
 * the result line an earlier coding-agent worker image writes is still restored as the
 * {@link CodingAgentJobOutput} it was copied from, and a malformed one is not a result.
 *
 * @author  Michael Murray
 */
public class CodingAgentWorkerResultDecoderTest extends TestSuiteBase {

	/**
	 * The result line an earlier worker image writes (the same marked prefix, then the exit
	 * code and Base64 session id, prompt and output) is still restored as a coding-agent output.
	 */
	@Test(timeout = 10000)
	public void previousFrameFormatIsDecoded() {
		Base64.Encoder encoder = Base64.getEncoder();
		String line = "\u0001flowtree-worker-result 3 "
				+ encoder.encodeToString("session-9".getBytes(StandardCharsets.UTF_8)) + " "
				+ encoder.encodeToString("fix\nit".getBytes(StandardCharsets.UTF_8)) + " "
				+ encoder.encodeToString("out\nput".getBytes(StandardCharsets.UTF_8));

		WorkerResult restored = WorkerResult.parseLine(line);

		Assert.assertNotNull("the earlier result line must still parse", restored);
		CodingAgentJobOutput output = (CodingAgentJobOutput) restored.jobOutput();
		Assert.assertEquals(3, output.getExitCode());
		Assert.assertEquals("session-9", output.getSessionId());
		Assert.assertEquals("fix\nit", output.getPrompt());
		Assert.assertEquals("out\nput", output.getOutput());
	}

	/**
	 * An earlier worker image wrote an absent session id, prompt or output as an empty
	 * Base64 value, leaving adjacent separators; those fields are restored as empty strings.
	 */
	@Test(timeout = 10000)
	public void previousFrameWithEmptyFieldsIsDecoded() {
		WorkerResult restored = WorkerResult.parseLine("\u0001flowtree-worker-result -1   ");

		Assert.assertNotNull("an earlier result line with empty fields must still parse", restored);
		CodingAgentJobOutput output = (CodingAgentJobOutput) restored.jobOutput();
		Assert.assertEquals(-1, output.getExitCode());
		Assert.assertEquals("", output.getSessionId());
		Assert.assertEquals("", output.getPrompt());
		Assert.assertEquals("", output.getOutput());
	}

	/** A malformed line in the earlier result format, or one without the marker, is not a result. */
	@Test(timeout = 10000)
	public void malformedPreviousFrameIsNotAResult() {
		Assert.assertNull(WorkerResult.parseLine("\u0001flowtree-worker-result 3 only two"));
		Assert.assertNull(WorkerResult.parseLine("\u0001flowtree-worker-result x a b c"));
		Assert.assertNull(WorkerResult.parseLine("\u0001flowtree-worker-result 0 !! a b"));
		Assert.assertNull(WorkerResult.parseLine("flowtree-worker-result 0 YQ== YQ== YQ=="));
		Assert.assertNull(WorkerResult.parseLine("log: flowtree-worker-result 0 YQ== YQ== YQ=="));
	}

	/** The decoder alone rejects a payload that does not have exactly four fields. */
	@Test(timeout = 10000)
	public void decoderRejectsOtherFieldCounts() {
		CodingAgentWorkerResultDecoder decoder = new CodingAgentWorkerResultDecoder();
		Assert.assertNull(decoder.decode("3 only"));
		Assert.assertNotNull(decoder.decode("3 YQ== YQ== YQ=="));
	}
}
