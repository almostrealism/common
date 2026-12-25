/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.ml.qwen3;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * One instruction example for an audio-to-text model: one or more clips, a question about them and
 * the answer the model should give. The clips are mono samples at the rate of the
 * {@link Qwen3OmniCaptioner captioner} that hears them; the example owns them and releases them
 * when {@link #destroy() destroyed}.
 *
 * <p>The answer's first token is the example's <em>verdict</em>: an instruction set whose answers
 * open with a short judgement ({@code yes}, {@code no}, the name of a choice) and go on to explain
 * it is scored on whether the model, having heard the clips and the question, would open its answer
 * with the right one.</p>
 */
public class InstructionExample implements Destroyable {

	/** A name for the example in messages, such as its identifier in the dataset. */
	private final String name;

	/** The clips the question is about, in the order they are heard. */
	private final List<PackedCollection> clips;

	/** The question's text. */
	private final String question;

	/** The answer's text. */
	private final String answer;

	/**
	 * Creates an example.
	 *
	 * @param name     a name for the example in messages
	 * @param clips    the clips, at least one, in the order they are heard; owned by the example
	 * @param question the question's text
	 * @param answer   the answer's text, not empty
	 * @throws IllegalArgumentException if there is no clip or the answer is empty
	 */
	public InstructionExample(String name, List<PackedCollection> clips, String question, String answer) {
		if (clips.isEmpty()) {
			throw new IllegalArgumentException("Example " + name + " has no clip");
		} else if (answer == null || answer.isEmpty()) {
			throw new IllegalArgumentException("Example " + name + " has no answer");
		}

		this.name = name;
		this.clips = List.copyOf(clips);
		this.question = question;
		this.answer = answer;
	}

	/**
	 * Returns the example's name.
	 *
	 * @return the name
	 */
	public String getName() { return name; }

	/**
	 * Returns the clips, in the order they are heard.
	 *
	 * @return an unmodifiable list of the clips
	 */
	public List<PackedCollection> getClips() { return clips; }

	/**
	 * Returns the question's text.
	 *
	 * @return the question
	 */
	public String getQuestion() { return question; }

	/**
	 * Returns the answer's text.
	 *
	 * @return the answer
	 */
	public String getAnswer() { return answer; }

	/** Releases the clips. */
	@Override
	public void destroy() {
		Destroyable.destroy(clips);
	}
}
