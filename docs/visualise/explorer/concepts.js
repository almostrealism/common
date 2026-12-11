/**
 * Pure logic of the concept explorer: the entry-point list read from the
 * concept-graph payload, the resolution of a concept selection (a spine row, a
 * family, or a gap) to the type ids it highlights, the relationship-edge filter
 * behind the explorer's toggle, and the URL state encode/decode.
 *
 * Nothing here touches the DOM or WebGL, so it runs under Node and is unit
 * tested there. The explorer page (explorer.js) is the only caller that then
 * drives the shared viewer and chrome with these results.
 *
 * @module concepts
 */

/** Edge kinds that carry inheritance direction (supertype/subtype). */
export const INHERITANCE_KINDS = ['extends', 'implements'];

/** Strip Markdown emphasis and backticks from a concept-map label. */
export function plainText(text) {
  return String(text ?? '').replace(/\*\*|`|\*/g, '');
}

/**
 * The concept entry points the start panel lists, read from the envelope's
 * `concept-graph` payload: the foundational spine rows, the Part II alignment
 * families (each with its members and gaps), and the per-layer maps.
 *
 * @param {object} envelope an indexed concept-graph envelope
 * @returns {{spine: object[], families: object[], layers: object[]}} the entry points
 */
export function entryPoints(envelope) {
  const payload = (envelope && envelope.payload) || {};
  const spine = (payload.spine || []).map((row, index) => ({
    rowId: row.id != null ? row.id : `#${index}`,
    index,
    ids: row.ids || [],
    concept: row.concept,
    where: row.where,
    what: row.what,
    ref: row.ref,
    label: plainText(row.concept),
  }));
  const families = (payload.families || []).map((family) => ({
    number: family.number,
    name: family.name,
    anchor: family.anchor,
    members: family.members || [],
    gaps: (family.gaps || []).map((gap, index) => ({
      index,
      text: gap.text,
      types: gap.types || [],
      anchor: gap.anchor,
    })),
    label: `Family ${family.number}: ${family.name}`,
    memberCount: (family.members || []).length,
    gapCount: (family.gaps || []).length,
  }));
  const layers = (payload.layers || []).map((layer) => ({
    id: layer.id,
    map: layer.map,
    concepts: layer.concepts,
    buildsOn: layer.builds_on || [],
    label: String(layer.id || '').replace(/^layer:/, ''),
  }));
  return { spine, families, layers };
}

/**
 * The `gap` edges a gap draws: one from its first type to each of the others,
 * matching how the exporter emits them. A gap on a single type (an unmet
 * contract with no second endpoint) draws no edge.
 *
 * @param {object} gap a gap with a `types` array
 * @returns {object[]} the gap edges, each `{from, to, kind: 'gap'}`
 */
export function gapEdgesFor(gap) {
  const types = (gap && gap.types) || [];
  const edges = [];
  for (let i = 1; i < types.length; i++) {
    edges.push({ from: types[0], to: types[i], kind: 'gap' });
  }
  return edges;
}

/**
 * Parse a strictly decimal non-negative integer, or null. Unlike
 * `Number.parseInt`, this rejects a trailing remainder (`1x`, `1.5`), so a
 * malformed token is reported as a dead link rather than silently resolving to
 * the integer prefix (`family:1x` to family 1).
 */
function parseInteger(text) {
  return /^\d+$/.test(text) ? Number.parseInt(text, 10) : null;
}

/** Parse a `?concept=` token into a descriptor, or null when malformed. */
export function parseConcept(token) {
  if (!token) return null;
  if (token.startsWith('spine:')) {
    const rowId = token.slice('spine:'.length);
    return rowId ? { kind: 'spine', rowId } : null;
  }
  if (token.startsWith('family:')) {
    const number = parseInteger(token.slice('family:'.length));
    return number === null ? null : { kind: 'family', number };
  }
  if (token.startsWith('gap:')) {
    const parts = token.slice('gap:'.length).split('.');
    if (parts.length !== 2) return null;
    const number = parseInteger(parts[0]);
    const index = parseInteger(parts[1]);
    return number === null || index === null ? null : { kind: 'gap', number, index };
  }
  return null;
}

/** Format a concept descriptor as a `?concept=` token, or null. */
export function formatConcept(descriptor) {
  if (!descriptor) return null;
  if (descriptor.kind === 'spine') return `spine:${descriptor.rowId}`;
  if (descriptor.kind === 'family') return `family:${descriptor.number}`;
  if (descriptor.kind === 'gap') return `gap:${descriptor.number}.${descriptor.index}`;
  return null;
}

/** The spine row a descriptor names, by its id or its `#index` fallback. */
function spineRow(points, rowId) {
  const byId = points.spine.find((row) => row.rowId === rowId);
  if (byId) return byId;
  if (rowId.startsWith('#')) return points.spine[Number.parseInt(rowId.slice(1), 10)];
  return undefined;
}

/**
 * Resolve a concept descriptor to the data the explorer needs to highlight and
 * describe it: the set of type ids, the member and gap lists for the panel, the
 * gap edges to force into the drawn set (R9), and a screen-reader announcement.
 * A gap on a single type has no edge to draw, so it names that type as the
 * `focusId` the viewer enlarges and labels, with a `note` saying why; every
 * other concept has a null `focusId` (a highlighted set, no single node).
 * A concept none of whose named types resolved to the graph (the exporter
 * drops names it cannot resolve) has empty `ids` and a `note` saying so, and
 * the explorer leaves the scene undimmed rather than highlighting nothing.
 *
 * @param {{spine: object[], families: object[], layers: object[]}} points the entry points
 * @param {object} descriptor a descriptor from {@link parseConcept}
 * @returns {object|null} the resolved concept, or null when it names nothing
 */
export function resolveConcept(points, descriptor) {
  const resolved = resolveDescriptor(points, descriptor);
  if (resolved && !resolved.ids.length) {
    resolved.note = 'None of the types this concept names are in the graph, so nothing is highlighted.';
  }
  return resolved;
}

/** The {@link resolveConcept} result for a descriptor, before the no-types note. */
function resolveDescriptor(points, descriptor) {
  if (!descriptor) return null;
  if (descriptor.kind === 'spine') {
    const row = spineRow(points, descriptor.rowId);
    if (!row) return null;
    return {
      kind: 'spine',
      descriptor: { kind: 'spine', rowId: row.rowId },
      title: row.label,
      description: plainText(row.what),
      where: row.where,
      ref: row.ref,
      ids: row.ids,
      members: row.ids,
      gaps: [],
      gapEdges: [],
      focusId: null,
      note: null,
      announce: `Selected spine concept ${row.label}, ${row.ids.length} types`,
    };
  }
  if (descriptor.kind === 'family') {
    const family = points.families.find((f) => f.number === descriptor.number);
    if (!family) return null;
    return {
      kind: 'family',
      descriptor: { kind: 'family', number: family.number },
      title: family.label,
      description: '',
      anchor: family.anchor,
      ids: family.members,
      members: family.members,
      gaps: family.gaps,
      gapEdges: [],
      focusId: null,
      note: null,
      announce: `Selected ${family.label}, ${family.memberCount} types, ${family.gapCount} gaps`,
    };
  }
  if (descriptor.kind === 'gap') {
    const family = points.families.find((f) => f.number === descriptor.number);
    const gap = family && family.gaps[descriptor.index];
    if (!gap) return null;
    const single = gap.types.length === 1;
    return {
      kind: 'gap',
      descriptor: { kind: 'gap', number: family.number, index: gap.index },
      family,
      title: `Gap in ${family.label}`,
      description: plainText(gap.text),
      anchor: gap.anchor,
      ids: gap.types,
      members: gap.types,
      gaps: [gap],
      gapEdges: gapEdgesFor(gap),
      focusId: single ? gap.types[0] : null,
      note: single ? 'This gap concerns a single type, so no dashed line is drawn; the type is enlarged and labelled instead.' : null,
      announce: `Selected gap in ${family.label}, ${gap.types.length} ${single ? 'type' : 'types'}`,
    };
  }
  return null;
}

/**
 * The edges the relationship toggle draws for its state: `all` is
 * inheritance plus gaps, `inheritance` is extends/implements only, and `off`
 * is none. Any unrecognised state is treated as `inheritance`, the default.
 *
 * @param {object} envelope an indexed envelope (its `data.edges`)
 * @param {string} rel the toggle state, `all` | `inheritance` | `off`
 * @returns {object[]} the subset of edges to draw
 */
export function relationshipEdges(envelope, rel) {
  const edges = (envelope && envelope.data && envelope.data.edges) || [];
  if (rel === 'off') return [];
  if (rel === 'all') {
    return edges.filter((e) => INHERITANCE_KINDS.includes(e.kind) || e.kind === 'gap');
  }
  return edges.filter((e) => INHERITANCE_KINDS.includes(e.kind));
}

/**
 * The edges the viewer draws for a toggle state with a selected concept's gap
 * edges forced in (R9). It is {@link relationshipEdges} for `rel` plus only
 * those `gapEdges` the base set does not already carry, so a gap already drawn
 * under the `all` toggle is not drawn a second time over itself.
 *
 * @param {object} envelope an indexed envelope (its `data.edges`)
 * @param {string} rel the toggle state, `all` | `inheritance` | `off`
 * @param {object[]} gapEdges the selected concept's gap edges, each `{from, to, kind}`
 * @returns {object[]} the edges to draw
 */
export function drawnEdges(envelope, rel, gapEdges) {
  const base = relationshipEdges(envelope, rel);
  const extra = (gapEdges || []).filter((edge) =>
    !base.some((drawn) => drawn.kind === edge.kind && drawn.from === edge.from && drawn.to === edge.to));
  return extra.length ? base.concat(extra) : base;
}

/** The relationship-toggle states, in the order the control offers them. */
export const RELATIONSHIP_STATES = ['all', 'inheritance', 'off'];

/** The toggle state `rel`, or the `inheritance` default when unrecognised. */
export function normaliseRel(rel) {
  return RELATIONSHIP_STATES.includes(rel) ? rel : 'inheritance';
}

/**
 * Decode the explorer's URL state: `?concept=` (a descriptor, applied first on
 * load), else `?select=` (a node or group id), and `?rel=` (the toggle state).
 *
 * @param {string} search a `location.search` string
 * @returns {{select: ?string, concept: ?object, rel: string}} the decoded state
 */
export function decodeState(search) {
  const params = new URLSearchParams(search || '');
  return {
    select: params.get('select') || null,
    concept: parseConcept(params.get('concept')),
    rel: normaliseRel(params.get('rel')),
  };
}

/**
 * Encode the explorer's state into a query string. A concept selection takes
 * precedence over a node/group `select` (the two are mutually exclusive in the
 * URL, matching the load order); the default `inheritance` toggle is omitted.
 *
 * @param {{select: ?string, concept: ?(object|string), rel: ?string}} state the state
 * @returns {string} the query string, starting with `?`, or empty when there is nothing to encode
 */
export function encodeState(state) {
  const { select = null, concept = null, rel = 'inheritance' } = state || {};
  const params = new URLSearchParams();
  const conceptToken = typeof concept === 'string' ? concept : formatConcept(concept);
  if (conceptToken) params.set('concept', conceptToken);
  else if (select) params.set('select', select);
  if (rel && rel !== 'inheritance') params.set('rel', rel);
  const query = params.toString();
  return query ? `?${query}` : '';
}
