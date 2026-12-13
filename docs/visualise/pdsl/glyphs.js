/**
 * The PDSL trace's visual vocabulary for the shared viewer: a glyph table keyed
 * by the trace's node kinds (S1), a per-node box size driven by a built block's
 * output shape (S2), an edge style per edge kind so colour is never the only
 * carrier (S3), and a colour per processing stage for the legend and minimap.
 *
 * The viewer lays these over its built-in table and applies them; this module
 * holds only the trace-specific choices, so the viewer stays kind-agnostic.
 *
 * @module glyphs
 */

import * as THREE from '../shared/vendor/three/three.module.min.js';

/**
 * Glyph geometry per trace node kind, merged over the viewer's built-in table
 * (S1). Every entry is `{shape, make}` as the viewer expects: `shape` names the
 * glyph for the legend, `make` builds its geometry. An operation that recorded
 * generated source is a dodecahedron so it stands apart from a grouping node.
 */
export const TRACE_GLYPHS = {
  token: { shape: 'tile', make: () => new THREE.BoxGeometry(0.5, 0.5, 0.08) },
  definition: { shape: 'prism', make: () => new THREE.CylinderGeometry(0.34, 0.34, 1.0, 3) },
  parameter: { shape: 'cylinder', make: () => new THREE.CylinderGeometry(0.22, 0.22, 0.6, 10) },
  statement: { shape: 'octahedron', make: () => new THREE.OctahedronGeometry(0.46) },
  expression: { shape: 'sphere', make: () => new THREE.IcosahedronGeometry(0.36, 1) },
  inlineBlock: { shape: 'ring', make: () => new THREE.TorusGeometry(0.34, 0.1, 6, 14) },
  binding: { shape: 'cylinder', make: () => new THREE.CylinderGeometry(0.28, 0.28, 0.7, 12) },
  block: { shape: 'box', make: () => new THREE.BoxGeometry(1, 1, 1) },
  operation: { shape: 'cube', make: () => new THREE.BoxGeometry(0.5, 0.5, 0.5) },
  operationSource: { shape: 'dodecahedron', make: () => new THREE.DodecahedronGeometry(0.42) },
};

/** Stage colours, readable on both the light and the dark background. */
export const STAGE_COLOURS = {
  source: '#5a6fd6', tokens: '#2f7fc1', parse: '#3a9a4b', interpreted: '#c0662b',
  built: '#b8951a', compiled: '#9a4fb0',
};

/** Edge colours by kind; `becomes` is dashed so shape, not colour alone, reads. */
const EDGE_STYLES = {
  becomes: { colour: 0xc0662b, dashed: true },
  flows: { colour: 0x3a9a4b, dashed: false },
  reads: { colour: 0x5a6fd6, dashed: true },
  contains: { colour: 0x8899aa, dashed: false },
};

/**
 * The per-instance scale for a node (S2). A built block's box shows its output
 * shape: its height grows with the last axis and its depth with the product of
 * the other axes, both on a log scale so a large tensor stays on screen, with a
 * fixed width. Every other node keeps the uniform unit scale.
 *
 * @param {object} node the envelope node
 * @returns {number[]} the `[sx, sy, sz]` scale
 */
export function sizeOf(node) {
  const shape = node.kind === 'block' ? node.attrs?.outputShape : null;
  if (!Array.isArray(shape) || !shape.length) return [1, 1, 1];
  const last = shape[shape.length - 1];
  const rest = shape.slice(0, -1).reduce((product, axis) => product * axis, 1);
  const height = 1 + Math.log2(Math.max(1, last));
  const depth = 1 + Math.log2(Math.max(1, rest));
  return [1.2, height, depth];
}

/**
 * The style for an edge kind (S3): a colour and whether the thread is dashed.
 *
 * @param {string} kind the edge kind (`becomes`, `flows`, `reads`, `contains`)
 * @returns {{colour: number, dashed: boolean}} the style
 */
export function edgeStyle(kind) {
  return EDGE_STYLES[kind] ?? { colour: 0x8899aa, dashed: false };
}

/**
 * The colour of a stage group for the legend and minimap (S5's `groupColour`).
 *
 * @param {object} group the envelope group (a stage)
 * @returns {string} the colour
 */
export function groupColour(group) {
  return STAGE_COLOURS[group.id] ?? STAGE_COLOURS[group.label?.toLowerCase()] ?? '#6f7a8a';
}
