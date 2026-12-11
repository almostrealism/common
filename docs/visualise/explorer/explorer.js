/**
 * The concept explorer page's wiring. It composes the shared shell (the
 * envelope loader, the 3-D viewer and the 2-D chrome) with the explorer's own
 * surfaces: a concept start panel built from the payload's entry points, a
 * concept selection that highlights a set of types with no single enlarged
 * node, a relationship-edge toggle, a gap list drawn as dashed missing-link
 * markers, and URL state.
 *
 * The shared modules and the pure concept logic are injected by index.html
 * rather than imported here, so this wiring has no hard dependency on the DOM
 * or WebGL beyond the elements it looks up, and index.html stays the single
 * place that names the shared modules.
 *
 * @module explorer
 */

/** Build an element with a class, text and a click handler, appending children. */
function create(tag, { className, text, title, onClick, href, type, id } = {}, ...children) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (id) element.id = id;
  if (title) element.title = title;
  if (type) element.type = type;
  if (href) { element.href = href; element.target = '_blank'; element.rel = 'noopener'; }
  if (text != null) element.textContent = text;
  if (onClick) element.addEventListener('click', onClick);
  for (const child of children) if (child != null) element.append(child);
  return element;
}

/** A chrome-style link button that runs `onClick`. */
function linkButton(label, onClick, title) {
  return create('button', { type: 'button', className: 'chrome-link', text: label, title, onClick });
}

/**
 * Start the explorer against injected shell modules and pure concept logic.
 *
 * On load the URL state applies `?concept=` first, else `?select=`. A concept
 * token that no longer names anything in this graph (a family renumbered by a
 * later export, say), or that does not parse as a concept at all, is reported
 * verbatim in the notice and dropped from the URL, and the
 * `?select=` fallback, if any, applies instead, so a stale link is never silent.
 *
 * @param {object} deps the injected dependencies
 * @param {string} deps.dataUrl where the concept-graph envelope is served
 * @param {string} deps.repoUrl hosted repository base for doc and source links
 * @param {function} deps.loadEnvelope the shell's envelope loader
 * @param {function} deps.createViewer the shell's viewer factory
 * @param {function} deps.createChrome the shell's chrome factory
 * @param {function} deps.repoLink the shell's repository-link builder
 * @param {object} deps.concepts the pure concept logic (this module's sibling)
 * @returns {Promise<void>} resolves once the page is wired or the notice is shown
 */
export async function startExplorer(deps) {
  const { dataUrl, repoUrl, loadEnvelope, createViewer, createChrome, repoLink, concepts } = deps;
  const byId = (id) => document.getElementById(id);
  const notice = byId('notice');

  let envelope;
  try {
    envelope = await loadEnvelope(dataUrl);
  } catch (error) {
    notice.textContent = `Could not load the concept graph (${error.message}). `
      + 'Generate it with: python3 scripts/export-concept-graph.py';
    return;
  }

  const viewer = createViewer(byId('viewer-canvas'), { labelLayer: byId('labels') });
  if (!viewer.available) {
    notice.textContent = `${viewer.reason}; the start panel, search, trail and details still work.`;
  }
  viewer.setGroups(envelope.data.groups);
  viewer.setNodes(envelope.data.nodes);

  const points = concepts.entryPoints(envelope);
  const initial = concepts.decodeState(location.search);
  let rel = initial.rel;
  let currentConcept = null;
  let selectedId = null;

  viewer.setEdges(concepts.drawnEdges(envelope, rel, []));

  function updateUrl() {
    const search = concepts.encodeState({
      select: currentConcept ? null : selectedId,
      concept: currentConcept ? currentConcept.descriptor : null,
      rel,
    });
    history.replaceState(null, '', search || location.pathname);
  }

  const chrome = createChrome({
    search: byId('search'), results: byId('results'), breadcrumb: byId('breadcrumb'),
    back: byId('back'), forward: byId('forward'), details: byId('details'),
    legend: byId('legend'), live: byId('live'),
  }, envelope, viewer, {
    repoUrl,
    onSelect(id) {
      // Stepping into a node leaves concept mode: drop any gap-specific edges
      // and restore the toggle's edge set, then reflect the node in the URL.
      currentConcept = null;
      selectedId = id;
      viewer.setEdges(concepts.drawnEdges(envelope, rel, []));
      updateUrl();
    },
  });

  function conceptLink(label, anchor) {
    const href = repoLink(repoUrl, envelope.generated && envelope.generated.commit, anchor);
    return href ? create('a', { href, text: label }) : create('span', { text: `${label} (${anchor})` });
  }

  function listSection(title, items) {
    if (!items.length) return null;
    return create('div', {}, create('h3', { text: `${title} (${items.length})` }),
      create('ul', {}, ...items.map((item) => create('li', {}, item))));
  }

  function renderConceptPanel(resolved) {
    const details = byId('details');
    details.replaceChildren();
    details.append(create('h2', { id: 'details-title', className: 'concept-title', text: resolved.title }));
    if (resolved.where) details.append(create('p', { className: 'concept-where', text: `Where: ${resolved.where}` }));
    if (resolved.description) details.append(create('p', { className: 'concept-description', text: resolved.description }));
    if (resolved.note) details.append(create('p', { className: 'concept-note', text: resolved.note }));

    const links = [];
    if (resolved.ref) links.push(conceptLink('Deeper reference', resolved.ref));
    if (resolved.anchor) links.push(conceptLink('Concept map', resolved.anchor));
    if (links.length) {
      details.append(create('h3', { text: 'Documentation' }),
        create('ul', {}, ...links.map((link) => create('li', {}, link))));
    }

    const members = resolved.members.map((id) =>
      linkButton(envelope.get(id) && envelope.get(id).label || id, () => chrome.select(id), id));
    const memberSection = listSection('Member types', members);
    if (memberSection) details.append(memberSection);

    if (resolved.kind === 'family' && resolved.gaps.length) {
      const gaps = resolved.gaps.map((gap) =>
        linkButton(concepts.plainText(gap.text).slice(0, 120), () =>
          selectConcept({ kind: 'gap', number: resolved.descriptor.number, index: gap.index }), gap.text));
      details.append(create('div', { className: 'gap-list' },
        create('h3', { text: `Gaps (${gaps.length}) — shown dashed` }),
        create('ul', {}, ...gaps.map((gap) => create('li', {}, gap)))));
    }
  }

  // Returns whether the descriptor named a concept in this graph.
  function selectConcept(descriptor) {
    const resolved = concepts.resolveConcept(points, descriptor);
    if (!resolved) return false;
    currentConcept = resolved;
    selectedId = null;
    viewer.setEdges(concepts.drawnEdges(envelope, rel, resolved.gapEdges));
    if (resolved.ids.length) {
      viewer.setFocus(resolved.focusId, resolved.ids);
      viewer.frame(resolved.ids);
    } else {
      viewer.clearFocus();
    }
    renderConceptPanel(resolved);
    byId('live').textContent = resolved.announce;
    updateUrl();
    return true;
  }

  function applyInitialState() {
    if (initial.concept && selectConcept(initial.concept)) return;
    const token = new URLSearchParams(location.search).get('concept');
    if (token) {
      const message = `The linked concept ${token} is not in this concept graph; choose one from the start panel.`;
      notice.textContent = notice.textContent ? `${notice.textContent} ${message}` : message;
      updateUrl();
    }
    if (initial.select) chrome.select(initial.select);
  }

  function buildStartPanel() {
    byId('start-spine').replaceChildren(...points.spine.map((row) =>
      create('li', {}, linkButton(row.label, () => selectConcept({ kind: 'spine', rowId: row.rowId }),
        `${row.where} — ${concepts.plainText(row.what)}`))));
    byId('start-families').replaceChildren(...points.families.map((family) =>
      create('li', {}, linkButton(`${family.label} (${family.memberCount} types, ${family.gapCount} gaps)`,
        () => selectConcept({ kind: 'family', number: family.number }), family.name))));
    byId('start-layers').replaceChildren(...points.layers.map((layer) => {
      const button = linkButton(layer.label, () => chrome.select(layer.id), layer.concepts);
      const docHref = repoLink(repoUrl, envelope.generated && envelope.generated.commit, layer.map);
      return create('li', {}, button, docHref ? create('a', { href: docHref, className: 'layer-map', text: ' map' }) : null);
    }));
  }

  function setRel(next, fromUrl) {
    rel = concepts.normaliseRel(next);
    for (const radio of document.querySelectorAll('input[name="rel"]')) {
      radio.checked = radio.value === rel;
    }
    viewer.setEdges(concepts.drawnEdges(envelope, rel, currentConcept ? currentConcept.gapEdges : []));
    if (!fromUrl) updateUrl();
  }

  for (const radio of document.querySelectorAll('input[name="rel"]')) {
    radio.addEventListener('change', (event) => setRel(event.target.value, false));
  }

  buildStartPanel();
  setRel(rel, true);

  applyInitialState();
}
