/**
 * The source panel: the document text laid out so a click selects the parse
 * item around the caret, a keyboard token cursor walks the tokens, and a
 * selection's lineage is highlighted in the text.
 *
 * It renders `payload.document.text` into a `<pre>`, wraps each token in a
 * `<span data-item="tok/i">` built from the token spans, and keeps the comments
 * and whitespace between tokens as plain text. A click (or the end of a text
 * selection) is converted to a one-based `(line, column)` and handed to the
 * trace's `smallestCovering`; the chosen parse item is passed to `select`. The
 * panel is a single tab stop whose arrow keys move a token cursor marked with
 * `aria-activedescendant`, and Enter selects as a click would.
 *
 * The returned `highlight(lineage, mainId)` marks the lineage's tokens, the main
 * item's own strongest, and scrolls them into view; `focusError()` marks the
 * trace's error position with a wavy underline and a ⚠ sign, shows the message
 * under the source, and scrolls it into view.
 *
 * @module source-panel
 */

/** Create an element with attributes and children. */
function el(tag, attrs = {}, ...children) {
  const element = document.createElement(tag);
  for (const [key, value] of Object.entries(attrs)) {
    if (value !== undefined && value !== null) element.setAttribute(key, value);
  }
  for (const child of children) {
    if (child !== null && child !== undefined) {
      element.append(child instanceof Node ? child : String(child));
    }
  }
  return element;
}

/**
 * Wire a source panel over a trace.
 *
 * @param {HTMLElement} root the panel element
 * @param {import('./trace.js').Trace} trace the trace model
 * @param {function(string): void} onSelect called with the parse item id a caret picks
 * @returns {{highlight: function(Set<string>, string): void, focusError: function(): void}}
 *   the panel's highlighting and error controls
 */
export function createSourcePanel(root, trace, onSelect) {
  const text = trace.document.text ?? '';
  const lines = text.split('\n');
  const tokens = trace.stageItems('tokens');
  const byLine = new Map();
  for (const token of tokens) {
    const line = token.span[0];
    if (!byLine.has(line)) byLine.set(line, []);
    byLine.get(line).push(token);
  }
  const tokenSpans = new Map();
  let cursor = tokens.length ? 0 : -1;

  const pre = el('pre', { class: 'source-text', tabindex: '0', role: 'group',
    'aria-label': 'Source; arrow keys move the token cursor, Enter selects' });
  const gutter = el('div', { class: 'source-gutter', 'aria-hidden': 'true' });
  lines.forEach((content, index) => {
    gutter.append(el('span', {}, String(index + 1)));
    renderLine(index + 1, content);
    pre.append('\n');
  });
  root.replaceChildren(gutter, pre);

  /** Render one source line, wrapping its tokens in addressable spans. */
  function renderLine(lineNumber, content) {
    const spans = (byLine.get(lineNumber) ?? []).slice().sort((a, b) => a.span[1] - b.span[1]);
    let column = 1;
    for (const token of spans) {
      const [, sc, , ec] = token.span;
      if (sc > column) pre.append(content.slice(column - 1, sc - 1));
      const element = el('span', { class: 'source-token', id: `src-${token.id}`,
        'data-item': token.id, role: 'option' }, content.slice(sc - 1, ec - 1));
      element.addEventListener('click', () => selectAt(lineNumber, sc));
      pre.append(element);
      tokenSpans.set(token.id, element);
      column = ec;
    }
    if (column - 1 < content.length) pre.append(content.slice(column - 1));
  }

  /** Select the smallest parse item covering a caret. */
  function selectAt(line, column) {
    const item = trace.smallestCovering('parse', line, column);
    if (item) onSelect(item.id);
  }

  /** Select the smallest parse item covering a text selection; whether one was found. */
  function selectRange() {
    const selection = typeof getSelection === 'function' ? getSelection() : null;
    if (!selection || selection.isCollapsed || !selection.rangeCount) return false;
    const start = caretOf(selection.anchorNode, selection.anchorOffset);
    const end = caretOf(selection.focusNode, selection.focusOffset);
    if (!start || !end) return false;
    const [a, b] = start[0] < end[0] || (start[0] === end[0] && start[1] <= end[1])
      ? [start, end] : [end, start];
    const item = trace.smallestCoveringRange(a[0], a[1], b[0], b[1]);
    if (item) { onSelect(item.id); return true; }
    return false;
  }

  /** The one-based `(line, column)` of a DOM caret inside a token, if any. */
  function caretOf(node, offset) {
    const element = node?.nodeType === Node.TEXT_NODE ? node.parentElement : node;
    const tokenElement = element?.closest?.('.source-token');
    if (!tokenElement) return null;
    const token = trace.item(tokenElement.dataset.item);
    return token ? [token.span[0], token.span[1] + offset] : null;
  }

  pre.addEventListener('mouseup', () => { selectRange(); });

  /** Move the token cursor and announce it through `aria-activedescendant`. */
  function moveCursor(delta) {
    if (!tokens.length) return;
    cursor = Math.max(0, Math.min(tokens.length - 1, cursor + delta));
    const token = tokens[cursor];
    pre.setAttribute('aria-activedescendant', `src-${token.id}`);
    for (const [, element] of tokenSpans) element.classList.remove('source-token--cursor');
    tokenSpans.get(token.id)?.classList.add('source-token--cursor');
    tokenSpans.get(token.id)?.scrollIntoView({ block: 'nearest' });
  }

  pre.addEventListener('keydown', (event) => {
    if (event.key === 'ArrowRight' || event.key === 'ArrowDown') { event.preventDefault(); moveCursor(1); }
    else if (event.key === 'ArrowLeft' || event.key === 'ArrowUp') { event.preventDefault(); moveCursor(-1); }
    else if (event.key === 'Enter' && cursor >= 0) {
      event.preventDefault();
      const token = tokens[cursor];
      selectAt(token.span[0], token.span[1]);
    }
  });

  /** The token ids that `become` a parse item (or the item itself), for the strong mark. */
  function reachableTokens(id) {
    const found = new Set();
    for (const member of trace.containsClosure(id)) {
      for (const edge of trace.envelope.edgesOf(member, ['becomes']).in) {
        if (trace.stageOf(edge.from) === 'tokens') found.add(edge.from);
      }
    }
    return found;
  }

  function clearMarks() {
    for (const [, element] of tokenSpans) {
      element.classList.remove('source-token--lineage', 'source-token--main');
    }
  }

  let errorToken = null;
  let errorSign = null;
  let errorMessage = null;

  /** Remove any error marker a previous `focusError()` left behind. */
  function clearErrorMark() {
    errorToken?.classList.remove('source-token--error');
    errorSign?.remove();
    errorMessage?.remove();
    errorToken = errorSign = errorMessage = null;
  }

  /** The token element at `(line, column)`: the covering token, else the nearest on the line. */
  function errorTokenElement(line, column) {
    const covering = trace.smallestCovering('tokens', line, column);
    if (covering) return tokenSpans.get(covering.id) ?? null;
    const spans = (byLine.get(line) ?? []).slice().sort((a, b) => a.span[1] - b.span[1]);
    const token = spans.find((candidate) => candidate.span[1] >= column) ?? spans[spans.length - 1];
    return token ? tokenSpans.get(token.id) ?? null : null;
  }

  /** Mark the error at `(line, column)`: a wavy underline, a ⚠ sign, and the message below. */
  function markError(line, column, message) {
    clearErrorMark();
    errorSign = el('span', { class: 'source-error-sign', title: message,
      'aria-label': `Error: ${message}` }, '⚠');
    const element = errorTokenElement(line, column);
    if (element) {
      element.classList.add('source-token--error');
      element.setAttribute('title', message);
      element.before(errorSign);
      errorToken = element;
    } else {
      pre.prepend(errorSign);
    }
    errorMessage = el('p', { class: 'source-error', role: 'note' },
      el('span', { class: 'source-error-sign', 'aria-hidden': 'true' }, '⚠'), message);
    root.append(errorMessage);
    (errorToken ?? errorSign).scrollIntoView({ block: 'center' });
  }

  return {
    highlight(lineage, mainId) {
      clearMarks();
      const mainTokens = reachableTokens(mainId);
      let first = null;
      for (const token of tokens) {
        if (!lineage.has(token.id)) continue;
        const element = tokenSpans.get(token.id);
        element.classList.add('source-token--lineage');
        if (mainTokens.has(token.id)) {
          element.classList.add('source-token--main');
          first = first ?? element;
        }
      }
      first?.scrollIntoView({ block: 'center' });
    },
    focusError() {
      const error = trace.error();
      if (!error?.span) return;
      markError(error.span[0], error.span[1], error.message ?? 'Processing error');
      pre.focus();
    },
  };
}
