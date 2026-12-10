# Vendored three.js

This directory is the **only** record of which three.js release the visualisation shell uses. No
other file states the version; update this file whenever the vendored files change.

| | |
|---|---|
| Library | three.js (MIT licence, see `LICENSE`, copied verbatim from the package) |
| Release | r170 (npm package version `0.170.0`) |
| Used by | `../../viewer.js` only — the apps reach three.js through the shell, never directly |

## Files

| File | Source | SHA-256 of the committed file |
|---|---|---|
| `three.module.min.js` | `https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.module.min.js` (unmodified) | `08fd7545d13d2c7fb65ab691530a802dafefd638596501854f267d0fb13c39e7` |
| `OrbitControls.min.js` | `https://cdn.jsdelivr.net/npm/three@0.170.0/examples/jsm/controls/OrbitControls.min.js` (patched, see below) | `c0ed9dc31f8b8594488bb5553357ef713a2283b9f162e951dd1a18bd9e48a4ac` |
| `LICENSE` | `https://cdn.jsdelivr.net/npm/three@0.170.0/LICENSE` (unmodified) | `4c40a1ef62450b857c3b2aaf294936304cd552d965fbcd9d32d4c5bcf4ba4454` |

`OrbitControls.min.js` is the CDN's minified build of the addon (the downloaded file's SHA-256 is
`aea2562b5991c12ae1408179d50dbd87c94b1b67915d173be358e7aa6e2e8671`). The minified build is used,
like the core module, because the repository's comment-length check applies to every committed
`.js` file and the addon's unminified source carries long explanatory comments. The one patch is
its import specifier: `from"three"` becomes `from"./three.module.min.js"`, so the addon loads its
sibling module build without an import map or a bundler.

## Updating

1. Download the three files above with the new version in place of `0.170.0`.
2. In `OrbitControls.min.js`, replace the single `from"three"` with `from"./three.module.min.js"`.
3. Record the new release and the SHA-256 of each committed file (`shasum -a 256 <file>`) here.
4. Serve `docs/` and open `../demo.html`; check that the graph renders, orbit works and clicking
   a glyph fills the details panel. The shell uses only `InstancedMesh`, `ShaderMaterial`,
   `WebGLRenderTarget` picking and `OrbitControls`, which are stable across recent releases.

No npm, no `package.json`, no lockfile.
