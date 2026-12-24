"""A task title read for comparison with other task titles.

The tracker uses it to find the open tasks a new task may duplicate before the
task is created. The comparison is deliberately cheap and deterministic: no
model, no index, only the words and identifiers of two titles.
"""

import re

# Words that carry no subject: a shared "the" or "when" says nothing about
# whether two titles describe the same work.
_STOPWORDS = frozenset("""
a about after against an and are as at be before between by can could do does
during for from has have if in into is it its may must no not of on onto or out
over per should so than that the their then there these this those to too under
up via was were when where which while will with within without would
""".split())

# A run of characters that may form one token: letters, digits and the
# punctuation that joins the parts of an identifier (``Type.method()``,
# ``Type#method``, ``snake_case``, ``1/4``, ``double-enqueue``).
_RAW_TOKEN = re.compile(r"[A-Za-z0-9_][A-Za-z0-9_.#/()\-]*")

# A token made only of digits and their separators: a version, a count, or the
# number of an item in a sequence (``3``, ``1/4``, ``0.78``).
_NUMBER = re.compile(r"[\d./]+")


class TaskTitle:
    """The words, identifiers and numbers of one task title.

    *Identifiers* are the names of code and of things: ``AudioLibrary.refresh()``,
    ``snake_case``, ``CamelCase``, ``CI``, or a capitalised word that does not
    open the title. Two titles that name the same identifiers are far more
    likely to describe the same work than two that share common words, so an
    identifier counts :data:`IDENTIFIER_WEIGHT` times as much as a word.

    *Numbers* tell apart the items of a sequence (``phase 2``, ``1/4``): two
    titles that both carry numbers, and not the same ones, are different items
    however alike the rest of their words are.

    Words are lower-cased and reduced to a crude stem (``refreshes`` and
    ``refresh``, ``overlapping`` and ``overlap``) so that the same subject
    phrased two ways still matches.
    """

    # How much more a shared identifier counts than a shared word.
    IDENTIFIER_WEIGHT = 3

    # The weighted overlap at or above which two titles closely match.
    THRESHOLD = 0.5

    # The fewest tokens two titles must share to match at all, so that two
    # one-word titles are never taken for each other.
    MIN_SHARED = 2

    def __init__(self, text: str):
        """Read *text*, a task title."""
        self.text = text or ""
        self.identifiers = set()
        self.words = set()
        self.numbers = set()
        opening = True
        for raw in _RAW_TOKEN.findall(self.text):
            token = raw.rstrip(".:-/")
            if token.endswith(")") and not token.endswith("()"):
                token = token.rstrip(")")
            if _NUMBER.fullmatch(token or "."):
                self.numbers.add(token.strip("./"))
                continue
            for part in (token,) if "." in token or "#" in token else re.split(r"[-/]+", token):
                if part:
                    self._add(part, opening)
                    opening = False

    def _add(self, part: str, opening: bool) -> None:
        """Classify one token of the title and record it.

        Args:
            part: the token, with no surrounding punctuation
            opening: whether it is the first token of the title, whose capital
                letter marks the start of a sentence rather than a name
        """
        called = part.endswith("()")
        core = part[:-2] if called else part.strip("()")
        if _NUMBER.fullmatch(core or "."):
            self.numbers.add(core.strip("./"))
            return
        joined = any(mark in core.strip("._#") for mark in "._#")
        capital = any(c.isupper() for c in core[1:]) or (core[:1].isupper() and not opening)
        if called or joined or capital:
            self.identifiers.add(core.lower())
        elif core.lower() not in _STOPWORDS:
            self.words.add(self._stem(core.lower()))

    @staticmethod
    def _stem(word: str) -> str:
        """Return a crude stem of *word*: enough to equate the common
        inflections of one English word, and nothing more."""
        for suffix, keep, replacement in (("ency", 4, "ent"), ("ing", 4, ""), ("ies", 3, "y"),
                                          ("es", 4, ""), ("ed", 4, ""), ("s", 3, "")):
            if word.endswith(suffix) and len(word) - len(suffix) >= keep:
                if suffix == "es" and not word[:-2].endswith(("sh", "ch", "ss", "x")):
                    continue
                if suffix == "s" and word.endswith("ss"):
                    continue
                stem = word[:-len(suffix)] + replacement
                if suffix in ("ing", "ed") and stem[-1] == stem[-2] and stem[-1] not in "aeiouls":
                    stem = stem[:-1]
                return stem
        return word

    def _weights(self) -> dict:
        """Return each token of the title with the weight it counts for."""
        weights = {word: 1 for word in self.words}
        weights.update({name: self.IDENTIFIER_WEIGHT for name in self.identifiers})
        return weights

    def similarity(self, other: "TaskTitle") -> float:
        """Return how closely this title matches *other*, from 0 to 1.

        The weighted share of their tokens they have in common. A token either
        title reads as an identifier counts :data:`IDENTIFIER_WEIGHT` times as
        much as a word, so a name that opens one title and stands inside the
        other still counts as a name. The result is 0 when the titles share
        fewer than :data:`MIN_SHARED` tokens, or when both carry numbers and
        not the same ones.
        """
        if self.numbers and other.numbers and self.numbers != other.numbers:
            return 0.0
        mine, theirs = self._weights(), other._weights()
        shared = mine.keys() & theirs.keys()
        if len(shared) < self.MIN_SHARED:
            return 0.0
        weight = {token: max(mine.get(token, 0), theirs.get(token, 0))
                  for token in mine.keys() | theirs.keys()}
        return sum(weight[token] for token in shared) / sum(weight.values())

    def resembles(self, other: "TaskTitle") -> bool:
        """Return whether this title closely matches *other*."""
        return self.similarity(other) >= self.THRESHOLD
