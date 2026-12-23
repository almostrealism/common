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

import org.almostrealism.io.JobOutput;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Exercises the worker-to-host framing on {@link ContainerWorkerResult}: whatever
 * {@link JobOutput} a job emits — a plain one or a {@link CodingAgentJobOutput} —
 * survives the {@code encodeLine}/{@code parseLine} round-trip with its type and every
 * field intact even when its text spans multiple lines, a heartbeat is recognised, and
 * ordinary agent logging is not mistaken for either.
 *
 * @author  Michael Murray
 */
public class ContainerWorkerResultTest extends TestSuiteBase {

	/** A plain job output survives the framed-line round-trip with every field intact. */
	@Test(timeout = 10000)
	public void resultSurvivesLineRoundTrip() {
		JobOutput emitted = new JobOutput("task-7", "user-a", "secret",
				"line one\nline two::with a separator\nline three");
		emitted.setTime(1234L);

		ContainerWorkerResult restored = ContainerWorkerResult.parseLine(
				new ContainerWorkerResult(emitted).encodeLine());

		Assert.assertNotNull("the framed line must parse back to a result", restored);
		JobOutput output = restored.jobOutput();
		Assert.assertEquals("a plain output is restored as a plain output",
				JobOutput.class, output.getClass());
		Assert.assertEquals("task-7", output.getTaskId());
		Assert.assertEquals("user-a", output.getUser());
		Assert.assertEquals("secret", output.getPassword());
		Assert.assertEquals(1234L, output.getTime());
		Assert.assertEquals("line one\nline two::with a separator\nline three", output.getOutput());
	}

	/** A coding-agent output keeps its type, prompt, session id and exit code. */
	@Test(timeout = 10000)
	public void promptSurvivesRoundTripIntoJobOutput() {
		CodingAgentJobOutput emitted = new CodingAgentJobOutput("task-1", "fix\nthe::build",
				"done\nand pushed", "session-1", 4);

		ContainerWorkerResult restored = ContainerWorkerResult.parseLine(
				new ContainerWorkerResult(emitted).encodeLine());

		Assert.assertNotNull("the framed line must parse back to a result", restored);
		Assert.assertTrue("a coding-agent output is restored as a coding-agent output",
				restored.jobOutput() instanceof CodingAgentJobOutput);
		CodingAgentJobOutput output = (CodingAgentJobOutput) restored.jobOutput();
		Assert.assertEquals("task-1", output.getTaskId());
		Assert.assertEquals("fix\nthe::build", output.getPrompt());
		Assert.assertEquals("done\nand pushed", output.getOutput());
		Assert.assertEquals("session-1", output.getSessionId());
		Assert.assertEquals(4, output.getExitCode());
	}

	/**
	 * Pins the exact bytes a worker writes for a coding-agent output, both its
	 * {@link JobOutput#encode() encoding} and the framed line, so any change to the wire
	 * format that a host already deployed would not read fails here.
	 */
	@Test(timeout = 10000)
	public void codingAgentWireEncodingIsPinned() {
		CodingAgentJobOutput emitted = new CodingAgentJobOutput("task-1", null, "done", "s1", 4);
		emitted.setTime(1234L);

		Assert.assertEquals("io.flowtree.jobs.CodingAgentJobOutput::task-1::::::1234::4,czE=,-::done",
				emitted.encode());
		Assert.assertEquals("\u0001flowtree-worker-result "
						+ "aW8uZmxvd3RyZWUuam9icy5Db2RpbmdBZ2VudEpvYk91dHB1dDo6dGFzay0xOjo6Ojo6MTIzNDo6NCxjekU9LC06OmRvbmU=",
				new ContainerWorkerResult(emitted).encodeLine());
	}

	/** Pins the exact framed line a worker writes for a plain job output. */
	@Test(timeout = 10000)
	public void plainWireEncodingIsPinned() {
		JobOutput emitted = new JobOutput("task-7", "user-a", "secret", "text");
		emitted.setTime(1234L);

		Assert.assertEquals("\u0001flowtree-worker-result "
						+ "b3JnLmFsbW9zdHJlYWxpc20uaW8uSm9iT3V0cHV0Ojp0YXNrLTc6OnVzZXItYTo6c2VjcmV0OjoxMjM0Ojp0ZXh0",
				new ContainerWorkerResult(emitted).encodeLine());
	}

	/** A coding-agent output with no session id or prompt restores them as absent. */
	@Test(timeout = 10000)
	public void absentCodingAgentFieldsRemainAbsent() {
		CodingAgentJobOutput emitted = new CodingAgentJobOutput("task-2", null, "", null, -1);

		CodingAgentJobOutput output = (CodingAgentJobOutput) JobOutput.decode(emitted.encode());

		Assert.assertNull("an absent prompt stays absent", output.getPrompt());
		Assert.assertNull("an absent session id stays absent", output.getSessionId());
		Assert.assertEquals(-1, output.getExitCode());
		Assert.assertEquals("", output.getOutput());
		Assert.assertEquals("task-2", output.getTaskId());
	}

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

		ContainerWorkerResult restored = ContainerWorkerResult.parseLine(line);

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
		ContainerWorkerResult restored = ContainerWorkerResult.parseLine("\u0001flowtree-worker-result -1   ");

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
		Assert.assertNull(ContainerWorkerResult.parseLine("\u0001flowtree-worker-result 3 only two"));
		Assert.assertNull(ContainerWorkerResult.parseLine("\u0001flowtree-worker-result x a b c"));
		Assert.assertNull(ContainerWorkerResult.parseLine("\u0001flowtree-worker-result 0 !! a b"));
		Assert.assertNull(ContainerWorkerResult.parseLine("flowtree-worker-result 0 YQ== YQ== YQ=="));
		Assert.assertNull(ContainerWorkerResult.parseLine("log: flowtree-worker-result 0 YQ== YQ== YQ=="));
	}

	/** The framed result line is a single line, so a multi-line transcript cannot split it. */
	@Test(timeout = 10000)
	public void resultLineIsSingleLine() {
		String line = new ContainerWorkerResult(
				new CodingAgentJobOutput("t", "p\nq", "a\nb\nc", "s", 0)).encodeLine();

		Assert.assertFalse("the framed result must occupy exactly one line",
				line.contains("\n"));
	}

	/** The heartbeat line is recognised and is not parsed as a result. */
	@Test(timeout = 10000)
	public void heartbeatIsNotAResult() {
		Assert.assertTrue("the heartbeat line is recognised",
				ContainerWorkerResult.isHeartbeat(ContainerWorkerResult.HEARTBEAT_LINE));
		Assert.assertNull("a heartbeat is not a result line",
				ContainerWorkerResult.parseLine(ContainerWorkerResult.HEARTBEAT_LINE));
	}

	/** Ordinary agent logging on the same stream is neither a heartbeat nor a result. */
	@Test(timeout = 10000)
	public void agentLoggingIsNeither() {
		String log = "CodingAgentJob [task-1]: running the primary session";

		Assert.assertFalse(ContainerWorkerResult.isHeartbeat(log));
		Assert.assertNull(ContainerWorkerResult.parseLine(log));
	}

	/**
	 * A log line that spells out the marker words without the leading control character
	 * is neither a heartbeat nor a result.
	 */
	@Test(timeout = 10000)
	public void bareMarkerWordsAreNeither() {
		String framed = new ContainerWorkerResult(
				new JobOutput("task-3", "", "", "text")).encodeLine();

		Assert.assertFalse(ContainerWorkerResult.isHeartbeat("flowtree-worker-heartbeat"));
		Assert.assertNull(ContainerWorkerResult.parseLine(framed.substring(1)));
	}
}
