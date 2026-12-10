/**
 * The details renderer for a trace selection: given an item id, it builds the
 * DOM subtree the details panel shows, by stage (the "details panel" table).
 *
 * The app renders this into the shell's details section after every selection,
 * so the panel shows a token's type and position, a parse node's kind, span and
 * definition, an interpreted binding's kind and shape, a built block's input and
 * output `TraversalPolicy`, weight shapes and source link, and a compiled
 * operation's name, whether it is attributed and its generated source. A source
 * link follows the shell's `repoLink`, pointing at the export's commit (or the
 * default branch when the commit is `unknown`), exactly as the shell does (D14).
 *
 * @module details
 */

import { repoLink } from '../shared/chrome.js';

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

/** A shape array rendered as a `TraversalPolicy`, e.g. `[1, 8]`. */
function shape(value) {
  return Array.isArray(value) ? `[${value.join(', ')}]` : String(value);
}

/** A span rendered as `line:column–line:column`. */
function spanText(span) {
  return Array.isArray(span) ? `${span[0]}:${span[1]}–${span[2]}:${span[3]}` : '';
}

/** The payload stage item for an id, searched through the `contains` tree. */
function payloadItem(trace, stageId, id) {
  const find = (item) => {
    if (item.id === id) return item;
    for (const child of item.children ?? []) {
      const found = find(child);
      if (found) return found;
    }
    return null;
  };
  for (const item of trace.stageItems(stageId)) {
    const found = find(item);
    if (found) return found;
  }
  return null;
}

/**
 * A details renderer bound to a trace and a repository base.
 *
 * @param {import('./trace.js').Trace} trace the trace model
 * @param {object} [options]
 * @param {string} [options.repoUrl] the hosted repository base for source links
 * @param {function(string): void} [options.onItemLink] called with an id a link
 *   inside the panel selects (a child, a definition, an attributed block)
 * @param {function(): void} [options.onError] called when the error button is pressed
 * @returns {{detailsFor: function(string): (Node|null)}} the renderer
 */
export function createDetails(trace, options = {}) {
  const commit = trace.envelope.generated?.commit;
  const select = options.onItemLink ?? (() => {});

  function facts(pairs) {
    const list = el('dl', {});
    for (const [term, value] of pairs) {
      if (value === null || value === undefined || value === '') continue;
      list.append(el('dt', {}, term), el('dd', {}, value));
    }
    return list;
  }

  function idLink(id, label) {
    return el('button', { type: 'button', class: 'chrome-link',
      onclick: () => select(id) }, label ?? trace.item(id)?.label ?? id);
  }

  function childrenList(item) {
    const children = item.children ?? [];
    if (!children.length) return null;
    return el('div', {}, el('h3', {}, `Children (${children.length})`),
      el('ul', {}, ...children.slice(0, 200).map((child) => el('li', {}, idLink(child.id)))));
  }

  function sourceLink(node) {
    if (!node?.source || !options.repoUrl) return null;
    const href = repoLink(options.repoUrl, commit, node.source.path, node.source.line);
    if (!href) return null;
    return el('p', {}, el('a', { href, target: '_blank', rel: 'noopener' },
      `Source: ${node.source.path.split('/').pop()}:${node.source.line}`));
  }

  function tokenDetails(item) {
    return facts([['Type', item.type], ['Value', item.value], ['Position', spanText(item.span)]]);
  }

  function parseDetails(item) {
    const definition = trace.enclosingDefinition(item.id);
    const body = el('div', {}, facts([['Kind', item.kind], ['Span', spanText(item.span)]]));
    if (definition !== item.id) {
      body.append(el('p', {}, 'In definition: ', idLink(definition)));
    }
    const children = childrenList(item);
    if (children) body.append(children);
    const becomes = trace.envelope.edgesOf(item.id, ['becomes']).out
      .filter((edge) => trace.stageOf(edge.to) !== 'tokens');
    if (becomes.length) {
      body.append(el('div', {}, el('h3', {}, 'Becomes'),
        el('ul', {}, ...becomes.map((edge) => el('li', {}, idLink(edge.to))))));
    }
    return body;
  }

  function interpretedDetails(item) {
    return facts([['Kind', item.kind], ['Shape', item.shape ? shape(item.shape) : null],
      ['Parameter', item.param ? spanText(item.param) : null]]);
  }

  function builtDetails(item, node) {
    const body = el('div', {}, facts([
      ['Input', shape(item.inputShape)],
      ['Output', shape(item.outputShape)],
      ['Statement', node?.attrs?.statementKind ?? item.label],
      ['Iteration', node?.attrs?.iteration ?? null],
      ['Weights', (item.weights ?? []).map(shape).join(', ') || null],
    ]));
    const link = sourceLink(node);
    if (link) body.append(link);
    const children = childrenList(item);
    if (children) body.append(children);
    return body;
  }

  function compiledDetails(item) {
    const node = trace.envelope.get(item.id);
    const attributedTo = trace.envelope.edgesOf(item.id, ['becomes']).in
      .filter((edge) => trace.stageOf(edge.from) === 'built');
    const attributed = node?.attrs?.attributed;
    const body = el('div', {}, facts([
      ['Operation', item.label],
      ['Attributed', attributed === false ? 'no (unattributed)' : attributed ? 'yes' : null],
    ]));
    if (attributedTo.length) {
      body.append(el('p', {}, 'Attributed to: ', idLink(attributedTo[0].from)));
    }
    if (!(item.source ?? []).length) {
      body.append(el('p', { class: 'details-note' }, 'No generated source was recorded.'));
    }
    for (const source of item.source ?? []) body.append(sourceBlock(source));
    return body;
  }

  function sourceBlock(source) {
    const code = source.code ?? '';
    const long = code.split('\n').length > 60;
    const pre = el('pre', { class: 'generated-source' + (long ? ' generated-source--collapsed' : '') }, code);
    const wrapper = el('div', {});
    if (long) {
      const toggle = el('button', { type: 'button', class: 'chrome-link',
        onclick: () => pre.classList.toggle('generated-source--collapsed') }, 'Expand / collapse source');
      wrapper.append(toggle);
    }
    wrapper.append(pre);
    const names = source.argumentNames ?? source.argumentKeys;
    if (names?.length) wrapper.append(el('p', { class: 'details-note' }, `Arguments: ${names.join(', ')}`));
    return wrapper;
  }

  function errorDetails() {
    const error = trace.error();
    const body = el('div', {}, facts([['Message', error.message], ['Stage', error.stage],
      ['Position', error.span ? spanText(error.span) : null]]));
    if (error.span && options.onError) {
      body.append(el('button', { type: 'button', class: 'chrome-link', onclick: options.onError },
        'Move caret to the error'));
    }
    return body;
  }

  return {
    detailsFor(id) {
      if (id === 'error') {
        const error = trace.error();
        if (!error) return null;
        return el('div', {}, el('h2', {}, 'Processing error'), errorDetails());
      }
      const stageId = trace.stageOf(id);
      const item = trace.item(id);
      if (!stageId || !item) return null;
      const node = trace.envelope.get(id);
      const header = el('h2', {}, item.label ?? id);
      let body;
      if (stageId === 'tokens') body = tokenDetails(item);
      else if (stageId === 'parse') body = parseDetails(item);
      else if (stageId === 'interpreted') body = interpretedDetails(item);
      else if (stageId === 'built') body = builtDetails(item, node);
      else if (stageId === 'compiled') body = compiledDetails(item);
      else body = facts([['Kind', node?.kind]]);
      return el('div', {}, header,
        el('p', { class: 'details-stage' }, trace.stageById.get(stageId)?.label ?? stageId), body);
    },
  };
}
