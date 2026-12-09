/**
 * Loading and indexing of a visualisation envelope.
 *
 * Every app under docs/visualise/ reads the same envelope (see
 * docs/visualise/schema/envelope.schema.json): a schema marker, a kind, a
 * provenance stamp, groups, nodes, edges and a kind-specific payload. This
 * module fetches one, checks its shape and indexes it, and is deliberately
 * kind-agnostic so the concept explorer and the PDSL visualiser share it.
 *
 * It depends on no DOM and no WebGL, so it also runs under Node.
 *
 * @module envelope
 */

/** The format marker every envelope carries; anything else is rejected. */
export const SCHEMA_MARKER = 'almostrealism-visualise';

/** The top-level keys every envelope has. */
export const REQUIRED_KEYS = ['schema', 'kind', 'generated', 'groups', 'nodes', 'edges', 'payload'];

/**
 * Throws when the value is not shaped like an envelope: the marker, the
 * required keys, and arrays of groups/nodes/edges whose entries carry ids.
 *
 * @param {object} data the decoded JSON
 */
export function checkEnvelope(data) {
  if (data === null || typeof data !== 'object') {
    throw new Error('envelope is not an object');
  }
  if (data.schema !== SCHEMA_MARKER) {
    throw new Error(`unknown envelope format ${JSON.stringify(data.schema)}`);
  }
  for (const key of REQUIRED_KEYS) {
    if (!(key in data)) throw new Error(`envelope is missing "${key}"`);
  }
  for (const key of ['groups', 'nodes', 'edges']) {
    if (!Array.isArray(data[key])) throw new Error(`envelope "${key}" is not an array`);
  }
  for (const item of [...data.groups, ...data.nodes]) {
    if (typeof item.id !== 'string') throw new Error('a group or node has no string id');
  }
  for (const node of data.nodes) {
    const p = node.position;
    if (!Array.isArray(p) || p.length !== 3 || p.some((v) => typeof v !== 'number')) {
      throw new Error(`node ${node.id} has no [x, y, z] position`);
    }
  }
}

/**
 * An indexed envelope: lookups by id, adjacency in both directions, the
 * group tree, and search over labels and ids.
 */
export class Envelope {
  /**
   * @param {object} data an envelope that passed {@link checkEnvelope}
   */
  constructor(data) {
    checkEnvelope(data);
    this.data = data;
    this.kind = data.kind;
    this.generated = data.generated;
    this.payload = data.payload;
    this.groups = new Map(data.groups.map((g) => [g.id, g]));
    this.nodes = new Map(data.nodes.map((n) => [n.id, n]));
    this.outgoing = new Map();
    this.incoming = new Map();
    for (const edge of data.edges) {
      if (!this.outgoing.has(edge.from)) this.outgoing.set(edge.from, []);
      if (!this.incoming.has(edge.to)) this.incoming.set(edge.to, []);
      this.outgoing.get(edge.from).push(edge);
      this.incoming.get(edge.to).push(edge);
    }
    this.children = new Map();
    for (const group of data.groups) {
      const parent = group.parent ?? null;
      if (!this.children.has(parent)) this.children.set(parent, []);
      this.children.get(parent).push(group.id);
    }
    this.members = new Map();
    for (const node of data.nodes) {
      if (!this.members.has(node.group)) this.members.set(node.group, []);
      this.members.get(node.group).push(node.id);
    }
  }

  /** @returns {object|undefined} the node or group with this id */
  get(id) {
    return this.nodes.get(id) ?? this.groups.get(id);
  }

  /** @returns {boolean} whether the id names a node (rather than a group) */
  isNode(id) {
    return this.nodes.has(id);
  }

  /**
   * The chain of groups enclosing a node or group, outermost first.
   *
   * @param {string} id a node or group id
   * @returns {object[]} the enclosing groups
   */
  ancestors(id) {
    const chain = [];
    const seen = new Set();
    let current = this.nodes.has(id) ? this.nodes.get(id).group : this.groups.get(id)?.parent;
    while (current != null && this.groups.has(current) && !seen.has(current)) {
      seen.add(current);
      chain.unshift(this.groups.get(current));
      current = this.groups.get(current).parent;
    }
    return chain;
  }

  /**
   * Every node id in a group and the groups beneath it.
   *
   * @param {string} groupId the group
   * @returns {string[]} node ids
   */
  nodesUnder(groupId) {
    const found = [];
    const seen = new Set();
    const pending = [groupId];
    while (pending.length) {
      const current = pending.pop();
      if (seen.has(current)) continue;
      seen.add(current);
      found.push(...(this.members.get(current) ?? []));
      pending.push(...(this.children.get(current) ?? []));
    }
    return found;
  }

  /**
   * Edges leaving and entering an id, optionally of the given kinds.
   *
   * @param {string} id a node or group id
   * @param {string[]} [kinds] edge kinds to keep; all when omitted
   * @returns {{out: object[], in: object[]}} the edges
   */
  edgesOf(id, kinds) {
    const keep = (e) => !kinds || kinds.includes(e.kind);
    return {
      out: (this.outgoing.get(id) ?? []).filter(keep),
      in: (this.incoming.get(id) ?? []).filter(keep),
    };
  }

  /**
   * The ids within `depth` edge hops of an id, in either direction.
   *
   * @param {string} id the starting id
   * @param {number} depth how many hops to follow
   * @returns {Set<string>} the neighbourhood, including the id itself
   */
  neighbourhood(id, depth = 1) {
    const found = new Set([id]);
    let frontier = [id];
    for (let hop = 0; hop < depth; hop++) {
      const next = [];
      for (const current of frontier) {
        const { out, in: inbound } = this.edgesOf(current);
        for (const e of out) if (!found.has(e.to)) { found.add(e.to); next.push(e.to); }
        for (const e of inbound) if (!found.has(e.from)) { found.add(e.from); next.push(e.from); }
      }
      frontier = next;
    }
    return found;
  }

  /**
   * Groups and nodes whose label or id contains the query, case-insensitive;
   * an exact label match ranks first, then a label prefix, then any match.
   *
   * @param {string} query the search text
   * @param {number} [limit] the most results to return
   * @returns {{id: string, label: string, kind: string, type: string}[]} matches
   */
  search(query, limit = 20) {
    const q = query.trim().toLowerCase();
    if (!q) return [];
    const scored = [];
    const consider = (item, type) => {
      const label = String(item.label ?? item.id).toLowerCase();
      const id = item.id.toLowerCase();
      let score = -1;
      if (label === q) score = 0;
      else if (label.startsWith(q)) score = 1;
      else if (label.includes(q)) score = 2;
      else if (id.includes(q)) score = 3;
      if (score >= 0) scored.push({ score, id: item.id, label: item.label ?? item.id, kind: item.kind, type });
    };
    for (const node of this.nodes.values()) consider(node, 'node');
    for (const group of this.groups.values()) consider(group, 'group');
    scored.sort((a, b) => a.score - b.score || a.label.length - b.label.length
      || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
    return scored.slice(0, limit).map(({ score, ...rest }) => rest);
  }
}

/**
 * Fetch, check and index the envelope at a URL.
 *
 * @param {string} url where the envelope JSON is served
 * @param {Function} [fetchImpl] the fetch to use; the global one by default
 * @returns {Promise<Envelope>} the indexed envelope
 */
export async function loadEnvelope(url, fetchImpl = globalThis.fetch) {
  const response = await fetchImpl(url);
  if (!response.ok) {
    throw new Error(`could not load ${url}: ${response.status} ${response.statusText ?? ''}`.trim());
  }
  return new Envelope(await response.json());
}
