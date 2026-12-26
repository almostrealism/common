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

package org.almostrealism.layers;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;

import java.util.function.UnaryOperator;

/**
 * The invertible building blocks of channel-coupling normalising flows over
 * {@code [batch, channels, length]} signals: the affine coupling transform and the channel
 * reversal placed between couplings so that every channel is transformed by some layer.
 *
 * <p>An affine coupling splits the channels into halves {@code x0} and {@code x1}, passes
 * {@code x0} unchanged, and transforms {@code x1} with statistics computed from {@code x0}
 * alone by an arbitrary network, which is why the transform is invertible however complex the
 * network is: the inverse recomputes the same statistics from the unchanged {@code x0}.</p>
 *
 * @see ResidualConvolutionFeatures#gatedResidualStack
 */
public interface CouplingFlowFeatures extends CollectionFeatures {

	/**
	 * An affine coupling transform or its inverse. With {@code x0}, {@code x1} the first and
	 * second channel halves of {@code input} and {@code stats = network(x0)}:
	 * <ul>
	 *   <li>if {@code stats} has half the channels it is a shift {@code m} (a mean-only
	 *       coupling, {@code logs = 0});</li>
	 *   <li>if it has all the channels, its halves are {@code m} and {@code logs}.</li>
	 * </ul>
	 * The forward transform is {@code x1' = m + x1 * exp(logs)} and the inverse is
	 * {@code x1' = (x1 - m) * exp(-logs)}; both return {@code concat(x0, x1')}.
	 *
	 * @param input   the signal, {@code [batch, channels, length]} with an even channel count
	 * @param network the network computing the statistics from {@code x0}
	 *                ({@code [batch, channels/2, length]})
	 * @param reverse whether to apply the inverse transform
	 * @return the transformed signal, shaped like {@code input}
	 * @throws IllegalArgumentException if the shapes do not describe a coupling
	 */
	default CollectionProducer affineCoupling(Producer<PackedCollection> input,
											  UnaryOperator<CollectionProducer> network,
											  boolean reverse) {
		TraversalPolicy shape = shape(input);
		int batch = shape.length(0);
		int channels = shape.length(1);
		int length = shape.length(2);
		if (channels % 2 != 0) {
			throw new IllegalArgumentException("An affine coupling needs an even channel count, not " + shape);
		}

		int halfChannels = channels / 2;
		TraversalPolicy half = shape(batch, halfChannels, length);
		CollectionProducer x = c(input);
		CollectionProducer x0 = x.subset(half, 0, 0, 0);
		CollectionProducer x1 = x.subset(half, 0, halfChannels, 0);

		CollectionProducer stats = network.apply(x0);
		int statChannels = shape(stats).length(1);
		CollectionProducer m;
		CollectionProducer logs = null;
		if (statChannels == halfChannels) {
			m = stats;
		} else if (statChannels == channels) {
			m = stats.subset(half, 0, 0, 0);
			logs = stats.subset(half, 0, halfChannels, 0);
		} else {
			throw new IllegalArgumentException("Coupling statistics " + shape(stats)
					+ " must have " + halfChannels + " or " + channels + " channels");
		}

		CollectionProducer transformed;
		if (reverse) {
			transformed = x1.subtract(m);
			if (logs != null) transformed = transformed.multiply(logs.minus().exp());
		} else {
			transformed = logs == null ? x1 : x1.multiply(logs.exp());
			transformed = transformed.add(m);
		}

		return concat(1, x0, transformed);
	}

	/**
	 * Reverses the channel order of a {@code [batch, channels, length]} signal: the permutation
	 * between coupling layers. It is its own inverse.
	 *
	 * @param input the signal
	 * @return the signal with its channel axis reversed
	 */
	default CollectionProducer flipChannels(Producer<PackedCollection> input) {
		return reverse(1, input);
	}
}
