/*
 * Copyright 2021 Michael Murray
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

package org.almostrealism.io;

import java.io.Externalizable;
import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;

/**
 * Represents the output of a job execution with associated metadata.
 *
 * <p>JobOutput stores job results along with authentication credentials
 * and timing information. It supports both Java serialization (via {@link Externalizable})
 * and string-based encoding/decoding for transmission.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create job output
 * JobOutput output = new JobOutput("task-123", "user", "pass", "result data");
 * output.setTime(System.currentTimeMillis());
 *
 * // Encode for transmission
 * String encoded = output.encode();
 *
 * // Decode on receiving end
 * JobOutput received = JobOutput.decode(encoded);
 * String result = received.getOutput();
 * }</pre>
 *
 * @author Michael Murray
 * @see OutputHandler
 */
public class JobOutput implements Externalizable, ConsoleFeatures {
	/** Separator used in string encoding between fields. */
	public static final String ENTRY_SEPARATOR = "::";

	/** Identifier of the task that produced this output. */
	private String taskId;
	/** The user, password, and job output string associated with this record. */
	private String user, passwd, output;
	/** Unix timestamp (milliseconds) recording when this output was generated. */
	private long time;

	/**
	 * Default constructor for externalization support.
	 */
	public JobOutput() {
		this.taskId = "";
		this.user = "";
		this.passwd = "";
		this.output = "";
	}

	/**
	 * Creates a new JobOutput with the specified fields.
	 *
	 * @param taskId the task identifier
	 * @param user the username
	 * @param passwd the password
	 * @param output the job output data
	 */
    public JobOutput(String taskId, String user, String passwd, String output) {
		this.taskId = taskId;
        this.user = user;
        this.passwd = passwd;
        setOutput(output);
    }

    /** Sets the task identifier. */
    public void setTaskId(String taskId) { this.taskId = taskId; }
    /** Returns the task identifier. */
    public String getTaskId() { return this.taskId; }

    /** Sets the username. */
    public void setUser(String user) { this.user = user; }
    /** Sets the password. */
    public void setPassword(String passwd) { this.passwd = passwd; }
    /** Sets the output data. */
    public void setOutput(String output) { this.output = output; }
    /** Sets the timestamp. */
    public void setTime(long time) { this.time = time; }

    /** Returns the username. */
    public String getUser() { return this.user; }
    /** Returns the password. */
    public String getPassword() { return this.passwd; }
    /** Returns the output data. */
    public String getOutput() { return this.output; }
    /** Returns the timestamp. */
    public long getTime() { return this.time; }

    /**
     * Encodes this JobOutput as a string for transmission.
     * Uses {@link #ENTRY_SEPARATOR} to delimit fields. A subtype that carries fields of
     * its own contributes them through {@link #encodeExtension()}, as one segment placed
     * between the timestamp and the output; a plain JobOutput has no such segment, so its
     * encoding is unchanged.
     *
     * @return the encoded string representation
     * @see #decode(String)
     */
    public String encode() {
		String extension = encodeExtension();
		return this.getClass().getName() + ENTRY_SEPARATOR +
				this.taskId + ENTRY_SEPARATOR +
				this.user + ENTRY_SEPARATOR +
				this.passwd + ENTRY_SEPARATOR +
				this.time + ENTRY_SEPARATOR +
				(extension == null ? "" : extension + ENTRY_SEPARATOR) +
				this.getOutput();
    }

	/**
	 * Returns the encoding of the fields a subtype adds to this output, or {@code null}
	 * when the type adds none. The segment must not contain {@link #ENTRY_SEPARATOR} or a
	 * line break. A subtype that overrides this must return a non-{@code null} value for
	 * every instance, including one built by its no-argument constructor, because
	 * {@link #decode(String)} asks a fresh instance whether the segment is present.
	 *
	 * @return the encoded subtype fields, or {@code null} for none.
	 * @see #decodeExtension(String)
	 */
	protected String encodeExtension() {
		return null;
	}

	/**
	 * Restores the fields a subtype adds from the segment {@link #encodeExtension()}
	 * produced. A plain JobOutput has no such fields, so this does nothing.
	 *
	 * @param extension the encoded subtype fields.
	 */
	protected void decodeExtension(String extension) {
	}

    /**
     * Decodes a string representation back into a JobOutput instance. The output is the
     * remainder of the string after the leading fields, so it may contain separators and
     * line breaks.
     *
     * @param data the encoded string from {@link #encode()}
     * @return the decoded JobOutput, or null if decoding fails
     * @see #encode()
     */
    public static JobOutput decode(String data) {
		JobOutput j = null;

		try {
			int index = data.indexOf(ENTRY_SEPARATOR);
			String className = data.substring(0, index);
			j = (JobOutput) Class.forName(className).getDeclaredConstructor().newInstance();

			String rest = data.substring(index + ENTRY_SEPARATOR.length());
			for (int i = 0; rest != null && i < 4; i++) {
				int end = fieldEnd(rest, i < 3);
				String s = end < 0 ? rest : rest.substring(0, end);
				rest = end < 0 ? null : rest.substring(end + ENTRY_SEPARATOR.length());

				if (i == 0)
					j.setTaskId(s);
				else if (i == 1)
					j.setUser(s);
				else if (i == 2)
					j.setPassword(s);
				else
					j.setTime(Long.parseLong(s));
			}

			if (rest != null && j.encodeExtension() != null) {
				int end = rest.indexOf(ENTRY_SEPARATOR);
				j.decodeExtension(end < 0 ? rest : rest.substring(0, end));
				rest = end < 0 ? null : rest.substring(end + ENTRY_SEPARATOR.length());
			}

			if (rest != null) j.setOutput(rest);
		} catch (Exception e) {
			Console.root().println("JobOutput.decode: " + e);
			Console.root().warn(e.getMessage(), e);
		}

		return j;
    }

	/**
	 * Locates the separator that ends the leading field of {@code data}. For the task,
	 * user and password fields a separator directly followed by {@code '/'} is treated as
	 * part of the value (as in a URL), so the field extends to the next separator.
	 *
	 * @param data        the remaining encoded text.
	 * @param allowSlash  whether a separator followed by {@code '/'} belongs to the value.
	 * @return the index of the ending separator, or {@code -1} if the field runs to the end.
	 */
	private static int fieldEnd(String data, boolean allowSlash) {
		int index = data.indexOf(ENTRY_SEPARATOR);
		int next = index + ENTRY_SEPARATOR.length();
		if (allowSlash && index >= 0 && next < data.length() && data.charAt(next) == '/') {
			index = data.indexOf(ENTRY_SEPARATOR, next);
		}
		return index;
	}
    
	/**
	 * This method writes three UTF strings: the username, password, and output data
	 * stored by this JobOutput object. A subclass of this class should store the username
	 * and password in addition to whatever data is included.
	 * 
	 * @see java.io.Externalizable#writeExternal(java.io.ObjectOutput)
	 */
	@Override
	public void writeExternal(ObjectOutput out) throws IOException {
		out.writeUTF(this.taskId);
		out.writeUTF(this.user);
		out.writeUTF(this.passwd);
		out.writeUTF(this.output);
		out.writeLong(this.time);
		out.writeObject(null);
	}

	/**
	 * @see java.io.Externalizable#readExternal(java.io.ObjectInput)
	 */
	@Override
	public void readExternal(ObjectInput in) throws IOException, ClassNotFoundException {
		this.taskId = in.readUTF();
		this.user = in.readUTF();
		this.passwd = in.readUTF();
		this.output = in.readUTF();
		this.time = in.readLong();
		
		Object o = in.readObject();
		
		if (o != null)
			warn("JobOutput: Received " + o + " during external read.");
	}

	@Override
	public String toString() { return this.getOutput(); }
}
