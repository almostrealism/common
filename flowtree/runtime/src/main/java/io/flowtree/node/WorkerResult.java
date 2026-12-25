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

package io.flowtree.node;

import org.almostrealism.io.JobOutput;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.ServiceLoader;
import java.util.stream.Collectors;

/**
 * The result a {@link JobWorker} reports to its host {@link WorkerProcessNode} over the
 * worker process's standard output, and the framing of that output stream.
 *
 * <p>Because the worker is not a Server, its standard output is the only transport
 * back to the host. The stream carries two kinds of framed line, distinguished by a
 * leading control-character marker so ordinary job logging on the same stream is never mistaken for
 * either:</p>
 * <ul>
 *   <li>a {@link #HEARTBEAT_LINE heartbeat} line, emitted periodically so the host's
 *       outer silence guard sees the worker is alive even while the job is quiet;</li>
 *   <li>a single {@link #encodeLine() result} line, emitted once the job finishes,
 *       carrying the {@link JobOutput#encode() encoding} of whatever {@link JobOutput}
 *       the job emitted. The encoding names the output's own type and includes the
 *       fields that type adds, so the host {@link #parseLine(String) parses} it back into
 *       the same type and forwards {@link #jobOutput() that output} to the job's own
 *       output consumer, exactly as an in-process run would deliver it.</li>
 * </ul>
 *
 * <p>The encoded output is Base64-encoded so the line is newline-safe and a multi-line
 * output never splits the framed record.</p>
 *
 * <p>A worker built before this framing may write the result line in another format: the
 * same marked prefix followed by space-separated fields, where the current line carries a
 * single Base64 value. This class does not know those formats. It asks every
 * {@link WorkerResultDecoder} registered through {@link ServiceLoader} to decode such a
 * payload, so the code that owns an earlier format keeps it readable without this class
 * naming any job type. The reverse is not readable: a host running code from before this
 * framing ignores the new result line, so a worker must never be newer than its host.</p>
 *
 * @author  Michael Murray
 * @see JobWorker
 * @see WorkerResultDecoder
 */
public class WorkerResult {

	/**
	 * Leading control character of both framed lines; job logging never begins with
	 * it, so a log line that merely contains the marker words is never read as framing.
	 */
	private static final String CONTROL_MARKER = "\u0001";

	/** Leading marker that distinguishes the result line from job logging. */
	private static final String RESULT_PREFIX = CONTROL_MARKER + "flowtree-worker-result ";

	/** The liveness line the worker emits while the job runs. */
	public static final String HEARTBEAT_LINE = CONTROL_MARKER + "flowtree-worker-heartbeat";

	/** The decoders of earlier result-line formats found on the class path. */
	private static final List<WorkerResultDecoder> DECODERS =
			ServiceLoader.load(WorkerResultDecoder.class, WorkerResult.class.getClassLoader())
					.stream().map(ServiceLoader.Provider::get).collect(Collectors.toList());

	/** The output the job emitted. */
	private final JobOutput output;

	/**
	 * Constructs a result carrying the output a job emitted.
	 *
	 * @param output  the job's output; must not be {@code null}.
	 */
	public WorkerResult(JobOutput output) {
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
	 * Decodes a framed result line produced by {@link #encodeLine()}, or a result line in
	 * an earlier format that a registered {@link WorkerResultDecoder} recognises (see the
	 * class notes).
	 *
	 * @param line  a line read from the worker's standard output.
	 * @return  the decoded result, or {@code null} if the line is not a result line
	 *          (a heartbeat, ordinary job logging, or a malformed record).
	 */
	public static WorkerResult parseLine(String line) {
		if (line == null || !line.startsWith(RESULT_PREFIX)) return null;

		String payload = line.substring(RESULT_PREFIX.length());
		if (payload.indexOf(' ') >= 0) return parseEarlierFormat(payload);

		String encoded;
		try {
			encoded = new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			return null;
		}

		if (!encoded.contains(JobOutput.ENTRY_SEPARATOR)) return null;
		JobOutput output = JobOutput.decode(encoded);
		return output == null ? null : new WorkerResult(output);
	}

	/**
	 * Decodes the payload of a result line in an earlier format, with the first registered
	 * {@link WorkerResultDecoder} that recognises it.
	 *
	 * @param payload  the text after the result prefix; it contains a space, which a single
	 *                 Base64 value never does.
	 * @return  the decoded result, or {@code null} if no decoder recognises the payload.
	 */
	private static WorkerResult parseEarlierFormat(String payload) {
		for (WorkerResultDecoder decoder : DECODERS) {
			JobOutput output = decoder.decode(payload);
			if (output != null) return new WorkerResult(output);
		}
		return null;
	}

	/**
	 * Returns whether the given line is the worker's liveness heartbeat.
	 *
	 * @param line  a line read from the worker's standard output.
	 * @return  {@code true} if it is a heartbeat line.
	 */
	public static boolean isHeartbeat(String line) {
		return HEARTBEAT_LINE.equals(line);
	}
}
