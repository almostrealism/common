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

/**
 * Decodes the payload of a {@link WorkerResult} line written in a format other than the
 * current single-value one, typically by a worker built before that format existed.
 *
 * <p>Implementations are found with {@link java.util.ServiceLoader}: a module that owns an
 * earlier format names its decoder in
 * {@code META-INF/services/io.flowtree.node.WorkerResultDecoder}. This is the same
 * mechanism the job codecs use, and it lets the platform read the earlier formats of job
 * types it does not know.</p>
 *
 * @author  Michael Murray
 * @see WorkerResult#parseLine(String)
 */
public interface WorkerResultDecoder {

	/**
	 * Decodes a result-line payload, if it is in a format this decoder owns.
	 *
	 * @param payload  the text of the result line after its marked prefix; it contains at
	 *                 least one space.
	 * @return  the output the payload carries, or {@code null} if this decoder does not
	 *          recognise it or it is malformed.
	 */
	JobOutput decode(String payload);
}
