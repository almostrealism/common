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
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.MaskedTokenCrossEntropy;
import org.almostrealism.optimize.ValueTarget;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Instruction examples as the adapted top of a decoder trains on them, built by
 * {@link InstructionTuning#cache(Iterable)}: for each example, the hidden state the frozen lower
 * layers leave at every position of its sequence, and the tokens the upper layers are to predict
 * from it.
 *
 * <p>Each sample's input is the cached hidden state, {@code [1, seqLen, dim]}, and its expected
 * output the {@link MaskedTokenCrossEntropy} target, {@code [seqLen, 2]}: at row {@code r} the token
 * that follows position {@code r}, and a mask that is one where that token belongs to the answer
 * (its tokens and the end of the message) and zero on the prompt and the padding after the
 * sequence. A sample's loss is therefore the mean negative log likelihood of its answer given the
 * clips and the question.</p>
 *
 * <p>Each example also keeps its {@link InstructionExample verdict}: a {@code [seqLen]} collection
 * holding the answer's first token at the position that predicts it and {@code -1} elsewhere, which
 * no predicted token equals.</p>
 *
 * <p>The cache owns every collection it holds and releases them when {@link #destroy() destroyed}.</p>
 */
public class InstructionCache implements Dataset<PackedCollection>, Destroyable {

	/** The samples: the cached hidden state and the target of each example, in order. */
	private final List<ValueTarget<PackedCollection>> samples;

	/** The verdict collection of each example, in order. */
	private final List<PackedCollection> verdicts;

	/** The verdict token of each example, in order. */
	private final List<Integer> verdictTokens;

	/** Creates an empty cache, which {@link InstructionTuning} fills. */
	InstructionCache() {
		this.samples = new ArrayList<>();
		this.verdicts = new ArrayList<>();
		this.verdictTokens = new ArrayList<>();
	}

	/**
	 * Adds an example's cached state. The cache takes ownership of the collections.
	 *
	 * @param hidden       the hidden state of the example's sequence
	 * @param target       the example's token targets
	 * @param verdict      the example's verdict collection
	 * @param verdictToken the example's verdict token
	 */
	void add(PackedCollection hidden, PackedCollection target, PackedCollection verdict, int verdictToken) {
		samples.add(ValueTarget.of(hidden, target));
		verdicts.add(verdict);
		verdictTokens.add(verdictToken);
	}

	/**
	 * Returns the number of examples.
	 *
	 * @return the example count
	 */
	public int size() { return samples.size(); }

	/**
	 * Returns the verdict collection of each example, in order.
	 *
	 * @return an unmodifiable list of the verdict collections
	 */
	public List<PackedCollection> getVerdicts() { return Collections.unmodifiableList(verdicts); }

	/**
	 * Returns the verdict token of each example, the first token of its answer, in order.
	 *
	 * @return an unmodifiable list of the verdict tokens
	 */
	public List<Integer> getVerdictTokens() { return Collections.unmodifiableList(verdictTokens); }

	/**
	 * Returns the token that is the verdict of the most examples, the lowest such token on a tie:
	 * what a model that ignores the clips and the question would best answer every time.
	 *
	 * @return the most common verdict token
	 * @throws IllegalStateException if the cache is empty
	 */
	public int majorityVerdict() {
		Map<Integer, Long> counts = verdictTokens.stream()
				.collect(Collectors.groupingBy(Function.identity(), TreeMap::new, Collectors.counting()));
		return counts.entrySet().stream()
				.reduce((a, b) -> b.getValue() > a.getValue() ? b : a)
				.map(Map.Entry::getKey)
				.orElseThrow(() -> new IllegalStateException("An empty cache has no verdict"));
	}

	/**
	 * Returns the fraction of this cache's examples whose verdict is the given token: the verdict
	 * accuracy of answering every example with it.
	 *
	 * @param token the verdict token answered every time
	 * @return the fraction of examples with that verdict
	 */
	public double verdictFrequency(int token) {
		return samples.isEmpty() ? Double.NaN : Collections.frequency(verdictTokens, token) / (double) size();
	}

	/**
	 * Returns the samples, the cached hidden state and target of each example, in order.
	 *
	 * @return an iterator over the samples
	 */
	@Override
	public Iterator<ValueTarget<PackedCollection>> iterator() {
		return Collections.unmodifiableList(samples).iterator();
	}

	/** Releases every collection of the cache. */
	@Override
	public void destroy() {
		samples.forEach(sample -> Destroyable.destroy(List.of(sample.getInput(), sample.getExpectedOutput())));
		Destroyable.destroy(verdicts);
		samples.clear();
		verdicts.clear();
		verdictTokens.clear();
	}
}
