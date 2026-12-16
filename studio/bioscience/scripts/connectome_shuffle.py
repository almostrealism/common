"""Shuffled-connectome controls on a neuron-level edge list.

A shuffled connectome is the control a claim about the real wiring is compared
with: whatever the real connectome does that its shuffles do not is due to the
wiring rather than to the statistics a shuffle keeps. Both conversion scripts
import this module, so ``connectome_csr.py --shuffle <mode> --seed <s>`` and
``male_cns_cell_types.py --shuffle <mode> --seed <s>`` write the compressed rows
and the cell-type matrix of the same shuffled brain.

Two modes are provided:

- ``weights``: the stored signed weights (``sign(pre) * count``) are permuted
  across the edges, which keep their presynaptic and postsynaptic neurons. This
  is the control of Shiu et al. (2024), whose shuffled connectomes keep the
  connections and the global distribution of their weights. The edge set, every
  neuron's in-degree and out-degree, and the multiset of signed weights are
  preserved; the sign an edge carries is the sign of the weight it received, so
  a neuron's outgoing edges may now differ in sign.
- ``degree``: a degree-preserving edge swap. Pairs of edges ``a -> b`` and
  ``c -> d`` become ``a -> d`` and ``c -> b``, each weight staying with its
  presynaptic neuron, in ``DEGREE_ROUNDS`` rounds of proposals that pair every
  edge with another at random. A swap is refused when it would create a self
  connection or an edge that already exists (or that another swap of the same
  round creates). Every neuron's in-degree and out-degree, its outgoing weights
  and hence its sign, and the multiset of signed weights are preserved.

A shuffle depends only on the set of edges and the seed: the edges are put in
(postsynaptic, presynaptic) order before any random draw, so the two scripts,
which read the edges in different orders, shuffle them identically.
"""

MODES = ("weights", "degree")

DEGREE_ROUNDS = 20

DESCRIPTIONS = {
    "weights": "the signed weights permuted across the edges; edges, in/out degrees and the "
               "signed weight multiset preserved (Shiu et al. 2024)",
    "degree": "degree-preserving edge swap (a->b, c->d to a->d, c->b, weights staying with "
              "the presynaptic neuron, no self connection or duplicate edge created) in %d rounds; "
              "in/out degrees, outgoing weights and the signed weight multiset preserved"
              % DEGREE_ROUNDS,
}


def canonical(pre, post, values):
    """Returns the edges in (postsynaptic, presynaptic) order.

    Args:
        pre, post: int64 numpy arrays of presynaptic and postsynaptic indices.
        values: the value of each edge.

    Returns:
        ``(pre, post, values)`` reordered.
    """
    import numpy as np

    order = np.lexsort((pre, post))
    return pre[order], post[order], values[order]


def shuffle_edges(n, pre, post, values, mode, seed):
    """Shuffles an edge list.

    Args:
        n: the number of neurons.
        pre, post: int64 numpy arrays of presynaptic and postsynaptic indices,
            with no edge occurring twice.
        values: the signed weight of each edge.
        mode: one of ``MODES``.
        seed: the seed of the shuffle.

    Returns:
        ``(pre, post, values, record)``: the shuffled edges in
        (postsynaptic, presynaptic) order of the input edges they replace, and
        the provenance of the shuffle (mode, seed, method and, for ``degree``,
        the rounds and accepted swaps), as recorded in the output metadata.

    Raises:
        ValueError: for an unknown mode or a negative seed.
    """
    import numpy as np

    if mode not in MODES:
        raise ValueError("unknown shuffle mode %r; expected one of %s" % (mode, ", ".join(MODES)))
    if seed < 0:
        raise ValueError("the shuffle seed must not be negative, got %d" % seed)

    rng = np.random.default_rng(seed)
    pre, post, values = canonical(pre, post, values)
    record = {"mode": mode, "seed": int(seed), "method": DESCRIPTIONS[mode]}

    if mode == "weights":
        return pre, post, values[rng.permutation(len(values))], record

    post = post.copy()
    swaps = 0
    for _ in range(DEGREE_ROUNDS):
        accepted = swap_round(n, pre, post, rng)
        swaps += accepted
    record.update(rounds=DEGREE_ROUNDS, swaps=int(swaps))
    return pre, post, values, record


def swap_round(n, pre, post, rng):
    """Proposes one swap for every pair of a random pairing of the edges and applies the valid ones.

    The postsynaptic neurons of the two edges of each pair are exchanged in
    place, so ``pre`` and every edge's weight are untouched.

    Args:
        n: the number of neurons.
        pre: the presynaptic index of each edge.
        post: the postsynaptic index of each edge, modified in place.
        rng: the numpy generator.

    Returns:
        The number of swaps applied.
    """
    import numpy as np

    count = len(pre)
    order = rng.permutation(count)
    half = count // 2
    a, b = order[:half], order[half:2 * half]
    to_a, to_b = post[b], post[a]
    key_a = to_a * n + pre[a]
    key_b = to_b * n + pre[b]

    existing = np.sort(post * n + pre)
    valid = (post[a] != post[b]) & (pre[a] != to_a) & (pre[b] != to_b)
    valid &= ~contains(existing, key_a) & ~contains(existing, key_b)

    proposed = np.concatenate([key_a[valid], key_b[valid]])
    _, inverse, counts = np.unique(proposed, return_inverse=True, return_counts=True)
    repeated = counts[inverse] > 1
    chosen = np.flatnonzero(valid)
    clash = repeated[:len(chosen)] | repeated[len(chosen):]
    valid[chosen[clash]] = False

    post[a[valid]] = to_a[valid]
    post[b[valid]] = to_b[valid]
    return int(valid.sum())


def contains(ordered, keys):
    """Returns whether each key occurs in a sorted int64 array."""
    import numpy as np

    if len(ordered) == 0:
        return np.zeros(len(keys), dtype=bool)
    position = np.minimum(np.searchsorted(ordered, keys), len(ordered) - 1)
    return ordered[position] == keys


def require_new_output(output, seed):
    """Refuses a shuffle with no seed, a negative seed or an output directory that already exists.

    A shuffled control is always written to a new directory, so it can never
    overwrite a converted dataset or another shuffle. The conversion scripts
    call this before reading their source tables, so a shuffle that would be
    refused is refused before any of that work is done.

    Args:
        output: the directory the shuffle would be written to.
        seed: the seed of the shuffle.

    Raises:
        SystemExit: if the seed is missing or negative, or the directory exists.
    """
    import os

    if seed is None:
        raise SystemExit("a shuffle needs a seed")
    if seed < 0:
        raise SystemExit("the shuffle seed must not be negative, got %d" % seed)
    if os.path.exists(output):
        raise SystemExit("%s exists; a shuffle is written only to a new directory" % output)


def require_invariants(n, original, shuffled, mode):
    """Checks that a shuffle preserved what its mode promises.

    Every mode keeps the weight multiset, every neuron's in-degree and
    out-degree, and has no duplicate edge. ``weights`` keeps the edge set;
    ``degree`` keeps the multiset of each neuron's outgoing weights and has no
    self connection that was not already an edge.

    Args:
        n: the number of neurons.
        original: ``(pre, post, values)`` before the shuffle.
        shuffled: ``(pre, post, values)`` after it.
        mode: the shuffle mode.

    Raises:
        ValueError: naming the first invariant that does not hold.
    """
    import numpy as np

    (pre0, post0, values0), (pre1, post1, values1) = original, shuffled
    if not np.array_equal(np.sort(values0), np.sort(values1)):
        raise ValueError("the shuffle changed the multiset of weights")
    for name, before, after in (("out", pre0, pre1), ("in", post0, post1)):
        if not np.array_equal(np.bincount(before, minlength=n), np.bincount(after, minlength=n)):
            raise ValueError("the shuffle changed a neuron's %s-degree" % name)
    if len(np.unique(post1 * n + pre1)) != len(pre1):
        raise ValueError("the shuffle created a duplicate edge")
    if mode == "weights" and not np.array_equal(np.sort(post0 * n + pre0), np.sort(post1 * n + pre1)):
        raise ValueError("the weight shuffle changed the edge set")
    if mode == "degree":
        before, after = np.lexsort((values0, pre0)), np.lexsort((values1, pre1))
        if not (np.array_equal(pre0[before], pre1[after]) and np.array_equal(values0[before], values1[after])):
            raise ValueError("the degree shuffle changed a neuron's outgoing weights")
        loops = (pre1 == post1)
        if not np.all(contains(np.sort(post0 * n + pre0), (post1 * n + pre1)[loops])):
            raise ValueError("the degree shuffle created a self connection")
