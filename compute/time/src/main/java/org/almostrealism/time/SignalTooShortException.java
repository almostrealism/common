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

package org.almostrealism.time;

/**
 * Thrown when a signal has too few samples for the features asked of it, such as
 * {@link SpectrogramFeatures#whisperLogMelSpectrogram} or {@link SpectrogramFeatures#onsetStrength}.
 * Nothing else about the request is wrong: a longer signal would be accepted.
 *
 * <p>It is an {@link IllegalArgumentException}, so a caller that treats every refused argument
 * alike still does, while a caller that takes clips of any length can tell this case, which is a
 * property of the clip, from a fault in its own request.</p>
 */
public class SignalTooShortException extends IllegalArgumentException {
	/**
	 * Creates the exception.
	 *
	 * @param message what the features need, and the length of the signal
	 */
	public SignalTooShortException(String message) {
		super(message);
	}
}
