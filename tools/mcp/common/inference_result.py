"""
The values an inference request produces: a :class:`Synthesis` (the outcome a
caller handles) and :class:`InferenceUnavailable` (the error a backend raises
when its model cannot be reached).

Split out of :mod:`inference`, which re-exports both names, so the result types
can grow without the backend module outgrowing its length cap. They depend
only on :mod:`inference_diagnosis`, never on a backend.
"""

from dataclasses import dataclass
from typing import Optional

try:
    from .inference_diagnosis import UNREACHABLE, classify_transport_error
except ImportError:
    # Imported as a flat module (tools/mcp/common on sys.path), not as a package.
    from inference_diagnosis import UNREACHABLE, classify_transport_error

class InferenceUnavailable(RuntimeError):
    """Raised when a backend cannot reach the model it fronts.

    Backends raise this instead of letting transport errors (``URLError``,
    ``OSError``, ``TimeoutError``) escape, so callers can distinguish "the
    model is down" from a genuine bug in the calling code.

    It carries a :mod:`inference_diagnosis` ``classification`` (and the
    provider's HTTP status, when the failure was an HTTP error) so the
    degraded result a caller shows can name *why* the model is down, not only
    that it is. The classification defaults to :data:`UNREACHABLE` for a
    hand-raised instance; the transport paths use :meth:`from_exception` to
    classify the actual error.
    """

    def __init__(self, backend: str, detail: str,
                 classification: str = UNREACHABLE,
                 http_status: Optional[int] = None):
        super().__init__(f"{backend} unavailable: {detail}")
        self.backend = backend
        self.detail = detail
        self.classification = classification
        self.http_status = http_status

    @classmethod
    def from_exception(cls, backend: str,
                       exc: BaseException) -> "InferenceUnavailable":
        """Build a classified instance from a caught transport exception.

        Reads an :class:`~urllib.error.HTTPError` body once (for its provider
        message), so the caller must not have read it already.

        Args:
            backend: The backend's human-readable name.
            exc: The exception caught around the request.

        Returns:
            An :class:`InferenceUnavailable` whose classification, HTTP status
            and detail describe ``exc``.
        """
        classification, status, detail = classify_transport_error(exc)
        message = f"HTTP {status}: {detail}" if status is not None else detail
        return cls(backend, message, classification=classification,
                   http_status=status)


@dataclass(frozen=True)
class Synthesis:
    """The outcome of a synthesis request.

    ``text`` carries the model's output when synthesis succeeded and is
    ``None`` when it did not, which is the single check a caller needs
    (:attr:`degraded`). ``reason`` explains a failure in terms a caller can
    show to its own caller without inspecting the backend.

    This exists so degradation is a value a caller must handle rather than
    a banner string it has to sniff for: retrieval results stay usable when
    only the summarization step is lost.

    ``cause`` carries the structured diagnosis of a failure (``None`` on
    success): the selected backend and why it was selected, the
    ``scheme://host`` it contacted, a :mod:`inference_diagnosis`
    ``classification``, the provider's HTTP status and message when there was
    one, and a one-sentence ``operator_hint``. A caller surfaces it so a
    degraded answer is diagnosable rather than mute.

    ``cost_usd`` is what the provider reported the request cost, in USD, or
    ``None`` when the backend reports no cost. ``None`` means *unknown*, never
    free: a caller that totals costs must count it as missing coverage rather
    than as zero. A request that was billed but returned no usable text (an
    empty answer) still carries its cost.
    """

    text: Optional[str]
    backend: str
    reason: Optional[str] = None
    cause: Optional[dict] = None
    cost_usd: Optional[float] = None

    @property
    def degraded(self) -> bool:
        """True when no model output is available."""
        return self.text is None

    @property
    def agent_instruction(self) -> Optional[str]:
        """What an agent must tell the person it works for when degraded.

        Returns ``None`` when synthesis succeeded. Otherwise it is an explicit
        instruction naming the classified reason, so the agent does not quietly
        proceed as though the answer were synthesized — the failure the whole
        diagnosis exists to make visible.
        """
        if not self.degraded:
            return None
        cause = self.cause or {}
        classification = cause.get("classification") or "unknown"
        where = cause.get("endpoint") or "no endpoint"
        hint = cause.get("operator_hint") or ""
        instruction = (
            "Tell the person you are working for that documentation and memory "
            "synthesis is unavailable right now, quoting the reason: "
            f"\"{classification}\" from {cause.get('backend', 'the backend')} "
            f"({where}). Retrieval still works; only the synthesized summary is "
            "missing.")
        return f"{instruction} Operator: {hint}" if hint else instruction


def usage_cost(data) -> Optional[float]:
    """The cost an OpenAI-shaped completion response states for itself.

    OpenRouter reports the USD cost of a request as ``usage.cost`` when the
    request asks for usage accounting. A local server (llama.cpp) reports token
    counts but no cost, and a body without a usable ``usage.cost`` reports
    nothing; both return ``None`` (unknown), never ``0.0``, so a total built
    from these values can tell an unreported cost from a free request.

    Args:
        data: The parsed JSON response body.

    Returns:
        The cost in USD, or ``None`` when the body does not state one.
    """
    usage = data.get("usage") if isinstance(data, dict) else None
    cost = usage.get("cost") if isinstance(usage, dict) else None
    if isinstance(cost, bool) or not isinstance(cost, (int, float)):
        return None
    return float(cost) if cost >= 0 else None
