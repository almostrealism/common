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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.SplitIndexTraversalOrdering;
import org.almostrealism.collect.computations.CounterRandom;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.optimize.Dataset;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.time.SimulationRunner;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/**
 * Simulated activity of a {@link ConnectomeNetwork}: the binned firing rates of a declared set of
 * recorded neurons over many trials, each trial under its own stimulus drawn from a
 * {@link StimulusProtocol}, together with that stimulus. It is the training data of models that
 * learn from the simulated brain (a decoder reading the recorded neurons, a rate model fitted to
 * the spiking one).
 *
 * <p>{@link #generate} runs the trials as many at once as the network has replicas. Before each
 * pass it sets the seed {@code seed + pass} for both the protocol and the network's Poisson input,
 * which draw from independent streams; the network's setup then draws every replica's stimulus on
 * the device. The result is a pure function of the connectome, the network's configuration, the
 * protocol, the recording and the seed.</p>
 *
 * <p>The binning is explicit, because {@link SimulationRunner#record} samples rather than
 * accumulates. The recorded neurons' cumulative spike counts
 * ({@code ExponentialSynapseNeurons.getSpikeCounts()}, zeroed by the network's setup) are read
 * through a gather of those neurons in every replica and recorded once per bin, so sample
 * {@code k} is the count at the end of bin {@code k}. After the pass, one compiled operation
 * subtracts each sample from the next (the first from zero) and scales by the bin width, giving
 * each bin's rate. Nothing is evaluated inside the simulation loop, and every value of the
 * dataset is computed on the device; the host only copies each pass's results into place.</p>
 *
 * <p>A dataset holds, for {@code T} trials, {@code B} bins, {@code C} recorded neurons and
 * {@code G} protocol groups:</p>
 * <ul>
 *   <li>{@value #RATES}, {@code [T, B, C]}: the rate of each recorded neuron in each bin, in hertz;</li>
 *   <li>{@value #STIMULUS}, {@code [T, B, G]}: each group's input rate in each bin, the rate
 *       times the fraction of the bin at or after the onset, in hertz;</li>
 *   <li>{@value #ACTIVE}, {@value #STIMULUS_RATES} and {@value #ONSETS}, each {@code [T, G]}:
 *       whether each group was stimulated in each trial, at what rate in hertz, and from which
 *       step (zero for a group that was not).</li>
 * </ul>
 * <p>{@link #save(File)} writes them as one protobuf collection library ({@value #DATA_FILE},
 * read back with {@link StateDictionary}) and the provenance as {@value #MANIFEST_FILE}.</p>
 *
 * <p>As a {@link Dataset}, it yields one {@link ValueTarget} per trial: the trial's stimulus,
 * {@code [B, G]}, as the input and its binned rates, {@code [B, C]}, as the expected output. Both
 * are views of the dataset's collections, so they live as long as the dataset does.</p>
 */
public class ActivityDataset implements Dataset<PackedCollection>, Destroyable, CollectionFeatures {
	/** The key of the binned rates. */
	public static final String RATES = "rates";

	/** The key of the per-bin stimulus. */
	public static final String STIMULUS = "stimulus";

	/** The key of the per-trial activity of each group. */
	public static final String ACTIVE = "active";

	/** The key of the per-trial rate of each group. */
	public static final String STIMULUS_RATES = "stimulus_rates";

	/** The key of the per-trial onset step of each group. */
	public static final String ONSETS = "onsets";

	/** The file the collections are written to. */
	public static final String DATA_FILE = "activity.pb";

	/** The file the provenance is written to. */
	public static final String MANIFEST_FILE = "manifest.json";

	/** The collections of the dataset, by key, each allocated by {@link #allocate}. */
	private final Map<String, PackedCollection> data;

	/** The provenance of the dataset. */
	private final Map<String, Object> manifest;

	/** The wall-clock time the generation took, in milliseconds. */
	private long wallMillis;

	/** Creates an empty dataset, which {@link #generate} fills. */
	protected ActivityDataset() {
		this.data = new LinkedHashMap<>();
		this.manifest = new LinkedHashMap<>();
	}

	/**
	 * Generates a dataset by running a network under a protocol. The protocol is installed in the
	 * network, which therefore must not yet have been stepped or set up, and the network's runner
	 * keeps the recording; the network stays the caller's and is spent for other experiments.
	 *
	 * @param network  the network, not yet stepped or set up; it belongs to the caller
	 * @param protocol the stimulus protocol
	 * @param recorded the indices of the recorded neurons
	 * @param binSteps the number of steps of a bin
	 * @param bins     the number of bins of a trial
	 * @param trials   the number of trials, a multiple of the network's replicas
	 * @param seed     the seed of the first pass
	 * @return the dataset, which the caller destroys
	 * @throws IllegalArgumentException if no neuron is recorded, a recorded neuron is out of range
	 *                                  or given twice, a count is not positive, the trials are not
	 *                                  a multiple of the replicas, or a pass's seed is out of range
	 */
	public static ActivityDataset generate(ConnectomeNetwork network, StimulusProtocol protocol,
										   int[] recorded, int binSteps, int bins, int trials, int seed) {
		int replicas = network.getReplicas();
		int n = network.getConnectome().getNeuronCount();
		if (recorded.length == 0 || Arrays.stream(recorded).anyMatch(i -> i < 0 || i >= n)
				|| Arrays.stream(recorded).distinct().count() != recorded.length) {
			throw new IllegalArgumentException("Recorded neurons must be distinct indices within [0, " + n + ")");
		} else if (binSteps <= 0 || bins <= 0 || trials <= 0 || trials % replicas != 0) {
			throw new IllegalArgumentException("Bins of " + binSteps + " steps, " + bins + " bins and "
					+ trials + " trials must be positive, the trials a multiple of " + replicas + " replicas");
		}

		int passes = trials / replicas;
		if (seed < 0 || (long) seed + passes > CounterRandom.SEED_LIMIT) {
			throw new IllegalArgumentException("Seeds " + seed + " through " + (seed + passes - 1)
					+ " are not all valid seeds");
		}

		long start = System.currentTimeMillis();
		ActivityDataset dataset = new ActivityDataset();
		try (Generation generation = new Generation(dataset, network, protocol, recorded, binSteps, bins, trials)) {
			for (int pass = 0; pass < passes; pass++) {
				generation.run(pass, seed + pass);
			}
		} catch (RuntimeException | Error e) {
			dataset.destroy();
			throw e;
		}

		dataset.wallMillis = System.currentTimeMillis() - start;
		Map<String, Object> manifest = dataset.manifest;
		manifest.put("connectome_sha256", network.getConnectome().getChecksum());
		manifest.put("neurons", n);
		manifest.put("seed", seed);
		manifest.put("trials", trials);
		manifest.put("replicas", replicas);
		manifest.put("dt_ms", ConnectomeNetwork.DT);
		manifest.put("bin_steps", binSteps);
		manifest.put("bin_ms", binSteps * ConnectomeNetwork.DT);
		manifest.put("bins", bins);
		manifest.put("trial_ms", (double) binSteps * bins * ConnectomeNetwork.DT);
		manifest.put("recorded", recorded.clone());
		manifest.put("recorded_body_ids", Arrays.stream(recorded).mapToLong(network.getConnectome()::getBodyId).toArray());
		manifest.put("silenced", network.getSilenced());
		manifest.put("protocol", protocol.describe());
		manifest.put("wall_ms", dataset.wallMillis);
		return dataset;
	}

	/**
	 * Allocates a collection of the dataset, which the dataset owns from now on.
	 *
	 * @param key   the key of the collection
	 * @param shape the shape of the collection
	 * @return the collection
	 */
	private PackedCollection allocate(String key, TraversalPolicy shape) {
		PackedCollection collection = new PackedCollection(shape);
		data.put(key, collection);
		return collection;
	}

	/**
	 * Returns a collection of the dataset.
	 *
	 * @param key one of {@value #RATES}, {@value #STIMULUS}, {@value #ACTIVE},
	 *            {@value #STIMULUS_RATES} and {@value #ONSETS}
	 * @return the collection, owned by the dataset
	 * @throws IllegalArgumentException if there is no such collection
	 */
	public PackedCollection get(String key) {
		PackedCollection collection = data.get(key);
		if (collection == null) throw new IllegalArgumentException("No collection " + key);
		return collection;
	}

	/** Returns the binned rates, {@code [trials, bins, recorded]}, in hertz. */
	public PackedCollection getRates() { return get(RATES); }

	/** Returns the per-bin stimulus, {@code [trials, bins, groups]}, in hertz. */
	public PackedCollection getStimulus() { return get(STIMULUS); }

	/** Returns the number of trials. */
	public int getTrialCount() { return getRates().getShape().length(0); }

	/**
	 * Returns one {@link ValueTarget} per trial: the trial's per-bin stimulus, {@code [bins, groups]},
	 * as the input and its binned rates, {@code [bins, recorded]}, as the expected output. Both are
	 * views of the dataset's collections.
	 *
	 * @return an iterator over the trials
	 */
	@Override
	public Iterator<ValueTarget<PackedCollection>> iterator() {
		PackedCollection stimulus = getStimulus();
		PackedCollection rates = getRates();
		TraversalPolicy input = stimulus.getShape().subset(1);
		TraversalPolicy output = rates.getShape().subset(1);
		return IntStream.range(0, getTrialCount())
				.mapToObj(t -> ValueTarget.<PackedCollection>of(
						stimulus.range(input, t * input.getTotalSize()),
						rates.range(output, t * output.getTotalSize())))
				.iterator();
	}

	/** Returns the provenance written to {@value #MANIFEST_FILE}. */
	public Map<String, Object> getManifest() { return manifest; }

	/**
	 * Returns the wall-clock time the generation took, in milliseconds.
	 *
	 * @return the wall-clock time
	 */
	public long getWallMillis() { return wallMillis; }

	/**
	 * Writes the dataset into a directory: the collections as {@value #DATA_FILE} and the
	 * provenance as {@value #MANIFEST_FILE}.
	 *
	 * @param directory the directory, created if absent
	 * @throws IOException if a file cannot be written
	 */
	public void save(File directory) throws IOException {
		Files.createDirectories(directory.toPath());
		new StateDictionary(data).save(new File(directory, DATA_FILE).toPath());
		new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)
				.writeValue(new File(directory, MANIFEST_FILE), manifest);
	}

	/** Releases the collections. */
	@Override
	public void destroy() {
		Destroyable.destroy(data.values());
		data.clear();
		Destroyable.super.destroy();
	}

	/**
	 * The state of one generation into a dataset: the protocol's draw, the recording of the
	 * gathered spike counts, the compiled operations that turn one pass into its results, and the
	 * per-pass results they write. Destroying it releases all of that and leaves the dataset's
	 * collections, which the dataset owns, alone.
	 */
	private static final class Generation implements Destroyable, CollectionFeatures {
		/** The network; it belongs to the caller. */
		private final ConnectomeNetwork network;

		/** The number of steps of a trial. */
		private final long steps;

		/** The compiled operations that write the per-pass results, released before what they read. */
		@Owned(order = 0)
		private List<Runnable> results;

		/** The per-pass results, each {@code [replicas, ...]}, in the order of {@link #targets}. */
		@Owned(order = 1)
		private List<PackedCollection> outputs;

		/** The dataset's collection each per-pass result is copied into; they belong to the dataset. */
		private final List<PackedCollection> targets;

		/** The lanes of the gather of the recorded neurons in every replica. */
		@Owned(order = 1)
		private PackedCollection lanes;

		/** The protocol's draw, installed in the network. */
		@Owned(order = 1)
		private StimulusProtocol.Draw draw;

		/**
		 * Installs the protocol, the recording and the per-pass operations, allocating the
		 * dataset's collections. If this fails, whatever was created so far is released.
		 *
		 * @param dataset  the dataset to fill
		 * @param network  the network
		 * @param protocol the protocol
		 * @param recorded the recorded neurons
		 * @param binSteps the steps of a bin
		 * @param bins     the bins of a trial
		 * @param trials   the trials
		 */
		Generation(ActivityDataset dataset, ConnectomeNetwork network, StimulusProtocol protocol,
				   int[] recorded, int binSteps, int bins, int trials) {
			this.network = network;
			this.steps = (long) binSteps * bins;
			this.results = new ArrayList<>();
			this.outputs = new ArrayList<>();
			this.targets = new ArrayList<>();

			try {
				build(dataset, protocol, recorded, binSteps, bins, trials);
			} catch (RuntimeException | Error e) {
				destroy();
				throw e;
			}
		}

		/**
		 * Builds what the constructor installs.
		 *
		 * @param dataset  the dataset to fill
		 * @param protocol the protocol
		 * @param recorded the recorded neurons
		 * @param binSteps the steps of a bin
		 * @param bins     the bins of a trial
		 * @param trials   the trials
		 */
		private void build(ActivityDataset dataset, StimulusProtocol protocol, int[] recorded,
						   int binSteps, int bins, int trials) {
			int replicas = network.getReplicas();
			int n = network.getConnectome().getNeuronCount();
			int c = recorded.length;
			int g = protocol.getGroupCount();
			this.draw = protocol.stimulate(network);

			int[] positions = new int[replicas * c];
			for (int r = 0; r < replicas; r++) {
				for (int j = 0; j < c; j++) {
					positions[r * c + j] = r * n + recorded[j];
				}
			}

			this.lanes = PackedCollection.ofSplitIndices(positions);
			PackedCollection counts = new PackedCollection(shape(replicas * c), 0,
					network.getNeurons().getSpikeCounts(), 0, new SplitIndexTraversalOrdering(lanes));
			SimulationRunner.Recording recording = network.getRunner().record(cp(counts), binSteps, bins);

			CollectionProducer cumulative = cp(recording.getBuffer());
			CollectionProducer previous = bins == 1 ? zeros(shape(1, replicas * c))
					: pad(shape(bins, replicas * c), cumulative.subset(shape(bins - 1, replicas * c), 0, 0), 1, 0);
			CollectionProducer rates = cumulative.subtract(previous)
					.multiply(c(1000.0 / (binSteps * ConnectomeNetwork.DT)))
					.reshape(shape(bins, replicas, c)).permute(1, 0, 2);

			add(dataset, RATES, rates, trials, shape(replicas, bins, c));
			add(dataset, STIMULUS, draw.stimulus(binSteps, bins), trials, shape(replicas, bins, g));
			add(dataset, ACTIVE, draw.active(), trials, shape(replicas, g));
			add(dataset, STIMULUS_RATES, draw.rates(), trials, shape(replicas, g));
			add(dataset, ONSETS, draw.onsets(), trials, shape(replicas, g));
		}

		/**
		 * Adds a per-pass result: its collection, the dataset's collection it fills, and the
		 * compiled assignment that writes it.
		 *
		 * @param dataset the dataset to fill
		 * @param key     the key of the result
		 * @param value   producer of the result of one pass
		 * @param trials  the number of trials
		 * @param shape   the shape of one pass's result, replicas first
		 */
		private void add(ActivityDataset dataset, String key, CollectionProducer value, int trials,
						 TraversalPolicy shape) {
			PackedCollection out = new PackedCollection(shape);
			outputs.add(out);
			targets.add(dataset.allocate(key, shape.replaceDimension(0, trials)));
			results.add(a(cp(out), value.reshape(shape)).get());
		}

		/**
		 * Runs one pass and copies its results into the dataset.
		 *
		 * @param index the index of the pass
		 * @param seed  the seed of the pass, for the protocol and the Poisson input
		 */
		void run(int index, int seed) {
			draw.setSeed(seed);
			network.getPoisson().setSeed(seed);
			SimulationRunner runner = network.getRunner();
			runner.reset();
			runner.run(steps);
			results.forEach(Runnable::run);

			for (int i = 0; i < outputs.size(); i++) {
				PackedCollection out = outputs.get(i);
				targets.get(i).setFrom(index * out.getMemLength(), out);
			}
		}
	}
}
