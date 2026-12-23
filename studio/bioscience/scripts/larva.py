"""Reading the larval Drosophila whole-brain connectome of Winding et al. (2023).

Winding, M., Pedigo, B. D., Barnes, C. L., et al. "The connectome of an insect
brain." Science 379, eadd9330 (2023), doi:10.1126/science.add9330. The data is
the supplementary material of the article (about 3,000 brain neurons of a
first-instar larva, reconstructed in CATMAID). Check the licence on the
article's supplementary page before redistributing anything derived from it;
the converted output is never committed to this repository.

The article distributes connectivity as square adjacency matrices in CSV, one
per edge type (axo-dendritic, axo-axonic, dendro-dendritic, dendro-axonic) and
one summing them (``MATRIX_FILE``, the default). This module reads one of them
in that layout:

- the first line is a label cell (any text, often empty) followed by the
  CATMAID skeleton id of every neuron, which fixes the neuron index order;
- every other line is a skeleton id followed by one synapse count per column;
- the row is the **presynaptic** neuron and the column the postsynaptic one;
- counts are non-negative integers (an integral value written as ``3.0`` is
  accepted).

The matrices carry no transmitter, so they define no sign. Signs, types and
sides come from an optional annotation table in this project's own format
(``ANNOTATIONS_FILE``, columns ``ANNOTATION_COLUMNS``, tab-separated) that the
owner of the data prepares from the article's annotations. A neuron the table
does not list, or every neuron when there is no table, is excitatory.

Everything read is validated and a malformed file is rejected with a
``ValueError`` naming the file, the line and the problem.

``numpy`` is imported inside the functions that use it, so the constants can be
imported with the standard library alone.
"""

import csv
import os

# TODO(review): confirm this CSV layout and the dataset licence against the published files, then record the licence.
MATRIX_FILE = "all-all_connectivity_matrix.csv"
ANNOTATIONS_FILE = "neuron-annotations.tsv"
ANNOTATION_COLUMNS = ("skeleton_id", "type", "superclass", "class", "transmitter", "side")
SIDES = frozenset(("", "L", "R", "M"))

CITATION = "Winding et al., The connectome of an insect brain, Science 379 (2023), doi:10.1126/science.add9330"  # temporary-identifier-ok: the article's DOI


class Matrix:
    """A larval adjacency matrix as read, with its validated labels.

    Attributes:
        body_ids: int64 numpy array, the skeleton id of each column, in the
            file's column order; position ``i`` is neuron ``i``.
        row_ids: int64 numpy array, the skeleton id of each row, in the file's
            row order (the same set of ids as ``body_ids``).
        counts: int64 numpy array ``[rows, columns]`` of synapse counts in the
            file's own order, row = presynaptic.
    """

    def __init__(self, body_ids, row_ids, counts):
        self.body_ids = body_ids
        self.row_ids = row_ids
        self.counts = counts

    def edges(self):
        """Returns the edges of the matrix in neuron indices.

        Returns:
            ``(pre, post, count)``: int64 numpy arrays, one entry per non-zero
            cell, the presynaptic and postsynaptic neuron index and the count.
        """
        import numpy as np

        index_of = {int(b): i for i, b in enumerate(self.body_ids)}
        row_index = np.array([index_of[int(r)] for r in self.row_ids], dtype=np.int64)
        rows, columns = np.nonzero(self.counts)
        return row_index[rows], columns.astype(np.int64), self.counts[rows, columns]

    def edges_by_body(self, body):
        """Returns the incoming and outgoing edges of a neuron, read by skeleton id.

        The row and column are located by their labels in the file, not by
        neuron index, so this is an independent path to the spot checks.

        Args:
            body: a skeleton id.

        Returns:
            ``(pre_ids, post_ids, counts)`` of every non-zero cell in the
            neuron's row or column.
        """
        import numpy as np

        row = int(np.flatnonzero(self.row_ids == body)[0])
        column = int(np.flatnonzero(self.body_ids == body)[0])
        outgoing = np.flatnonzero(self.counts[row])
        incoming = np.flatnonzero(self.counts[:, column])
        incoming = incoming[incoming != row]
        pre_ids = np.concatenate([np.full(len(outgoing), body), self.row_ids[incoming]])
        post_ids = np.concatenate([self.body_ids[outgoing], np.full(len(incoming), body)])
        counts = np.concatenate([self.counts[row, outgoing], self.counts[incoming, column]])
        return pre_ids.astype(np.int64), post_ids.astype(np.int64), counts.astype(np.int64)


def parse_id(text, where):
    """Parses a skeleton id.

    Args:
        text: the field.
        where: a description of the field's position, for the error message.

    Returns:
        The id as an int.

    Raises:
        ValueError: if the field is not a positive integer.
    """
    try:
        value = int(text.strip())
    except ValueError:
        raise ValueError("%s: skeleton id %r is not an integer" % (where, text))
    if value <= 0:
        raise ValueError("%s: skeleton id %d is not positive" % (where, value))
    return value


def parse_counts(fields, where):
    """Parses the synapse counts of one matrix row.

    Args:
        fields: the count fields of the row.
        where: a description of the row, for the error message.

    Returns:
        An int64 numpy array of the counts.

    Raises:
        ValueError: if a field is empty, not a number, negative, not an
            integer, or not finite.
    """
    import numpy as np

    values = np.empty(len(fields), dtype=np.float64)
    for k, field in enumerate(fields):
        try:
            values[k] = float(field)
        except ValueError:
            raise ValueError("%s, column %d: synapse count %r is not a number" % (where, k + 2, field))
    bad = np.flatnonzero(~np.isfinite(values) | (values < 0) | (values != np.floor(values)))
    if len(bad):
        raise ValueError("%s, column %d: synapse count %r is not a non-negative integer"
                         % (where, bad[0] + 2, fields[bad[0]]))
    return values.astype(np.int64)


def read_matrix(path):
    """Reads and validates an adjacency matrix in the article's CSV layout.

    Args:
        path: the CSV file.

    Returns:
        A ``Matrix``.

    Raises:
        ValueError: if the file is empty, a skeleton id is malformed or
            repeated, a row has the wrong number of fields, a count is not a
            non-negative integer, or the rows do not list exactly the neurons
            of the header.
    """
    import numpy as np

    name = os.path.basename(path)
    with open(path, newline="") as source:
        reader = csv.reader(source)
        header = next(reader, None)
        if not header or len(header) < 2:
            raise ValueError("%s: the first line must be a label cell followed by at least one skeleton id"
                             % name)
        body_ids = [parse_id(text, "%s, line 1, column %d" % (name, k + 2)) for k, text in enumerate(header[1:])]
        n = len(body_ids)
        columns = {}
        for k, body in enumerate(body_ids):
            if body in columns:
                raise ValueError("%s, line 1: skeleton id %d labels columns %d and %d"
                                 % (name, body, columns[body] + 2, k + 2))
            columns[body] = k

        row_ids, rows, seen = [], [], {}
        for line, fields in enumerate(reader, start=2):
            if not fields or (len(fields) == 1 and not fields[0].strip()):
                continue
            where = "%s, line %d" % (name, line)
            if len(fields) != n + 1:
                raise ValueError("%s: %d fields, expected %d (a skeleton id and %d counts)"
                                 % (where, len(fields), n + 1, n))
            body = parse_id(fields[0], where + ", column 1")
            if body not in columns:
                raise ValueError("%s: row skeleton id %d is not a column of the header" % (where, body))
            if body in seen:
                raise ValueError("%s: skeleton id %d already labels line %d" % (where, body, seen[body]))
            seen[body] = line
            row_ids.append(body)
            rows.append(parse_counts(fields[1:], where))

    missing = sorted(set(body_ids) - set(seen))
    if missing:
        raise ValueError("%s: %d of the %d header neurons have no row, the first %s"
                         % (name, len(missing), n, missing[:5]))
    return Matrix(np.array(body_ids, dtype=np.int64), np.array(row_ids, dtype=np.int64),
                  np.vstack(rows) if rows else np.zeros((0, n), dtype=np.int64))


def read_annotations(path, body_ids):
    """Reads and validates the optional annotation table.

    Args:
        path: the tab-separated file, with the header ``ANNOTATION_COLUMNS``.
        body_ids: the skeleton ids of the matrix, in neuron index order.

    Returns:
        A list of ``(type, superclass, class, transmitter, side)`` per neuron in
        index order; a neuron the table does not list has every field empty.

    Raises:
        ValueError: if the header is wrong, a row has the wrong number of
            fields, a skeleton id is malformed, repeated or not a neuron of
            the matrix, or a side is not one of ``L``, ``R``, ``M`` or empty.
    """
    name = os.path.basename(path)
    index_of = {int(b): i for i, b in enumerate(body_ids)}
    annotations = [("", "", "", "", "")] * len(body_ids)
    seen = {}
    with open(path) as table:
        header = table.readline().rstrip("\r\n").split("\t")
        if tuple(header) != ANNOTATION_COLUMNS:
            raise ValueError("%s: the header is %s, expected %s" % (name, header, list(ANNOTATION_COLUMNS)))
        for line, text in enumerate(table, start=2):
            text = text.rstrip("\r\n")
            if not text.strip():
                continue
            where = "%s, line %d" % (name, line)
            fields = text.split("\t")
            if len(fields) != len(ANNOTATION_COLUMNS):
                raise ValueError("%s: %d fields, expected %d" % (where, len(fields), len(ANNOTATION_COLUMNS)))
            body = parse_id(fields[0], where)
            if body not in index_of:
                raise ValueError("%s: skeleton id %d is not a neuron of the matrix" % (where, body))
            if body in seen:
                raise ValueError("%s: skeleton id %d is already annotated on line %d" % (where, body, seen[body]))
            if fields[5] not in SIDES:
                raise ValueError("%s: side %r is not L, R, M or empty" % (where, fields[5]))
            seen[body] = line
            annotations[index_of[body]] = tuple(fields[1:])
    return annotations
