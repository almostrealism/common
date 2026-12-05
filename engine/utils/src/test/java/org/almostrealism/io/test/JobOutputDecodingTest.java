/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.io.test;

import org.almostrealism.io.JobOutput;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Optional;
import java.util.stream.Stream;

/**
 * Tests for JobOutput encoding and decoding.
 */
public class JobOutputDecodingTest extends TestSuiteBase {
	/**
	 * Tests JobOutput encode/decode round-trip.
	 */
	@Test(timeout = 10000)
	public void decode() {
		JobOutput output = new JobOutput();
		output.setTaskId("test-task");
		output.setOutput("asdfasdf");
		output.setUser("user");
		output.setPassword("password");
		output.setTime(1234567);

		Optional<JobOutput> result = Stream.of(output)
				.map(JobOutput::encode)
				.map(JobOutput::decode)
				.findAny();
		assert result.isPresent();

		assert result.get().getTaskId().equals("test-task");
		assert result.get().getOutput().equals("asdfasdf");
		assert result.get().getUser().equals("user");
		assert result.get().getPassword().equals("password");
		assert result.get().getTime() == 1234567L;
	}

	/**
	 * The output is the remainder of the encoded string after the leading fields, so an
	 * output that starts with {@code '/'} or that contains the {@link JobOutput#ENTRY_SEPARATOR}
	 * and line breaks survives the round-trip unchanged.
	 */
	@Test(timeout = 10000)
	public void decodeOutputStartingWithSlash() {
		JobOutput output = new JobOutput();
		output.setTaskId("test-task");
		output.setUser("user");
		output.setPassword("password");
		output.setTime(1234567);
		output.setOutput("/results/output.txt::more\nlines");

		JobOutput result = JobOutput.decode(output.encode());

		assert result != null;
		assert result.getTaskId().equals("test-task");
		assert result.getUser().equals("user");
		assert result.getPassword().equals("password");
		assert result.getTime() == 1234567L;
		assert result.getOutput().equals("/results/output.txt::more\nlines");
	}
}
