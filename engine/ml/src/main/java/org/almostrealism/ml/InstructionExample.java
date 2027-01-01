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

package org.almostrealism.ml;

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * One instruction example for a language model: a question, the answer the model should give, and
 * whatever the question is about besides its text, such as the clips of audio a model hears before
 * it. A question of text alone has no such inputs. What an input holds is a matter for the
 * {@link InstructionTuning tuning} the example is given to; the example owns its inputs and releases
 * them when {@link #destroy() destroyed}.
 *
 * <p>The answer's first token is the example's <em>verdict</em>: an instruction set whose answers
 * open with a short judgement ({@code yes}, {@code no}, the name of a choice) and go on to explain
 * it is scored on whether the model, given the question, would open its answer with the right
 * one.</p>
 */
public class InstructionExample implements Destroyable {

	/** A name for the example in messages, such as its identifier in the dataset. */
	private final String name;

	/** What the question is about besides its text, in the order the model is given it. */
	private final List<PackedCollection> inputs;

	/** The question's text. */
	private final String question;

	/** The answer's text. */
	private final String answer;

	/**
	 * Creates an example.
	 *
	 * @param name     a name for the example in messages
	 * @param inputs   what the question is about besides its text, in the order the model is given it,
	 *                 possibly nothing; owned by the example
	 * @param question the question's text
	 * @param answer   the answer's text, not empty
	 * @throws IllegalArgumentException if the answer is empty
	 */
	public InstructionExample(String name, List<PackedCollection> inputs, String question, String answer) {
		if (answer == null || answer.isEmpty()) {
			throw new IllegalArgumentException("Example " + name + " has no answer");
		}

		this.name = name;
		this.inputs = List.copyOf(inputs);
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
	 * Returns what the question is about besides its text, in the order the model is given it.
	 *
	 * @return an unmodifiable list of the inputs, possibly empty
	 */
	public List<PackedCollection> getInputs() { return inputs; }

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

	/** Releases the inputs. */
	@Override
	public void destroy() {
		Destroyable.destroy(inputs);
	}
}
