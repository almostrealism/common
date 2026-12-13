/**
 * The PDSL visualiser's wiring: loading a trace (from the sample list, a
 * same-origin `?src` path, or a file the user opens or drops), setting up the
 * shared viewer and chrome with the trace's glyphs, sizes, edge styles, lineage
 * focus, details and stage colours, and keeping the source panel, stepper,
 * outline and the URL in step with every selection.
 *
 * It owns no computation of its own: the layout and the lineage come from the
 * trace export and `trace.js`; this module only connects the shell's public API
 * to the trace's 2-D surfaces and the deep-link URL.
 *
 * @module app
 */

import { Envelope } from '../shared/envelope.js';
import { createViewer } from '../shared/viewer.js';
import { createChrome } from '../shared/chrome.js';
import { Trace } from './trace.js';
import { TRACE_GLYPHS, sizeOf, edgeStyle, groupColour } from './glyphs.js';
import { createSourcePanel } from './source-panel.js';
import { createStepper } from './stepper.js';
import { createDetails } from './details.js';

const REPO_URL = 'https://github.com/almostrealism/common';

/** The page elements the app binds to, looked up once by id. */
function elements() {
  const by = (id) => document.getElementById(id);
  return {
    canvas: by('viewer-canvas'), labels: by('labels'), notice: by('notice'),
    picker: by('picker'), file: by('file'), source: by('source'),
    stepperNav: by('stepper'), steps: by('steps'), prev: by('prev'), next: by('next'),
    outline: by('outline'), details: by('details'),
    search: by('search'), results: by('results'), breadcrumb: by('breadcrumb'),
    back: by('back'), forward: by('forward'), legend: by('legend'), live: by('live'),
  };
}

/** The current app state: the live trace and the teardown of its shell. */
const state = { viewer: null, dispose: null };

/** Report a message in the status region without disturbing the loaded trace. */
function notice(parts, message) {
  parts.notice.textContent = message;
}

/**
 * Load the sample index and fill the picker. When it is missing, the picker is
 * left empty and the one-line generation command is shown.
 */
async function loadSampleList(parts) {
  try {
    const response = await fetch('../data/pdsl/index.json');
    if (!response.ok) throw new Error(String(response.status));
    const samples = await response.json();
    parts.picker.replaceChildren(new Option('Choose a sample…', ''),
      ...samples.map((sample) => new Option(sample.label ?? sample.name, sample.name)));
    return samples;
  } catch (error) {
    notice(parts, 'No samples yet. Generate them with: '
      + 'python3 scripts/generate-pdsl-samples.py');
    return [];
  }
}

/** Whether a `src` is a safe same-origin relative path (no scheme, no host). */
function isSameOrigin(src) {
  return !/^[a-z]+:/i.test(src) && !src.startsWith('//');
}

/** Build an Envelope and Trace from decoded JSON, or throw with the reason. */
function toTrace(data) {
  return new Trace(new Envelope(data));
}

/** Tear down the previous shell, if any, before loading another trace. */
function teardown() {
  if (state.dispose) state.dispose();
  state.dispose = null;
  state.viewer = null;
}

/**
 * Wire a loaded trace into the viewer, chrome, source panel, stepper and URL.
 *
 * Every selection goes through a local `select`, which hands envelope items to
 * the chrome and shows the processing error (id `error`, not an envelope node,
 * so the chrome cannot select it) directly. The listeners the chrome and
 * stepper add are removed when the trace is replaced.
 *
 * @param {object} parts the page elements
 * @param {import('./trace.js').Trace} trace the trace model
 * @param {object} deep the deep-link state `{stage, select}` to apply on load
 * @param {boolean} hasUrl whether this trace has a shareable URL (not a file)
 */
function show(parts, trace, deep, hasUrl) {
  teardown();
  const envelope = trace.envelope;
  const viewer = createViewer(parts.canvas,
    { labelLayer: parts.labels, glyphs: TRACE_GLYPHS, sizeOf, edgeStyle });
  state.viewer = viewer;
  if (!viewer.available) notice(parts, `${viewer.reason}; the 2-D panels still work.`);
  else notice(parts, '');
  viewer.setGroups(envelope.data.groups);
  viewer.setNodes(envelope.data.nodes);
  viewer.setEdges(envelope.data.edges);
  viewer.setRegions(stageRegions(envelope));
  const listeners = new AbortController();

  const details = createDetails(trace, { repoUrl: REPO_URL,
    onItemLink: (id) => select(id),
    onError: () => sourcePanel.focusError() });
  const chrome = createChrome({
    search: parts.search, results: parts.results, breadcrumb: parts.breadcrumb,
    back: parts.back, forward: parts.forward, details: parts.details,
    legend: parts.legend, live: parts.live,
  }, envelope, viewer, { repoUrl: REPO_URL, focusOf: (id) => trace.lineage(id), groupColour,
    signal: listeners.signal });

  const sourcePanel = createSourcePanel(parts.source, trace, (id) => select(id));
  const stepper = createStepper(
    { stepper: parts.stepperNav, steps: parts.steps, prev: parts.prev, next: parts.next,
      outline: parts.outline },
    trace, (id) => select(id), (stageId) => {
      viewer.flyTo(stageId);
      updateUrl(hasUrl, { stage: stageId });
    }, { signal: listeners.signal });

  chrome.onSelect((id) => {
    sourcePanel.highlight(trace.lineage(id), id);
    stepper.showItem(id);
    parts.details.replaceChildren(details.detailsFor(id) ?? parts.details.firstChild);
    updateUrl(hasUrl, { select: id });
  });

  function select(id) {
    if (id !== 'error') {
      chrome.select(id);
      return;
    }
    const error = trace.error();
    if (!error) return;
    viewer.clearFocus();
    stepper.showItem('error');
    parts.details.replaceChildren(details.detailsFor('error'));
    parts.live.textContent = `Processing error in the ${error.stage} stage: ${error.message}`;
    if (error.span) sourcePanel.focusError();
    updateUrl(hasUrl, { select: 'error' });
  }

  state.dispose = () => { listeners.abort(); viewer.dispose(); };
  applyDeepLink(parts, trace, select, stepper, deep);
}

/** The translucent stage planes drawn behind the glyphs (S4). */
function stageRegions(envelope) {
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

/** Apply the deep-link state: a selection wins over a stage; an unknown id is reported. */
function applyDeepLink(parts, trace, select, stepper, deep) {
  if (deep.select) {
    if (trace.item(deep.select) || deep.select === 'error') select(deep.select);
    else notice(parts, `No item "${deep.select}" in this trace.`);
  } else if (deep.stage) {
    if (trace.stageById.has(deep.stage) || deep.stage === 'error') stepper.showStage(deep.stage);
    else notice(parts, `No stage "${deep.stage}" in this trace.`);
  }
  if (trace.error() && !deep.select) select('error');
}

/** Update the shareable URL in place (never a browser history entry). */
function updateUrl(hasUrl, changes) {
  if (!hasUrl) return;
  const params = new URLSearchParams(location.search);
  for (const [key, value] of Object.entries(changes)) {
    if (value) params.set(key, value);
    else params.delete(key);
  }
  history.replaceState(null, '', `${location.pathname}?${params.toString()}`);
}

/** Load a trace by sample name, recording it in the URL. */
async function loadSample(parts, name) {
  try {
    const response = await fetch(`../data/pdsl/${name}.json`);
    if (!response.ok) throw new Error(`${response.status} ${response.statusText}`);
    const trace = toTrace(await response.json());
    const params = new URLSearchParams(location.search);
    params.set('trace', name);
    params.delete('src');
    history.replaceState(null, '', `${location.pathname}?${params.toString()}`);
    show(parts, trace, deepLinkFrom(params), true);
  } catch (error) {
    notice(parts, `Could not load sample "${name}" (${error.message}). The previous trace is kept.`);
  }
}

/** Load a trace from a same-origin `?src` path. */
async function loadSrc(parts, src, deep) {
  if (!isSameOrigin(src)) {
    notice(parts, `Refusing to load a cross-origin src: ${src}`);
    return;
  }
  try {
    const response = await fetch(src);
    if (!response.ok) throw new Error(`${response.status} ${response.statusText}`);
    show(parts, toTrace(await response.json()), deep, true);
  } catch (error) {
    notice(parts, `Could not load ${src} (${error.message}). The previous trace is kept.`);
  }
}

/** Load a trace from a file the user opened or dropped. */
function loadFile(parts, file) {
  const reader = new FileReader();
  reader.onload = () => {
    try {
      const trace = toTrace(JSON.parse(reader.result));
      notice(parts, `Opened ${file.name}. A deep link reopens the selection only after the same file is opened.`);
      show(parts, trace, {}, false);
    } catch (error) {
      notice(parts, `"${file.name}" is not a valid trace (${error.message}). The previous trace is kept.`);
    }
  };
  reader.readAsText(file);
}

/** The deep-link state carried by the URL. */
function deepLinkFrom(params) {
  return { stage: params.get('stage'), select: params.get('select') };
}

/** Bind the picker, file input and drop target, then load the URL's trace. */
async function start() {
  const parts = elements();
  await loadSampleList(parts);
  parts.picker.addEventListener('change', () => { if (parts.picker.value) loadSample(parts, parts.picker.value); });
  parts.file.addEventListener('change', () => { if (parts.file.files[0]) loadFile(parts, parts.file.files[0]); });
  document.body.addEventListener('dragover', (event) => event.preventDefault());
  document.body.addEventListener('drop', (event) => {
    event.preventDefault();
    if (event.dataTransfer?.files[0]) loadFile(parts, event.dataTransfer.files[0]);
  });

  const params = new URLSearchParams(location.search);
  const deep = deepLinkFrom(params);
  if (params.get('trace')) { parts.picker.value = params.get('trace'); await loadSample(parts, params.get('trace')); }
  else if (params.get('src')) await loadSrc(parts, params.get('src'), deep);
}

if (typeof document !== 'undefined') start();
