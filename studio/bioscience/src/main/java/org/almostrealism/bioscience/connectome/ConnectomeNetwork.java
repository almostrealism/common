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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Setup;
import io.almostrealism.relation.Producer;
import org.almostrealism.biology.neuron.ExponentialSynapseNeurons;
import org.almostrealism.biology.neuron.PoissonInput;
import org.almostrealism.collect.CollectionFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CounterRandom;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.Block;
import org.almostrealism.time.SimulationRunner;
import org.almostrealism.time.Temporal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Supplier;
import java.util.function.ToDoubleFunction;
import java.util.stream.Stream;

/**
 * A spiking network over a {@link NeuronConnectome}: every neuron an
 * {@link ExponentialSynapseNeurons} neuron, every synapse a delayed, weighted connection, and a
 * selected set of neurons driven by Poisson inputs. With the default constants this is the
 * whole-brain model of Shiu et al. (2024), "A Drosophila computational brain model reveals
 * sensorimotor processing", which its authors simulate with Brian2.
 *
 * <p>One time step is the PDSL layer {@code connectome_step} in {@code /pdsl/connectome.pdsl}. An
 * external drive flows in, one value per neuron, added to the membrane potential; it is zero
 * unless something outside the network stimulates it. The Poisson input adds its kicks to the
 * drive. The drive then goes to the membrane, while the spikes written into the delay line
 * {@link #DELAY} earlier are read back, multiplied by the connectome's signed synapse counts and
 * by the potential of one synapse ({@link #SYNAPSE_WEIGHT} in the model), and go to the
 * synaptic potential. The neurons take both and emit
 * this step's spikes, which are written into the delay line and flow out of the step. The neuron
 * model and the Poisson input are Java types, placed in the pipe by naming them; the composition
 * around them is PDSL.</p>
 *
 * <p>The delay line has {@code delay + 1} rows of {@code N} spikes. On step {@code k} it is
 * written at row {@code k mod rows} and read at row {@code (k + 1) mod rows}, the row written
 * {@code delay} steps earlier, so the read never sees the row the same step writes.</p>
 *
 * <p>The network may hold several independent replicas of the connectome, stepped together: every
 * neuron, every Poisson draw and every row of the delay line is repeated for each replica, while
 * the connectome is shared, so the synaptic input of all replicas is one sparse product over a
 * batch. Replicas are the trials of an experiment run at once; with one replica the network is a
 * single brain.</p>
 *
 * <p>The network is a {@link Temporal} stepped by a {@link SimulationRunner}, which owns the loop;
 * {@link #getRunner()} returns the runner over this network's step counter. Its {@link Setup}
 * returns every neuron to rest and empties the delay line, so each run of the runner after a
 * reset is a fresh trial for every replica. {@link #meanRates(int, long, int)} runs a number of
 * trials, as many at once as there are replicas, each with its own Poisson draws, and returns the
 * mean firing rate of every neuron.</p>
 *
 * <p>The experiments of Shiu et al. are expressed the way the authors' {@code model.run_exp}
 * expresses them. Besides the set of neurons stimulated at the rate given at construction,
 * {@link #stimulate(double, int...)} drives further sets, each at its own rate (the model's
 * {@code neu_exc2} at {@code r_poi2}, for instance bitter against sugar input), and
 * {@link #silence(int...)} silences neurons. Silencing is the model's: its {@code silence}
 * sets the weight of every synapse <em>out of</em> a silenced neuron to zero (checked in the
 * {@code model.py} whose checksum {@code brian2_reference.py} records in each reference's
 * manifest). A silenced neuron therefore still integrates its input and still spikes, and those
 * spikes are counted by the neurons and by {@link #meanRates(int, long, int)}, as they appear in
 * the model's spike table; none of them reaches another neuron. The neurons carry the silencing
 * ({@link ExponentialSynapseNeurons#silenceOutput(PackedCollection)}), so the delay line holds
 * only the spikes that are transmitted. A readout that should show a silenced neuron as inactive
 * must exclude it explicitly. Every replica is stimulated and silenced alike by these.</p>
 *
 * <p>Replicas can also be stimulated differently, which {@code model.run_exp} cannot express:
 * {@link #stimulateReplicas(Producer, Producer)} adds a Poisson rate and an onset for every
 * neuron of every replica, given as producers that the setup evaluates, so a stimulus protocol
 * drawn on the device (a different stimulated set, rate and onset per trial) changes from one
 * run to the next with no recompilation. A neuron before its onset receives no kicks.</p>
 *
 * <p>Times are in milliseconds and potentials in millivolts; rates are in hertz.</p>
 */
public class ConnectomeNetwork implements Temporal, Setup, Destroyable, CollectionFeatures {

	/** The classpath resource holding the network step. */
	public static final String PDSL_RESOURCE = "/pdsl/connectome.pdsl";

	/** The layer of {@link #PDSL_RESOURCE} that is one network step. */
	public static final String STEP_LAYER = "connectome_step";

	/** The duration of one step. */
	public static final double DT = 0.1;

	/** The resting potential. */
	public static final double REST_POTENTIAL = -52.0;

	/** The potential a spike resets the membrane to. */
	public static final double RESET_POTENTIAL = -52.0;

	/** The potential the membrane must exceed to spike. */
	public static final double THRESHOLD_POTENTIAL = -45.0;

	/** The membrane time constant. */
	public static final double MEMBRANE_TIME = 20.0;

	/** The synaptic time constant. */
	public static final double SYNAPTIC_TIME = 5.0;

	/** The refractory period of a neuron that is not driven by a Poisson input. */
	public static final double REFRACTORY_PERIOD = 2.2;

	/** The synaptic delay. */
	public static final double DELAY = 1.8;

	/** The synaptic potential contributed by one synapse. */
	public static final double SYNAPSE_WEIGHT = 0.275;

	/**
	 * The number of synapses' worth of potential one Poisson spike kicks the membrane by: the
	 * kick is this times the network's synapse weight, as in the model, so a different weight per
	 * synapse scales the Poisson input with it.
	 */
	public static final int POISSON_SYNAPSES = 250;

	/** The number of values of an {@link #activity(Producer)} summary. */
	public static final int ACTIVITY_SIZE = 4;

	/** The position in an {@link #activity(Producer)} summary of the number of active neurons. */
	public static final int ACTIVE_NEURONS = 0;

	/**
	 * The position in an {@link #activity(Producer)} summary of the number of active neurons outside
	 * the stimulated sets.
	 */
	public static final int ACTIVE_UNSTIMULATED_NEURONS = 1;

	/** The position in an {@link #activity(Producer)} summary of the mean rate of the active neurons. */
	public static final int MEAN_ACTIVE_RATE = 2;

	/** The position in an {@link #activity(Producer)} summary of the mean rate of the stimulated neurons. */
	public static final int MEAN_STIMULATED_RATE = 3;

	/** The connectome, which belongs to the caller. */
	private final NeuronConnectome connectome;

	/** The sets of neurons driven by the Poisson input, each at its own rate. */
	private final List<StimulatedSet> stimulated;

	/** The indices of the silenced neurons. */
	private int[] silencedNeurons;

	/** Whether the step or the setup has been built, after which the experiment is fixed. */
	private boolean built;

	/** The number of replicas of the connectome stepped together. */
	private final int replicas;

	/** The step counter, advanced by the runner. */
	private final PackedCollection step;

	/** 1 for each neuron of each replica driven by the Poisson input, written by the setup. */
	private final PackedCollection targets;

	/** The Poisson rate of each neuron of each replica, per millisecond, written by the setup. */
	private final PackedCollection rates;

	/**
	 * 1 for each silenced neuron of each replica, written by the setup, or {@code null} until
	 * {@link #silence(int...)} names a neuron.
	 */
	private PackedCollection silenced;

	/**
	 * The Poisson rate of each neuron of each replica in hertz, added to that of the stimulated
	 * sets, or {@code null} until {@link #stimulateReplicas(Producer, Producer)} is called.
	 */
	private Producer<PackedCollection> replicaRates;

	/**
	 * The step from which each neuron of each replica receives its Poisson input, or {@code null}
	 * until {@link #stimulateReplicas(Producer, Producer)} is called.
	 */
	private Producer<PackedCollection> replicaOnsets;

	/** The onsets written by the setup from {@link #replicaOnsets}, or {@code null} without them. */
	private PackedCollection onsets;

	/** The spike delay line, {@code [delay + 1, replicas * N]}. */
	private final PackedCollection ring;

	/** The spike counts of every neuron summed over the trials of {@link #meanRates(int, long, int)}. */
	private final PackedCollection totals;

	/** The neurons. */
	private final ExponentialSynapseNeurons neurons;

	/** The Poisson input. */
	private final PoissonInput poisson;

	/** The external drive, one membrane kick per neuron per step. */
	private final Producer<PackedCollection> drive;

	/** The silent drive this network allocated, or {@code null} for a caller's drive. */
	private final PackedCollection silentDrive;

	/** The network step built from {@link #PDSL_RESOURCE}. */
	private final Block block;

	/** The runner over this network, created on first use. */
	private SimulationRunner runner;

	/**
	 * Creates a network of one replica with no external drive.
	 *
	 * @param connectome  the connectome; it belongs to the caller
	 * @param poissonRate the rate of the Poisson input to each stimulated neuron, in hertz
	 * @param seed        the Poisson seed of the first trial
	 * @param stimulated  the indices of the neurons driven by the Poisson input, possibly none
	 */
	public ConnectomeNetwork(NeuronConnectome connectome, double poissonRate, int seed, int... stimulated) {
		this(connectome, 1, poissonRate, seed, stimulated);
	}

	/**
	 * Creates a network with no external drive.
	 *
	 * @param connectome  the connectome; it belongs to the caller
	 * @param replicas    the number of independent replicas stepped together
	 * @param poissonRate the rate of the Poisson input to each stimulated neuron, in hertz
	 * @param seed        the Poisson seed of the first trial
	 * @param stimulated  the indices of the neurons driven by the Poisson input, possibly none
	 */
	public ConnectomeNetwork(NeuronConnectome connectome, int replicas, double poissonRate, int seed,
							 int... stimulated) {
		this(connectome, null, SYNAPSE_WEIGHT, replicas, poissonRate, seed, stimulated);
	}

	/**
	 * Creates a network.
	 *
	 * @param connectome  the connectome; it belongs to the caller
	 * @param drive       the external drive, {@code [rows, N]} membrane kicks: row
	 *                    {@code k mod rows} is added on step {@code k}, so a schedule has one row
	 *                    per step and a drive written from outside the network has one row; or
	 *                    {@code null} for none. Every replica receives the same drive. It belongs
	 *                    to the caller
	 * @param synapseWeight the synaptic potential contributed by one synapse, {@link #SYNAPSE_WEIGHT}
	 *                    in the model; a Poisson spike kicks the membrane by
	 *                    {@link #POISSON_SYNAPSES} times this
	 * @param replicas    the number of independent replicas stepped together
	 * @param poissonRate the rate of the Poisson input to each stimulated neuron, in hertz
	 * @param seed        the Poisson seed of the first trial
	 * @param stimulated  the indices of the neurons driven by the Poisson input, possibly none
	 * @throws IllegalArgumentException if there is no replica, the Poisson rate is negative or
	 *                                  above one kick per step, a stimulated neuron is out of range
	 *                                  or named twice, or the drive does not have one column per
	 *                                  neuron; when construction fails after state has been
	 *                                  allocated, that state is released before the failure is thrown
	 */
	public ConnectomeNetwork(NeuronConnectome connectome, PackedCollection drive,
							 double synapseWeight, int replicas, double poissonRate, int seed,
							 int... stimulated) {
		if (replicas <= 0) {
			throw new IllegalArgumentException("A network needs at least one replica, got " + replicas);
		}

		int n = connectome.getNeuronCount();
		int count = replicas * n;
		int delaySteps = (int) ((DELAY + 1e-3 * DT) / DT);
		this.connectome = connectome;
		this.stimulated = new ArrayList<>();
		this.silencedNeurons = new int[0];
		this.replicas = replicas;
		stimulate(poissonRate, stimulated);

		try {
			this.step = new PackedCollection(shape(1));
			this.targets = new PackedCollection(shape(count));
			this.rates = new PackedCollection(shape(count));
			this.ring = new PackedCollection(shape(delaySteps + 1, count));
			this.totals = new PackedCollection(shape(n));
			this.silentDrive = drive == null ? new PackedCollection(shape(1, n)) : null;
			this.drive = scheduled(drive == null ? silentDrive : drive);

			this.neurons = new ExponentialSynapseNeurons(count, DT, REST_POTENTIAL, RESET_POTENTIAL,
					THRESHOLD_POTENTIAL, MEMBRANE_TIME, SYNAPTIC_TIME, REFRACTORY_PERIOD);
			this.neurons.exemptFromRefractoryPeriod(targets);
			this.poisson = new PoissonInput(rates, DT, POISSON_SYNAPSES * synapseWeight, step, seed);

			this.block = stepBlock(synapseWeight, delaySteps, count);
		} catch (RuntimeException | Error e) {
			try {
				destroy();
			} catch (RuntimeException | Error releaseFailure) {
				e.addSuppressed(releaseFailure);
			}

			throw e;
		}
	}

	/**
	 * Drives another set of neurons with Poisson input at its own rate, as the model's second
	 * input set ({@code neu_exc2} at {@code r_poi2}). Like the set given at construction, its
	 * neurons have no refractory period. Every replica receives it, each with its own draws. Call
	 * this before the network is first stepped or set up.
	 *
	 * @param rate    the rate of the Poisson input to each neuron of the set, in hertz
	 * @param neurons the indices of the neurons, none of which is already stimulated; possibly none
	 * @throws IllegalArgumentException if the rate is not a number, negative or above one kick per step, or a
	 *                                  neuron is out of range, named twice or already stimulated
	 * @throws IllegalStateException    if the step or the setup has already been built
	 */
	public void stimulate(double rate, int... neurons) {
		requireUnbuilt();
		if (!(rate >= 0 && rate * 1e-3 * DT <= 1.0)) {
			throw new IllegalArgumentException("Rate " + rate + " Hz is not within [0, "
					+ 1.0 / (1e-3 * DT) + "], at most one kick per step");
		}

		Set<Integer> taken = new HashSet<>();
		stimulated.forEach(set -> Arrays.stream(set.neurons()).forEach(taken::add));
		int[] overlap = Arrays.stream(requireNeurons(neurons)).filter(taken::contains).toArray();
		if (overlap.length > 0) {
			throw new IllegalArgumentException("Neurons " + Arrays.toString(overlap)
					+ " are already stimulated; each neuron is driven at one rate");
		}

		stimulated.add(new StimulatedSet(rate, neurons.clone()));
	}

	/**
	 * Silences neurons as the model does: their outgoing synapses carry nothing, while they still
	 * integrate, spike and are counted (see the class description). The neurons replace any
	 * silenced before. Call this before the network is first stepped or set up.
	 *
	 * @param neurons the indices of the neurons to silence; possibly none
	 * @throws IllegalArgumentException if a neuron is out of range or named twice
	 * @throws IllegalStateException    if the step or the setup has already been built
	 */
	public void silence(int... neurons) {
		requireUnbuilt();
		silencedNeurons = requireNeurons(neurons).clone();
		if (silenced == null && neurons.length > 0) {
			silenced = new PackedCollection(shape(targets));
			this.neurons.silenceOutput(silenced);
		}
	}

	/**
	 * Drives every neuron of every replica with Poisson input at a rate and from an onset of its
	 * own, in addition to the stimulated sets. Both are producers that the setup evaluates
	 * whenever the network is set up (on the first run of its runner and after each
	 * {@link SimulationRunner#reset()}), so a protocol whose producers read a seed that changes
	 * between runs gives every run its own stimulus, while the step and the setup are compiled
	 * once. A neuron with a positive rate here is driven, so it has no refractory period for the
	 * whole run, as the neurons of a stimulated set have none; before its onset it receives no
	 * kicks. A neuron that is also in a stimulated set is driven at the sum of the two rates, and
	 * is exempt from its refractory period once. The caller keeps every rate, and every such sum,
	 * within {@code [0, 1 / dt]} (a neuron above it is kicked on every step) and every onset a
	 * whole number of steps. Call this before the network is first stepped or set up.
	 *
	 * @param rates  producer of the Poisson rate of each neuron of each replica in hertz,
	 *               {@code [replicas * N]} values with replica {@code r}'s neurons at
	 *               {@code r * N}; zero for a neuron that receives no input
	 * @param onsets producer of the first step of each neuron's input, laid out as the rates
	 * @throws IllegalArgumentException if either does not have one value per neuron of every replica
	 * @throws IllegalStateException    if the step or the setup has already been built, or the
	 *                                  replicas are already stimulated this way
	 */
	public void stimulateReplicas(Producer<PackedCollection> rates, Producer<PackedCollection> onsets) {
		requireUnbuilt();
		if (replicaRates != null) {
			throw new IllegalStateException("The replicas are already stimulated");
		}

		int count = targets.getShape().getTotalSize();
		if (shape(rates).getTotalSize() != count || shape(onsets).getTotalSize() != count) {
			throw new IllegalArgumentException("Rates " + shape(rates) + " and onsets " + shape(onsets)
					+ " do not each hold one value for each of " + count + " neurons");
		}

		this.replicaRates = rates;
		this.replicaOnsets = onsets;
		this.onsets = new PackedCollection(shape(count));
		this.poisson.startAt(this.onsets);
	}

	/**
	 * Returns the indices of the silenced neurons.
	 *
	 * @return the indices of the silenced neurons
	 */
	public int[] getSilenced() { return silencedNeurons.clone(); }

	/**
	 * Checks that neuron indices are within the connectome and distinct.
	 *
	 * @param indices the neuron indices
	 * @return the indices
	 * @throws IllegalArgumentException if an index is out of range or given twice
	 */
	private int[] requireNeurons(int... indices) {
		int n = connectome.getNeuronCount();
		if (Arrays.stream(indices).anyMatch(i -> i < 0 || i >= n)) {
			throw new IllegalArgumentException("A neuron index is outside [0, " + n + ")");
		} else if (Arrays.stream(indices).distinct().count() != indices.length) {
			throw new IllegalArgumentException("A neuron index is given twice");
		}

		return indices;
	}

	/**
	 * Fails once the step or the setup has been built, since both read the experiment as it was
	 * then: the setup writes the stimulated and silenced sets it saw, and the step silences the
	 * neurons only if some were silenced.
	 *
	 * @throws IllegalStateException if the step or the setup has been built
	 */
	private void requireUnbuilt() {
		if (built) {
			throw new IllegalStateException("The experiment is fixed once the network has been stepped or set up");
		}
	}

	/**
	 * Builds the network step from {@link #PDSL_RESOURCE} over this network's state, with the
	 * step's output discarded.
	 *
	 * @param synapseWeight the synaptic potential contributed by one synapse
	 * @param delaySteps    the synaptic delay in steps
	 * @param count         the number of neurons over every replica
	 * @return the network step
	 */
	private Block stepBlock(double synapseWeight, int delaySteps, int count) {
		CollectionProducer rows = c((double) (delaySteps + 1));
		Map<String, Object> args = new HashMap<>();
		args.put("weights", connectome.getWeights());
		args.put("synapse_weight", synapseWeight);
		args.put("ring", ring);
		args.put("replica_shape", shape(replicas, connectome.getNeuronCount()));
		args.put("read_row", mod(cp(step).add(c(1.0)), rows));
		args.put("write_row", mod(cp(step), rows));
		args.put("poisson", poisson);
		args.put("neurons", neurons);

		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parseResource(PDSL_RESOURCE);
		Block layer = loader.buildLayer(program, STEP_LAYER, shape(count), args);
		layer.getForward().setReceptor(spikes -> new OperationList("connectome-step-output"));
		return layer;
	}

	/**
	 * Returns the row of a drive schedule that applies to the current step, row
	 * {@code step mod rows}, for every replica. The schedule is read at logical positions, so a
	 * schedule stored sparsely (a collection carrying a compressed-row ordering, one row per step)
	 * is read through its ordering like a dense one. Each position is formed from the row and the
	 * neuron on integers inside the kernel, so a schedule of more than {@code 2^24} positions (a
	 * second of steps for a whole brain) is read exactly on a single-precision backend.
	 *
	 * @param schedule the {@code [rows, N]} drive schedule
	 * @return a producer of the {@code [replicas * N]} drive of the current step
	 * @throws IllegalArgumentException if the schedule does not have one column per neuron
	 */
	protected CollectionProducer scheduled(PackedCollection schedule) {
		int n = connectome.getNeuronCount();
		TraversalPolicy shape = schedule.getShape();
		if (shape.getDimensions() != 2 || shape.length(1) != n) {
			throw new IllegalArgumentException("Drive " + shape + " does not have one column for each of "
					+ n + " neurons");
		}

		CollectionProducer row = mod(cp(step), c((double) shape.length(0)));
		return rows(shape(replicas, n), cp(schedule), row.repeat(replicas)).reshape(shape(replicas * n));
	}

	/**
	 * Builds one network step: the PDSL step applied to this step's external drive.
	 *
	 * @return the operations of one step
	 */
	@Override
	public Supplier<Runnable> tick() {
		built = true;
		return block.forward(drive);
	}

	/**
	 * Returns the network to its initial condition: the neurons at rest with no spikes counted,
	 * an empty delay line, and the Poisson targets, Poisson rates, onsets and silenced neurons of
	 * every replica written.
	 *
	 * @return the operations of the setup
	 */
	@Override
	public Supplier<Runnable> setup() {
		built = true;
		OperationList setup = new OperationList("connectome-network-setup");
		if (replicaRates == null) {
			setup.add(perNeuron(targets, set -> 1.0, null, null));
			setup.add(perNeuron(rates, set -> set.rate() * 1e-3, null, null));
		} else {
			CollectionProducer driven = greaterThan(c(replicaRates), c(0.0));
			setup.add(perNeuron(targets, set -> 1.0, driven, this::max));
			setup.add(perNeuron(rates, set -> set.rate() * 1e-3, c(replicaRates).multiply(c(1e-3)),
					CollectionProducer::add));
			setup.add(a(cp(onsets), c(replicaOnsets).reshape(shape(onsets))));
		}

		if (silenced != null) {
			setup.add(write(silenced, silencedNeurons.length == 0 ? null : connectome.mask(silencedNeurons)));
		}

		setup.add(a(cp(ring.reshape(shape(ring.getShape().getTotalSize()))).each(), c(0.0)));
		setup.add(block.setup());
		return setup;
	}

	/**
	 * Returns the assignment of a value to every stimulated neuron of every replica, and of zero
	 * to every other neuron, combined with a value of each neuron of each replica when one is
	 * given. The combination is chosen by what the destination holds: Poisson rates add, while
	 * the refractory-exemption mask takes the maximum so that a neuron driven both ways still
	 * holds 1, as every other driven neuron does.
	 *
	 * @param destination the {@code [replicas * N]} collection to write
	 * @param value       the value of the neurons of a stimulated set
	 * @param perReplica  producer of the {@code [replicas * N]} values of every neuron of every
	 *                    replica, or {@code null} for none
	 * @param combine     how a stimulated-set value and a per-replica value of one neuron combine,
	 *                    or {@code null} when there are no per-replica values
	 * @return the assignment
	 */
	private Supplier<Runnable> perNeuron(PackedCollection destination, ToDoubleFunction<StimulatedSet> value,
										 CollectionProducer perReplica,
										 BinaryOperator<CollectionProducer> combine) {
		CollectionProducer values = null;
		for (StimulatedSet set : stimulated) {
			if (set.neurons().length == 0) continue;
			CollectionProducer term = connectome.mask(set.neurons()).multiply(c(value.applyAsDouble(set)));
			values = values == null ? term : values.add(term);
		}

		if (perReplica == null) return write(destination, values);

		CollectionProducer own = perReplica.reshape(shape(destination));
		return a(cp(destination), values == null ? own
				: combine.apply(values.traverse(0).repeat(replicas).reshape(shape(destination)), own));
	}

	/**
	 * Returns the assignment of one replica's values to every replica.
	 *
	 * @param destination the {@code [replicas * N]} collection to write
	 * @param values      the {@code [N]} values of one replica, or {@code null} for zero
	 * @return the assignment
	 */
	private Supplier<Runnable> write(PackedCollection destination, CollectionProducer values) {
		return values == null ? a(cp(destination).each(), c(0.0))
				: a(cp(destination), values.traverse(0).repeat(replicas).reshape(shape(destination)));
	}

	/**
	 * Runs a number of trials and returns the firing rate of every neuron averaged over them.
	 * The trials run as many at once as there are replicas: each pass is a fresh network whose
	 * Poisson input has the seed {@code seed + pass}, and every replica of it draws independently.
	 *
	 * @param trials the number of trials, a multiple of the number of replicas
	 * @param steps  the number of steps of each trial
	 * @param seed   the Poisson seed of the first pass
	 * @return producer of the mean firing rate of every neuron in hertz, {@code [N]}, over the
	 *         spike counts of these trials
	 * @throws IllegalArgumentException if the number of trials or steps is not positive, or the
	 *                                  trials are not a multiple of the replicas
	 */
	public CollectionProducer meanRates(int trials, long steps, int seed) {
		if (trials <= 0 || steps <= 0 || trials % replicas != 0) {
			throw new IllegalArgumentException("Trials (" + trials + ") must be a positive multiple of "
					+ replicas + " replicas and steps (" + steps + ") positive");
		}

		int passes = trials / replicas;
		if (seed < 0 || (long) seed + passes > CounterRandom.SEED_LIMIT) {
			// validate the whole seed range up front, so a later pass cannot throw after an earlier one ran
			throw new IllegalArgumentException("Seeds " + seed + " through " + (seed + passes - 1)
					+ " of " + passes + " passes are not all within [0, " + CounterRandom.SEED_LIMIT + ")");
		}

		int n = connectome.getNeuronCount();
		SimulationRunner simulation = getRunner();
		a(cp(totals).each(), c(0.0)).get().run();
		CollectionProducer counts = cp(neurons.getSpikeCounts().reshape(shape(replicas, n)))
				.permute(1, 0).sum(1).reshape(shape(n));
		Runnable accumulate = a(cp(totals), cp(totals).add(counts)).get();

		for (int pass = 0; pass < passes; pass++) {
			poisson.setSeed(seed + pass);
			simulation.reset();
			simulation.run(steps);
			accumulate.run();
		}

		return cp(totals).multiply(c(1000.0 / (trials * steps * DT)));
	}

	/**
	 * Returns how much activity a set of per-neuron rates of this network carries, as reductions
	 * over the whole network computed on the device: the {@link #ACTIVITY_SIZE} values are, at
	 * {@link #ACTIVE_NEURONS}, the number of neurons with a nonzero rate; at
	 * {@link #ACTIVE_UNSTIMULATED_NEURONS}, the number of those outside every stimulated set (the
	 * neurons the activity reached through the connectome); at {@link #MEAN_ACTIVE_RATE}, the mean
	 * rate over the active neurons, zero when none is active; and at {@link #MEAN_STIMULATED_RATE},
	 * the mean rate of the neurons of the stimulated sets, zero when there are none. Neurons driven
	 * only by {@link #stimulateReplicas(Producer, Producer)} are counted as unstimulated, since
	 * which neurons those are can differ between replicas.
	 *
	 * @param rates producer of the {@code [N]} rate of every neuron, such as
	 *              {@link #meanRates(int, long, int)} returns
	 * @return producer of the {@code [}{@link #ACTIVITY_SIZE}{@code ]} activity summary
	 */
	public CollectionProducer activity(Producer<PackedCollection> rates) {
		int n = connectome.getNeuronCount();
		CollectionProducer rate = c(rates).reshape(shape(n));
		CollectionProducer active = greaterThan(rate, c(0.0), c(1.0), c(0.0));
		CollectionProducer activeCount = active.sum(0);

		int[] driven = stimulated.stream().flatMapToInt(set -> Arrays.stream(set.neurons())).toArray();
		CollectionProducer unstimulated = driven.length == 0 ? activeCount
				: active.multiply(c(1.0).subtract(connectome.mask(driven))).sum(0);
		CollectionProducer stimulatedRate = driven.length == 0 ? c(0.0)
				: rate.multiply(connectome.mask(driven)).sum(0).divide(c((double) driven.length));
		CollectionProducer meanActive = rate.sum(0).divide(max(activeCount, c(1.0)));
		return concat(shape(ACTIVITY_SIZE), activeCount, unstimulated, meanActive, stimulatedRate);
	}

	/**
	 * Runs a number of trials from seed zero; see {@link #meanRates(int, long, int)}.
	 *
	 * @param trials the number of trials
	 * @param steps  the number of steps of each trial
	 * @return producer of the mean firing rate of every neuron in hertz, {@code [N]}
	 */
	public CollectionProducer meanRates(int trials, long steps) {
		return meanRates(trials, steps, 0);
	}

	/**
	 * Returns the runner that steps this network over its step counter, creating it on first use.
	 *
	 * @return the runner
	 */
	public SimulationRunner getRunner() {
		if (runner == null) {
			runner = new SimulationRunner(this, DT, step);
		}

		return runner;
	}

	/**
	 * Returns the number of replicas stepped together.
	 *
	 * @return the number of replicas
	 */
	public int getReplicas() { return replicas; }

	/**
	 * Returns the connectome.
	 *
	 * @return the connectome
	 */
	public NeuronConnectome getConnectome() { return connectome; }

	/**
	 * Returns the neurons.
	 *
	 * @return the neurons
	 */
	public ExponentialSynapseNeurons getNeurons() { return neurons; }

	/**
	 * Returns the Poisson input.
	 *
	 * @return the Poisson input
	 */
	public PoissonInput getPoisson() { return poisson; }

	/**
	 * Returns the step counter, which a drive may read.
	 *
	 * @return the step counter, which a drive may read
	 */
	public PackedCollection getStep() { return step; }

	/**
	 * Returns the spike delay line, {@code [delay + 1, replicas * N]}.
	 *
	 * @return the spike delay line
	 */
	public PackedCollection getRing() { return ring; }

	/**
	 * Returns the number of elements of memory this network allocates for its own state: the
	 * step counter, the Poisson targets, rates and seed, the delay line, the spike totals, the
	 * neuron state, the silencing mask once a neuron has been silenced, the onsets once the
	 * replicas are stimulated one by one and, when the network has
	 * no caller's drive, its silent drive. The connectome and a caller's drive belong to the
	 * caller and are not counted.
	 *
	 * @return the number of elements of the network's own state
	 */
	public long getStateMemLength() {
		return Stream.of(step, targets, rates, silenced, onsets, ring, totals, poisson.getSeed(), neurons.getMembrane(),
						neurons.getSynapse(), neurons.getRefractory(), neurons.getSpikes(),
						neurons.getSpikeCounts(), silentDrive)
				.filter(Objects::nonNull)
				.mapToLong(PackedCollection::getMemLength).sum();
	}

	/**
	 * Releases the runner, the step layer, the neurons, the Poisson input and the network's own
	 * state. The step layer releases only what it built for itself: the neurons, the Poisson input
	 * and the delay line it was given are released here, and the connectome's weights, which
	 * belong to the caller, stay alive. Only what has been allocated is released, so the
	 * constructor calls this to release a network whose construction failed part of the way.
	 */
	@Override
	public void destroy() {
		if (runner != null) runner.destroy();
		if (block != null) block.destroy();
		if (poisson != null) poisson.destroy();
		if (neurons != null) neurons.destroy();
		if (ring != null) ring.destroy();
		if (totals != null) totals.destroy();
		if (targets != null) targets.destroy();
		if (rates != null) rates.destroy();
		if (silenced != null) silenced.destroy();
		if (onsets != null) onsets.destroy();
		if (step != null) step.destroy();
		if (silentDrive != null) silentDrive.destroy();
	}

	/**
	 * A set of neurons driven by Poisson input at one rate.
	 *
	 * @param rate    the rate of the input to each neuron, in hertz
	 * @param neurons the indices of the neurons
	 */
	private record StimulatedSet(double rate, int[] neurons) { }
}
