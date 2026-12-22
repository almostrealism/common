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

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * The result a {@link CodingAgentJobWorker} reports to its host {@code DockerNode}
 * over the container's standard output, and the framing of that output stream.
 *
 * <p>Because the worker is not a Server, its standard output is the only transport
 * back to the host. The stream carries two kinds of framed line, distinguished by a
 * leading control-character marker so ordinary agent logging on the same stream is never mistaken for
 * either:</p>
 * <ul>
 *   <li>a {@link #HEARTBEAT_LINE heartbeat} line, emitted periodically so the host's
 *       outer silence guard sees the worker is alive even while the agent is quiet
 *       inside a long tool call;</li>
 *   <li>a single {@link #encodeLine() result} line, emitted once the job finishes,
 *       carrying the {@link JobOutput#encode() encoding} of whatever {@link JobOutput}
 *       the job emitted. The encoding names the output's own type and includes the
 *       fields that type adds (for a {@link CodingAgentJobOutput}: the prompt, session
 *       id and exit code), so the host {@link #parseLine(String) parses} it back into
 *       the same type and forwards {@link #jobOutput() that output} to the job's own
 *       output consumer, exactly as an in-process run would deliver it.</li>
 * </ul>
 *
 * <p>The encoded output is Base64-encoded so the line is newline-safe and a multi-line
 * transcript never splits the framed record.</p>
 *
 * <p>A worker image built before this framing (an install run with {@code --no-build}
 * keeps the image it already has) writes the earlier result line instead: the same
 * marked prefix, then the agent exit code and the Base64 session id, prompt and output
 * separated by single spaces, where the current line carries a single Base64 value.
 * {@link #parseLine(String)} still accepts that line and restores it as the
 * {@link CodingAgentJobOutput} it was copied from, with an absent session id or prompt
 * as the empty string the earlier format wrote for it.
 * The reverse is not readable: a host running code from before this framing ignores the
 * new result line, so the worker image must never be newer than the host Server, which
 * the host install ensures by building the images and swapping the Server together.</p>
 *
 * @author  Michael Murray
 * @see CodingAgentJobWorker
 */
public class ContainerWorkerResult {

	/**
	 * Leading control character of both framed lines; agent logging never begins with
	 * it, so a log line that merely contains the marker words is never read as framing.
	 */
	private static final String CONTROL_MARKER = "\u0001";

	/** Leading marker that distinguishes the result line from agent logging. */
	private static final String RESULT_PREFIX = CONTROL_MARKER + "flowtree-worker-result ";

	/** The number of space-separated values after {@link #RESULT_PREFIX} in an earlier worker image's line. */
	private static final int LEGACY_FIELD_COUNT = 4;

	/** The liveness line the worker emits while the job runs. */
	public static final String HEARTBEAT_LINE = CONTROL_MARKER + "flowtree-worker-heartbeat";

	/** The output the job emitted. */
	private final JobOutput output;

	/**
	 * Constructs a result carrying the output a job emitted.
	 *
	 * @param output  the job's output; must not be {@code null}.
	 */
	public ContainerWorkerResult(JobOutput output) {
		if (output == null) throw new IllegalArgumentException("A worker result requires an output");
		this.output = output;
	}

	/**
	 * Returns the output the job emitted, of the same type the job emitted it as.
	 *
	 * @return  the job output; never {@code null}.
	 */
	public JobOutput jobOutput() {
		return output;
	}

	/**
	 * Encodes this result as the single framed line the worker writes to its standard
	 * output. The counterpart decoder is {@link #parseLine(String)}.
	 *
	 * @return  the framed result line (without a trailing newline).
	 */
	public String encodeLine() {
		return RESULT_PREFIX + Base64.getEncoder().encodeToString(
				output.encode().getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * Decodes a framed result line produced by {@link #encodeLine()}, or the result line
	 * of an earlier worker image (see the class notes).
	 *
	 * @param line  a line read from the container's standard output.
	 * @return  the decoded result, or {@code null} if the line is not a result line
	 *          (a heartbeat, ordinary agent logging, or a malformed record).
	 */
	public static ContainerWorkerResult parseLine(String line) {
		if (line == null || !line.startsWith(RESULT_PREFIX)) return null;

		String payload = line.substring(RESULT_PREFIX.length());
		if (payload.indexOf(' ') >= 0) return parseLegacyPayload(payload);

		String encoded;
		try {
			encoded = new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			return null;
		}

		if (!encoded.contains(JobOutput.ENTRY_SEPARATOR)) return null;
		JobOutput output = JobOutput.decode(encoded);
		return output == null ? null : new ContainerWorkerResult(output);
	}

	/**
	 * Decodes the payload of an earlier worker image's result line: the exit code, then
	 * the Base64 session id, prompt and output. The task id is left empty, because the
	 * host sets it from its own job before forwarding the output.
	 *
	 * @param payload  the text after {@link #RESULT_PREFIX}; it contains a space, which
	 *                 a single Base64 value never does.
	 * @return  the decoded result, or {@code null} if the payload is malformed.
	 */
	private static ContainerWorkerResult parseLegacyPayload(String payload) {
		String[] parts = payload.split(" ", LEGACY_FIELD_COUNT);
		if (parts.length != LEGACY_FIELD_COUNT) return null;

		try {
			Base64.Decoder decoder = Base64.getDecoder();
			return new ContainerWorkerResult(new CodingAgentJobOutput("",
					new String(decoder.decode(parts[2]), StandardCharsets.UTF_8),
					new String(decoder.decode(parts[3]), StandardCharsets.UTF_8),
					new String(decoder.decode(parts[1]), StandardCharsets.UTF_8),
					Integer.parseInt(parts[0])));
		} catch (IllegalArgumentException e) {
			return null;
		}
	}

	/**
	 * Returns whether the given line is the worker's liveness heartbeat.
	 *
	 * @param line  a line read from the container's standard output.
	 * @return  {@code true} if it is a heartbeat line.
	 */
	public static boolean isHeartbeat(String line) {
		return HEARTBEAT_LINE.equals(line);
	}
}
