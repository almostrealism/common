/**
 * The 2-D chrome shared by the visualisation apps: search, breadcrumb with
 * back/forward history, a details panel, and a legend that doubles as a
 * clickable minimap of the top-level groups.
 *
 * Everything is semantic HTML (lists, buttons, links, landmarks) and keyboard
 * operable; the current selection is announced through an aria-live region.
 * Selection is two-way bound with the viewer: picking a glyph selects it here,
 * and selecting here focuses and flies the viewer. The chrome works without
 * the viewer (an inert viewer when WebGL2 is missing).
 *
 * @module chrome
 */

import { GLYPHS, LAYER_COLOURS } from './viewer.js';

const RELATION_KINDS = ['extends', 'implements'];

/** Create an element with attributes and children. */
function el(tag, attrs = {}, ...children) {
  const element = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (key === 'onclick') element.addEventListener('click', value);
    else if (value !== undefined && value !== null) element.setAttribute(key, value);
  }
  for (const child of children) {
    if (child !== null && child !== undefined) {
      element.append(child instanceof Node ? child : String(child));
    }
  }
  return element;
}

/**
 * The hosted-repository URL of a repository-relative path at the export's
 * commit, or null when no repository base is configured.
 */
export function repoLink(base, commit, path, line) {
  if (!base) return null;
  const ref = commit && commit !== 'unknown' ? commit : 'master';
  const [file, fragment] = path.split('#');
  const anchor = line ? `#L${line}` : fragment ? `#${fragment}` : '';
  return `${base.replace(/\/$/, '')}/blob/${ref}/${file}${anchor}`;
}

/**
 * The concept-map entries that mention a node: spine rows, family
 * memberships and the gaps that concern it.
 */
export function conceptEntries(envelope, id) {
  const payload = envelope.payload ?? {};
  const plain = (text) => text.replace(/\*\*|`/g, '');
  const entries = [];
  for (const row of payload.spine ?? []) {
    if ((row.ids ?? []).includes(id)) entries.push({ label: `Spine: ${plain(row.what)}`, path: row.ref });
  }
  for (const family of payload.families ?? []) {
    if ((family.members ?? []).includes(id)) {
      entries.push({ label: `Family ${family.number}: ${family.name}`, path: family.anchor });
    }
    for (const gap of family.gaps ?? []) {
      if ((gap.types ?? []).includes(id)) {
        entries.push({ label: `Gap: ${plain(gap.text).slice(0, 140)}`, path: gap.anchor });
      }
    }
  }
  return entries;
}

/**
 * Wire the chrome to an envelope and a viewer.
 *
 * @param {object} parts the chrome's elements: `search` (input), `results`
 *   (list), `breadcrumb` (nav list), `back`/`forward` (buttons), `details`
 *   (section), `legend` (section) and `live` (aria-live region)
 * @param {import('./envelope.js').Envelope} envelope the indexed envelope
 * @param {object} viewer a viewer from createViewer
 * @param {object} [options]
 * @param {string} [options.repoUrl] hosted repository base for source and doc links
 * @param {number} [options.depth] neighbourhood depth for focus (default 1)
 * @param {function(string): void} [options.onSelect] called with the id after each selection,
 *   so an app can reflect it into the URL; not called for an empty selection
 * @returns {{select: function(string, boolean=): void}} the selection entry point
 */
export function createChrome(parts, envelope, viewer, options = {}) {
  const depth = options.depth ?? 1;
  const history = [];
  let position = -1;

  function link(label, path, line) {
    const href = repoLink(options.repoUrl, envelope.generated?.commit, path, line);
    return href ? el('a', { href, target: '_blank', rel: 'noopener' }, label) : el('span', {}, `${label} (${path})`);
  }

  function idButton(id) {
    const item = envelope.get(id);
    return el('button', { type: 'button', class: 'chrome-link', title: id,
      onclick: () => select(id) }, item?.label ?? id);
  }

  function renderBreadcrumb(id) {
    parts.breadcrumb.replaceChildren();
    const trail = [...envelope.ancestors(id), envelope.get(id)].filter(Boolean);
    trail.forEach((item, i) => {
      const last = i === trail.length - 1;
      parts.breadcrumb.append(el('li', {},
        last ? el('span', { 'aria-current': 'location' }, item.label ?? item.id) : idButton(item.id)));
    });
  }

  function relationList(title, ids) {
    if (!ids.length) return null;
    return el('div', {}, el('h3', {}, `${title} (${ids.length})`),
      el('ul', {}, ...ids.map((id) => el('li', {}, idButton(id)))));
  }

  function renderDetails(id) {
    const item = envelope.get(id);
    parts.details.replaceChildren();
    if (!item) return;
    parts.details.append(el('h2', { id: 'details-title' }, item.label ?? item.id));
    const facts = el('dl', {});
    const add = (term, value) => value && facts.append(el('dt', {}, term), el('dd', {}, value));
    add('Kind', item.kind);
    add('Id', item.id);
    if (envelope.isNode(id)) {
      add('Package', envelope.groups.get(item.group)?.label);
      if (item.attrs?.count !== undefined) add('Count', String(item.attrs.count));
    }
    parts.details.append(facts);
    if (envelope.isNode(id)) {
      const { out, in: inbound } = envelope.edgesOf(id, RELATION_KINDS);
      const supertypes = relationList('Supertypes', out.map((e) => e.to));
      const subtypes = relationList('Subtypes', inbound.map((e) => e.from));
      if (supertypes) parts.details.append(supertypes);
      if (subtypes) parts.details.append(subtypes);
    } else {
      const children = (envelope.children.get(id) ?? []).slice(0, 200);
      const members = (envelope.members.get(id) ?? []).slice(0, 200);
      const childList = relationList('Contains', [...children, ...members]);
      if (childList) parts.details.append(childList);
    }
    const links = [];
    for (const entry of conceptEntries(envelope, id)) links.push(link(entry.label, entry.path));
    for (const doc of item.docs ?? []) links.push(link(doc.label, doc.path));
    if (item.source) links.push(link(`Source: ${item.source.path.split('/').pop()}`, item.source.path, item.source.line));
    if (links.length) {
      parts.details.append(el('h3', {}, 'Documentation and source'),
        el('ul', {}, ...links.map((a) => el('li', {}, a))));
    }
  }

  function renderHistoryButtons() {
    parts.back.disabled = position <= 0;
    parts.forward.disabled = position >= history.length - 1;
  }

  /** Select a node or group: details, breadcrumb, announcement and viewer focus. */
  function select(id, fromHistory = false) {
    if (!id || !envelope.get(id)) {
      viewer.clearFocus();
      return;
    }
    if (!fromHistory) {
      history.splice(position + 1);
      history.push(id);
      position = history.length - 1;
    }
    renderBreadcrumb(id);
    renderDetails(id);
    renderHistoryButtons();
    const item = envelope.get(id);
    parts.live.textContent = `Selected ${item.kind} ${item.label ?? id}`;
    if (envelope.isNode(id)) {
      viewer.setFocus(id, envelope.neighbourhood(id, depth));
    } else {
      viewer.setFocus(id, new Set(envelope.nodesUnder(id)));
    }
    viewer.flyTo(id);
    if (options.onSelect) options.onSelect(id);
  }

  function renderResults() {
    const matches = envelope.search(parts.search.value, 15);
    parts.results.replaceChildren(...matches.map((m) => el('li', {},
      el('button', { type: 'button', class: 'chrome-link', title: m.id,
        onclick: () => { select(m.id); parts.results.replaceChildren(); } },
      `${m.label} `, el('small', {}, `${m.kind} · ${m.id}`)))));
  }

  function renderLegend() {
    const kinds = [...new Set(envelope.data.nodes.map((n) => n.kind))].sort();
    const shapes = el('ul', { class: 'legend-kinds' }, ...kinds.map((kind) => el('li', {},
      el('span', { class: `legend-glyph legend-glyph--${GLYPHS[kind]?.shape ?? 'cube'}`, 'aria-hidden': 'true' }),
      `${kind} — ${GLYPHS[kind]?.shape ?? 'cube'}`)));
    const roots = envelope.children.get(null) ?? [];
    const minimap = el('ul', { class: 'legend-minimap' }, ...roots.map((id) => {
      const group = envelope.groups.get(id);
      return el('li', {}, el('button', { type: 'button', class: 'chrome-link',
        style: `border-left: 0.6em solid ${LAYER_COLOURS[group.label] ?? '#888'}`,
        onclick: () => select(id) }, `${group.label} (${envelope.nodesUnder(id).length})`));
    }));
    parts.legend.replaceChildren(el('h2', {}, 'Legend'), el('h3', {}, 'Glyph shape = kind'), shapes,
      el('h3', {}, 'Colour = layer (click to go there)'), minimap);
  }

  parts.search.addEventListener('input', renderResults);
  parts.search.addEventListener('keydown', (event) => {
    if (event.key === 'Enter') {
      const first = envelope.search(parts.search.value, 1)[0];
      if (first) { select(first.id); parts.results.replaceChildren(); }
    } else if (event.key === 'Escape') {
      parts.search.value = '';
      parts.results.replaceChildren();
    }
  });
  parts.back.addEventListener('click', () => {
    if (position > 0) select(history[--position], true);
  });
  parts.forward.addEventListener('click', () => {
    if (position < history.length - 1) select(history[++position], true);
  });
  viewer.onPick((id) => { if (id) select(id); });
  renderLegend();
  renderHistoryButtons();
  return { select };
}
