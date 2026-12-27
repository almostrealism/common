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

import io.flowtree.node.WorkerResultDecoder;
import org.almostrealism.io.JobOutput;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Reads the result line an earlier coding-agent worker image wrote, before the platform's
 * {@link io.flowtree.node.WorkerResult} carried a single encoded {@link JobOutput}: the
 * agent exit code, then the Base64 session id, prompt and output, separated by single
 * spaces. An install run with {@code --no-build} keeps the image it already has, so a host
 * may still receive that line, and this decoder restores it as the
 * {@link CodingAgentJobOutput} it was copied from, with an absent session id or prompt as
 * the empty string the earlier format wrote for it. The task id is left empty, because
 * the host sets it from its own job before forwarding the output.
 *
 * <p>It is registered in {@code META-INF/services/io.flowtree.node.WorkerResultDecoder}.</p>
 *
 * @author  Michael Murray
 */
public class CodingAgentWorkerResultDecoder implements WorkerResultDecoder {

	/** The number of space-separated values in an earlier worker image's payload. */
	private static final int FIELD_COUNT = 4;

	/**
	 * Decodes an earlier coding-agent worker image's payload.
	 *
	 * @param payload  the text after the result line's marked prefix.
	 * @return  the restored {@link CodingAgentJobOutput}, or {@code null} if the payload is
	 *          not in that format.
	 */
	@Override
	public JobOutput decode(String payload) {
		String[] parts = payload.split(" ", FIELD_COUNT);
		if (parts.length != FIELD_COUNT) return null;

		try {
			Base64.Decoder decoder = Base64.getDecoder();
			return new CodingAgentJobOutput("",
					new String(decoder.decode(parts[2]), StandardCharsets.UTF_8),
					new String(decoder.decode(parts[3]), StandardCharsets.UTF_8),
					new String(decoder.decode(parts[1]), StandardCharsets.UTF_8),
					Integer.parseInt(parts[0]));
		} catch (IllegalArgumentException e) {
			return null;
		}
	}
}
