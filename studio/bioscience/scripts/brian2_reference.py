"""Brian2 reference runs of the Shiu et al. (2024) whole-brain model.

The platform's spiking network (ConnectomeNetwork in studio/bioscience) is
checked against Brian2, the simulator the model was written for:

``synthetic``
    Runs the model's neuron and synapse equations on a converted connectome
    (by default the committed synthetic fixture) under a fixed, seeded schedule
    of membrane kicks, and writes the schedule and every spike as dense
    ``(step, neuron)`` events (the kicks in compressed rows by step, which is
    how the Java test builds its drive). The schedule makes the run deterministic, so
    the Java test can require the same spikes on the same steps. ``--silence``
    silences neurons as the authors' model does (see ``silenced_weights``).
    ``--text`` writes the same events as one JSON file (``events.json``)
    instead of safetensors, for a reference small enough to commit as text
    (every kick is ``kick_mv``, so the text form leaves the kick values out).

``circuit``
    Cuts the sugar circuit out of the FlyWire 630 connectome: every neuron that
    fires in a ``sugar`` reference run, with the edges joining them, written as
    a converted connectome by ``connectome_csr``. Then runs it as ``synthetic``
    does, with the model's own synapse weight and the kicks on the sugar
    neurons, for a test that exercises a real connectome at a scale every
    runner can afford.

``sugar``
    Runs the authors' own ``model.run_exp`` unchanged (from a checkout of
    their repository) for the sugar-sensing experiment: Poisson input to the 21
    sugar gustatory receptor neurons. Writes the spike table it produces, the
    mean rate of every neuron in the order of the converted FlyWire connectome
    (the authors' completeness order), and a manifest.

``experiment``
    Runs the same ``model.run_exp`` unchanged on any converted connectome (for
    example MaleCNS): writes the connectome as the two tables the authors'
    model reads, a neuron table indexed by body id and a connectivity table of
    presynaptic index, postsynaptic index and signed synapse count, then drives
    the neurons named by body id or by cell type (optionally on one side)
    with Poisson input. A second set, named the same way with the ``--stimulate2``
    options, is driven at its own rate (``--rate2``), and the neurons named by
    the ``--silence`` options are silenced: these are the model's ``neu_exc2``,
    ``r_poi2`` and ``neu_slnc``. Writes
    the same outputs as ``sugar``, rates in the connectome's index order.

``summarize``
    Reads ``sugar`` or ``experiment`` outputs and prints, per run, the
    quantities a calibration of the model is judged on: the number of neurons
    above 10 Hz (over all trials and within each trial) and, for watched
    neurons such as MN9, the mean rate, the trials in which it fired and the
    median and interquartile range of its first-spike time.

Brian2 (and, for ``circuit``, ``sugar`` and ``experiment``, pandas and
pyarrow, and for ``sugar`` and ``experiment`` joblib) must be installed; all
are listed in requirements.txt. They are imported only inside the functions
that run a reference, so the script's tests need only numpy.

Usage:
    brian2_reference.py synthetic --connectome <csr dir> [--silence 2,7] [--text] --output <dir>
    brian2_reference.py circuit --source <FlyWire dir> --rates <sugar output> \\
        --connectome-output <dir> --output <dir>
    brian2_reference.py sugar --repo <model repo> --snapshot 630 --rate 150 \\
        --trials 30 --processes 8 --output <dir>
    brian2_reference.py experiment --repo <model repo> --connectome <csr dir> \\
        --name <name> --stimulate-types LB3a,LB3b,LB3c,LB3d --rate 150 --trials 30 \\
        [--stimulate2-ids <body ids> --rate2 100] [--silence-ids <body ids>] \\
        --processes 8 --output <dir>
    brian2_reference.py summarize --watch <MN9 body ids> <run dir> [<run dir> ...]
"""

import argparse
import json
import os
import sys
import tempfile

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import connectome_csr  # noqa: E402
import flywire  # noqa: E402
import male_cns  # noqa: E402

DT_MS = 0.1
KICK_MV = 250 * 0.275
SYNTHETIC_SEED = 20261031
SYNTHETIC_STEPS = 2000
SYNTHETIC_RATE_HZ = 150.0
SYNTHETIC_DRIVEN = (0, 1, 2, 3, 4)
SYNTHETIC_SYNAPSE_MV = 4.0
SYNAPSE_MV = 0.275
CIRCUIT_NAME = "flywire-630-sugar-circuit"
CIRCUIT_SEED = 20261101
CIRCUIT_STEPS = 5000
CIRCUIT_RATE_HZ = 200.0
ACTIVE_HZ = 10.0

SUGAR_NEURONS = (
    720575940624963786, 720575940630233916, 720575940637568838, 720575940638202345,
    720575940617000768, 720575940630797113, 720575940632889389, 720575940621754367,
    720575940621502051, 720575940640649691, 720575940639332736, 720575940616885538,
    720575940639198653, 720575940620900446, 720575940617937543, 720575940632425919,
    720575940633143833, 720575940612670570, 720575940628853239, 720575940629176663,
    720575940611875570,
)

KICKS_OUTPUT = "kicks.safetensors"
SPIKES_OUTPUT = "spikes.safetensors"
EVENTS_OUTPUT = "events.json"
RATES_OUTPUT = "rates.safetensors"
MANIFEST_OUTPUT = "manifest.json"
NEURONS_INPUT = "neurons.csv"
CONNECTIVITY_INPUT = "connectivity.parquet"


def kick_schedule(neurons, driven, steps, rate_hz, seed):
    """Draws a fixed schedule of membrane kicks: independent Bernoulli trials.

    Returns:
        A ``[steps, neurons]`` float array holding ``KICK_MV`` where a driven
        neuron is kicked and 0 elsewhere.
    """
    rng = np.random.default_rng(seed)
    drive = np.zeros((steps, neurons))
    draws = rng.random((steps, len(driven))) < rate_hz * DT_MS * 1e-3
    drive[:, list(driven)] = draws * KICK_MV
    return drive


def events(array):
    """Returns the ``(step, neuron)`` position of every nonzero entry of a
    ``[steps, neurons]`` array, in step-major order, as an int array of shape
    ``[k, 2]``."""
    return np.argwhere(array).astype(np.int64).reshape(-1, 2)


def compressed_steps(array):
    """Returns a ``[steps, neurons]`` array in compressed sparse rows, one row
    per step: the ``steps + 1`` row offsets, and the neuron and value of each
    nonzero entry in step-major order. This is the form the Java test reads a
    kick schedule in, as a collection with a compressed-row ordering."""
    steps, neurons = np.nonzero(array)
    offsets = np.zeros(array.shape[0] + 1, dtype=np.int64)
    np.cumsum(np.bincount(steps, minlength=array.shape[0]), out=offsets[1:])
    return offsets, neurons.astype(np.int64), array[steps, neurons]


def connectivity(connectome):
    """Returns the edges of a converted connectome as three int64 arrays: the
    presynaptic index, the postsynaptic index and the signed synapse count of
    each edge, in the order of its compressed rows."""
    offsets = connectome["row_offsets"].astype(np.int64)
    post = np.repeat(np.arange(len(offsets) - 1), np.diff(offsets))
    return connectome["presynaptic"].astype(np.int64), post, connectome["weights"].astype(np.int64)


def stimulated_indices(body_ids, annotations, ids=(), types=(), sides=()):
    """Returns the sorted indices of the neurons named by body id or by cell
    type.

    Args:
        body_ids: the body id of each neuron, in index order.
        annotations: ``(type, superclass, class, transmitter, side)`` per neuron.
        ids: body ids of neurons to include.
        types: cell types whose neurons are included.
        sides: when not empty, only the neurons of ``types`` on one of these
            sides are included; ``ids`` are included whatever their side.

    Raises:
        SystemExit: if a body id or a type names no neuron, or nothing is named.
    """
    index = {int(b): i for i, b in enumerate(body_ids)}
    missing = [b for b in ids if int(b) not in index]
    if missing:
        raise SystemExit("body ids not in the connectome: %s" % missing)
    present = {a[0] for a in annotations}
    unknown = [t for t in types if t not in present]
    if unknown:
        raise SystemExit("cell types not in the connectome: %s" % unknown)
    chosen = {index[int(b)] for b in ids} | {i for i, a in enumerate(annotations)
                                             if a[0] in types and (not sides or a[4] in sides)}
    if not chosen:
        raise SystemExit("no neuron is stimulated: name body ids or cell types")
    return sorted(chosen)


def optional_indices(body_ids, annotations, ids=(), types=(), sides=()):
    """Returns the sorted indices of the neurons named by body id or by cell
    type, as ``stimulated_indices`` does, or no indices when nothing is named:
    the second stimulated set and the silenced set are optional. Sides named
    without an id or a type are rejected by ``stimulated_indices`` rather than
    silently dropped."""
    return stimulated_indices(body_ids, annotations, ids, types, sides) if ids or types or sides else []


def silenced_weights(pre, signed, silenced):
    """Returns the signed synapse counts of a connectome with every synapse
    out of a silenced neuron set to zero.

    This is how the authors' model silences a neuron: ``model.silence`` sets
    ``w`` to zero on every synapse whose presynaptic index is the neuron's
    (``syn.w['<i> == i'] = 0``). Only the outgoing synapses change. A silenced
    neuron still integrates its input and may still spike, and its spikes are
    recorded, but none of them reaches another neuron.

    Args:
        pre: the presynaptic index of each edge.
        signed: the signed synapse count of each edge.
        silenced: the indices of the silenced neurons.
    """
    return np.where(np.isin(pre, np.asarray(list(silenced), dtype=np.int64)), 0, signed)


def write_model_inputs(directory, body_ids, connectome):
    """Writes a converted connectome as the two tables the authors' model
    reads: ``neurons.csv``, indexed by body id in index order (the model's
    neuron index), and ``connectivity.parquet`` with the presynaptic index,
    postsynaptic index and signed synapse count of every edge.

    Returns:
        The paths of the neuron table and of the connectivity table.
    """
    import pandas as pd

    neurons_path = os.path.join(directory, NEURONS_INPUT)
    connectivity_path = os.path.join(directory, CONNECTIVITY_INPUT)
    pd.DataFrame({"Completed": True}, index=pd.Index(body_ids, name="")).to_csv(neurons_path)
    pre, post, signed = connectivity(connectome)
    pd.DataFrame({flywire.PRE_INDEX: pre, flywire.POST_INDEX: post,
                  flywire.COUNT: np.abs(signed), flywire.EXCITATORY + " x " + flywire.COUNT: signed}
                 ).to_parquet(connectivity_path)
    return neurons_path, connectivity_path


def run_kicks(connectome, drive, driven, synapse_mv, silenced=()):
    """Runs the model's equations on a connectome under a kick schedule.

    Args:
        connectome: a dict of the converted tensors (row_offsets, presynaptic,
            weights), rows postsynaptic.
        drive: the ``[steps, neurons]`` kick schedule in millivolts.
        driven: the indices of the kicked neurons, which have no refractory
            period, as Poisson targets have in the model.
        synapse_mv: the synaptic potential of one synapse in millivolts: the
            model's ``SYNAPSE_MV`` for a real connectome; the small synthetic
            connectome needs more to carry activity beyond the kicked neurons.
        silenced: the indices of the neurons whose outgoing synapses are
            silenced, as the authors' model silences them (``silenced_weights``).

    Returns:
        The ``[steps, neurons]`` spike array, 1 where a neuron spiked.
    """
    from brian2 import (NeuronGroup, Synapses, SpikeGeneratorGroup, SpikeMonitor,
                        Network, defaultclock, mV, ms)

    steps, n = drive.shape
    defaultclock.dt = DT_MS * ms
    namespace = {"v_0": -52 * mV, "v_rst": -52 * mV, "v_th": -45 * mV,
                 "t_mbr": 20 * ms, "tau": 5 * ms}
    neurons = NeuronGroup(n, """
        dv/dt = (v_0 - v + g) / t_mbr : volt (unless refractory)
        dg/dt = -g / tau               : volt (unless refractory)
        rfc                            : second
        """, method="linear", threshold="v > v_th", reset="v = v_rst; g = 0 * mV",
        refractory="rfc", namespace=namespace)
    neurons.v = -52 * mV
    neurons.g = 0 * mV
    neurons.rfc = 2.2 * ms
    neurons.rfc[list(driven)] = 0 * ms

    pre, post, signed = connectivity(connectome)
    synapses = Synapses(neurons, neurons, "w : volt", on_pre="g += w", delay=1.8 * ms)
    synapses.connect(i=pre, j=post)
    synapses.w = silenced_weights(pre, signed, silenced).astype(np.float64) * synapse_mv * mV

    kick_steps, kick_neurons = np.nonzero(drive)
    generator = SpikeGeneratorGroup(n, kick_neurons, kick_steps * DT_MS * ms)
    kicks = Synapses(generator, neurons, on_pre="v_post += %r * mV" % KICK_MV)
    kicks.connect(j="i")

    monitor = SpikeMonitor(neurons)
    Network(neurons, synapses, generator, kicks, monitor).run(steps * DT_MS * ms)

    spikes = np.zeros((steps, n))
    spike_steps = np.round(np.asarray(monitor.t / ms) / DT_MS).astype(np.int64)
    spikes[spike_steps, np.asarray(monitor.i)] = 1
    return spikes


def write_events(output, drive, spikes, text=False):
    """Writes the kicks of a run in compressed rows by step (``kick_offsets``,
    ``kick_neurons``, ``kick_values``) and its spikes as ``(step, neuron)``
    events, flattened.

    Args:
        output: the output directory.
        drive: the ``[steps, neurons]`` kick schedule.
        spikes: the ``[steps, neurons]`` spike array.
        text: whether to write the integer arrays (``kick_offsets``,
            ``kick_neurons``, ``spikes``) as one JSON object (``EVENTS_OUTPUT``)
            rather than writing all four as two safetensors files. The kick
            values are left out of the text form: every kick of a schedule is
            ``KICK_MV``, which the manifest records as ``kick_mv``.
    """
    os.makedirs(output, exist_ok=True)
    offsets, neurons, values = compressed_steps(drive)
    if text:
        if np.any(values != KICK_MV):
            raise SystemExit("a text reference needs every kick to be %s mV" % KICK_MV)
        with open(os.path.join(output, EVENTS_OUTPUT), "w") as out:
            json.dump({
                "kick_offsets": [int(i) for i in offsets],
                "kick_neurons": [int(i) for i in neurons],
                "spikes": [int(i) for i in events(spikes).reshape(-1)],
            }, out, sort_keys=True)
            out.write("\n")
        return
    male_cns.write_safetensors(os.path.join(output, KICKS_OUTPUT), [
        ("kick_offsets", "I32", offsets), ("kick_neurons", "I32", neurons), ("kick_values", "F32", values)])
    male_cns.write_safetensors(os.path.join(output, SPIKES_OUTPUT), [("spikes", "I32", events(spikes))])


def write_manifest(output, manifest):
    """Writes the manifest and the checksums of every file in the output."""
    import brian2

    manifest = dict(manifest, brian2_version=brian2.__version__, dt_ms=DT_MS)
    with open(os.path.join(output, MANIFEST_OUTPUT), "w") as out:
        json.dump(manifest, out, indent=2, sort_keys=True)
        out.write("\n")
    names = sorted(name for name in os.listdir(output) if name != "SHA256SUMS")
    with open(os.path.join(output, "SHA256SUMS"), "w") as out:
        for name in names:
            out.write("%s  %s\n" % (male_cns.sha256(os.path.join(output, name)), name))


def synthetic_command(args):
    connectome = male_cns.read_safetensors(os.path.join(args.connectome, connectome_csr.TENSORS_OUTPUT))
    n = len(connectome["row_offsets"]) - 1
    silenced = parse_ints(args.silence)
    if any(i < 0 or i >= n for i in silenced):
        raise SystemExit("silenced neurons outside 0..%d: %s" % (n - 1, silenced))
    drive = kick_schedule(n, SYNTHETIC_DRIVEN, args.steps, SYNTHETIC_RATE_HZ, SYNTHETIC_SEED)
    spikes = run_kicks(connectome, drive, SYNTHETIC_DRIVEN, args.synapse_weight, silenced)

    write_events(args.output, drive, spikes, args.text)
    write_manifest(args.output, {
        "experiment": "synthetic kick schedule",
        "connectome": os.path.basename(os.path.normpath(args.connectome)),
        "steps": args.steps,
        "driven": list(SYNTHETIC_DRIVEN),
        "silenced": silenced,
        "rate_hz": SYNTHETIC_RATE_HZ,
        "kick_mv": KICK_MV,
        "synapse_mv": args.synapse_weight,
        "seed": SYNTHETIC_SEED,
        "spikes": int(spikes.sum()),
        "spikes_per_neuron": spikes.sum(axis=0).astype(int).tolist(),
    })
    print("%d spikes over %d steps" % (spikes.sum(), args.steps))


def circuit_command(args):
    rates = male_cns.read_safetensors(os.path.join(args.rates, RATES_OUTPUT))["rates"]
    with open(os.path.join(args.rates, MANIFEST_OUTPUT)) as source:
        reference = json.load(source)
    full = connectome_csr.read_flywire(args.source, reference["snapshot"])
    keep = rates > 0
    keep[reference["stimulated_indices"]] = True
    rule = "the neurons that fire in %s (%d trials)" % (reference["experiment"], reference["trials"])
    circuit = full.subset(CIRCUIT_NAME, keep, rule)
    source_sums = male_cns.source_checksums(args.source, circuit.sources)
    command = "python " + " ".join([os.path.basename(__file__)] + sys.argv[1:])
    connectome_csr.convert(circuit, args.connectome_output, 1, source_sums, command)

    connectome = male_cns.read_safetensors(os.path.join(args.connectome_output, connectome_csr.TENSORS_OUTPUT))
    index = {int(b): i for i, b in enumerate(circuit.body_ids)}
    driven = [index[b] for b in SUGAR_NEURONS]
    drive = kick_schedule(len(circuit.body_ids), driven, args.steps, CIRCUIT_RATE_HZ, CIRCUIT_SEED)
    spikes = run_kicks(connectome, drive, driven, SYNAPSE_MV)

    write_events(args.output, drive, spikes)
    write_manifest(args.output, {
        "experiment": "sugar circuit kick schedule",
        "connectome": CIRCUIT_NAME,
        "circuit_source": reference["experiment"],
        "steps": args.steps,
        "driven": driven,
        "rate_hz": CIRCUIT_RATE_HZ,
        "kick_mv": KICK_MV,
        "synapse_mv": SYNAPSE_MV,
        "seed": CIRCUIT_SEED,
        "spikes": int(spikes.sum()),
        "spikes_per_neuron": spikes.sum(axis=0).astype(int).tolist(),
    })
    print("%d neurons, %d spikes over %d steps" % (len(circuit.body_ids), spikes.sum(), args.steps))


def run_model(args, name, stimulated, path_comp, path_con, manifest, stimulated2=(), silenced=()):
    """Runs the authors' ``model.run_exp`` unchanged with Poisson input to some
    neurons, then writes the mean rate of every neuron in the order of the
    neuron table and a manifest.

    Args:
        args: the parsed arguments: ``repo``, ``rate``, ``trials``,
            ``processes``, ``output`` and an optional ``synapse_weight``,
            ``duration_ms`` (the length of a trial; the model's own when absent)
            and ``rate2`` (the rate of the second set, the model's ``r_poi2``).
        name: the experiment name, which names the spike table.
        stimulated: the body ids of the neurons driven by Poisson input.
        path_comp: the neuron table, indexed by body id.
        path_con: the connectivity table.
        manifest: entries the manifest records besides the run's own.
        stimulated2: the body ids of the neurons driven at the second rate,
            the model's ``neu_exc2``.
        silenced: the body ids of the silenced neurons, the model's
            ``neu_slnc``; the model zeroes their outgoing synapses.
    """
    import pandas as pd
    from brian2 import Hz, mV, ms

    sys.path.insert(0, args.repo)
    import model

    params = dict(model.default_params)
    params["r_poi"] = args.rate * Hz
    params["n_run"] = args.trials
    if getattr(args, "synapse_weight", None) is not None:
        params["w_syn"] = args.synapse_weight * mV
    if getattr(args, "duration_ms", None) is not None:
        params["t_run"] = args.duration_ms * ms
    rate2 = getattr(args, "rate2", None)
    rate2 = 0.0 if rate2 is None else rate2
    params["r_poi2"] = rate2 * Hz
    os.makedirs(args.output, exist_ok=True)
    model.run_exp(exp_name=name, neu_exc=list(stimulated), path_res=args.output,
                  path_comp=path_comp, path_con=path_con, params=params,
                  neu_slnc=list(silenced), neu_exc2=list(stimulated2),
                  n_proc=args.processes, force_overwrite=True)

    order = pd.read_csv(path_comp, index_col=0).index
    spikes = pd.read_parquet(os.path.join(args.output, name + ".parquet"))
    duration_s = float(params["t_run"] / model.ms) * 1e-3
    counts = spikes.groupby("flywire_id").size().reindex(order, fill_value=0)
    rates = counts.to_numpy(dtype=np.float64) / args.trials / duration_s
    synapse_mv = float(params["w_syn"] / mV)
    male_cns.write_safetensors(os.path.join(args.output, RATES_OUTPUT), [("rates", "F32", rates)])
    write_manifest(args.output, dict(manifest, **{
        "experiment": name,
        "rate_hz": args.rate,
        "trials": args.trials,
        "duration_s": duration_s,
        "synapse_mv": synapse_mv,
        "poisson_kick_mv": synapse_mv * params["f_poi"],
        "stimulated": [str(i) for i in stimulated],
        "stimulated_indices": [int(order.get_loc(i)) for i in stimulated],
        "rate2_hz": rate2,
        "stimulated2": [str(i) for i in stimulated2],
        "stimulated2_indices": [int(order.get_loc(i)) for i in stimulated2],
        "silenced": [str(i) for i in silenced],
        "silenced_indices": [int(order.get_loc(i)) for i in silenced],
        "neurons": len(order),
    }))
    print("%s: %d neurons active, mean active rate %.2f Hz" % (name, (rates > 0).sum(), rates[rates > 0].mean()))


def sugar_command(args):
    neurons_file, connectivity_file = flywire.SNAPSHOTS[args.snapshot]
    run_model(args, "sugarR_%s_%gHz" % (args.snapshot, args.rate), SUGAR_NEURONS,
              os.path.join(args.repo, neurons_file), os.path.join(args.repo, connectivity_file), {
                  "snapshot": args.snapshot,
                  "source_sha256": {f: male_cns.sha256(os.path.join(args.repo, f))
                                    for f in (neurons_file, connectivity_file, "model.py")},
              })


def parse_ints(text):
    """Returns the integers of a comma-separated option, none when it is absent."""
    return [int(i) for i in text.split(",")] if text else []


def parse_names(text):
    """Returns the names of a comma-separated option, none when it is absent."""
    return text.split(",") if text else []


def named_set(args, prefix):
    """Returns the body ids, cell types and sides that the ``--<prefix>-ids``,
    ``--<prefix>-types`` and ``--<prefix>-sides`` options name."""
    return (parse_ints(getattr(args, prefix + "_ids")), parse_names(getattr(args, prefix + "_types")),
            parse_names(getattr(args, prefix + "_sides")))


def require_second_rate(indices2, rate2):
    """Checks that a second stimulated set has a rate the platform can replay.
    ``ConnectomeNetwork.stimulate`` accepts a rate from zero up to one kick per
    step (10 kHz at ``DT_MS``), and the same test is made here, so a reference
    is never written that the platform could not reproduce.

    Raises:
        SystemExit: if there is a second set and no rate for it, or its rate is
            not a number, negative or above one kick per step.
    """
    if not indices2:
        return
    if rate2 is None:
        raise SystemExit("--rate2 is needed for a second stimulated set")
    if not (rate2 >= 0 and rate2 * 1e-3 * DT_MS <= 1.0):
        raise SystemExit("--rate2 %s Hz is not within [0, %g], at most one kick per step"
                         % (rate2, 1.0 / (1e-3 * DT_MS)))


def experiment_command(args):
    body_ids, annotations = connectome_csr.read_neurons(args.connectome)
    ids, types, sides = named_set(args, "stimulate")
    indices = stimulated_indices(body_ids, annotations, ids, types, sides)
    indices2 = optional_indices(body_ids, annotations, *named_set(args, "stimulate2"))
    silenced = optional_indices(body_ids, annotations, *named_set(args, "silence"))
    if set(indices) & set(indices2):
        # The model gives a neuron in both sets two independent inputs; the platform drives
        # each neuron at one rate, so such a run would have no counterpart there.
        raise SystemExit("neurons in both stimulated sets: %s" % sorted(set(indices) & set(indices2)))
    require_second_rate(indices2, args.rate2)
    connectome = male_cns.read_safetensors(os.path.join(args.connectome, connectome_csr.TENSORS_OUTPUT))
    with open(os.path.join(args.connectome, connectome_csr.METADATA_OUTPUT)) as source:
        dataset = json.load(source)["dataset"]

    with tempfile.TemporaryDirectory() as inputs:
        path_comp, path_con = write_model_inputs(inputs, body_ids, connectome)
        run_model(args, args.name, [int(body_ids[i]) for i in indices], path_comp, path_con, {
            "connectome": dataset,
            "stimulated_types": types,
            "stimulated_sides": sides,
            "source_sha256": {
                connectome_csr.TENSORS_OUTPUT: male_cns.sha256(
                    os.path.join(args.connectome, connectome_csr.TENSORS_OUTPUT)),
                connectome_csr.NEURONS_OUTPUT: male_cns.sha256(
                    os.path.join(args.connectome, connectome_csr.NEURONS_OUTPUT)),
                "model.py": male_cns.sha256(os.path.join(args.repo, "model.py")),
            },
        }, [int(body_ids[i]) for i in indices2], [int(body_ids[i]) for i in silenced])


def run_summary(times, trials, ids, n_trials, duration_s, stimulated, watched, active_hz=ACTIVE_HZ):
    """Summarizes the spikes of a Poisson-input run by the quantities a
    calibration is judged on.

    Args:
        times: the time of each spike in seconds.
        trials: the trial of each spike, ``0 .. n_trials - 1``.
        ids: the body id of the neuron of each spike.
        n_trials: the number of trials of the run.
        duration_s: the length of a trial in seconds.
        stimulated: the body ids of the Poisson-driven neurons.
        watched: body ids of neurons (such as MN9) whose rate and onset to report.
        active_hz: the mean rate above which a neuron counts as active.

    Returns:
        A dict with ``active`` (the number of neurons above ``active_hz`` over
        all trials), ``active_unstimulated`` (the same, less the driven
        neurons), ``active_per_trial`` (the median, smallest and largest number
        of neurons above ``active_hz`` within one trial), and per watched
        neuron its mean ``rate``, the number of trials in which it fired
        (``trials_fired``) and the median and interquartile range in
        milliseconds of its first spike over the trials in which it fired
        (``onset_median_ms``, ``onset_iqr_ms``).
    """
    times = np.asarray(times, dtype=np.float64)
    trials = np.asarray(trials, dtype=np.int64)
    ids = np.asarray(ids, dtype=np.int64)
    neurons, neuron_of = np.unique(ids, return_inverse=True)
    rates = np.bincount(neuron_of, minlength=len(neurons)) / n_trials / duration_s
    driven = np.isin(neurons, np.asarray(list(stimulated), dtype=np.int64))
    per_trial = np.zeros((n_trials, len(neurons)))
    np.add.at(per_trial, (trials, neuron_of), 1.0 / duration_s)
    active_trial = (per_trial > active_hz).sum(axis=1)
    summary = {
        "active": int((rates > active_hz).sum()),
        "active_unstimulated": int((rates[~driven] > active_hz).sum()),
        "active_per_trial": {"median": float(np.median(active_trial)),
                             "min": int(active_trial.min()), "max": int(active_trial.max())},
        "watched": {},
    }
    for neuron in watched:
        mine = ids == int(neuron)
        onsets = [times[mine & (trials == t)].min() * 1e3 for t in range(n_trials) if (mine & (trials == t)).any()]
        entry = {"rate": float(mine.sum() / n_trials / duration_s), "trials_fired": len(onsets),
                 "onset_median_ms": None, "onset_iqr_ms": None}
        if onsets:
            q1, median, q3 = np.percentile(onsets, [25, 50, 75])
            entry.update(onset_median_ms=float(median), onset_iqr_ms=float(q3 - q1))
        summary["watched"][str(int(neuron))] = entry
    return summary


def summarize_command(args):
    import pandas as pd

    watched = [int(i) for i in args.watch.split(",")] if args.watch else []
    for run in args.runs:
        with open(os.path.join(run, MANIFEST_OUTPUT)) as source:
            manifest = json.load(source)
        spikes = pd.read_parquet(os.path.join(run, manifest["experiment"] + ".parquet"))
        summary = run_summary(spikes["t"].to_numpy(), spikes["trial"].to_numpy(), spikes["flywire_id"].to_numpy(),
                              manifest["trials"], manifest["duration_s"],
                              [int(i) for i in manifest["stimulated"]], watched)
        summary.update(experiment=manifest["experiment"], rate_hz=manifest["rate_hz"],
                       trials=manifest["trials"], synapse_mv=manifest.get("synapse_mv", SYNAPSE_MV))
        print(json.dumps(summary, sort_keys=True))


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)

    synthetic = commands.add_parser("synthetic", help="deterministic spikes on a converted connectome")
    synthetic.add_argument("--connectome", required=True, help="a connectome_csr.py output directory")
    synthetic.add_argument("--output", required=True)
    synthetic.add_argument("--steps", type=int, default=SYNTHETIC_STEPS)
    synthetic.add_argument("--synapse-weight", type=float, default=SYNTHETIC_SYNAPSE_MV,
                           help="synaptic potential of one synapse in mV")
    synthetic.add_argument("--silence", help="comma-separated indices of neurons to silence")
    synthetic.add_argument("--text", action="store_true",
                           help="write the events as JSON (events.json) instead of safetensors")
    synthetic.set_defaults(run=synthetic_command)

    circuit = commands.add_parser("circuit", help="deterministic spikes on the FlyWire sugar circuit")
    circuit.add_argument("--source", required=True, help="the FlyWire snapshot directory")
    circuit.add_argument("--rates", required=True, help="a sugar command output directory")
    circuit.add_argument("--connectome-output", required=True, help="the directory to write the circuit to")
    circuit.add_argument("--output", required=True, help="the directory to write the Brian2 run to")
    circuit.add_argument("--steps", type=int, default=CIRCUIT_STEPS)
    circuit.set_defaults(run=circuit_command)

    sugar = commands.add_parser("sugar", help="the authors' sugar experiment")
    sugar.add_argument("--repo", required=True, help="checkout of the authors' model repository")
    sugar.add_argument("--snapshot", choices=sorted(flywire.SNAPSHOTS), default="630")
    sugar.add_argument("--rate", type=float, default=150.0, help="Poisson rate in Hz")
    sugar.add_argument("--trials", type=int, default=30)
    sugar.add_argument("--processes", type=int, default=1)
    sugar.add_argument("--output", required=True)
    sugar.set_defaults(run=sugar_command)

    experiment = commands.add_parser("experiment", help="the authors' model on a converted connectome")
    experiment.add_argument("--repo", required=True, help="checkout of the authors' model repository")
    experiment.add_argument("--connectome", required=True, help="a connectome_csr.py output directory")
    experiment.add_argument("--name", required=True, help="the experiment name")
    experiment.add_argument("--stimulate-ids", help="comma-separated body ids to drive")
    experiment.add_argument("--stimulate-types", help="comma-separated cell types whose neurons to drive")
    experiment.add_argument("--stimulate-sides",
                            help="comma-separated sides (L, R, M) the neurons of --stimulate-types must be on")
    experiment.add_argument("--rate", type=float, default=150.0, help="Poisson rate in Hz")
    for prefix, role in (("stimulate2", "drive at --rate2"), ("silence", "silence")):
        experiment.add_argument("--%s-ids" % prefix, help="comma-separated body ids to %s" % role)
        experiment.add_argument("--%s-types" % prefix,
                                help="comma-separated cell types whose neurons to %s" % role)
        experiment.add_argument("--%s-sides" % prefix,
                                help="comma-separated sides the neurons of --%s-types must be on" % prefix)
    experiment.add_argument("--rate2", type=float, help="Poisson rate in Hz of the second stimulated set")
    experiment.add_argument("--trials", type=int, default=30)
    experiment.add_argument("--synapse-weight", type=float,
                            help="synaptic potential of one synapse in mV (default: the model's)")
    experiment.add_argument("--duration-ms", type=float, help="length of a trial in ms (default: the model's)")
    experiment.add_argument("--processes", type=int, default=1)
    experiment.add_argument("--output", required=True)
    experiment.set_defaults(run=experiment_command)

    summarize = commands.add_parser("summarize", help="the calibration quantities of sugar/experiment runs")
    summarize.add_argument("--watch", help="comma-separated body ids (such as MN9) whose rate and onset to report")
    summarize.add_argument("runs", nargs="+", help="sugar or experiment output directories")
    summarize.set_defaults(run=summarize_command)

    args = parser.parse_args(argv)
    args.run(args)


if __name__ == "__main__":
    main()
