/**
 * A DOM-free model of one PDSL trace, built over a shared {@link
 * module:envelope.Envelope} and its `pdsl-trace` payload.
 *
 * The visualiser's non-visual logic lives here so it can be tested under Node,
 * exactly as `envelope.js` is: stage order, item lookup by id, span arithmetic
 * over the parse stage, the lineage of a selection, and access to a trace that
 * carries a processing error. It never touches the DOM or WebGL.
 *
 * A span is the `[startLine, startColumn, endLine, endColumn]` array the trace
 * records, one-based in both coordinates, with the end column exclusive (it is
 * the column just past the last character, as the token tiles are laid out).
 *
 * @module trace
 */

/** The stages a trace may carry, in processing order. */
export const STAGE_ORDER = ['source', 'tokens', 'parse', 'interpreted', 'built', 'compiled'];

/**
 * Whether a span covers a caret at `(line, column)`: the caret is at or after
 * the span's start and strictly before its end.
 *
 * @param {number[]} span `[startLine, startColumn, endLine, endColumn]`
 * @param {number} line the one-based line
 * @param {number} column the one-based column
 * @returns {boolean} whether the caret falls inside the span
 */
export function covers(span, line, column) {
  if (!Array.isArray(span) || span.length !== 4) return false;
  const [sl, sc, el, ec] = span;
  const afterStart = line > sl || (line === sl && column >= sc);
  const beforeEnd = line < el || (line === el && column < ec);
  return afterStart && beforeEnd;
}

/** The number of characters a span spans, counted over whole lines as large. */
function spanSize(span) {
  const [sl, sc, el, ec] = span;
  return (el - sl) * 100000 + (ec - sc);
}

/**
 * A trace: the envelope, its payload, its stages indexed by id, and every stage
 * item indexed by id across all stages.
 */
export class Trace {
  /**
   * @param {import('../shared/envelope.js').Envelope} envelope an indexed
   *   envelope whose `kind` is `pdsl-trace`
   */
  constructor(envelope) {
    this.envelope = envelope;
    this.payload = envelope.payload ?? {};
    this.document = this.payload.document ?? { label: '', text: '' };
    this.stages = this.payload.stages ?? [];
    this.stageById = new Map(this.stages.map((stage) => [stage.id, stage]));
    this.items = new Map();
    this.itemStage = new Map();
    for (const stage of this.stages) {
      for (const item of stage.items ?? []) this.indexItem(item, stage.id);
    }
  }

  /** Index an item and its `contains` children by id, recording its stage. */
  indexItem(item, stageId) {
    this.items.set(item.id, item);
    this.itemStage.set(item.id, stageId);
    for (const child of item.children ?? []) this.indexItem(child, stageId);
  }

  /** @returns {object|undefined} the stage item with this id */
  item(id) {
    return this.items.get(id);
  }

  /** @returns {string|undefined} the stage id an item belongs to */
  stageOf(id) {
    return this.itemStage.get(id);
  }

  /** @returns {object[]} the top-level items of a stage */
  stageItems(stageId) {
    return this.stageById.get(stageId)?.items ?? [];
  }

  /** @returns {string[]} the ids of the stages present, in processing order */
  stageIds() {
    return this.stages.map((stage) => stage.id);
  }

  /**
   * The smallest item in a stage whose span covers a caret at `(line, column)`.
   *
   * It walks every item of the stage, including the `contains` children, keeps
   * those whose span covers the caret, and returns the one with the smallest
   * span. Used over the parse stage so a source click lands on the tightest
   * statement or expression around the caret (V3).
   *
   * @param {string} stageId the stage to search
   * @param {number} line the one-based line
   * @param {number} column the one-based column
   * @returns {object|null} the smallest covering item, or null when none covers
   */
  smallestCovering(stageId, line, column) {
    let best = null;
    let bestSize = Infinity;
    const visit = (item) => {
      if (item.span && covers(item.span, line, column)) {
        const size = spanSize(item.span);
        if (size < bestSize) { best = item; bestSize = size; }
      }
      for (const child of item.children ?? []) visit(child);
    };
    for (const item of this.stageItems(stageId)) visit(item);
    return best;
  }

  /**
   * The smallest parse item whose span covers an entire source selection, so a
   * drag that spans several tokens still selects one meaningful node (V3).
   *
   * @param {number} startLine the selection's start line (one-based)
   * @param {number} startColumn the selection's start column (one-based)
   * @param {number} endLine the selection's end line (one-based)
   * @param {number} endColumn the selection's end column (one-based)
   * @returns {object|null} the smallest parse item covering the selection
   */
  smallestCoveringRange(startLine, startColumn, endLine, endColumn) {
    let best = null;
    let bestSize = Infinity;
    const endCaret = endLine === startLine
      ? Math.max(startColumn, endColumn - 1)
      : endColumn - 1;
    const visit = (item) => {
      if (item.span
          && covers(item.span, startLine, startColumn)
          && covers(item.span, endLine, endCaret)) {
        const size = spanSize(item.span);
        if (size < bestSize) { best = item; bestSize = size; }
      }
      for (const child of item.children ?? []) visit(child);
    };
    for (const item of this.stageItems('parse')) visit(item);
    return best;
  }

  /**
   * The ids a `contains` subtree rooted at an id holds, the id included. This is
   * the selection set *S* of the lineage rule (V4).
   *
   * @param {string} id the root item id
   * @returns {Set<string>} the id and its `contains` descendants
   */
  containsClosure(id) {
    const found = new Set();
    const pending = [id];
    while (pending.length) {
      const current = pending.pop();
      if (found.has(current)) continue;
      found.add(current);
      for (const edge of this.envelope.edgesOf(current, ['contains']).out) pending.push(edge.to);
    }
    return found;
  }

  /**
   * The parse definition that encloses a parse item: the root reached by
   * following `contains` edges backward (a parent → child edge entering the
   * item), or the item itself when it is already a top-level definition.
   *
   * @param {string} id a parse item id
   * @returns {string} the enclosing `parse/<def>` id
   */
  enclosingDefinition(id) {
    let current = id;
    const seen = new Set();
    for (;;) {
      if (seen.has(current)) return current;
      seen.add(current);
      const parents = this.envelope.edgesOf(current, ['contains']).in;
      if (!parents.length) return current;
      current = parents[0].from;
    }
  }

  /**
   * Every id reachable from a starting set by following `becomes` edges in one
   * direction only. Forward follows an edge from its `from` to its `to`;
   * backward follows it from its `to` to its `from`. A single walk never
   * reverses, so a statement does not reach its siblings through a shared
   * ancestor (V4).
   *
   * @param {Iterable<string>} start the starting ids
   * @param {boolean} forward true to walk `from → to`, false to walk `to → from`
   * @returns {Set<string>} the reachable ids, the starting set included
   */
  becomesReach(start, forward) {
    const found = new Set(start);
    const pending = [...found];
    while (pending.length) {
      const current = pending.pop();
      const edges = this.envelope.edgesOf(current, ['becomes']);
      const next = forward ? edges.out.map((e) => e.to) : edges.in.map((e) => e.from);
      for (const id of next) if (!found.has(id)) { found.add(id); pending.push(id); }
    }
    return found;
  }

  /**
   * The lineage of a selection: the item's meaning through the pipeline (V4).
   *
   * Let *S* be the selected item plus its `contains` descendants. The lineage is
   * *S*; everything reachable from *S* by following `becomes` edges forward only;
   * everything reachable from *S* by following them backward only; the `contains`
   * subtree of every parse statement so reached; the interpreted definition that
   * each parse member of the reached lineage encloses; and every binding with a
   * `reads` edge into such a parse member.
   *
   * The interpreted enrichment examines every parse member of the reached
   * lineage, not only the original selection. Selecting a built block or an
   * attributed operation reaches its parse statement through the backward
   * `becomes` walk rather than through *S*; expanding that statement's `contains`
   * subtree recovers its identifier expressions, so the selection still carries
   * up to the enclosing interpreted definition and the bindings it reads.
   *
   * @param {string} id the selected item id
   * @returns {Set<string>} the lineage ids, drawn bright by the viewer
   */
  lineage(id) {
    const selection = this.containsClosure(id);
    const lineage = new Set(selection);
    for (const reached of this.becomesReach(selection, true)) lineage.add(reached);
    for (const reached of this.becomesReach(selection, false)) lineage.add(reached);
    for (const member of [...lineage]) {
      if (this.stageOf(member) !== 'parse') continue;
      for (const inner of this.containsClosure(member)) lineage.add(inner);
    }
    for (const member of [...lineage]) {
      if (this.stageOf(member) !== 'parse') continue;
      for (const edge of this.envelope.edgesOf(this.enclosingDefinition(member), ['becomes']).out) {
        if (this.stageOf(edge.to) === 'interpreted') lineage.add(edge.to);
      }
      for (const edge of this.envelope.edgesOf(member, ['reads']).in) lineage.add(edge.from);
    }
    return lineage;
  }

  /** @returns {object|null} the processing error, or null when the trace succeeded */
  error() {
    return this.payload.error ?? null;
  }
}

/**
 * The translucent stage planes drawn behind the glyphs (S4): one box per stage
 * group, around that stage's node positions with a small margin. Shared by the
 * standalone page and the embed mode.
 *
 * @param {import('../shared/envelope.js').Envelope} envelope the indexed envelope
 * @returns {{id: string, label: string, kind: string, min: number[], max: number[]}[]} the regions
 */
export function stageRegions(envelope) {
  const byStage = new Map();
  for (const node of envelope.data.nodes) {
    const box = byStage.get(node.group) ?? { min: [Infinity, Infinity, Infinity], max: [-Infinity, -Infinity, -Infinity] };
    for (let axis = 0; axis < 3; axis++) {
      box.min[axis] = Math.min(box.min[axis], node.position[axis]);
      box.max[axis] = Math.max(box.max[axis], node.position[axis]);
    }
    byStage.set(node.group, box);
  }
  const regions = [];
  for (const [stageId, box] of byStage) {
    const group = envelope.groups.get(stageId);
    regions.push({ id: stageId, label: group?.label ?? stageId, kind: stageId,
      min: box.min.map((v) => v - 4), max: box.max.map((v) => v + 4) });
  }
  return regions;
}
