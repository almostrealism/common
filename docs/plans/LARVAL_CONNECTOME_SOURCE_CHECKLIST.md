---
status: proposed
created: 2026-12-24
closed:
tracker: [c489fd5e-da72-443e-b6ff-2938ab4801fd]
---

# Confirming the Larval Connectome Source Against Its Publication

The larval ingest (`studio/bioscience/scripts/larva.py`, its fixture under
`src/test/resources/connectome/larva-source`, and the "The larval connectome" section of
`studio/bioscience/README.md`, all on the open `project/connectome-ingest` branch) reads the
whole-brain connectome of the first-instar *Drosophila* larva in a layout and under a licence that
nobody has yet checked against the published files:

> Winding, M., Pedigo, B. D., Barnes, C. L., et al. "The connectome of an insect brain."
> *Science* 379, eadd9330 (2023). doi:10.1126/science.add9330.

The session that wrote this checklist could not reach the article, its supplementary materials or
the authors' repositories (web access was refused), so **nothing below has been confirmed**. Each
item states what the ingest currently assumes and what must be read off the published files.
Nothing here changes the ingest branch; the corrections belong there, or on a branch made from it
once it merges.

## Where to look

1. The article's supplementary-materials page on science.org (the "Supplementary Materials" tab of
   the DOI above), and the data files it links.
2. The author manuscript in PubMed Central, if there is one, for its licence statement.
3. Any data or code repository the article's "Data and materials availability" statement names.

Record, for each item, the URL and the date it was read.

## The matrix file

- [ ] **File name.** The ingest's default is `all-all_connectivity_matrix.csv` (`MATRIX_FILE`),
      the matrix summing every edge type. Confirm the exact name, and which supplementary item
      (Data S1, S2, ... or an archive inside one) holds it.
- [ ] **Edge-type files.** The ingest assumes one further matrix per edge type (axo-dendritic,
      axo-axonic, dendro-dendritic, dendro-axonic), selectable with `--matrix`. Confirm their names
      and that the summed matrix is exactly their sum.
- [ ] **Delimiter and encoding.** Comma-separated, UTF-8, no byte-order mark, no quoting.
- [ ] **Header line.** A label cell (empty or any text) followed by one CATMAID skeleton id per
      column. Confirm the first cell's content and that every other header cell is an integer
      skeleton id.
- [ ] **Row lines.** A skeleton id, then one value per column. Confirm the rows list the same
      skeleton ids as the columns (the ingest accepts them in a different order) and that there is
      no trailing total row or column.
- [ ] **Direction.** Row = presynaptic neuron, column = postsynaptic neuron. This is the assumption
      most likely to be wrong silently: a transposed reading still loads and still passes every
      structural check. Confirm it from the article's methods or the file's documentation, and
      check one documented connection (a pair the article names, with its direction) in the file.
- [ ] **Value and unit.** Each cell a non-negative integer synapse count (the ingest also accepts
      an integral value written as `3.0`). Confirm the cells are counts and not a normalised
      quantity such as the fraction of a neuron's input, which the article also uses; if they are
      fractions, the ingest must read the raw-count files instead.
- [ ] **Diagonal.** Whether autapses appear on the diagonal, and whether the authors removed them.
- [ ] **Neuron set.** The number of neurons (about 3,000 brain neurons is the ingest's figure),
      and whether sensory neurons, descending or ascending neurons, or fragments are included.

## The annotations

- [ ] **Annotation source.** The matrices carry no transmitter, so the ingest takes signs, types
      and sides from an optional `neuron-annotations.tsv` in this project's own format
      (`skeleton_id`, `type`, `superclass`, `class`, `transmitter`, `side`). Identify the
      published file(s) these are prepared from, their names and their columns.
- [ ] **Transmitter.** Which neurons have a transmitter identity in the published data, how it was
      determined, and the spelling of each value (the ingest treats GABA and glutamate as
      inhibitory, as in Shiu et al. 2024; check the published spelling matches what the
      annotation table is written with).
- [ ] **Side.** How hemisphere is recorded (left, right, midline or unpaired), to map it to the
      ingest's `L`, `R`, `M` or empty.

## The licence

- [ ] **Licence of the supplementary data.** Quote the exact licence or terms under which the
      supplementary data files are distributed (the journal's terms, a Creative Commons licence,
      or a licence of the authors' repository), with the URL it was read from.
- [ ] **Redistribution.** Whether a converted copy may be redistributed. The ingest commits no
      data from the dataset; its fixture is invented. Confirm that nothing derived from the real
      files needs to enter the repository.
- [ ] **Attribution wording.** The citation or attribution text the licence or the authors
      require, verbatim, to be placed in the `larva.py` module docstring, the "The larval
      connectome" section of `studio/bioscience/README.md` and the README the conversion writes
      beside its output.

## When it is confirmed

On the ingest branch (or its successor): correct `larva.read_matrix` and the source fixture if any
layout item differs; record the confirmed licence and attribution in the `larva.py` docstring and
the README section, replacing the statement that they are unconfirmed; remove the comment in
`larva.py` that says the layout and licence are unconfirmed; and run `test_larva.py` against a
matrix in the confirmed layout.
