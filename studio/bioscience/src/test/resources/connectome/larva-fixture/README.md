# larva connectome in compressed sparse rows

Written by `studio/bioscience/scripts/connectome_csr.py` in almostrealism/common.

## Contents

- `connectome-tensors.json`: `row_offsets` [11], `presynaptic` [17], `weights` [17],
  `signs` [10]. Rows are postsynaptic neurons; `weights` holds sign(pre) * count.
  They are in the text layout, as integer arrays, which `NeuronConnectome` reads
  when there is no `connectome.safetensors`.
- `neurons.tsv`: body_id, type, superclass, class, transmitter, side per neuron, in index order.
- `connectome.json`: dataset, filters, sign rule and totals.
- `spot-checks.json`: selected neurons recomputed from the source table by body id.

## Construction

- Source: Winding et al., The connectome of an insect brain, Science 379 (2023), doi:10.1126/science.add9330, supplementary all-all_connectivity_matrix.csv
- Neurons: the columns of all-all_connectivity_matrix.csv, in order (CATMAID skeleton ids) (10).
- Edges: both ends kept, at least 1 synapses (17 edges, 64 synapses).
- Sign: Shiu et al. (2024) applied to the 'transmitter' column of neuron-annotations.tsv: -1 for gaba or glutamate, +1 otherwise and for a neuron it does not list.

## Sources

    049b0e2fde4188409e5b50f182cdb59c44cc23b2fca80bdcbe204719aabce70c  all-all_connectivity_matrix.csv
    ea30f3b7ab18a74d7c26f5089de859f96665de99818be156984d8271fc353f89  neuron-annotations.tsv

## Command

    python connectome_csr.py --dataset larva --source studio/bioscience/src/test/resources/connectome/larva-source --output studio/bioscience/src/test/resources/connectome/larva-fixture --text
