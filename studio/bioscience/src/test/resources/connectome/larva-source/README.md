# Hand-made larval connectome source fixture

A small, invented connectome written in the layout `studio/bioscience/scripts/larva.py` reads
from the larval whole-brain data of Winding et al. (2023). It contains no data from that
dataset: the skeleton ids, counts and annotations are made up to exercise the ingest.

- `all-all_connectivity_matrix.csv`: a label cell, then one column per neuron (10 skeleton ids);
  one row per neuron, row = presynaptic, column = postsynaptic, each cell a synapse count.
  Neuron 7505 has an autapse; 8010 has no synapse at all.
- `neuron-annotations.tsv`: the optional annotation table (`skeleton_id`, `type`, `superclass`,
  `class`, `transmitter`, `side`). 7202 (gaba) and 7505 (glutamate) are inhibitory; 7909 and
  8010 are not listed, so they are excitatory with empty annotations.

The converted fixture `../larva-fixture` is its output:

    python connectome_csr.py --dataset larva \
        --source studio/bioscience/src/test/resources/connectome/larva-source \
        --output studio/bioscience/src/test/resources/connectome/larva-fixture --text

`--text` writes the tensors as `connectome-tensors.json`, the text layout `NeuronConnectome` reads
when there is no `connectome.safetensors`, so the fixture is committed as text.
