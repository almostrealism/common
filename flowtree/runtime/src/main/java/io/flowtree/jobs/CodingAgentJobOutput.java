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
 * Output record produced by a completed {@link CodingAgentJob}.  Carries the
 * prompt, the Claude Code session ID, and the final process exit code.
 *
 * <p>These three fields travel with the rest of the output through
 * {@link JobOutput#encode()} and {@link JobOutput#decode(String)}: they form the
 * subtype's extension segment, in which the exit code is written in decimal and the
 * session id and prompt are Base64-encoded, so a prompt containing line breaks or the
 * entry separator cannot corrupt the record. A {@code null} session id or prompt is
 * written as {@value #NULL_FIELD} and restored as {@code null}.</p>
 */
public class CodingAgentJobOutput extends JobOutput {
	/** Separates the values inside the extension segment; not a Base64 character. */
	private static final String FIELD_SEPARATOR = ",";

	/** Marks a {@code null} value in the extension segment; not a Base64 character. */
	private static final String NULL_FIELD = "-";

	/** The prompt that was submitted to Claude Code for this job. */
	private String prompt;
	/** The session identifier assigned by Claude Code. */
	private String sessionId;
	/** The process exit code returned by the Claude Code process. */
	private int exitCode;

	/**
	 * Constructs an empty output, as {@link JobOutput#decode(String)} requires before
	 * restoring the encoded fields onto it.
	 */
	public CodingAgentJobOutput() {
		super();
	}

	/**
	 * Constructs a new {@link CodingAgentJobOutput}.
	 *
	 * @param taskId     the task identifier
	 * @param prompt     the prompt submitted to Claude Code
	 * @param output     the raw text output produced by Claude Code
	 * @param sessionId  the Claude Code session identifier
	 * @param exitCode   the process exit code
	 */
	public CodingAgentJobOutput(String taskId, String prompt, String output,
							   String sessionId, int exitCode) {
		super(taskId, "", "", output);
		this.prompt = prompt;
		this.sessionId = sessionId;
		this.exitCode = exitCode;
	}

	/** Returns the prompt that was submitted to Claude Code. */
	public String getPrompt() { return prompt; }

	/** Returns the Claude Code session identifier. */
	public String getSessionId() { return sessionId; }

	/** Returns the process exit code (0 typically indicates success). */
	public int getExitCode() { return exitCode; }

	/**
	 * Encodes the exit code, session id and prompt as this type's extension segment.
	 *
	 * @return the encoded segment; never {@code null}.
	 */
	@Override
	protected String encodeExtension() {
		return exitCode + FIELD_SEPARATOR + encodeField(sessionId)
				+ FIELD_SEPARATOR + encodeField(prompt);
	}

	/**
	 * Restores the exit code, session id and prompt from the segment
	 * {@link #encodeExtension()} produced.
	 *
	 * @param extension the encoded segment.
	 * @throws IllegalArgumentException if the segment is malformed.
	 */
	@Override
	protected void decodeExtension(String extension) {
		String[] fields = extension.split(FIELD_SEPARATOR, -1);
		if (fields.length != 3) {
			throw new IllegalArgumentException("Malformed coding agent output fields: " + extension);
		}

		this.exitCode = Integer.parseInt(fields[0]);
		this.sessionId = decodeField(fields[1]);
		this.prompt = decodeField(fields[2]);
	}

	/**
	 * @param value the value to encode, possibly {@code null}.
	 * @return the Base64 encoding of its UTF-8 bytes, or {@link #NULL_FIELD}.
	 */
	private static String encodeField(String value) {
		if (value == null) return NULL_FIELD;
		return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * @param value the encoded value.
	 * @return the decoded string, or {@code null} for {@link #NULL_FIELD}.
	 */
	private static String decodeField(String value) {
		if (NULL_FIELD.equals(value)) return null;
		return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
	}

	@Override
	public String toString() {
		return "CodingAgentJobOutput{taskId=" + getTaskId() + ", exitCode=" + exitCode
				+ ", sessionId=" + sessionId + "}";
	}
}
