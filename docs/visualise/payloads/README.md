# Payload kinds

Every file a visualisation view loads is one envelope (`../schema/envelope.schema.json`). The
envelope's `kind` selects the shape of its `payload`, defined by one schema per kind that
references the envelope through `allOf`:

| Kind | Schema | Produced by |
|---|---|---|
| `concept-graph` | `../schema/concept-graph.schema.json` | `scripts/export-concept-graph.py` |
| `pdsl-trace` | `../schema/pdsl-trace.schema.json` (added by the PDSL trace work) | the PDSL trace hook |

A new kind adds its own `<kind>.schema.json` and reuses the envelope unchanged; the shared part of
the envelope (everything except `payload`) does not change for it. The `groups[].kind` and
`edges[].kind` sets are open, so a new kind can introduce its own (`stage`, `becomes`, `flows`)
without a schema change to the envelope.
