"""
The curated concept map that consult retrieves against.

``docs/internals/consult-concept-map.md`` is a hand-maintained, machine-readable
map of the core abstractions in the codebase. Each ``##`` heading is one
concept; under it, bold-labelled list items give the concept statement, the
owning module, the canonical types that already represent it, how it is meant to
be extended, and the near-duplicates and anti-patterns that recur when an agent
reaches for a new type instead of the existing one.

This module parses that document into :class:`ConceptEntry` objects and scores
them against a consult question (and the files being touched), so the matching
entries can be presented as consult's own top evidence tier — ahead of document
fragments — telling the agent *the concept you are touching is X, its type is Y,
and this is how it is meant to be extended*. :meth:`ConceptMap.undeclared_types`
backs the upkeep check that fails when an entry names a type the source tree no
longer declares.

The map is parsed, never executed, and this module depends on nothing of the
project's, so it loads from a checkout and from the ar-manager image alike. The
document path is resolved the same way documentation is (``AR_DOCS_DIR`` when
set, otherwise relative to the repository root), so the two stay in step.
"""

import os
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, Optional

# The map's location relative to the corpus root (the parent of the docs dir).
CONCEPT_MAP_RELATIVE = "docs/internals/consult-concept-map.md"

# Field labels, exactly as they appear in the document. ``canonical_types`` must
# be present and non-empty for a ``##`` section to count as a concept entry;
# that is what distinguishes a real entry from the "## Format" section, whose
# bold labels describe the fields rather than populate them.
_LABEL_CONCEPT = "Concept"
_LABEL_MODULE = "Module"
_LABEL_CANONICAL = "Canonical types"
_LABEL_EXTENSION = "Extension points"
_LABEL_ANTI = "Near-duplicates and anti-patterns"
_LABEL_KEYWORDS = "Keywords"

_HEADING = re.compile(r"^##\s+(.+?)\s*$")
_FIELD = re.compile(r"^\s*-\s*\*\*(?P<label>[^:*]+):\*\*\s*(?P<value>.*)$")
_BACKTICK_TYPE = re.compile(r"`([A-Za-z_][\w.]*)`")
_WORD = re.compile(r"[a-z0-9]{3,}")

# Scoring weights (see :meth:`ConceptMap.match`). A curated keyword phrase that
# the question contains is the strongest signal; a concept name or canonical
# type named as a whole word is next; shared vocabulary is a weak tie-breaker.
_SCORE_KEYWORD_PHRASE = 5.0
_SCORE_NAME = 4.0
_SCORE_TYPE = 4.0
_SCORE_WORD_OVERLAP = 1.0

# Common words that would match too many entries to narrow anything.
_STOP_WORDS = frozenset({
    "the", "and", "for", "with", "that", "this", "from", "into", "are", "was",
    "its", "has", "have", "not", "but", "can", "how", "what", "which", "when",
    "where", "does", "they", "all", "any", "new", "add", "use", "using", "type",
    "types", "class", "value", "values",
})


def _tokens(text: str) -> set:
    """The salient lowercase word tokens of ``text`` (length >= 3, stop words
    removed)."""
    return {w for w in _WORD.findall(text.lower()) if w not in _STOP_WORDS}


def _phrase_present(phrase: str, text: str) -> bool:
    """Whether ``phrase`` occurs in ``text`` on word boundaries.

    A raw substring test would let a short keyword surface an entry on an
    incidental fragment — ``cell`` inside ``cancellation`` — defeating the
    strong-signal requirement. Anchoring the (escaped) phrase on ``\\b`` keeps
    a genuine multi-word phrase matching while rejecting the fragment. Both
    arguments are expected lowercase."""
    if not phrase:
        return False
    return re.search(r"\b" + re.escape(phrase) + r"\b", text) is not None


@dataclass
class ConceptEntry:
    """One concept and the types that represent it.

    ``start``/``end`` are the 1-based inclusive line range the entry occupies in
    the document, so a citation names what the reader saw. ``order`` is the
    entry's position in the document, used only as a stable tie-breaker when two
    entries score equally.
    """

    name: str
    statement: str = ""
    module: str = ""
    canonical_types: list = field(default_factory=list)
    extension_points: str = ""
    anti_patterns: str = ""
    keywords: list = field(default_factory=list)
    start: int = 0
    end: int = 0
    order: int = 0

    def search_tokens(self) -> set:
        """Every word this entry can be matched on: its name, statement,
        keywords, module, extension points and canonical type names."""
        parts = [self.name, self.statement, self.module, self.extension_points,
                 " ".join(self.keywords), " ".join(self.canonical_types)]
        return _tokens(" ".join(parts))

    def render(self) -> str:
        """The entry as shown to the model: a compact, labelled block naming the
        concept, its module, its canonical types and how to extend it."""
        lines = [f"Concept: {self.name} — {self.statement}"]
        if self.module:
            lines.append(f"Module: {self.module}")
        if self.canonical_types:
            lines.append("Canonical types: "
                         + ", ".join(self.canonical_types))
        if self.extension_points:
            lines.append(f"Extension points: {self.extension_points}")
        if self.anti_patterns:
            lines.append(f"Near-duplicates and anti-patterns: {self.anti_patterns}")
        return "\n".join(lines)

    def label(self) -> str:
        """The short label a citation of this entry carries."""
        return f"concept {self.name}"


class ConceptMap:
    """The parsed concept map, with keyword/type retrieval over its entries."""

    def __init__(self, entries: list, path: str = ""):
        self.entries = entries
        self.path = path

    @classmethod
    def parse(cls, text: str, path: str = "") -> "ConceptMap":
        """Parse the map document ``text`` into its concept entries.

        A ``##`` section is a concept entry when it declares at least one
        canonical type; the format-describing section, whose bold labels carry
        no backticked type, is skipped.
        """
        entries: list = []
        lines = text.split("\n")
        heading_idx: Optional[int] = None
        name = ""
        fields: dict = {}

        def _flush(end_line: int) -> None:
            if heading_idx is None:
                return
            types = _BACKTICK_TYPE.findall(fields.get(_LABEL_CANONICAL, ""))
            if not types:
                return
            keywords = [k.strip() for k in fields.get(_LABEL_KEYWORDS, "").split(";")
                        if k.strip()]
            entries.append(ConceptEntry(
                name=name,
                statement=fields.get(_LABEL_CONCEPT, "").strip(),
                module=fields.get(_LABEL_MODULE, "").strip(),
                canonical_types=types,
                extension_points=fields.get(_LABEL_EXTENSION, "").strip(),
                anti_patterns=fields.get(_LABEL_ANTI, "").strip(),
                keywords=keywords,
                start=heading_idx + 1,
                end=end_line,
                order=len(entries),
            ))

        for i, line in enumerate(lines):
            match = _HEADING.match(line)
            if match:
                _flush(i)
                heading_idx = i
                name = match.group(1).strip()
                fields = {}
                continue
            field_match = _FIELD.match(line)
            if field_match and heading_idx is not None:
                fields[field_match.group("label").strip()] = field_match.group("value")
        _flush(len(lines))
        return cls(entries, path)

    @classmethod
    def load(cls, path: Optional[str] = None) -> Optional["ConceptMap"]:
        """The concept map at ``path`` (the default location when omitted), or
        ``None`` when the document is absent or unreadable."""
        resolved = Path(path) if path else default_path()
        try:
            text = resolved.read_text(encoding="utf-8")
        except OSError:
            return None
        return cls.parse(text, str(resolved))

    def match(self, query: str, limit: int = 3) -> list:
        """The concept entries ``query`` matches, most relevant first.

        ``query`` is the whole retrieval context — the question, its keywords
        and the names of any files being touched. An entry *qualifies* only on a
        strong signal: a curated keyword phrase the query contains, its concept
        name, or a canonical type named as a whole word (so a touched file such
        as ``IndexSequence.java`` matches the type it declares). Shared
        vocabulary alone never surfaces an entry — it would match unrelated
        questions on an incidental word — but it refines the ranking of entries
        that already qualified. Entries with no strong signal are dropped; ties
        keep document order.

        Args:
            query: The retrieval context to match against.
            limit: The most entries to return.

        Returns:
            The matching :class:`ConceptEntry` objects, highest score first.
        """
        tokens = _tokens(query)
        lowered = query.lower()
        scored: list = []
        for entry in self.entries:
            strong = 0.0
            for keyword in entry.keywords:
                if _phrase_present(keyword.lower().strip(), lowered):
                    strong += _SCORE_KEYWORD_PHRASE
            if entry.name.lower() in tokens:
                strong += _SCORE_NAME
            for type_name in entry.canonical_types:
                if type_name.lower() in tokens:
                    strong += _SCORE_TYPE
            if strong <= 0:
                continue
            weak = len(tokens & entry.search_tokens()) * _SCORE_WORD_OVERLAP
            scored.append((strong + weak, entry))
        scored.sort(key=lambda pair: (-pair[0], pair[1].order))
        return [entry for _, entry in scored[:limit]]

    def undeclared_types(self, type_exists: Callable[[str], bool]) -> list:
        """The entries naming a canonical type that ``type_exists`` rejects.

        Args:
            type_exists: Returns whether a type name is declared in the source
                tree (e.g. ``SnapshotIndex.declares_type``). A predicate that
                also accepts merely-imported names would let a deleted canonical
                type pass whenever another file still imports it.

        Returns:
            ``(entry, missing)`` pairs, one per entry that names at least one
            type the tree no longer declares, ``missing`` being those type
            names in document order.
        """
        flagged: list = []
        for entry in self.entries:
            missing = [t for t in entry.canonical_types if not type_exists(t)]
            if missing:
                flagged.append((entry, missing))
        return flagged


def default_path() -> Path:
    """The concept map's path, resolved like the documentation corpus so a
    checkout and the ar-manager image agree on it.

    ``AR_DOCS_DIR`` (the corpus baked into the ar-manager image) takes priority,
    exactly as :mod:`docs_retriever` resolves it; otherwise the path is taken
    relative to the repository root. Both bases are ``resolve()``-d so the
    result is correct even when this module was imported through a ``..`` entry
    on ``sys.path``."""
    env = os.environ.get("AR_DOCS_DIR", "").strip()
    common = (Path(env).resolve().parent if env
              else Path(__file__).resolve().parents[3])
    return common / CONCEPT_MAP_RELATIVE


# The orientation map: ``docs/internals/concept-map.md`` (Part I spine and layer
# table, Part II type-alignment families) and the per-layer maps it links to.
ALIGNMENT_MAP_RELATIVE = "docs/internals/concept-map.md"

_PART_HEADING = re.compile(r"^#\s+(.+?)\s*$")
_FAMILY_HEADING = re.compile(r"^##\s+(\d+)\.\s+(.+?)\s*$")
_SUB_HEADING = re.compile(r"^###\s+(.+?)\s*$")
_TABLE_RULE = re.compile(r"^\|\s*:?-{3,}")
_LINK = re.compile(r"\[([^\]]*)\]\(([^)\s]+)\)")
_BACKTICK_NAME = re.compile(r"`([A-Za-z_][\w.]*)(?:<[^`]*>)?[^`]*`")
_PACKAGE_IN_CELL = re.compile(r"\(`([a-z][\w.]*)`\)")


def heading_anchor(heading: str) -> str:
    """The anchor a Markdown renderer gives ``heading``: lowercase, characters
    other than letters, digits, spaces, hyphens and underscores dropped, spaces
    turned into hyphens (``1. Spatial functions`` → ``1-spatial-functions``)."""
    slug = re.sub(r"[^\w\- ]", "", heading.strip().lower())
    return slug.replace(" ", "-")


def backticked_types(text: str) -> list:
    """The type names written in backticks in ``text``, in order, each once.

    Generic arguments are dropped (``Producer<T>`` → ``Producer``); a member
    reference keeps only its type (``Mesh.neighbors`` → ``Mesh``); a qualified
    name keeps its package (``org.almostrealism.chem.Atom``). Names that do not
    start a type (a lowercase method or field name) are skipped.
    """
    found: list = []
    for raw in _BACKTICK_NAME.findall(text):
        segments = raw.split(".")
        upper = [i for i, s in enumerate(segments) if s[:1].isupper()]
        if not upper:
            continue
        name = ".".join(segments[:upper[0] + 1])
        if name not in found:
            found.append(name)
    return found


def _table_cells(line: str) -> list:
    """The cells of a Markdown table row, outer pipes removed, stripped."""
    return [cell.strip() for cell in line.strip().strip("|").split("|")]


def _table_rows(lines: list, start: int) -> tuple:
    """The data rows of the Markdown table whose header is ``lines[start]``,
    and the index of the first line after it."""
    rows: list = []
    i = start + 1
    if i < len(lines) and _TABLE_RULE.match(lines[i].strip()):
        i += 1
    while i < len(lines) and lines[i].strip().startswith("|"):
        rows.append(_table_cells(lines[i]))
        i += 1
    return rows, i


def _link_target(cell: str, base_dir: str) -> str:
    """The repository-relative path of the first link in ``cell``, resolved
    from the directory ``base_dir`` of the document holding it; empty when the
    cell has no link."""
    match = _LINK.search(cell)
    if not match:
        return ""
    target = match.group(2)
    path, _, fragment = target.partition("#")
    resolved = os.path.normpath(os.path.join(base_dir, path)).replace(os.sep, "/")
    return resolved + ("#" + fragment if fragment else "")


@dataclass
class SpineEntry:
    """One row of Part I's "foundational spine" table.

    ``concept`` is the first cell as written; ``types`` the type names it
    backticks (a row may name several, such as ``Expression``/``Scope``).
    """

    concept: str
    where: str
    what: str
    ref: str
    types: list = field(default_factory=list)


@dataclass
class LayerEntry:
    """One row of Part I's layer table."""

    layer: str
    builds_on: list
    concepts: str
    per_layer_map_path: str


@dataclass
class FamilyMember:
    """One row of a Part II family table: a type and where it is declared."""

    type: str
    module: str
    package: str

    @property
    def qualified(self) -> str:
        """The member's qualified name, ``package.Type`` (the type alone when
        the row gives no package)."""
        return f"{self.package}.{self.type}" if self.package else self.type


@dataclass
class Gap:
    """One bullet of a family's ``### Gaps`` list."""

    text: str
    types: list
    anchor: str


@dataclass
class Family:
    """One numbered Part II type-alignment family."""

    number: int
    name: str
    anchor: str
    members: list = field(default_factory=list)
    gaps: list = field(default_factory=list)
    start: int = 0


@dataclass
class LayerMapEntry:
    """A type a per-layer concept map names, and the section naming it."""

    type: str
    anchor: str


class AlignmentMap:
    """The parsed orientation map: Part I's spine and layer table, Part II's
    type-alignment families with their gaps, and the per-layer maps.

    This is a different document from the consult map :class:`ConceptMap`
    parses, with a different format and job (orienting a reader rather than
    steering retrieval), so the two parsers stay separate.
    """

    def __init__(self, spine: list, layers: list, families: list,
                 layer_maps: Optional[dict] = None, path: str = "",
                 problems: Optional[list] = None):
        self.spine = spine
        self.layers = layers
        self.families = families
        self.layer_maps = layer_maps or {}
        self.path = path
        self.problems = problems or []

    @classmethod
    def parse(cls, text: str, path: str = ALIGNMENT_MAP_RELATIVE) -> "AlignmentMap":
        """Parse the orientation map ``text``.

        Args:
            text: The document.
            path: Its repository-relative path; links are resolved from its
                directory and anchors are prefixed with its file name.

        Returns:
            The parsed map. A numbered family with no member table is recorded
            in :attr:`problems` rather than dropped silently.
        """
        lines = text.split("\n")
        base_dir = os.path.dirname(path)
        doc = os.path.basename(path)
        spine: list = []
        layers: list = []
        families: list = []
        problems: list = []
        section = ""
        family: Optional[Family] = None
        in_gaps = False
        gap_lines: list = []
        gap_anchor = ""
        gaps_seen = 0

        def _flush_gap() -> None:
            if family is not None and gap_lines:
                gap_text = " ".join(s.strip() for s in gap_lines).strip()
                family.gaps.append(Gap(gap_text, backticked_types(gap_text), gap_anchor))
            gap_lines.clear()

        i = 0
        while i < len(lines):
            line = lines[i]
            heading = _HEADING.match(line)
            sub = _SUB_HEADING.match(line)
            if _PART_HEADING.match(line) or heading:
                _flush_gap()
                in_gaps = False
                fam = _FAMILY_HEADING.match(line)
                if fam:
                    family = Family(int(fam.group(1)), fam.group(2),
                                    f"{doc}#{heading_anchor(fam.group(1) + '. ' + fam.group(2))}",
                                    start=i + 1)
                    families.append(family)
                else:
                    family = None
                section = (heading.group(1) if heading else "").lower()
                i += 1
                continue
            if sub:
                _flush_gap()
                in_gaps = sub.group(1).strip().lower() == "gaps"
                if in_gaps:
                    gap_anchor = f"{doc}#gaps" + (f"-{gaps_seen}" if gaps_seen else "")
                    gaps_seen += 1
                i += 1
                continue
            stripped = line.strip()
            if stripped.startswith("|"):
                header = [c.lower() for c in _table_cells(line)]
                rows, i = _table_rows(lines, i)
                if family is not None and header and header[0] == "type":
                    family.members.extend(_family_members(rows))
                elif section == "the foundational spine" and header[:1] == ["concept"]:
                    spine.extend(_spine_entry(row, base_dir) for row in rows
                                 if len(row) >= 4)
                elif section.startswith("the layers") and header[:1] == ["layer"]:
                    layers.extend(_layer_entry(row, base_dir) for row in rows
                                  if len(row) >= 4)
                continue
            if in_gaps and family is not None:
                if stripped.startswith("- "):
                    _flush_gap()
                    gap_lines.append(stripped[2:])
                elif stripped and gap_lines and line.startswith(" "):
                    gap_lines.append(stripped)
                elif not stripped:
                    pass
                else:
                    _flush_gap()
            i += 1
        _flush_gap()
        for fam in families:
            if not fam.members:
                problems.append(f"{path}:{fam.start}: family {fam.number} "
                                f"'{fam.name}' has no member table")
        return cls(spine, layers, families, path=path, problems=problems)

    @classmethod
    def load(cls, root: Optional[str] = None) -> Optional["AlignmentMap"]:
        """The orientation map of the repository at ``root`` (this checkout
        when omitted), with the per-layer maps its layer table links to, or
        ``None`` when the document is absent or unreadable."""
        base = Path(root) if root else Path(__file__).resolve().parents[3]
        try:
            text = (base / ALIGNMENT_MAP_RELATIVE).read_text(encoding="utf-8")
        except OSError:
            return None
        parsed = cls.parse(text, ALIGNMENT_MAP_RELATIVE)
        for layer in parsed.layers:
            rel = layer.per_layer_map_path.split("#", 1)[0]
            if not rel:
                continue
            try:
                layer_text = (base / rel).read_text(encoding="utf-8")
            except OSError:
                parsed.problems.append(f"{ALIGNMENT_MAP_RELATIVE}: per-layer map "
                                       f"{rel} of layer '{layer.layer}' is missing")
                continue
            parsed.layer_maps[layer.layer] = parse_layer_map(layer_text, rel)
        return parsed

    def unresolved(self, declares: Callable[[str], bool],
                   qualified_exists: Callable[[str], bool]) -> list:
        """Every spine type and family member the source tree does not declare.

        Args:
            declares: Whether a simple type name is declared
                (``SnapshotIndex.declares_type``); used for spine types, which
                the map names without a package.
            qualified_exists: Whether a qualified name is declared; used for
                family members, whose rows give the package, so a type moved to
                another package is caught as well as one renamed.

        Returns:
            ``(where, name)`` pairs naming the document location and the type.
        """
        missing: list = []
        for entry in self.spine:
            for name in entry.types:
                if not declares(name):
                    missing.append((f"{self.path} spine '{entry.concept}'", name))
        for fam in self.families:
            for member in fam.members:
                if not qualified_exists(member.qualified):
                    missing.append((f"{self.path}:{fam.start} family {fam.number} "
                                    f"'{fam.name}'", member.qualified))
        return missing


def _spine_entry(row: list, base_dir: str) -> SpineEntry:
    """A :class:`SpineEntry` from a spine table row."""
    return SpineEntry(concept=row[0], where=row[1].strip("`"), what=row[2],
                      ref=_link_target(row[3], base_dir),
                      types=backticked_types(row[0]))


def _layer_entry(row: list, base_dir: str) -> LayerEntry:
    """A :class:`LayerEntry` from a layer table row."""
    builds_on = [b.strip() for b in row[1].split(",")
                 if b.strip() and b.strip() not in ("—", "-")]
    return LayerEntry(layer=row[0].strip("* "), builds_on=builds_on,
                      concepts=row[2],
                      per_layer_map_path=_link_target(row[3], base_dir))


def _family_members(rows: list) -> list:
    """The :class:`FamilyMember` of each family table row that names a type."""
    members: list = []
    for row in rows:
        if len(row) < 3:
            continue
        names = backticked_types(row[0])
        if not names:
            continue
        module_match = re.match(r"`([^`]+)`", row[2])
        package_match = _PACKAGE_IN_CELL.search(row[2])
        members.append(FamilyMember(type=names[0],
                                    module=module_match.group(1) if module_match else "",
                                    package=package_match.group(1) if package_match else ""))
    return members


def parse_layer_map(text: str, path: str) -> list:
    """The types a per-layer concept map names in the first column of its
    tables, each with the anchor of the section that names it.

    Args:
        text: The per-layer map.
        path: Its repository-relative path, used to build the anchors.

    Returns:
        :class:`LayerMapEntry` objects in document order, each type once.
    """
    entries: list = []
    seen: set = set()
    anchor = path
    lines = text.split("\n")
    i = 0
    while i < len(lines):
        heading = re.match(r"^#{2,3}\s+(.+?)\s*$", lines[i])
        if heading:
            anchor = f"{path}#{heading_anchor(heading.group(1))}"
        if lines[i].strip().startswith("|"):
            rows, i = _table_rows(lines, i)
            for row in rows:
                for name in backticked_types(row[0]):
                    if name not in seen:
                        seen.add(name)
                        entries.append(LayerMapEntry(name, anchor))
            continue
        i += 1
    return entries
