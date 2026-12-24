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

package org.almostrealism.bioscience.connectome;

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CounterRandom;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A randomised stimulus protocol for a {@link ConnectomeNetwork}: a declared distribution from
 * which every trial draws its own stimulus. The protocol names groups of neurons, for example the
 * sensory neurons of one type. In each trial, independently for each group,
 * <ul>
 *   <li>the group is stimulated with probability {@link #getActiveProbability()};</li>
 *   <li>a stimulated group is driven by Poisson input at a rate drawn uniformly from
 *       {@code [minRate, maxRate)} hertz, every neuron of the group at that rate;</li>
 *   <li>its input starts at an onset drawn uniformly from the whole steps
 *       {@code 0 .. round(maxOnset / dt)}, so {@link #getMaxOnset()} milliseconds is the latest
 *       onset, and lasts to the end of the trial.</li>
 * </ul>
 * <p>Groups are disjoint, so every neuron is driven at one rate from one onset.</p>
 *
 * <p>The draws are made on the device, by a {@link CounterRandom} keyed by a seed, so a trial's
 * stimulus is a pure function of the seed and the replica it runs in, reproducible on every
 * backend, and nothing computed on the host is written into device memory. They use the counter
 * {@link #STREAM}, a step a trial never reaches, so a protocol and a network's Poisson input that
 * share a seed draw from independent streams. {@link #stimulate(ConnectomeNetwork)} installs the
 * protocol in a network as per-replica rates and onsets
 * ({@link ConnectomeNetwork#stimulateReplicas(Producer, Producer)}) and returns the
 * {@link Draw} whose seed selects the stimulus of the network's next run.</p>
 */
public class StimulusProtocol {
	/**
	 * The counter of the protocol's draws: {@link CounterRandom#SEED_LIMIT} less one, a step
	 * counter value no trial reaches, so the protocol's stream never coincides with a step's
	 * Poisson draws.
	 */
	public static final int STREAM = CounterRandom.SEED_LIMIT - 1;

	/** The number of uniform draws per replica and group: activity, rate and onset. */
	private static final int DRAWS = 3;

	/** The name of each group. */
	private final List<String> names;

	/** The neuron indices of each group. */
	private final int[][] groups;

	/** The probability that a group is stimulated in a trial. */
	private final double activeProbability;

	/** The lower bound of a stimulated group's rate, in hertz. */
	private final double minRate;

	/** The upper bound of a stimulated group's rate, in hertz. */
	private final double maxRate;

	/** The latest onset, in milliseconds. */
	private final double maxOnset;

	/**
	 * Creates a protocol.
	 *
	 * @param names             the name of each group
	 * @param groups            the neuron indices of each group, disjoint and none empty
	 * @param activeProbability the probability that a group is stimulated in a trial, in {@code [0, 1]}
	 * @param minRate           the lower bound of a stimulated group's rate, in hertz
	 * @param maxRate           the upper bound of a stimulated group's rate, in hertz, at most
	 *                          one kick per step; equal to {@code minRate} for a fixed rate
	 * @param maxOnset          the latest onset, in milliseconds; zero for input from the first step
	 * @throws IllegalArgumentException if there is no group, the names do not match the groups, a
	 *                                  group is empty, a neuron is in two groups or twice in one,
	 *                                  or a probability, rate or onset is out of range
	 */
	public StimulusProtocol(List<String> names, int[][] groups, double activeProbability,
							double minRate, double maxRate, double maxOnset) {
		if (groups.length == 0 || names.size() != groups.length) {
			throw new IllegalArgumentException(names.size() + " names for " + groups.length
					+ " groups; a protocol needs at least one group and a name for each");
		} else if (!(activeProbability >= 0 && activeProbability <= 1)) {
			throw new IllegalArgumentException("Probability " + activeProbability + " is not within [0, 1]");
		} else if (!(minRate >= 0 && minRate <= maxRate && maxRate * 1e-3 * ConnectomeNetwork.DT <= 1.0)) {
			throw new IllegalArgumentException("Rates [" + minRate + ", " + maxRate + "] Hz are not an interval"
					+ " within [0, " + 1.0 / (1e-3 * ConnectomeNetwork.DT) + "], at most one kick per step");
		} else if (!(maxOnset >= 0)) {
			throw new IllegalArgumentException("Onset " + maxOnset + " ms is negative");
		}

		Set<Integer> seen = new HashSet<>();
		for (int[] group : groups) {
			if (group.length == 0) {
				throw new IllegalArgumentException("A group is empty");
			}

			for (int neuron : group) {
				if (!seen.add(neuron)) {
					throw new IllegalArgumentException("Neuron " + neuron + " is in more than one group, or twice in one");
				}
			}
		}

		this.names = List.copyOf(names);
		this.groups = Arrays.stream(groups).map(int[]::clone).toArray(int[][]::new);
		this.activeProbability = activeProbability;
		this.minRate = minRate;
		this.maxRate = maxRate;
		this.maxOnset = maxOnset;
	}

	/** Returns the name of each group. */
	public List<String> getNames() { return names; }

	/** Returns the number of groups. */
	public int getGroupCount() { return groups.length; }

	/**
	 * Returns the neuron indices of a group.
	 *
	 * @param group the index of the group
	 * @return the neuron indices
	 */
	public int[] getGroup(int group) { return groups[group].clone(); }

	/** Returns the probability that a group is stimulated in a trial. */
	public double getActiveProbability() { return activeProbability; }

	/** Returns the lower bound of a stimulated group's rate, in hertz. */
	public double getMinRate() { return minRate; }

	/** Returns the upper bound of a stimulated group's rate, in hertz. */
	public double getMaxRate() { return maxRate; }

	/** Returns the latest onset, in milliseconds. */
	public double getMaxOnset() { return maxOnset; }

	/**
	 * Returns the latest onset in whole steps of {@link ConnectomeNetwork#DT}.
	 *
	 * @return the latest onset step
	 */
	public int getMaxOnsetSteps() { return (int) Math.round(maxOnset / ConnectomeNetwork.DT); }

	/**
	 * Returns a description of the protocol, for a dataset's manifest: the distribution and the
	 * neurons of every group.
	 *
	 * @return the description, in insertion order
	 */
	public Map<String, Object> describe() {
		Map<String, Object> groupMap = new LinkedHashMap<>();
		for (int g = 0; g < groups.length; g++) {
			groupMap.put(names.get(g), groups[g].clone());
		}

		Map<String, Object> description = new LinkedHashMap<>();
		description.put("active_probability", activeProbability);
		description.put("min_rate_hz", minRate);
		description.put("max_rate_hz", maxRate);
		description.put("max_onset_ms", maxOnset);
		description.put("max_onset_steps", getMaxOnsetSteps());
		description.put("stream", STREAM);
		description.put("groups", groupMap);
		return description;
	}

	/**
	 * Installs the protocol in a network: every replica of the network draws its own stimulus,
	 * as a Poisson rate and an onset for each of its neurons, from the returned draw's seed
	 * whenever the network is set up. Call this before the network is first stepped or set up.
	 *
	 * @param network the network, which must not yet have been stepped or set up
	 * @return the draw, whose seed the caller sets before each run and which the caller destroys
	 * @throws IllegalArgumentException if a group's neuron is outside the network's connectome
	 * @throws IllegalStateException    if the network has been built or is already stimulated per replica
	 */
	public Draw stimulate(ConnectomeNetwork network) {
		Draw draw = new Draw(network.getConnectome(), network.getReplicas());
		try {
			network.stimulateReplicas(draw.neuronRates(), draw.neuronOnsets());
			return draw;
		} catch (RuntimeException e) {
			draw.destroy();
			throw e;
		}
	}

	/**
	 * The stimulus of every replica of a network for one run, drawn on the device from a seed. All
	 * of its producers read the seed when they are evaluated, so setting it before a run selects
	 * that run's stimulus, and evaluating them after the run reports the stimulus the run had.
	 */
	public class Draw implements Destroyable, CollectionFeatures, MatrixFeatures {
		/** The number of replicas. */
		private final int replicas;

		/** The number of neurons of one replica. */
		private final int neurons;

		/** The mask of each group, {@code [groups, N]}. */
		private final CollectionProducer masks;

		/** The seed of the draws, a single value. */
		private final PackedCollection seed;

		/** The counter of the draws, a single value holding {@link #STREAM}. */
		private final PackedCollection counter;

		/** The uniform draws, {@code [replicas, groups, 3]}. */
		private final CounterRandom uniform;

		/**
		 * Creates the draws for a number of replicas of a connectome.
		 *
		 * @param connectome the connectome the groups index
		 * @param replicas   the number of replicas
		 * @throws IllegalArgumentException if a group's neuron is outside the connectome
		 */
		protected Draw(NeuronConnectome connectome, int replicas) {
			this.replicas = replicas;
			this.neurons = connectome.getNeuronCount();

			CollectionProducer[] rows = new CollectionProducer[groups.length];
			for (int g = 0; g < groups.length; g++) {
				rows[g] = connectome.mask(groups[g]).reshape(shape(1, neurons));
			}

			this.masks = rows.length == 1 ? rows[0] : concat(0, rows);
			this.seed = new PackedCollection(1);
			this.counter = new PackedCollection(1);
			this.counter.fill(STREAM);
			this.uniform = new CounterRandom(shape(replicas, groups.length, DRAWS), false, seed, counter);
		}

		/** Returns the number of replicas. */
		public int getReplicas() { return replicas; }

		/**
		 * Selects the stimulus of the next run.
		 *
		 * @param seed the seed, in {@code [0, }{@link CounterRandom#SEED_LIMIT}{@code )}
		 * @throws IllegalArgumentException if the seed is out of range
		 */
		public void setSeed(int seed) {
			if (seed < 0 || seed >= CounterRandom.SEED_LIMIT) {
				throw new IllegalArgumentException("Seed " + seed + " is outside [0, "
						+ CounterRandom.SEED_LIMIT + ")");
			}

			this.seed.fill(seed);
		}

		/**
		 * Returns one of the three uniform draws of every replica and group.
		 *
		 * @param draw 0 for activity, 1 for the rate, 2 for the onset
		 * @return a producer of the {@code [replicas, groups]} draws
		 */
		protected CollectionProducer uniform(int draw) {
			return c(uniform).subset(shape(replicas, groups.length, 1), 0, 0, draw)
					.reshape(shape(replicas, groups.length));
		}

		/**
		 * Returns 1 for every group stimulated in each replica and 0 elsewhere.
		 *
		 * @return a producer of the {@code [replicas, groups]} activity
		 */
		public CollectionProducer active() {
			return lessThan(uniform(0), c(activeProbability), c(1.0), c(0.0));
		}

		/**
		 * Returns the rate of every group in each replica in hertz, zero for a group that is not
		 * stimulated.
		 *
		 * @return a producer of the {@code [replicas, groups]} rates
		 */
		public CollectionProducer rates() {
			return active().multiply(uniform(1).multiply(c(maxRate - minRate)).add(c(minRate)));
		}

		/**
		 * Returns the onset of every group in each replica in steps, zero for a group that is not
		 * stimulated.
		 *
		 * @return a producer of the {@code [replicas, groups]} onset steps
		 */
		public CollectionProducer onsets() {
			return active().multiply(floor(uniform(2).multiply(c(getMaxOnsetSteps() + 1.0))));
		}

		/**
		 * Returns the rate of every neuron of every replica, its group's rate or zero.
		 *
		 * @return a producer of the {@code [replicas * N]} rates in hertz
		 */
		public CollectionProducer neuronRates() { return perNeuron(rates()); }

		/**
		 * Returns the onset of every neuron of every replica, its group's onset or zero.
		 *
		 * @return a producer of the {@code [replicas * N]} onset steps
		 */
		public CollectionProducer neuronOnsets() { return perNeuron(onsets()); }

		/**
		 * Spreads a value per replica and group over the neurons of each group.
		 *
		 * @param values producer of the {@code [replicas, groups]} values
		 * @return a producer of the {@code [replicas * N]} values, zero outside every group
		 */
		protected CollectionProducer perNeuron(CollectionProducer values) {
			return matmul(values, masks).reshape(shape(replicas * neurons));
		}

		/**
		 * Returns the stimulus of every group in every bin of a run of each replica: the group's
		 * rate times the fraction of the bin's steps at or after its onset. The bin ending at step
		 * {@code (b + 1) * binSteps} holds {@code rate * clamp(((b + 1) * binSteps - onset) /
		 * binSteps, 0, 1)}.
		 *
		 * @param binSteps the number of steps of a bin
		 * @param bins     the number of bins
		 * @return a producer of the {@code [replicas, bins, groups]} stimulus in hertz
		 */
		public CollectionProducer stimulus(int binSteps, int bins) {
			int g = groups.length;
			CollectionProducer ends = integers(1, bins + 1).multiply(c((double) binSteps))
					.reshape(shape(bins, 1)).traverse(1).repeat(g).reshape(shape(bins, g))
					.traverse(0).repeat(replicas).reshape(shape(replicas, bins, g));
			CollectionProducer starts = onsets().traverse(1).repeat(bins).reshape(shape(replicas, bins, g));
			CollectionProducer rate = rates().traverse(1).repeat(bins).reshape(shape(replicas, bins, g));
			CollectionProducer fraction = min(max(ends.subtract(starts).divide(c((double) binSteps)), c(0.0)), c(1.0));
			return rate.multiply(fraction);
		}

		/** Releases the generator and its seed and counter. */
		@Override
		public void destroy() {
			uniform.destroy();
			seed.destroy();
			counter.destroy();
		}
	}
}
