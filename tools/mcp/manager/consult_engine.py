"""
The consult pipeline: retrieval, evidence, synthesis and verification.

``consult`` (``memory_tools``) validates its arguments and hands the request
here. One turn runs:

1. **Nonexistence.** A question whose every named file is missing from the
   snapshot index, and which asks how those files behave rather than where to
   create one, is answered directly — "no file named X exists in the
   snapshot" — without asking the model to describe something that is not
   there. A question that also names a file that does exist, or that asks
   where to place a new one, keeps its answer.
2. **Retrieval.** Documentation chunks (with ranges and heading trails);
   notes from every semantic namespace, merged by distance; and, for the
   scripts, types and constants the question names, facts from the snapshot
   index.
3. **Tiering.** Each note gets a tier from :func:`consult_tiers.tier`, using
   its age, its branch's merge state and whether the names it uses still
   exist. At most one historical or stale note is presented.
4. **Synthesis** over the evidence list, citing items by ID.
5. **Post-processing.** The ``BASIS:``/``CONFLICTS:`` trailer is parsed (and
   never trusted as written: the basis is recomputed from the IDs actually
   cited); the citation verifier marks unsupported sentences; sentences that
   rest only on historical notes move to ``history``; IDs are expanded to the
   locations they stand for; abstention is reported with what was searched.

Everything reached in ``server`` goes through the module, so tests that patch
``server._get_llm`` and friends still apply.
"""

import logging
import os
import re
from datetime import datetime, timezone
from typing import Callable, Optional

import server
from branch_state import DEGRADED_REASON as BRANCH_STATE_REASON
from branch_state import BranchStateResolver
from citation_verifier import REASON_TIER, salient_tokens, verify
from concept_map import ConceptMap
from consult_evidence import (
    HISTORY_ONLY_TIERS, KIND_CONCEPT, KIND_DOC, KIND_INDEX, KIND_NOTE,
    NOTE_FACT_TIERS, TIER_CURRENT, TIER_ORDER, TIER_STALE, EvidenceList,
    marker_ids,
)
from consult_tiers import (
    BranchState, Caller, classify_mentions, extract_mentions, parse_time, tier,
)
from inference_diagnosis import not_configured_cause
from snapshot_index import SnapshotIndex

# Notes retrieved per namespace, and the most presented after tier selection.
MEMORY_CANDIDATES = 8
MEMORY_PRESENTED = 5

# Namespaces searched at most per consult. Namespaces are caller-defined, so
# their number is not bounded by anything consult controls.
MAX_NAMESPACES = 6

# Index facts presented at most.
MAX_INDEX_FACTS = 4

# Concept-map entries presented at most. The map is seeded with the core
# abstractions; a question rarely touches more than a couple at once, and the
# tier leads the evidence, so a small cap keeps it from crowding out
# documentation.
MAX_CONCEPT_ENTRIES = 2

# The sentence that opens an answer resting on notes. Generated here, never
# by the model, so a caller can rely on its wording.
NOTES_BASIS_SENTENCE = ("The documentation snapshot does not cover this. "
                        "The following rests on agent notes:")

# The sentence that opens a notes-only answer whose central claim the verifier
# could not support. Generated here, never by the model, so a weak model's
# confident "Yes"/"No" lead is replaced rather than passed through.
HEDGE_SENTENCE = ("This is unclear from the available evidence, and the notes "
                  "below are unverified — treat the following as unconfirmed:")
_LEADING_YES_NO = re.compile(r"^\s*(?:yes|no)\b[\s,.:;!—–-]*",
                             re.IGNORECASE)

BASIS_VALUES = ("documentation", "documentation+notes", "notes", "none")

_BASIS_LINE = re.compile(r"^\s*BASIS\s*:\s*(.+?)\s*$", re.IGNORECASE | re.MULTILINE)
_CONFLICTS_LINE = re.compile(r"^\s*CONFLICTS\s*:\s*(.*?)\s*$",
                             re.IGNORECASE | re.MULTILINE)
_NOT_DOCUMENTED = re.compile(r"^\s*\**not documented\**\s*[.!]?\s*", re.IGNORECASE)
_FILE_MENTION = re.compile(r"\.(?:sh|py|java|ya?ml|md|json|toml)$")
# A request asking where to put, create, or move a file, rather than how an
# existing one behaves. Such a request names a file the snapshot is expected
# not to contain yet, so a missing name is the premise, not a dead end.
_PLACEMENT_QUESTION = re.compile(
    r"\b(where|create|creating|put|place|placement|belongs?|rename|renaming|"
    r"relocate|move|moving|new file|add(?:ing)? a)\b", re.IGNORECASE)
_PRESENT_TENSE = re.compile(
    r"\b(exists?|is the|owns|handles|writes|runs|implements|currently|now)\b",
    re.IGNORECASE)

_branch_states = BranchStateResolver()
_index_cache: dict = {}
_concept_map_cache: dict = {}


def concept_map() -> Optional[ConceptMap]:
    """The curated concept map, parsed once per path; ``None`` when the map
    document does not ship with this server."""
    from concept_map import default_path

    path = str(default_path())
    if path not in _concept_map_cache:
        _concept_map_cache[path] = ConceptMap.load(path)
    return _concept_map_cache[path]


def concept_map_rel() -> str:
    """The concept map's repository-relative path, for citation."""
    from concept_map import CONCEPT_MAP_RELATIVE

    return CONCEPT_MAP_RELATIVE


def _now() -> datetime:
    """The current time. Replaced by the evaluation to freeze the clock."""
    return datetime.now(timezone.utc)


clock: Callable[[], datetime] = _now


def snapshot_index() -> Optional[SnapshotIndex]:
    """The snapshot index named by ``AR_SNAPSHOT_INDEX``, loaded once per
    path; ``None`` when no index ships with this server (a checkout)."""
    path = os.environ.get("AR_SNAPSHOT_INDEX", "").strip()
    if not path:
        return None
    if path not in _index_cache:
        _index_cache[path] = SnapshotIndex.load(path)
    return _index_cache[path]


def corpus_identity(index: Optional[SnapshotIndex]) -> dict:
    """``{commit, built_at}`` of the corpus: from the index when present,
    otherwise an explicit ``unknown`` — never an empty value that looks like
    an identity."""
    if index is not None:
        return index.corpus
    return {"commit": "unknown", "built_at": ""}


def resolve_caller(repo_url: str, branch: str, workstream_id: str) -> Caller:
    """The caller's own branch and the target branch of the question.

    The target is the workstream's ``baseBranch`` (default ``master``); the
    caller's branch is the explicit ``branch`` or the workstream's default
    branch. The workstream is the explicit one or the one bound to the
    request's temp token.
    """
    ws_id = workstream_id
    if not ws_id and not repo_url:
        try:
            ws_id = server._get_token_workstream_id() or ""
        except Exception:  # noqa: BLE001 - caller context is best effort
            ws_id = ""
    ws = None
    if ws_id:
        try:
            ws = server._find_workstream(ws_id)
        except Exception:  # noqa: BLE001
            ws = None
    ws = ws or {}
    return Caller(branch=branch or ws.get("defaultBranch", "") or "",
                  target_branch=ws.get("baseBranch") or "master")


def _non_semantic_namespaces() -> set:
    raw = os.environ.get("AR_MEMORY_NON_SEMANTIC_NAMESPACES", "messages")
    return {n.strip() for n in raw.split(",") if n.strip()}


def search_memories(client, query: str, repo: str, branch: str,
                    channels: Optional[list] = None,
                    subscriber: str = "") -> tuple[list, list, list]:
    """Search every semantic namespace and merge by distance.

    ``channels`` are ``(workspace_id, channel)`` pairs of FlowTree memory
    channels whose notes are unioned into each search; notes ``subscriber``
    wrote to them are left out, being its own.

    Returns ``(memories, namespaces_searched, degraded_reasons)``. The
    namespace list comes from the store, newest write first; ``default`` is
    always searched; at most :data:`MAX_NAMESPACES` are, and a cut is
    reported as ``memory_namespaces_capped`` rather than made silently.
    Every search carries the same resolved repo/branch filters.
    """
    reasons: list = []
    names: list = []
    try:
        stats = client.namespace_stats(repo_url=repo or None, branch=None)
        if isinstance(stats, list):
            names = [s["namespace"] for s in stats
                     if isinstance(s, dict) and isinstance(s.get("namespace"), str)]
    except Exception:  # noqa: BLE001 - fall back to the default namespace
        names = []
    skip = _non_semantic_namespaces()
    semantic = ["default"] + [n for n in names if n not in skip and n != "default"]
    if len(semantic) > MAX_NAMESPACES:
        reasons.append("memory_namespaces_capped")
        semantic = semantic[:MAX_NAMESPACES]

    union = {"channels": channels,
             "exclude_origin_workstream_id": subscriber or None} if channels else {}
    merged: dict = {}
    for namespace in semantic:
        try:
            found = client.search(query=query, namespace=namespace,
                                  limit=MEMORY_CANDIDATES,
                                  repo_url=repo or None, branch=branch or None,
                                  **union)
        except ConnectionError as e:
            logging.getLogger("ar-manager").warning(
                "Memory search failed during consult: %s", e)
            if "memory_search" not in reasons:
                reasons.append("memory_search")
            continue
        for memory in found or []:
            if not isinstance(memory, dict):
                continue
            memory = dict(memory)
            memory.setdefault("namespace", namespace)
            key = memory.get("id") or memory.get("content")
            if key not in merged:
                merged[key] = memory
    ordered = sorted(merged.values(), key=lambda m: (
        m.get("score") if isinstance(m.get("score"), (int, float)) else float("inf")))
    return ordered[:MEMORY_CANDIDATES], semantic, reasons


def select_notes(tiered: list[tuple[dict, str]], caller: Caller) -> list:
    """Choose the notes to present from ``(memory, tier)`` pairs.

    Ordered by tier (current first), the caller's own branch first within a
    tier, then by distance; at most one historical or stale note; at most
    :data:`MEMORY_PRESENTED` in all.
    """
    def rank(pair):
        memory, item_tier = pair
        own = 0 if caller.branch and memory.get("branch") == caller.branch else 1
        score = memory.get("score")
        return (TIER_ORDER.index(item_tier), own,
                score if isinstance(score, (int, float)) else float("inf"))

    chosen: list = []
    history_taken = False
    for pair in sorted(tiered, key=rank):
        if pair[1] in HISTORY_ONLY_TIERS:
            if history_taken:
                continue
            history_taken = True
        chosen.append(pair)
        if len(chosen) >= MEMORY_PRESENTED:
            break
    return chosen


def file_mentions(question: str, keywords, index) -> tuple[list[str], list[str]]:
    """The file-shaped names the request uses, split into those the snapshot
    contains (``present``) and those it lacks (``missing``)."""
    present: list[str] = []
    missing: list[str] = []
    if index is None:
        return present, missing
    text = " ".join([question] + [k for k in (keywords or []) if isinstance(k, str)])
    for mention in extract_mentions(text):
        if not _FILE_MENTION.search(mention):
            continue
        bucket = present if index.has_path(mention) else missing
        if mention not in bucket:
            bucket.append(mention)
    return present, missing


def nonexistent_mentions(question: str, keywords, index) -> list[str]:
    """Files the request names that warrant a direct "no such file" answer.

    Only when *every* file the request names is missing, and the request asks
    about those files rather than where to create or move one, is answering
    the model the wrong move. When a named file does exist (an existing file
    named alongside a planned one) or the request is about placing a file, the
    missing names are left for the model to address with the retrieved
    evidence instead of short-circuiting the whole answer.
    """
    present, missing = file_mentions(question, keywords, index)
    if not missing or present:
        return []
    if _PLACEMENT_QUESTION.search(question):
        return []
    return missing


def parse_trailer(text: str) -> tuple[str, Optional[str], list, bool, bool]:
    """Split the model's output into body and trailer.

    Returns ``(body, stated_basis, reported_conflicts, basis_present,
    conflicts_present)``; ``stated_basis`` is ``None`` when the line is
    missing or names no known basis. The two presence flags are reported
    separately so a caller can tell a complete two-line trailer from one
    that keeps only ``BASIS:`` or only ``CONFLICTS:``; ``basis_present or
    conflicts_present`` is the aggregate "a trailer is present at all".
    """
    basis_match = _BASIS_LINE.search(text)
    conflicts_match = _CONFLICTS_LINE.search(text)
    stated = None
    if basis_match:
        value = basis_match.group(1).strip().strip("`*").lower().replace(" ", "")
        stated = value if value in BASIS_VALUES else None
    conflicts: list = []
    if conflicts_match:
        for part in re.split(r";\s*", conflicts_match.group(1)):
            if not part.strip() or part.strip().lower().rstrip(".") == "none":
                continue
            conflicts.append(part.strip())
    body = _CONFLICTS_LINE.sub("", _BASIS_LINE.sub("", text)).strip()
    return body, stated, conflicts, bool(basis_match), bool(conflicts_match)


def compute_basis(ids: list, evidence: EvidenceList) -> str:
    """The answer basis from the evidence IDs the answer validly cites.

    Documentation and index facts count as documentation; a note counts only
    when it is current or branch-local, because historical and stale notes
    are forbidden from supplying present fact. An ID that names no presented
    item cannot raise the basis.
    """
    docs = notes = False
    for item_id in ids:
        item = evidence.get(item_id)
        if item is None:
            continue
        if item.kind in (KIND_DOC, KIND_INDEX, KIND_CONCEPT):
            docs = True
        elif item.tier in NOTE_FACT_TIERS:
            notes = True
    if docs and notes:
        return "documentation+notes"
    if docs:
        return "documentation"
    return "notes" if notes else "none"


def reported_conflicts(lines: list, evidence: EvidenceList) -> list[dict]:
    """``CONFLICTS:`` entries whose IDs were all presented."""
    out = []
    for line in lines:
        ids = re.findall(r"\b[DNIM]\d+\b", line)
        if len(ids) >= 2 and all(evidence.get(i) is not None for i in ids):
            summary = re.sub(r"^[^—\-:]*[—\-:]\s*", "", line).strip() or line
            out.append({"items": ids, "kind": "reported", "summary": summary})
    return out


def structural_conflicts(evidence: EvidenceList) -> list[dict]:
    """Conflicts code can see without the model.

    A stale note is a structural conflict only when it asserts that a name
    the snapshot lacks is present or current; a note that frames the name as
    history ("removed", "renamed to") is stale but contradicts nothing. Two
    current or branch-local notes from different branches naming the same
    symbol are listed together as a potential conflict.
    """
    out = []
    notes = evidence.of_kind(KIND_NOTE)
    for note in notes:
        absent = note.named_symbols.get("absent", [])
        if note.tier == TIER_STALE and absent and _PRESENT_TENSE.search(note.text) \
                and not re.search(r"\b(removed|renamed|deleted|formerly|used to)\b",
                                  note.text, re.IGNORECASE):
            out.append({"items": [note.id], "kind": "structural",
                        "summary": "asserts as current: " + ", ".join(absent)
                        + " — absent from the snapshot"})
    live = [n for n in notes if n.tier in NOTE_FACT_TIERS]
    for i, first in enumerate(live):
        for second in live[i + 1:]:
            if first.branch == second.branch:
                continue
            shared = (set(first.named_symbols.get("present", []))
                      & set(second.named_symbols.get("present", [])))
            if shared:
                out.append({"items": [first.id, second.id], "kind": "potential",
                            "summary": "notes from branches "
                            f"{first.branch} and {second.branch} both describe "
                            + ", ".join(sorted(shared))})
    return out


_EXIT_CLAIM = re.compile(
    r"\bexit(?:s|ed|ing)?(?:\s+with)?(?:\s+(?:status|code))?\s+`?(\d+)`?",
    re.IGNORECASE)


def value_conflicts(evidence: EvidenceList) -> tuple[list[dict], dict]:
    """Value-level conflicts between notes and snapshot facts, in code.

    Today this covers one value kind: a script's exit code. A note sentence
    that names a script and says it exits with a code the script contains no
    literal ``exit`` for is contradicted by the snapshot index fact for that
    script. Returns the conflicts and, per note ID, the contradicted values,
    so the verifier can flag an answer that repeats them.
    """
    conflicts: list = []
    contradicted: dict = {}
    for fact in evidence.of_kind(KIND_INDEX):
        if fact.label != "exit codes":
            continue
        codes = set(re.findall(r"exit (\d+)", fact.text))
        script = fact.file.rsplit("/", 1)[-1]
        for note in evidence.of_kind(KIND_NOTE):
            claimed: set = set()
            for sentence in re.split(r"(?<=[.!?])\s+|\n+", note.text):
                if script in sentence:
                    claimed |= {m.group(1) for m in _EXIT_CLAIM.finditer(sentence)}
            claimed -= codes
            if claimed:
                contradicted.setdefault(note.id, set()).update(claimed)
                conflicts.append({
                    "items": [note.id, fact.id], "kind": "value",
                    "summary": f"{note.id} says {script} exits "
                    f"{', '.join(sorted(claimed))}; the snapshot's literal exit "
                    f"codes for it are {', '.join(sorted(codes))}"})
    return conflicts, contradicted


def _relevant_current_note(question: str, keywords, evidence: EvidenceList) -> bool:
    """Whether some current note shares a salient term with the question —
    a candidate missed answer when the model abstains anyway."""
    terms = {t.lower() for t in extract_mentions(question)}
    for kw in keywords or []:
        if isinstance(kw, str) and len(kw) >= 4:
            terms.add(kw.lower())
    for note in evidence.of_kind(KIND_NOTE):
        if note.tier == TIER_CURRENT and any(t in note.text.lower() for t in terms):
            return True
    return False


def _uncovered_terms(question: str, answer: str, cited: list) -> list[str]:
    """Checkable names from the question that neither the answer nor any
    cited item mentions — what a partial answer leaves uncovered."""
    haystack = (answer + "\n" + "\n".join(it.haystack() for it in cited)).lower()
    subjects, _ = salient_tokens(question)
    return [s for s in subjects if s.lower() not in haystack]


class ConsultTurn:
    """One consult turn over fixed inputs.

    Args:
        question, context, keywords: The request.
        repo, branch: Resolved memory scope; ``scope_error`` set when the
            scope resolver failed, in which case notes are not searched.
        caller: Caller and target branch for tiering.
        conversation: The conversation this turn belongs to, if any.
        subscriptions: ``(subscriber_workstream_id, [(workspace_id, channel)])``
            — the FlowTree memory channels whose notes join the search, and
            the workstream whose own channel notes are left out.
    """

    def __init__(self, question: str, context: str, keywords, repo: str,
                 branch: str, scope_error: bool, caller: Caller,
                 conversation=None, subscriptions: tuple = ("", [])):
        self.question = question
        self.context = context
        self.keywords = keywords
        self.repo = repo
        self.branch = branch
        self.scope_error = scope_error
        self.caller = caller
        self.conversation = conversation
        self.subscriber, self.channels = subscriptions
        self.index = snapshot_index()
        self.corpus = corpus_identity(self.index)
        self.degraded_reasons: list = []
        self.evidence = EvidenceList(
            self.corpus, conversation.pool if conversation else None)
        self.namespaces: list = []
        # The terms this turn actually retrieves on, set in run(): the request's
        # keywords merged with those carried from earlier conversation turns.
        self.retrieval_keywords: list = []

    def _retrieval_terms(self) -> list:
        """The terms this turn retrieves on.

        The caller's keywords (or, on a follow-up that supplies none, the new
        question's own terms), merged with the keywords and resolved subjects
        carried from earlier turns, so a follow-up retrieves with the
        conversation's context rather than the new question's words alone. On
        the first turn there is nothing to carry, so this returns the caller's
        keywords unchanged — empty when none were given, which keeps the
        whole-question retrieval path for a plain first question.
        """
        from docs_retriever import _extract_keywords

        own = [k for k in (self.keywords or []) if isinstance(k, str) and k.strip()]
        carried = self.conversation.carried_terms() if self.conversation else []
        if not carried:
            return own
        if not own:
            own = _extract_keywords(self.question)
        merged: list = []
        for term in own + carried:
            if term not in merged:
                merged.append(term)
        return merged

    def run(self, docs, client, llm) -> dict:
        """Run the turn and return the tool response."""
        from docs_retriever import keyword_guidance

        missing = nonexistent_mentions(self.question, self.keywords, self.index)
        if missing:
            return self._nonexistent(missing, keyword_guidance(self.keywords))

        self.retrieval_keywords = self._retrieval_terms()
        try:
            retrieval = (docs.get_context_for_keywords(self.retrieval_keywords)
                         if self.retrieval_keywords
                         else docs.get_context_for_query(self.question))
        except OSError as e:
            return {"ok": False, "error": f"Documentation search failed: {e}"}
        doc_results = retrieval.get("markdown_results", [])
        html_refs = retrieval.get("html_refs", [])

        if self.conversation is not None:
            for item in self.conversation.carried():
                self.evidence.add(item)
        self._concepts()
        for r in doc_results:
            self.evidence.add_doc(r)
        if self.index is not None:
            mentions = extract_mentions(
                " ".join([self.question] + self.retrieval_keywords))
            # A keyword can name a script by its stem (``drain-agent-jobs``),
            # which extract_mentions does not surface; offer the terms
            # themselves so the index can resolve such a stem to its script.
            for term in self.retrieval_keywords:
                if term not in mentions:
                    mentions.append(term)
            for fact in self.index.facts_for(mentions, MAX_INDEX_FACTS):
                self.evidence.add_index(fact)
        presented = self._notes(client)

        result = {
            "ok": True,
            "sources": sorted({r["file"] for r in doc_results}),
            "html_refs": html_refs,
            "related_memories": [self._related(m, it) for m, it in presented],
            "corpus": self.corpus,
        }

        history = None
        if llm is None:
            synthesis, reason = None, "no inference backend could be constructed"
            no_backend_cause = not_configured_cause(reason)
        else:
            no_backend_cause = None
            history = (self.conversation.history() if self.conversation else None) or None
            synthesis = llm.consult(self.question, evidence=self.evidence,
                                    extra_context=self.context or None,
                                    history=history)
            reason = synthesis.reason if synthesis.degraded else None

        result["evidence"] = self.evidence.to_response()
        if synthesis is None or synthesis.degraded:
            result["degraded"] = True
            result["note"] = (
                f"No answer was synthesized ({reason}). The sources, html_refs, "
                "evidence and related_memories fields were retrieved "
                "successfully and hold the documentation matching this "
                "question — read them directly." + keyword_guidance(self.keywords))
            # The structured cause and the explicit instruction make an
            # inference-backend failure diagnosable and impossible to pass over:
            # the agent is told to report it, quoting the classified reason.
            if synthesis is not None and synthesis.cause:
                result["cause"] = synthesis.cause
            elif no_backend_cause is not None:
                # No backend object existed to build a cause, so the degraded
                # result would otherwise lose the classification/endpoint/hint
                # that every other degraded path carries. Supply the
                # not-configured cause so the no-backend case is diagnosable too.
                result["cause"] = no_backend_cause
            result["agent_action_required"] = (
                synthesis.agent_instruction if synthesis is not None else (
                    "Tell the person you are working for that documentation and "
                    f"memory synthesis is unavailable right now: {reason}."))
            self._finish(result, [])
            return result

        checked = self._revised(llm, synthesis.text, history, result)
        cited = self._post_process(checked, result, keyword_guidance)
        self._finish(result, cited)
        return result

    def _revised(self, llm, text: str, history, result: dict) -> dict:
        """Return the checked answer to present: the model's own, or — when the
        citation verifier flags any of its sentences — the better of it and
        one revision, which the model writes from the same evidence with the
        flagged sentences and reasons in front of it.

        The revision is kept only when it has fewer warnings than the draft,
        does not abstain where the draft answered, leaves a non-empty answer
        body, keeps every ``BASIS:`` / ``CONFLICTS:`` trailer line the draft
        had, leaves the draft's reported conflicts unchanged, does not raise
        the count of uncited claims, and leaves every draft sentence the
        verifier did not flag unchanged without adding any sentence beyond
        one per flagged sentence, so a retry can repair citations but
        cannot turn an answer into a refusal, a malformed response, a response
        whose published conflict metadata differs from the draft's, a response
        that trades a flagged cited sentence for a grounded but uncited one, or
        a response that rewrites or drops a sentence the check never faulted.
        The unflagged-sentence guard enforces the revision prompt's "keep every
        other sentence as it is": the model is shown only the flagged sentences,
        so a revision that replaced an unrelated, correctly cited sentence with
        another supported one would otherwise satisfy every aggregate guard and
        be published, altering the answer beyond citation repair
        (:func:`_unflagged_sentences_survive`). The uncited-claim guard is needed because
        ``VerificationReport.warnings`` excludes grounded-but-uncited sentences
        (:data:`REASON_UNCITED`) while :attr:`VerificationReport.uncited_claims`
        counts them: without it a revision could lower the warning count by
        dropping a citation and still be published. A revision with nothing left once
        :meth:`_post_process` moves its history-only sentences aside counts as
        a refusal too, since that method abstains on an empty answer, so the
        emptiness is measured after the same history removal rather than on the
        raw body. Each trailer line is checked on its own so dropping one while
        keeping the other is rejected. The ``CONFLICTS:`` entries are compared
        in full because :meth:`_post_process` publishes them through
        ``reported_conflicts``: a revision that drops, adds or rewrites a
        conflict would otherwise alter that metadata, which the citation retry
        has no mandate to touch. There is at most one retry; a backend without
        ``revise``, or a revision that fails, keeps the draft. When a retry
        runs, ``citation_retry`` in *result* says what it found.

        Args:
            llm: The inference backend the draft came from.
            text: The draft, trailer included.
            history: Condensed earlier turns, or ``None``.
            result: The response being built.

        Returns:
            The :meth:`_verify` result for the answer to post-process, so
            the kept text is parsed and verified only once.
        """
        draft = self._verify(text)
        warnings = draft["report"].warnings
        revise = getattr(llm, "revise", None)
        if not warnings or draft["abstained"] or revise is None:
            return draft
        record = {"warnings_before": len(warnings), "kept": "draft"}
        result["citation_retry"] = record
        synthesis = revise(self.question, evidence=self.evidence, draft=text,
                           warnings=warnings, extra_context=self.context or None,
                           history=history)
        if synthesis is None or synthesis.degraded:
            record["degraded"] = synthesis.reason if synthesis is not None else "no response"
            return draft
        revision = self._verify(synthesis.text)
        record["warnings_after"] = len(revision["report"].warnings)
        record["revision_abstained"] = revision["abstained"]
        lost_trailer = (draft["basis_present"] and not revision["basis_present"]) \
            or (draft["conflicts_present"] and not revision["conflicts_present"])
        if lost_trailer:
            record["revision_trailer_missing"] = True
        empty_body = not revision["abstained"] \
            and not _without_history(revision["report"])[0]
        if empty_body:
            record["revision_empty"] = True
        conflicts_changed = revision["conflict_lines"] != draft["conflict_lines"]
        if conflicts_changed:
            record["revision_conflicts_changed"] = True
        uncited_increased = revision["report"].uncited_claims \
            > draft["report"].uncited_claims
        if uncited_increased:
            record["revision_uncited_increased"] = True
        unflagged_altered = not revision["abstained"] and not empty_body \
            and not _unflagged_sentences_survive(draft, revision, warnings)
        if unflagged_altered:
            record["revision_altered_unflagged"] = True
        if revision["abstained"] or lost_trailer or empty_body \
                or conflicts_changed or uncited_increased or unflagged_altered \
                or record["warnings_after"] >= len(warnings):
            return draft
        record["kept"] = "revision"
        return revision

    def _verify(self, text: str) -> dict:
        """Parse a model answer and run the citation verifier over it.

        Args:
            text: The model's answer, trailer included.

        Returns:
            ``body`` (the answer without its trailer and abstention lead),
            ``conflict_lines``, ``basis_present`` and ``conflicts_present``
            (each required trailer line, tracked separately),
            ``trailer_present`` (either line present), ``abstained`` (the
            model said "Not documented."), ``report`` (the verifier's
            :class:`VerificationReport`) and ``value_conflicts``.
        """
        body, _, conflict_lines, basis_present, conflicts_present = parse_trailer(text)
        abstained = bool(_NOT_DOCUMENTED.match(body))
        if abstained:
            body = _NOT_DOCUMENTED.sub("", body, count=1).strip()
        found_value_conflicts, contradicted = value_conflicts(self.evidence)
        return {"body": body, "conflict_lines": conflict_lines,
                "basis_present": basis_present,
                "conflicts_present": conflicts_present,
                "trailer_present": basis_present or conflicts_present,
                "abstained": abstained,
                "report": verify(body, self.evidence, contradicted),
                "value_conflicts": found_value_conflicts}

    def _concepts(self) -> list:
        """Match the curated concept map against the question, keywords and
        context, and add the matching entries to the evidence as the top tier.

        The context carries the code and file names the question is about, so a
        file being touched (``IndexSequence.java``) matches the concept whose
        canonical type it declares. A map that does not ship with this server
        adds nothing.
        """
        cmap = concept_map()
        if cmap is None:
            return []
        query = " ".join([self.question] + self.retrieval_keywords
                         + ([self.context] if self.context else []))
        entries = cmap.match(query, MAX_CONCEPT_ENTRIES)
        rel = concept_map_rel()
        return [self.evidence.add_concept(entry, rel) for entry in entries]

    def _notes(self, client) -> list:
        """Search, tier and select the notes; add them to the evidence."""
        if client is None:
            return []
        if self.scope_error:
            self.degraded_reasons.append("memory_scope")
            return []
        query = " ".join([self.question] + self.retrieval_keywords)
        memories, self.namespaces, reasons = search_memories(
            client, query, self.repo, self.branch, self.channels, self.subscriber)
        self.degraded_reasons.extend(reasons)
        from memory_text import prefers_reformulated, present
        memories, _ = present(memories, reformulated=prefers_reformulated())
        if any(m.get("channel") for m in memories):
            import channel_tools
            channel_tools.mark_channel_origin(memories)

        tiered = []
        branch_degraded = False
        for memory in memories:
            symbols = classify_mentions(
                extract_mentions(memory.get("content", "")), self.index)
            if memory.get("channel"):
                state, degraded = BranchState(), False
            else:
                state, degraded = _branch_states.resolve(
                    memory.get("repo_url") or self.repo,
                    str(memory.get("branch") or ""), self.caller)
            branch_degraded = branch_degraded or degraded
            changed = (self.index.changed_after(symbols["present"],
                                                parse_time(memory.get("created_at")))
                       if self.index is not None else [])
            item_tier, why = tier(memory, state, self.caller,
                                  self.corpus.get("built_at", ""),
                                  symbols["absent"], now=clock(),
                                  changed_names=changed,
                                  foreign_repo=self._foreign(memory))
            tiered.append((memory, item_tier, state, symbols, why))
        if branch_degraded:
            self.degraded_reasons.append(BRANCH_STATE_REASON)

        chosen = select_notes([(t[0], t[1]) for t in tiered], self.caller)
        lookup = {id(t[0]): t for t in tiered}
        presented = []
        for memory, _ in chosen:
            _, item_tier, state, symbols, why = lookup[id(memory)]
            item = self.evidence.add_note(memory, item_tier, state.describe(),
                                          symbols, why)
            presented.append((memory, item))
        if presented:
            import channel_tools
            channel_tools.log_returned("consult", [m for m, _ in presented])
        return presented

    def _foreign(self, memory: dict) -> bool:
        """Whether a channel note was written about another repository."""
        origin = memory.get("origin_repo_url")
        if not memory.get("channel") or not origin or not self.repo:
            return False
        def key(url):
            parsed = server._extract_owner_repo(url)
            return tuple(p.lower() for p in parsed) if parsed else url.strip().lower()
        return key(origin) != key(self.repo)

    @staticmethod
    def _related(memory: dict, item) -> dict:
        """A ``related_memories`` entry: as before, plus provenance. ``score``
        is an L2 distance — lower is closer — and is also given as
        ``distance`` so it cannot be read as a similarity."""
        return {
            "content": memory.get("content", ""), "score": memory.get("score"),
            "distance": memory.get("score"), "id": memory.get("id"),
            "created_at": memory.get("created_at"),
            "branch": memory.get("branch"), "namespace": memory.get("namespace"),
            "tier": item.tier, "evidence_id": item.id,
        }

    def _post_process(self, checked: dict, result: dict, keyword_guidance) -> list:
        """Turn the model's checked output (a :meth:`_verify` result) into
        the answer fields. Returns the cited evidence items."""
        # The stated basis is parsed only so the line leaves the answer. The
        # computed basis is authoritative, and the model cannot predict it:
        # it rests on note tiers and on which sentences the verifier keeps,
        # so a disagreement is the expected case, not a format fault worth
        # reporting to the caller.
        body, conflict_lines = checked["body"], checked["conflict_lines"]
        abstained_by_model, report = checked["abstained"], checked["report"]
        found_value_conflicts = checked["value_conflicts"]
        warnings = []
        if not checked["trailer_present"]:
            warnings.append("trailer missing")

        basis = compute_basis(report.supporting_ids(), self.evidence)

        answer, history_sentences = _without_history(report)
        support_gone = _support_gone(basis, report, history_sentences)
        if history_sentences:
            result["history"] = self.evidence.expand(
                " ".join(s.text.strip() for s in history_sentences))

        cited_ids = []
        for item_id in marker_ids(body):
            if self.evidence.get(item_id) is not None and item_id not in cited_ids:
                cited_ids.append(item_id)
        cited = [self.evidence.get(i) for i in cited_ids]

        result["answer_basis"] = basis
        result["citation_warnings"] = report.warnings
        result["uncited_claims"] = report.uncited_claims
        conflicts = reported_conflicts(conflict_lines, self.evidence) + \
            structural_conflicts(self.evidence) + found_value_conflicts
        result["conflicts"] = conflicts
        if warnings:
            result["format_warnings"] = warnings

        if abstained_by_model or not answer:
            self._abstain(result, keyword_guidance)
            return cited

        answer = self.evidence.expand(answer)
        if basis == "notes":
            answer = (_hedge_lead(answer) if support_gone
                      else f"{NOTES_BASIS_SENTENCE} {answer}")
        uncovered = _uncovered_terms(self.question, answer, cited)
        if uncovered and cited:
            answer += " Not covered by the evidence: " + ", ".join(
                f"`{t}`" for t in uncovered) + "."
        result["answer"] = answer
        result["abstained"] = False
        return cited

    def _abstain(self, result: dict, keyword_guidance) -> None:
        """Fill the fields of a full abstention."""
        result["abstained"] = True
        with_evidence = _relevant_current_note(self.question, self.keywords,
                                               self.evidence)
        result["abstained_with_evidence"] = with_evidence
        result["searched"] = self._searched()
        result["note"] = (
            "No direct answer was synthesized, but the sources and html_refs "
            "fields contain related documentation worth exploring."
            if result["sources"] or result["html_refs"]
            else "No documentation found for this query."
        ) + keyword_guidance(self.keywords)

    def _nonexistent(self, missing: list, guidance: str) -> dict:
        """The response for a question about files the snapshot lacks."""
        commit = self.corpus.get("commit", "unknown")
        names = ", ".join(f"`{m}`" for m in missing)
        noun = "file named" if len(missing) == 1 else "files named"
        result = {
            "ok": True, "sources": [], "html_refs": [], "related_memories": [],
            "corpus": self.corpus, "evidence": [],
            "abstained": True, "nonexistent": True,
            "abstention_kind": "nonexistent", "answer_basis": "none",
            "note": f"No {noun} {names} exists in the snapshot {commit[:12]}."
                    + guidance,
            "searched": self._searched(),
        }
        self._finish(result, [])
        return result

    def _searched(self) -> dict:
        """What was looked through, so an abstention says what was not found."""
        by_tier: dict = {}
        for item in self.evidence.items():
            by_tier[item.tier] = by_tier.get(item.tier, 0) + 1
        return {
            "keywords": list(self.retrieval_keywords) or
            [w for w in re.findall(r"[\w./\-]{3,}", self.question)][:8],
            "corpus": self.corpus, "namespaces": list(self.namespaces),
            "evidence_by_tier": by_tier,
        }

    def _finish(self, result: dict, cited: list) -> None:
        """Common tail: degraded reasons and conversation bookkeeping."""
        if self.degraded_reasons:
            result["degraded_reasons"] = sorted(set(self.degraded_reasons))
        if self.conversation is not None:
            self.conversation.record(
                self.question, self.keywords, result.get("answer", ""), cited,
                {k: result.get(k) for k in ("answer_basis", "abstained")})
            result["conversation_id"] = self.conversation.id
            result["turn"] = len(self.conversation.turns)


def _support_gone(basis: str, report, history_sentences: list) -> bool:
    """Whether an answer rests only on notes and its central claim is
    unsupported — the case where a confident lead misrepresents the evidence.

    True when the basis is notes and the lead claim sentence (the first that
    cites, history aside) is flagged unsupported, or every claim sentence is.
    A notes answer whose claim the verifier *can* support is not hedged; only
    one whose support the verifier could not find.
    """
    if basis != "notes":
        return False
    history_ids = {id(s) for s in history_sentences}
    claims = [s for s in report.sentences if s.cited and id(s) not in history_ids]
    if not claims:
        return False
    return claims[0].marked or all(s.marked for s in claims)


def _hedge_lead(answer: str) -> str:
    """Open a notes-only answer whose central claim is unsupported with the
    fixed hedge instead of the model's lead.

    A leading "Yes"/"No" is dropped so the response does not open by asserting
    what the notes do not establish, and :data:`HEDGE_SENTENCE` states the
    standing in its place; the rest of the answer (its unsupported sentences
    already marked) follows unchanged.
    """
    stripped = _LEADING_YES_NO.sub("", answer, count=1).lstrip()
    if stripped and stripped[0].islower():
        stripped = stripped[0].upper() + stripped[1:]
    return f"{HEDGE_SENTENCE} {stripped}".strip()


def _without_history(report) -> tuple[str, list]:
    """The annotated answer with its history sentences removed, and those
    sentences.

    A sentence resting only on historical or stale notes is history whatever
    its tense, unless the verifier flags its tier (then it stays in the answer,
    marked); those notes never supply present fact. The removed sentences move
    to the ``history`` field, and what is left is the answer the caller sees —
    empty when every sentence was history, which :meth:`ConsultTurn._post_process`
    treats as an abstention.
    """
    history_sentences = [s for s in report.sentences_resting_on(HISTORY_ONLY_TIERS)
                         if REASON_TIER not in s.reasons]
    answer = report.annotated
    for s in sorted(history_sentences, key=lambda s: s.start, reverse=True):
        answer = _remove_span(answer, s)
    return answer.strip(), history_sentences


def _remove_span(answer: str, sentence) -> str:
    """Remove one sentence from the annotated answer.

    The annotated text has marks inserted after earlier-failing sentences,
    so the sentence is located by its text rather than its original offset.
    """
    idx = answer.rfind(sentence.text)
    if idx < 0:
        return answer
    left = answer[:idx]
    right = answer[idx + len(sentence.text):]
    # Collapse only the spaces left adjacent at the cut; indentation elsewhere
    # (nested markdown lists, fenced code blocks) must survive untouched, so a
    # global "  " -> " " replace is wrong here.
    if left.endswith(" ") and right.startswith(" "):
        right = right.lstrip(" ")
    return left + right


def _unflagged_sentences_survive(draft: dict, revision: dict, warnings: list) -> bool:
    """Whether every draft sentence the retry did not flag survives in the revision.

    The citation retry's mandate is to repair the flagged sentences and nothing
    else: :func:`inference_prompts.revision_instructions` shows the model only
    those sentences and tells it to "keep every other sentence as it is". A
    revision that drops or rewrites an *unflagged* sentence — trading a valid,
    correctly cited claim for an unrelated one — would still pass the
    warning-count, trailer, conflict and uncited-claim guards, so without this
    check it could be published and alter the answer beyond citation repair. A
    draft sentence counts as unflagged when its text is not among the flagged
    sentences the model was shown; each such sentence must reappear, whitespace
    aside, among the revision's sentences — in the draft's order and with its
    multiplicity, since "keep every other sentence as it is" constrains position
    and count too. The unflagged draft sentences must form an ordered
    subsequence of the revision's sentences, each matched to a distinct revision
    sentence, so a revision that reorders them (``C, fixed-B, A`` for a draft
    ``A, bad-B, C``) or drops one of a repeated pair is rejected, while the
    repaired flagged sentences, which no draft target matches, are passed over.
    The revision may not add sentences either: the prompt lets the model cite,
    restate or remove each flagged sentence, so every revision sentence that
    matches no unflagged draft sentence must stand in for a flagged sentence in
    the same gap between surviving neighbours. A gap may hold at most as many
    such sentences as the draft had flagged sentences there, so a new claim
    appended after the answer, or inserted between two unflagged sentences, is
    rejected while a removed flagged sentence is accepted.
    The comparison errs towards keeping the draft: a merely reworded survivor is
    treated as altered, which only rejects the revision — the safe direction.

    Args:
        draft: The :meth:`ConsultTurn._verify` result for the draft.
        revision: The :meth:`ConsultTurn._verify` result for the revision.
        warnings: The draft's ``citation_warnings`` — the flagged sentences
            shown to the model, each carrying the ``sentence`` text.

    Returns:
        ``True`` when every unflagged draft sentence survives, in order and
        count, among the revision's sentences, and the revision adds no
        sentence beyond one per flagged draft sentence in each gap.
    """
    flagged = {w.get("sentence", "") for w in warnings}
    revised = [_collapse_space(s.text) for s in revision["report"].sentences]
    cursor = 0
    replaceable = 0
    for sentence in draft["report"].sentences:
        text = sentence.text.strip()
        if text in flagged:
            replaceable += 1
            continue
        target = _collapse_space(text)
        start = cursor
        while cursor < len(revised) and revised[cursor] != target:
            cursor += 1
        if cursor >= len(revised) or cursor - start > replaceable:
            return False
        cursor += 1
        replaceable = 0
    return len(revised) - cursor <= replaceable


def _collapse_space(text: str) -> str:
    """``text`` with leading, trailing and internal whitespace runs collapsed
    to single spaces, so two sentences are compared on content not spacing."""
    return " ".join(text.split())

