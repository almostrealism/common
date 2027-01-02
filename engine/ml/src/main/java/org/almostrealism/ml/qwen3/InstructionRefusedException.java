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

package org.almostrealism.ml.qwen3;

/**
 * Thrown when instruction examples cannot be tuned on for a reason that lies in the examples
 * themselves: a folder of them does not follow its format, an example takes more positions than the
 * {@link InstructionTuning} was prepared for, or one of its clips is too short to be heard.
 *
 * <p>It is an {@link IllegalArgumentException}, so a caller that treats every refused argument
 * alike still does, while a caller that tells the user what to do about it can tell this case, which
 * other examples would put right, from a fault of the checkpoint, the settings or the tuning.</p>
 */
public class InstructionRefusedException extends IllegalArgumentException {
	/**
	 * Creates the exception.
	 *
	 * @param message where the examples are at fault, and how
	 */
	public InstructionRefusedException(String message) {
		super(message);
	}

	/**
	 * Creates the exception for a fault found by something the examples were given to.
	 *
	 * @param message where the examples are at fault, and how
	 * @param cause   the refusal
	 */
	public InstructionRefusedException(String message, Throwable cause) {
		super(message, cause);
	}
}
