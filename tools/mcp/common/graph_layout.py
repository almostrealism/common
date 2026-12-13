"""
Deterministic 3-D layout for the visualisation exports.

The browser apps under ``docs/visualise/`` do no layout of their own: every
node arrives with a precomputed ``position``. This module computes those
positions as a pure function of stable ids and the group tree, so a type stays
where a developer last saw it from one export to the next. There is no random
number generator, no force simulation and no clock; the same input always
yields the same output, and a node's position never depends on how many nodes
share its package.

The placement is stratified:

- **Layers** stack along Y in the order their groups are given, each in its own
  band of :data:`LAYER_HEIGHT`.
- **Modules** of a layer sit on a ring ordered by module id. A module that
  depends on other modules is offset by a fixed distance toward the mean
  direction of those modules' ring slots — computed once, in closed form, never
  by relaxation.
- **Packages** of a module sit on a golden-angle spiral indexed by their sorted
  position within the module.
- **Types** of a package sit on a golden-angle spiral in 3-D indexed by their
  sorted position: index ``i`` maps to a radius growing with ``cbrt(i)`` and a
  direction from two count-free low-discrepancy sequences. Adding a type moves
  only the types that sort after it.

Groups of any kind other than ``layer`` and ``module`` are treated as packages
(the generated-class aggregate group, for example). A node whose group chain
lacks a module or a layer is placed as if it had a single anonymous one.

The module depends on nothing of the project's.
"""

import math
from typing import Optional

LAYER_HEIGHT = 120.0
MODULE_SPACING = 180.0
MODULE_RING_MIN = 60.0
DEPENDENCY_NUDGE = 25.0
PACKAGE_SPACING = 14.0
NODE_SPACING = 1.0

_GOLDEN_ANGLE = math.pi * (3.0 - math.sqrt(5.0))
_GOLDEN_RATIO_FRACTION = (math.sqrt(5.0) - 1.0) / 2.0
_DIGITS = 4


def _spiral_2d(index: int, spacing: float) -> tuple:
    """The ``(x, z)`` offset of the ``index``-th point of a planar golden-angle
    spiral whose points sit ``spacing`` apart on average."""
    radius = spacing * math.sqrt(index + 0.5) if index else 0.0
    angle = index * _GOLDEN_ANGLE
    return radius * math.cos(angle), radius * math.sin(angle)


def _spiral_3d(index: int, spacing: float) -> tuple:
    """The ``(x, y, z)`` offset of the ``index``-th point of a 3-D golden
    spiral: radius ``spacing * cbrt(index)``, azimuth by the golden angle and
    polar cosine by the golden-ratio sequence, neither depending on a count."""
    if index == 0:
        return 0.0, 0.0, 0.0
    radius = spacing * index ** (1.0 / 3.0)
    azimuth = index * _GOLDEN_ANGLE
    cos_polar = ((index * _GOLDEN_RATIO_FRACTION) % 1.0) * 2.0 - 1.0
    sin_polar = math.sqrt(max(0.0, 1.0 - cos_polar * cos_polar))
    return (radius * sin_polar * math.cos(azimuth),
            radius * cos_polar,
            radius * sin_polar * math.sin(azimuth))


def _ancestor(group_id: Optional[str], kind: str, groups: dict) -> Optional[str]:
    """The nearest group of ``kind`` at or above ``group_id``, or ``None``."""
    seen = set()
    while group_id is not None and group_id in groups and group_id not in seen:
        seen.add(group_id)
        group = groups[group_id]
        if group.get("kind") == kind:
            return group_id
        group_id = group.get("parent")
    return None


def _module_slots(layer_modules: dict, depends_on: dict) -> dict:
    """The ``(x, z)`` centre of every module: a ring slot in its layer, then a
    fixed nudge toward the slots of the modules it depends on."""
    slots: dict = {}
    for modules in layer_modules.values():
        count = len(modules)
        radius = max(MODULE_RING_MIN, MODULE_SPACING * count / (2.0 * math.pi)) \
            if count > 1 else 0.0
        for i, module in enumerate(modules):
            angle = 2.0 * math.pi * i / count if count else 0.0
            slots[module] = (radius * math.cos(angle), radius * math.sin(angle))
    nudged: dict = {}
    for module, (x, z) in slots.items():
        targets = [slots[d] for d in sorted(depends_on.get(module, ()))
                   if d in slots and d != module]
        dx = sum(t[0] for t in targets) / len(targets) - x if targets else 0.0
        dz = sum(t[1] for t in targets) / len(targets) - z if targets else 0.0
        length = math.hypot(dx, dz)
        if length > 1e-9:
            x += DEPENDENCY_NUDGE * dx / length
            z += DEPENDENCY_NUDGE * dz / length
        nudged[module] = (x, z)
    return nudged


def layout(groups: list, nodes: list, depends_on: Optional[dict] = None) -> dict:
    """Positions for ``nodes``, a pure function of the inputs.

    Args:
        groups: Envelope groups (``id``, ``kind``, ``parent``). Layer groups
            are stacked along Y in the order they appear here, so the caller
            lists them in builds-on order.
        nodes: Envelope nodes (``id``, ``group``).
        depends_on: Optional module group id to the module group ids it
            depends on; each module is nudged a fixed distance toward them.

    Returns:
        ``{node_id: [x, y, z]}``, coordinates rounded to four decimals so two
        runs serialise byte-identically.
    """
    by_id = {g["id"]: g for g in groups}
    layer_order = [g["id"] for g in groups if g.get("kind") == "layer"]
    tier = {layer: i for i, layer in enumerate(layer_order)}

    placement: dict = {}
    for node in nodes:
        group = node.get("group")
        layer = _ancestor(group, "layer", by_id)
        module = _ancestor(group, "module", by_id) or f"{layer}:module"
        package = group if group not in (layer, module) else f"{module}:package"
        placement[node["id"]] = (layer, module, package)

    layer_modules: dict = {}
    module_packages: dict = {}
    package_nodes: dict = {}
    for node_id, (layer, module, package) in placement.items():
        layer_modules.setdefault(layer, set()).add(module)
        module_packages.setdefault(module, set()).add(package)
        package_nodes.setdefault(package, []).append(node_id)
    layer_modules = {k: sorted(v) for k, v in layer_modules.items()}
    slots = _module_slots(layer_modules, depends_on or {})

    package_centre: dict = {}
    for module, packages in module_packages.items():
        mx, mz = slots[module]
        for i, package in enumerate(sorted(packages)):
            px, pz = _spiral_2d(i, PACKAGE_SPACING)
            package_centre[package] = (mx + px, mz + pz)

    positions: dict = {}
    for package, members in package_nodes.items():
        cx, cz = package_centre[package]
        for i, node_id in enumerate(sorted(members)):
            layer = placement[node_id][0]
            base_y = tier.get(layer, len(layer_order)) * LAYER_HEIGHT
            ox, oy, oz = _spiral_3d(i, NODE_SPACING)
            positions[node_id] = [round(cx + ox, _DIGITS),
                                  round(base_y + oy, _DIGITS),
                                  round(cz + oz, _DIGITS)]
    return positions
