/**
 * The stage stepper and the per-stage outline: a complete 2-D way to reach
 * every item of a trace without the 3-D view.
 *
 * The stepper is a `<nav>` holding an `<ol>` of one button per stage present in
 * `payload.stages`, with Previous and Next buttons; the current stage carries
 * `aria-current="step"` and each step shows its item count. The outline beneath
 * it is a `role="tree"` of the current stage's items as nested `treeitem`s,
 * with arrow-key and Enter navigation and a "show N more" button once a level
 * passes 200 children. An error trace ends the stepper at the failing stage
 * with an Error step that selects the error.
 *
 * @module stepper
 */

const PAGE = 200;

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
 * The step ids for a trace: the stage ids as they are for a successful trace, or — for an error
 * trace — the stages through the one the failure was caught in, followed by a synthetic `error`
 * step. Truncating at the failing stage ends the stepper there rather than walking the user through
 * the empty later stages `payload.stages` still carries. A failing stage the stage list does not
 * contain falls back to every stage, so an unexpected stage name never drops a step.
 *
 * @param {string[]} stageIds the stage ids present, in processing order
 * @param {object|null} error the processing error, or null when the trace succeeded
 * @returns {string[]} the step ids to show
 */
export function stepsFor(stageIds, error) {
  if (!error) return stageIds;
  const at = stageIds.indexOf(error.stage);
  const reached = at >= 0 ? stageIds.slice(0, at + 1) : stageIds;
  return [...reached, 'error'];
}

/**
 * Wire the stepper and outline over a trace.
 *
 * @param {object} parts the elements: `stepper` (nav), `steps` (ol), `prev`/`next`
 *   (buttons) and `outline` (tree container)
 * @param {import('./trace.js').Trace} trace the trace model
 * @param {function(string): void} onSelect called with an outline item's id
 * @param {function(string): void} onStage called with the stage id when the step changes
 * @param {object} [options]
 * @param {AbortSignal} [options.signal] removes the listeners the stepper adds to `parts` and
 *   `window` when aborted, so a reloaded trace does not leave the old stepper wired
 * @returns {{showStage: function(string): void, showItem: function(string): void}}
 *   `showStage(id)` moves to a stage; `showItem(id)` moves to the selected
 *   item's stage and reveals it in the outline
 */
export function createStepper(parts, trace, onSelect, onStage, options = {}) {
  const listening = { signal: options.signal };
  const stageIds = trace.stageIds();
  const error = trace.error();
  const steps = stepsFor(stageIds, error);
  let index = 0;
  const outlineItems = new Map();

  function stageLabel(id) {
    if (id === 'error') return 'Error';
    return trace.stageById.get(id)?.label ?? id;
  }

  function stageCount(id) {
    if (id === 'error') return 1;
    return (trace.stageById.get(id)?.items ?? []).length;
  }

  function renderSteps() {
    parts.steps.replaceChildren(...steps.map((id, i) => el('li', {},
      el('button', { type: 'button', class: 'stepper-step',
        'aria-current': i === index ? 'step' : null, onclick: () => moveTo(i) },
      stageLabel(id), el('span', { class: 'stepper-count' }, ` (${stageCount(id)})`)))));
    parts.prev.disabled = index <= 0;
    parts.next.disabled = index >= steps.length - 1;
  }

  function moveTo(i) {
    index = Math.max(0, Math.min(steps.length - 1, i));
    renderSteps();
    renderOutline(steps[index]);
    onStage(steps[index]);
  }

  /** Render the current stage's items as a tree, or the error step's one item. */
  function renderOutline(stageId) {
    outlineItems.clear();
    parts.outline.replaceChildren();
    if (stageId === 'error') {
      parts.outline.append(el('p', { class: 'outline-error' },
        `${error.message} (${error.stage})`));
      return;
    }
    const tree = el('ul', { role: 'tree', 'aria-label': `${stageLabel(stageId)} items` });
    appendLevel(tree, trace.stageItems(stageId), 1);
    parts.outline.append(tree);
    const first = tree.querySelector('[role="treeitem"]');
    if (first) first.tabIndex = 0;
  }

  /** Append a level of outline items, paging beyond {@link PAGE} children. */
  function appendLevel(list, items, level, shown = PAGE) {
    const visible = items.slice(0, shown);
    for (const item of visible) list.append(outlineNode(item, level));
    if (items.length > shown) {
      const more = el('li', {}, el('button', { type: 'button', class: 'outline-more',
        onclick: () => {
          more.remove();
          appendLevel(list, items, level, shown + PAGE);
        } }, `show ${items.length - shown} more`));
      list.append(more);
    }
  }

  function outlineNode(item, level) {
    const children = item.children ?? [];
    const label = el('span', { class: 'outline-label' }, item.label ?? item.id);
    const button = el('div', { role: 'treeitem', tabindex: '-1', 'data-item': item.id,
      'aria-level': String(level), 'aria-expanded': children.length ? 'true' : null }, label);
    button.addEventListener('click', (event) => { event.stopPropagation(); onSelect(item.id); });
    outlineItems.set(item.id, button);
    const node = el('li', {}, button);
    if (children.length) {
      const sublist = el('ul', { role: 'group' });
      appendLevel(sublist, children, level + 1);
      node.append(sublist);
    }
    return node;
  }

  function focusTreeItem(element) {
    for (const [, item] of outlineItems) item.tabIndex = -1;
    element.tabIndex = 0;
    element.focus();
  }

  parts.outline.addEventListener('keydown', (event) => {
    const all = [...parts.outline.querySelectorAll('[role="treeitem"]')];
    const current = event.target.closest('[role="treeitem"]');
    if (!current) return;
    const at = all.indexOf(current);
    if (event.key === 'ArrowDown') { event.preventDefault(); if (all[at + 1]) focusTreeItem(all[at + 1]); }
    else if (event.key === 'ArrowUp') { event.preventDefault(); if (all[at - 1]) focusTreeItem(all[at - 1]); }
    else if (event.key === 'ArrowLeft' || event.key === 'ArrowRight') {
      event.preventDefault();
      const sibling = event.key === 'ArrowRight' ? all[at + 1] : all[at - 1];
      if (sibling) focusTreeItem(sibling);
    } else if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      onSelect(current.dataset.item);
    }
  }, listening);

  parts.prev.addEventListener('click', () => moveTo(index - 1), listening);
  parts.next.addEventListener('click', () => moveTo(index + 1), listening);
  parts.stepper.addEventListener('keydown', (event) => {
    if (event.target.closest('[role="tree"]')) return;
    if (event.key === 'ArrowLeft') { event.preventDefault(); moveTo(index - 1); }
    else if (event.key === 'ArrowRight') { event.preventDefault(); moveTo(index + 1); }
  }, listening);
  window.addEventListener('keydown', (event) => {
    const tag = event.target?.tagName;
    if (tag === 'INPUT' || tag === 'TEXTAREA' || event.target?.isContentEditable) return;
    if (event.key === '[') moveTo(index - 1);
    else if (event.key === ']') moveTo(index + 1);
  }, listening);

  moveTo(0);

  return {
    showStage(stageId) {
      const at = steps.indexOf(stageId);
      if (at >= 0) moveTo(at);
    },
    showItem(id) {
      const stageId = trace.stageOf(id) ?? (id === 'error' ? 'error' : null);
      if (stageId === null) return;
      const at = steps.indexOf(stageId);
      if (at >= 0 && at !== index) moveTo(at);
      const element = outlineItems.get(id);
      if (element) {
        focusTreeItem(element);
        element.scrollIntoView({ block: 'nearest' });
      }
    },
  };
}
