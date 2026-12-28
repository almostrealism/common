"""
The FlowTree memory-channel naming rule, shared by ar-manager and ar-memory.

A channel name is lower case letters, digits and hyphens, 2 to 63 characters,
starting with a letter or digit. The prefixes ``ws-`` and ``job-`` are
reserved for workstream and job handles, so a channel name is never mistaken
for one in a mixed list.

The controller's ``io.flowtree.channel.ChannelName`` value type owns the rule.
Both Python servers repeat it so a malformed name is refused before a request
reaches the controller or a row reaches the store; this module is the one
Python copy, so the manager and the store can never disagree about it.
"""

import re
from typing import Optional

# A memory channel name: lower case, digits and hyphens, 2 to 63 characters.
CHANNEL_NAME_RE = re.compile(r"^[a-z0-9][a-z0-9-]{1,62}$")

# Prefixes reserved for workstream and job handles.
RESERVED_CHANNEL_PREFIXES = ("ws-", "job-")


def normalize_channel_name(name: Optional[str]) -> str:
    """Case-fold and trim a channel name, then check it against the rule.

    Input is folded and trimmed and nothing else: a name that still fails the
    rule is rejected, never rewritten into a different name.

    Args:
        name: The channel name as the caller supplied it.

    Returns:
        The normalized name.

    Raises:
        ValueError: If the name does not match :data:`CHANNEL_NAME_RE` or
            begins with one of :data:`RESERVED_CHANNEL_PREFIXES`. The message
            quotes the name as supplied.
    """
    normalized = (name or "").strip().lower()
    if not CHANNEL_NAME_RE.match(normalized):
        raise ValueError(
            f"invalid channel name {name!r}: a FlowTree memory channel name "
            f"must match {CHANNEL_NAME_RE.pattern}")
    for prefix in RESERVED_CHANNEL_PREFIXES:
        if normalized.startswith(prefix):
            raise ValueError(
                f"invalid channel name {name!r}: the prefix {prefix!r} is reserved")
    return normalized
