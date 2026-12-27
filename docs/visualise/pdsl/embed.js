/**
 * The PDSL visualiser's embed mode: the built plane of a trace, on its own,
 * for an application that hosts the visualiser in a web view or a page of its
 * own.
 *
 * The host hands the envelope in; this module never fetches, never opens a
 * file and never reads the URL. It shows a single stage, the built plane, with
 * none of the standalone page's developer chrome (no picker, search, stepper,
 * token cursor, source panel, compiled plane or source links). Each block is
 * labelled from its node's `attrs.label` and `attrs.note` when the host
 * supplied them, falling back to the node's own label (the block kind), and
 * the host can change those attrs later without a reload or a new layout.
 *
 * Everything that comes from the envelope is data: text is set with
 * `textContent`, never as markup, and nothing in it is evaluated.
 *
 * ## The host entry point
 *
 * `embed.html` loads this module, which publishes a frozen object as
 * `window.pdslVisualiser` and then dispatches a `pdsl-visualiser-ready` event
 * on `document`. Module scripts run before the page's `load` event, so a host
 * that waits for the page to finish loading can call it straight away.
 *
 * - `pdslVisualiser.load(envelope)` — show the built plane of a `pdsl-trace`
 *   envelope, given as a JSON string or a plain object (which is copied).
 *   Returns the number of blocks shown; throws, keeping what was shown, when
 *   the value is not an envelope or has no built plane.
 * - `pdslVisualiser.updateAttrs(updates)` — merge attrs into shown blocks,
 *   given as `{ "<node id>": { "label": "...", "note": "..." }, ... }` (a JSON
 *   string or a plain object). Labels and notes change in place: the layout,
 *   camera and meshes are kept. Returns `{updated, unknown}`: how many blocks
 *   changed and the ids that are not blocks on the built plane.
 * - `pdslVisualiser.labelOf(id)` — the `{label, note}` a block shows, or null.
 *
 * {@link createEmbed} is the same API over elements the caller supplies, for a
 * host page that imports this module rather than loading `embed.html`.
 *
 * @module embed
 */

import { Envelope } from '../shared/envelope.js';
import { createViewer } from '../shared/viewer.js';
import { TRACE_GLYPHS, sizeOf, edgeStyle } from './glyphs.js';
import { stageRegions } from './trace.js';

/** The one stage the embed mode shows. */
export const EMBED_STAGE = 'built';

/** The node attr holding a host-supplied label. */
export const LABEL_ATTR = 'label';

/** The node attr holding a host-supplied short note. */
export const NOTE_ATTR = 'note';

/** The global the embed page publishes its API under. */
export const GLOBAL_NAME = 'pdslVisualiser';

/** The event dispatched on `document` once the API is published. */
export const READY_EVENT = 'pdsl-visualiser-ready';

/** Keys never merged from an attr update, so an update cannot reach an object's prototype. */
const UNSAFE_KEYS = new Set(['__proto__', 'constructor', 'prototype']);

/** A non-blank string attr of a node, trimmed, or '' when absent or not a string. */
function textAttr(node, key) {
  const attrs = node.attrs;
  if (!attrs || typeof attrs !== 'object' || !Object.prototype.hasOwnProperty.call(attrs, key)) return '';
  const value = attrs[key];
  return typeof value === 'string' ? value.trim() : '';
}

/**
 * What a block shows: the host's `attrs.label` when given, else the node's own
 * label (the block kind), and the host's `attrs.note` or ''.
 *
 * @param {object} node an envelope node
 * @returns {{label: string, note: string}} the label and note
 */
export function displayOf(node) {
  return {
    label: textAttr(node, LABEL_ATTR) || String(node.label ?? node.id),
    note: textAttr(node, NOTE_ATTR),
  };
}

/**
 * The text of a block's label in the 3-D view: the label, and the note on a
 * second line when there is one.
 *
 * @param {object} node an envelope node
 * @returns {string} the label text
 */
export function labelText(node) {
  const { label, note } = displayOf(node);
  return note ? `${label}\n${note}` : label;
}

/**
 * The built plane of an envelope: its nodes, the edges between them, and the
 * plane's region. Nothing from any other stage is included.
 *
 * @param {Envelope} envelope the indexed envelope
 * @returns {{nodes: object[], byId: Map<string, object>, edges: object[], regions: object[]}} the plane
 */
export function builtPlane(envelope) {
  const nodes = envelope.data.nodes.filter((node) => node.group === EMBED_STAGE);
  const byId = new Map(nodes.map((node) => [node.id, node]));
  const edges = envelope.data.edges.filter((edge) => byId.has(edge.from) && byId.has(edge.to));
  const regions = stageRegions(envelope).filter((region) => region.id === EMBED_STAGE);
  return { nodes, byId, edges, regions };
}

/**
 * Merge attr changes into a node's attrs. Only own, safe keys are copied, and
 * values are stored as given; nothing is evaluated.
 *
 * @param {object} node the envelope node to change
 * @param {object} changes the attrs to set
 * @returns {boolean} whether the changes were an object and were applied
 */
export function mergeAttrs(node, changes) {
  if (changes === null || typeof changes !== 'object' || Array.isArray(changes)) return false;
  if (!node.attrs || typeof node.attrs !== 'object') node.attrs = {};
  for (const key of Object.keys(changes)) {
    if (!UNSAFE_KEYS.has(key)) node.attrs[key] = changes[key];
  }
  return true;
}

/**
 * Decode a host value: a JSON string is parsed, an object is copied as plain
 * JSON so later changes by the host do not reach the shown plane.
 */
function decode(value, what) {
  if (typeof value === 'string') return JSON.parse(value);
  if (value === null || typeof value !== 'object') throw new Error(`${what} is not an object or a JSON string`);
  return JSON.parse(JSON.stringify(value));
}

/**
 * Create the embed view over elements the caller supplies.
 *
 * @param {object} parts the page elements
 * @param {HTMLCanvasElement} parts.canvas the canvas the 3-D view draws into
 * @param {HTMLElement} parts.labels the layer over the canvas that holds labels
 * @param {HTMLElement} parts.list the list the blocks are written into as text
 * @param {HTMLElement} parts.notice the status line
 * @param {object} [options]
 * @param {Function} [options.createViewer] the viewer factory; the shared shell's by default
 * @returns {{load: Function, updateAttrs: Function, labelOf: Function, dispose: Function}} the API
 */
export function createEmbed(parts, options = {}) {
  const makeViewer = options.createViewer ?? createViewer;
  const doc = parts.list.ownerDocument;
  const state = { viewer: null, plane: null, rows: new Map() };

  /** Write one block's label and note into its row. */
  function writeRow(row, node) {
    const { label, note } = displayOf(node);
    row.label.textContent = label;
    row.note.textContent = note;
    row.note.hidden = !note;
  }

  /** Replace the list with one row per block. */
  function writeList(nodes) {
    state.rows = new Map();
    const items = nodes.map((node) => {
      const item = doc.createElement('li');
      const row = { label: doc.createElement('span'), note: doc.createElement('span') };
      row.label.className = 'embed-label';
      row.note.className = 'embed-note';
      item.appendChild(row.label);
      item.appendChild(row.note);
      writeRow(row, node);
      state.rows.set(node.id, row);
      return item;
    });
    parts.list.replaceChildren(...items);
  }

  /** Release the current viewer, if any. */
  function teardown() {
    if (state.viewer) state.viewer.dispose();
    state.viewer = null;
  }

  return {
    load(value) {
      let plane;
      try {
        plane = builtPlane(new Envelope(decode(value, 'the envelope')));
        if (!plane.nodes.length) throw new Error('the envelope has no built plane');
      } catch (error) {
        parts.notice.textContent = `Could not show the blocks (${error.message}).`;
        throw error;
      }
      teardown();
      const viewer = makeViewer(parts.canvas, { labelLayer: parts.labels, glyphs: TRACE_GLYPHS,
        sizeOf, edgeStyle, labelOf: labelText, labelCap: Infinity });
      state.viewer = viewer;
      state.plane = plane;
      const ids = [...plane.byId.keys()];
      viewer.setNodes(plane.nodes);
      viewer.setEdges(plane.edges);
      viewer.setRegions(plane.regions);
      viewer.setFocus(null, ids);
      viewer.frame(ids);
      writeList(plane.nodes);
      parts.list.className = viewer.available ? 'embed-list visually-hidden' : 'embed-list';
      parts.notice.textContent = viewer.available ? '' : `${viewer.reason}; the blocks are listed instead.`;
      return plane.nodes.length;
    },

    updateAttrs(value) {
      if (!state.plane) throw new Error('no envelope has been loaded');
      const updates = decode(value, 'the update');
      let updated = 0;
      const unknown = [];
      for (const id of Object.keys(updates)) {
        const node = state.plane.byId.get(id);
        if (!node) { unknown.push(id); continue; }
        if (!mergeAttrs(node, updates[id])) continue;
        writeRow(state.rows.get(id), node);
        updated++;
      }
      if (updated) state.viewer.refreshLabels();
      return { updated, unknown };
    },

    labelOf(id) {
      const node = state.plane?.byId.get(id);
      return node ? displayOf(node) : null;
    },

    dispose() {
      teardown();
      state.plane = null;
    },
  };
}

/** Bind the embed page's elements and publish the API for the host. */
function publish() {
  const by = (id) => document.getElementById(id);
  const embed = createEmbed({ canvas: by('embed-canvas'), labels: by('labels'),
    list: by('blocks'), notice: by('notice') });
  const api = Object.freeze({
    load: (envelope) => embed.load(envelope),
    updateAttrs: (updates) => embed.updateAttrs(updates),
    labelOf: (id) => embed.labelOf(id),
  });
  Object.defineProperty(globalThis, GLOBAL_NAME, { value: api, enumerable: true });
  document.dispatchEvent(new Event(READY_EVENT));
}

if (typeof document !== 'undefined' && document.getElementById('embed-canvas')) publish();
