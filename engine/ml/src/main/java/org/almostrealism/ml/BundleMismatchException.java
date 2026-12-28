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

package org.almostrealism.ml;

/**
 * Thrown when a readable {@link ModelBundle} does not fit the model it is loaded into: it was
 * made on another base checkpoint than the model's, or it records another value for a
 * configuration entry the model requires ({@link ModelBundle#requireConfig}), such as the adapted
 * layers or the adapters' rank. The bundle itself is intact; it belongs to another model.
 *
 * <p>It is an {@link IllegalArgumentException}, so a caller that treats every refused argument
 * alike still does, while a caller that tells the user why a bundle cannot be used can tell this
 * case from a bundle that cannot be read ({@link java.io.IOException}) and from any other refused
 * argument.</p>
 */
public class BundleMismatchException extends IllegalArgumentException {
	/**
	 * Creates the exception.
	 *
	 * @param message what does not match, and what was expected
	 */
	public BundleMismatchException(String message) {
		super(message);
	}
}
