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

import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;

/**
 * Output record produced by a completed {@link CodingAgentJob}.  Carries the
 * prompt, the Claude Code session ID, and the final process exit code.
 *
 * <p>The record travels to an output server the way every {@link JobOutput}
 * does: its class name, then its externalized form. The externalized form is
 * the {@link JobOutput} fields followed by the prompt and session ID, each a
 * {@link String} object or {@code null}, and the exit code, so the
 * no-argument constructor and {@link #readExternal(ObjectInput)} rebuild an
 * equal record on the receiving side.</p>
 */
public class CodingAgentJobOutput extends JobOutput {
    /** The prompt that was submitted to Claude Code for this job. */
    private String prompt;
    /** The session identifier assigned by Claude Code. */
    private String sessionId;
    /** The process exit code returned by the Claude Code process. */
    private int exitCode;

    /**
     * Constructs an empty {@link CodingAgentJobOutput} for externalization;
     * {@link #readExternal(ObjectInput)} fills it in.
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
     * Writes the {@link JobOutput} fields, then the prompt, the session ID and
     * the exit code. The prompt and session ID are written as objects so that
     * neither is limited to the 64 KB of a modified UTF string and either may
     * be {@code null}.
     *
     * @param out the stream to write to
     * @throws IOException if the stream cannot be written
     */
    @Override
    public void writeExternal(ObjectOutput out) throws IOException {
        super.writeExternal(out);
        out.writeObject(prompt);
        out.writeObject(sessionId);
        out.writeInt(exitCode);
    }

    /**
     * Reads what {@link #writeExternal(ObjectOutput)} writes.
     *
     * @param in the stream to read from
     * @throws IOException            if the stream cannot be read, or the prompt
     *                                or session ID is not a {@link String}
     * @throws ClassNotFoundException if the stream names a class that cannot be found
     */
    @Override
    public void readExternal(ObjectInput in) throws IOException, ClassNotFoundException {
        super.readExternal(in);
        prompt = readString(in);
        sessionId = readString(in);
        exitCode = in.readInt();
    }

    /**
     * Reads an object that must be a {@link String} or {@code null}.
     *
     * @param in the stream to read from
     * @return the string, or {@code null}
     * @throws IOException            if the stream cannot be read or the object is not a string
     * @throws ClassNotFoundException if the stream names a class that cannot be found
     */
    private static String readString(ObjectInput in) throws IOException, ClassNotFoundException {
        Object value = in.readObject();
        if (value == null || value instanceof String) return (String) value;
        throw new IOException("Expected a string but read " + value.getClass().getName());
    }

    @Override
    public String toString() {
        return "CodingAgentJobOutput{taskId=" + getTaskId() + ", exitCode=" + exitCode
                + ", sessionId=" + sessionId + "}";
    }
}
