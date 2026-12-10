/**
 * The 3-D viewer shell shared by the visualisation apps.
 *
 * It keeps three.js behind a small API so an app never reaches past it:
 * the WebGL library can be replaced without changing the apps. Nodes are drawn
 * instanced, one InstancedMesh per glyph kind, with the glyph shape (not only
 * its colour) encoding the kind. Picking renders a one-pixel id-colour pass
 * off-screen instead of raycasting on every pointer move. Positions arrive
 * precomputed in the envelope; the viewer does no layout.
 *
 * When WebGL2 is unavailable, createViewer returns an inert viewer whose
 * `available` is false and whose `reason` says why, so the 2-D chrome keeps
 * working without it.
 *
 * @module viewer
 */

import * as THREE from './vendor/three/three.module.min.js';
import { OrbitControls } from './vendor/three/OrbitControls.min.js';

/** Glyph geometry per node kind; unknown kinds use the class glyph. */
export const GLYPHS = {
  interface: { shape: 'sphere', make: () => new THREE.IcosahedronGeometry(0.42, 1) },
  abstract: { shape: 'octahedron', make: () => new THREE.OctahedronGeometry(0.48) },
  class: { shape: 'cube', make: () => new THREE.BoxGeometry(0.6, 0.6, 0.6) },
  enum: { shape: 'tetrahedron', make: () => new THREE.TetrahedronGeometry(0.55) },
  record: { shape: 'cylinder', make: () => new THREE.CylinderGeometry(0.3, 0.3, 0.7, 10) },
  annotation: { shape: 'ring', make: () => new THREE.TorusGeometry(0.32, 0.12, 6, 12) },
  aggregate: { shape: 'dodecahedron', make: () => new THREE.DodecahedronGeometry(2.4) },
};

/** Layer colours, readable on both the light and the dark background. */
export const LAYER_COLOURS = {
  base: '#2f7fc1', compute: '#3a9a4b', domain: '#c0662b',
  engine: '#b8951a', extern: '#5a6fd6', studio: '#9a4fb0',
};

/**
 * How an edge of a given kind is drawn: its colour and whether it is dashed.
 * The default keeps every edge solid grey except `gap` edges, which are
 * dashed so a "missing link" reads without relying on colour. An app passes
 * its own `options.edgeStyle` to style other kinds (the PDSL visualiser's
 * `becomes`/`flows`); the shell itself stays kind-agnostic.
 *
 * @param {string} kind the edge kind
 * @returns {{color: number, dashed: boolean}} the style for that kind
 */
export function defaultEdgeStyle(kind) {
  return kind === 'gap'
    ? { color: 0xcc8844, dashed: true }
    : { color: 0x8899aa, dashed: false };
}

const DIM = 0.18;
const FLY_MS = 650;
const LABEL_CAP = 40;

const PICK_VERTEX = `
attribute float pickId;
varying float vPickId;
void main() {
  vPickId = pickId;
  gl_Position = projectionMatrix * modelViewMatrix * instanceMatrix * vec4(position, 1.0);
}`;

const PICK_FRAGMENT = `
varying float vPickId;
void main() {
  float id = floor(vPickId + 0.5);
  float r = mod(id, 256.0);
  float g = mod(floor(id / 256.0), 256.0);
  float b = floor(id / 65536.0);
  gl_FragColor = vec4(r / 255.0, g / 255.0, b / 255.0, 1.0);
}`;

/** A viewer that draws nothing, returned when WebGL2 is unavailable. */
function inertViewer(reason) {
  const noop = () => {};
  return {
    available: false, reason,
    setGroups: noop, setNodes: noop, setEdges: noop, onPick: noop,
    flyTo: noop, frame: noop, setFocus: noop, clearFocus: noop, dispose: noop,
  };
}

/** Whether the user asked the system for reduced motion. */
function prefersReducedMotion() {
  return typeof matchMedia === 'function' && matchMedia('(prefers-reduced-motion: reduce)').matches;
}

/**
 * Create a viewer drawing into a canvas.
 *
 * The returned object has:
 * - `available` / `reason` — false and an explanation when WebGL2 is missing;
 * - `setGroups(groups)` — the group tree, used to colour by layer and to fly to a group;
 * - `setNodes(nodes)` — the nodes to draw, at their precomputed positions;
 * - `setEdges(edges)` — the edges; only those inside the focused neighbourhood are drawn;
 * - `onPick(handler)` — called with the clicked node id, or null for empty space;
 * - `flyTo(id)` — move to a node or a group's centre (a cut under reduced motion);
 * - `setFocus(id, ids)` — enlarge `id`, keep the `ids` neighbourhood bright, dim the rest,
 *   draw the neighbourhood's edges and label it (labels capped per frame);
 * - `clearFocus()` — undo the focus; `dispose()` — release GPU resources.
 *
 * @param {HTMLCanvasElement} canvas the canvas to draw into
 * @param {object} [options]
 * @param {HTMLElement} [options.labelLayer] an element over the canvas to hold labels
 * @param {function(string): string} [options.colourOf] colour for a node (by id); by layer when omitted
 * @param {function(string): {color: number, dashed: boolean}} [options.edgeStyle] style per edge kind; {@link defaultEdgeStyle} when omitted
 * @returns {object} the viewer API
 */
export function createViewer(canvas, options = {}) {
  const edgeStyle = options.edgeStyle ?? defaultEdgeStyle;
  const gl = canvas.getContext('webgl2', { antialias: true });
  if (!gl) return inertViewer('WebGL2 is not available in this browser');

  const renderer = new THREE.WebGLRenderer({ canvas, context: gl, antialias: true });
  renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2));
  const scene = new THREE.Scene();
  const pickScene = new THREE.Scene();
  const camera = new THREE.PerspectiveCamera(50, 1, 0.5, 20000);
  camera.position.set(0, 400, 900);
  const controls = new OrbitControls(camera, canvas);
  controls.enableDamping = !prefersReducedMotion();
  scene.add(new THREE.HemisphereLight(0xffffff, 0x444455, 2.2));
  const sun = new THREE.DirectionalLight(0xffffff, 1.2);
  sun.position.set(300, 800, 400);
  scene.add(sun);
  const pickTarget = new THREE.WebGLRenderTarget(1, 1);
  const pickMaterial = new THREE.ShaderMaterial({ vertexShader: PICK_VERTEX, fragmentShader: PICK_FRAGMENT });

  const state = {
    groups: new Map(), nodes: [], index: new Map(), meshes: [], pickList: [],
    edges: [], edgeLines: [], focus: null,
    pickHandlers: [], labels: new Map(), animation: null, disposed: false,
  };

  const layerOf = (node) => {
    let current = state.groups.get(node.group);
    const seen = new Set();
    while (current && current.parent && !seen.has(current.id)) {
      seen.add(current.id);
      current = state.groups.get(current.parent);
    }
    return current ? current.label : '';
  };
  const baseColour = (node) => new THREE.Color(
    options.colourOf ? options.colourOf(node.id) : (LAYER_COLOURS[layerOf(node)] ?? '#888888'));

  function clearMeshes() {
    for (const { mesh, pick } of state.meshes) {
      scene.remove(mesh); pickScene.remove(pick);
      mesh.geometry.dispose(); mesh.material.dispose();
    }
    state.meshes = []; state.pickList = []; state.index.clear();
  }

  function buildMeshes() {
    clearMeshes();
    const byKind = new Map();
    for (const node of state.nodes) {
      const kind = GLYPHS[node.kind] ? node.kind : 'class';
      if (!byKind.has(kind)) byKind.set(kind, []);
      byKind.get(kind).push(node);
    }
    const matrix = new THREE.Matrix4();
    for (const [kind, nodes] of byKind) {
      const geometry = GLYPHS[kind].make();
      // Per-instance colour comes from setColorAt (instanceColor); leave vertexColors
      // off, as the glyphs have no per-vertex color attribute and enabling it would
      // multiply the surface by an absent attribute (0,0,0) and render them black.
      const material = new THREE.MeshStandardMaterial({ roughness: 0.55, metalness: 0.05 });
      const mesh = new THREE.InstancedMesh(geometry, material, nodes.length);
      const pick = new THREE.InstancedMesh(geometry, pickMaterial, nodes.length);
      const ids = new Float32Array(nodes.length);
      nodes.forEach((node, i) => {
        matrix.makeTranslation(node.position[0], node.position[1], node.position[2]);
        mesh.setMatrixAt(i, matrix);
        mesh.setColorAt(i, baseColour(node));
        state.pickList.push(node.id);
        ids[i] = state.pickList.length;
        state.index.set(node.id, { kind, i, mesh, node });
      });
      geometry.setAttribute('pickId', new THREE.InstancedBufferAttribute(ids, 1));
      pick.instanceMatrix = mesh.instanceMatrix;
      mesh.frustumCulled = false;
      pick.frustumCulled = false;
      mesh.instanceColor.needsUpdate = true;
      scene.add(mesh); pickScene.add(pick);
      state.meshes.push({ kind, mesh, pick });
    }
  }

  function setScale(entry, scale) {
    const matrix = new THREE.Matrix4();
    const p = entry.node.position;
    matrix.makeScale(scale, scale, scale).setPosition(p[0], p[1], p[2]);
    entry.mesh.setMatrixAt(entry.i, matrix);
  }

  function applyFocus() {
    const focus = state.focus;
    for (const entry of state.index.values()) {
      const colour = baseColour(entry.node);
      const inside = !focus || focus.ids.has(entry.node.id);
      if (!inside) colour.multiplyScalar(DIM);
      entry.mesh.setColorAt(entry.i, colour);
      setScale(entry, focus && entry.node.id === focus.id ? 1.8 : 1);
    }
    for (const { mesh } of state.meshes) {
      mesh.instanceColor.needsUpdate = true;
      mesh.instanceMatrix.needsUpdate = true;
    }
    for (const line of state.edgeLines) {
      scene.remove(line);
      line.geometry.dispose();
      line.material.dispose();
    }
    state.edgeLines = [];
    if (focus) {
      // Group the focused edges by their drawn style so each style is one
      // LineSegments; gap edges end up on a dashed line, the rest on a solid one.
      const byStyle = new Map();
      for (const edge of state.edges) {
        const a = state.index.get(edge.from);
        const b = state.index.get(edge.to);
        if (!a || !b || !focus.ids.has(edge.from) || !focus.ids.has(edge.to)) continue;
        const style = edgeStyle(edge.kind);
        const key = `${style.color}:${style.dashed}`;
        if (!byStyle.has(key)) byStyle.set(key, { style, points: [] });
        byStyle.get(key).points.push(...a.node.position, ...b.node.position);
      }
      for (const { style, points } of byStyle.values()) {
        const geometry = new THREE.BufferGeometry();
        geometry.setAttribute('position', new THREE.Float32BufferAttribute(points, 3));
        const material = style.dashed
          ? new THREE.LineDashedMaterial({ color: style.color, transparent: true, opacity: 0.9, dashSize: 6, gapSize: 4 })
          : new THREE.LineBasicMaterial({ color: style.color, transparent: true, opacity: 0.8 });
        const line = new THREE.LineSegments(geometry, material);
        if (style.dashed) line.computeLineDistances();
        scene.add(line);
        state.edgeLines.push(line);
      }
    }
    updateLabelSet();
  }

  function updateLabelSet() {
    const layer = options.labelLayer;
    if (!layer) return;
    const wanted = new Set();
    if (state.focus) {
      wanted.add(state.focus.id);
      for (const id of state.focus.ids) {
        if (wanted.size >= LABEL_CAP) break;
        wanted.add(id);
      }
    }
    for (const [id, element] of state.labels) {
      if (!wanted.has(id)) { element.remove(); state.labels.delete(id); }
    }
    for (const id of wanted) {
      const entry = state.index.get(id);
      if (!entry || state.labels.has(id)) continue;
      const element = document.createElement('span');
      element.className = 'viewer-label' + (state.focus && id === state.focus.id ? ' viewer-label--focus' : '');
      element.textContent = entry.node.label;
      element.setAttribute('aria-hidden', 'true');
      layer.appendChild(element);
      state.labels.set(id, element);
    }
  }

  const projected = new THREE.Vector3();
  function placeLabels() {
    const width = canvas.clientWidth;
    const height = canvas.clientHeight;
    for (const [id, element] of state.labels) {
      const p = state.index.get(id).node.position;
      projected.set(p[0], p[1], p[2]).project(camera);
      const visible = projected.z < 1 && Math.abs(projected.x) <= 1 && Math.abs(projected.y) <= 1;
      element.style.display = visible ? '' : 'none';
      if (visible) {
        element.style.transform =
          `translate(${(projected.x + 1) / 2 * width}px, ${(1 - projected.y) / 2 * height}px)`;
      }
    }
  }

  function resize() {
    const width = canvas.clientWidth || 1;
    const height = canvas.clientHeight || 1;
    if (canvas.width !== Math.floor(width * renderer.getPixelRatio())
        || canvas.height !== Math.floor(height * renderer.getPixelRatio())) {
      renderer.setSize(width, height, false);
      camera.aspect = width / height;
      camera.updateProjectionMatrix();
    }
  }

  function pickAt(clientX, clientY) {
    const rect = canvas.getBoundingClientRect();
    const x = Math.floor((clientX - rect.left) * renderer.getPixelRatio());
    const y = Math.floor((clientY - rect.top) * renderer.getPixelRatio());
    const width = renderer.domElement.width;
    const height = renderer.domElement.height;
    camera.setViewOffset(width, height, x, y, 1, 1);
    renderer.setRenderTarget(pickTarget);
    renderer.setClearColor(0x000000, 1);
    renderer.clear();
    renderer.render(pickScene, camera);
    renderer.setRenderTarget(null);
    camera.clearViewOffset();
    renderer.setClearColor(0x000000, 0);
    const pixel = new Uint8Array(4);
    renderer.readRenderTargetPixels(pickTarget, 0, 0, 1, 1, pixel);
    const id = pixel[0] + pixel[1] * 256 + pixel[2] * 65536;
    return id > 0 ? state.pickList[id - 1] ?? null : null;
  }

  let downAt = null;
  canvas.addEventListener('pointerdown', (event) => { downAt = [event.clientX, event.clientY]; });
  canvas.addEventListener('pointerup', (event) => {
    if (!downAt || Math.hypot(event.clientX - downAt[0], event.clientY - downAt[1]) > 4) return;
    downAt = null;
    const id = pickAt(event.clientX, event.clientY);
    for (const handler of state.pickHandlers) handler(id);
  });

  function centreOf(id) {
    const entry = state.index.get(id);
    if (entry) return new THREE.Vector3(...entry.node.position);
    const inside = state.nodes.filter((node) => {
      let current = node.group;
      const seen = new Set();
      while (current && !seen.has(current)) {
        if (current === id) return true;
        seen.add(current);
        current = state.groups.get(current)?.parent;
      }
      return false;
    });
    if (!inside.length) return null;
    const box = new THREE.Box3();
    for (const node of inside) box.expandByPoint(new THREE.Vector3(...node.position));
    return box.getCenter(new THREE.Vector3());
  }

  function tick(now) {
    if (state.disposed) return;
    resize();
    if (state.animation) {
      const { from, to, fromTarget, toTarget, start } = state.animation;
      const t = Math.min(1, (now - start) / FLY_MS);
      const ease = t * t * (3 - 2 * t);
      camera.position.lerpVectors(from, to, ease);
      controls.target.lerpVectors(fromTarget, toTarget, ease);
      if (t >= 1) state.animation = null;
    }
    controls.update();
    renderer.render(scene, camera);
    placeLabels();
    requestAnimationFrame(tick);
  }
  requestAnimationFrame(tick);

  return {
    available: true,
    reason: '',
    setGroups(groups) {
      state.groups = new Map(groups.map((g) => [g.id, g]));
    },
    setNodes(nodes) {
      state.nodes = nodes;
      buildMeshes();
      const box = new THREE.Box3();
      for (const node of nodes) box.expandByPoint(new THREE.Vector3(...node.position));
      if (!box.isEmpty()) {
        const centre = box.getCenter(new THREE.Vector3());
        const size = box.getSize(new THREE.Vector3()).length();
        controls.target.copy(centre);
        camera.position.copy(centre).add(new THREE.Vector3(0, size * 0.35, size * 0.9));
      }
      applyFocus();
    },
    setEdges(edges) {
      state.edges = edges;
      applyFocus();
    },
    onPick(handler) {
      state.pickHandlers.push(handler);
    },
    flyTo(id) {
      const centre = centreOf(id);
      if (!centre) return;
      const offset = camera.position.clone().sub(controls.target);
      const distance = state.index.has(id) ? 40 : Math.max(120, offset.length() * 0.6);
      offset.setLength(distance);
      const to = centre.clone().add(offset);
      if (prefersReducedMotion()) {
        controls.target.copy(centre);
        camera.position.copy(to);
        return;
      }
      state.animation = {
        from: camera.position.clone(), to,
        fromTarget: controls.target.clone(), toTarget: centre, start: performance.now(),
      };
    },
    frame(ids) {
      const box = new THREE.Box3();
      let any = false;
      for (const id of ids ?? []) {
        const entry = state.index.get(id);
        if (entry) { box.expandByPoint(new THREE.Vector3(...entry.node.position)); any = true; }
      }
      if (!any) return;
      const centre = box.getCenter(new THREE.Vector3());
      const size = Math.max(box.getSize(new THREE.Vector3()).length(), 1);
      const to = centre.clone().add(new THREE.Vector3(0, size * 0.35, size * 0.9));
      if (prefersReducedMotion()) {
        controls.target.copy(centre);
        camera.position.copy(to);
        return;
      }
      state.animation = {
        from: camera.position.clone(), to,
        fromTarget: controls.target.clone(), toTarget: centre, start: performance.now(),
      };
    },
    setFocus(id, ids) {
      state.focus = { id, ids: new Set(ids ?? [id]) };
      applyFocus();
    },
    clearFocus() {
      state.focus = null;
      applyFocus();
    },
    dispose() {
      state.disposed = true;
      clearMeshes();
      for (const line of state.edgeLines) {
        scene.remove(line);
        line.geometry.dispose();
        line.material.dispose();
      }
      state.edgeLines = [];
      pickTarget.dispose();
      controls.dispose();
      renderer.dispose();
    },
  };
}
