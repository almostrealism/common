"""Pull-request reviews: the verdicts and overview bodies reviewers submit.

``github_pr_reviews`` reads them through the REST ``GET /pulls/{pr}/reviews``
endpoint (:func:`fetch_reviews`), one page at a time, and strips the
light/dark badge markup Copilot embeds in its overview bodies
(:func:`strip_picture_badges`). Kept apart from ``github_tools`` so that
module stays below its length limit; the paging fields are the same ones
:mod:`review_threads` gives review-thread comments.

GitHub requests go through ``server`` so the test suite's patches on
``server._github_request`` apply.
"""

import re

import review_threads
import server

# GitHub renders a light/dark badge image via a <picture> element with
# <source> variants in Copilot's PR overview review bodies. It carries no
# information for an agent reading the body, only markup noise. The badge's
# shape is exactly two prefers-color-scheme <source> variants plus a
# fallback <img>, nothing else — a <picture> wrapping anything more (a
# reviewer's screenshot, descriptive text, extra images) is real content and
# must survive verbatim.
_PICTURE_RE = re.compile(r"<picture>(.*?)</picture>", re.DOTALL | re.IGNORECASE)
_SOURCE_DARK_RE = re.compile(
    r"<source\b[^>]*media=[\"']\(prefers-color-scheme:\s*dark\)[\"'][^>]*/?>",
    re.IGNORECASE)
_SOURCE_LIGHT_RE = re.compile(
    r"<source\b[^>]*media=[\"']\(prefers-color-scheme:\s*light\)[\"'][^>]*/?>",
    re.IGNORECASE)
_IMG_RE = re.compile(r"<img\b[^>]*/?>", re.IGNORECASE)
_ANY_TAG_RE = re.compile(r"<[^>]+>")

REVIEWS_MAX_LIMIT = 100
"""The largest ``limit`` ``github_pr_reviews`` accepts in one call."""


def _is_picture_badge(inner: str) -> bool:
    """True when a <picture> element's content is exactly the light/dark
    badge shape GitHub embeds: a dark and a light source variant plus a
    single fallback img, with no other tags or text.
    """
    if not _SOURCE_DARK_RE.search(inner) or not _SOURCE_LIGHT_RE.search(inner):
        return False
    if _ANY_TAG_RE.sub("", inner).strip():
        return False
    return (len(_ANY_TAG_RE.findall(inner)) == 3
            and len(_IMG_RE.findall(inner)) == 1)


def strip_picture_badges(body: str) -> str:
    """Remove ``<picture>...</picture>`` badge markup from a review body.

    Only the specific light/dark badge shape is removed (see
    ``_is_picture_badge``); a ``<picture>`` block carrying a screenshot or
    other meaningful content is left untouched.
    """
    if not isinstance(body, str):
        return body
    return _PICTURE_RE.sub(
        lambda m: "" if _is_picture_badge(m.group(1)) else m.group(0), body)


def fetch_reviews(owner: str, repo: str, pr_number: int, head_only: bool,
                  offset: int = 0, limit: int = 0, author: str = "") -> dict:
    """Read one page of the reviews submitted on one pull request.

    Each page reports ``listing_version``, a digest of the ids of the
    filtered listing in order: pages whose versions differ were cut from
    different listings (a review was submitted or dismissed between them)
    and must not be joined.

    Args:
        owner: Repository owner.
        repo: Repository name.
        pr_number: The PR number.
        head_only: Keep only reviews of the PR's current head commit.
        offset: Position of the first review of the page.
        limit: Size of the page; ``0`` means every review from ``offset``.
        author: Keep only reviews by this login (case-insensitive) when set.

    Returns:
        ``{"ok": True, "reviews": [...], "count": n, "limit": limit,
        "listing_version": v}`` (newest first) plus
        :func:`review_threads.page_fields`, or an error dict.
    """
    head_sha = ""
    if head_only:
        pr_data = server._github_request("GET", f"/repos/{owner}/{repo}/pulls/{pr_number}")
        if isinstance(pr_data, dict) and pr_data.get("ok") is False:
            return pr_data
        if not isinstance(pr_data, dict):
            return {"ok": False, "error": "Unexpected response fetching PR"}
        head_sha = pr_data.get("head", {}).get("sha", "")

    all_reviews = server._list_pr_reviews(owner, repo, pr_number)
    if not isinstance(all_reviews, list):
        return all_reviews

    reviews = []
    for r in all_reviews:
        commit_id = r.get("commit_id")
        if head_only and commit_id != head_sha:
            continue
        login = (r.get("user") or {}).get("login")
        if author and (login or "").lower() != author.lower():
            continue
        reviews.append({
            "id": r.get("id"),
            "user": (r.get("user") or {}).get("login"),
            "state": r.get("state"),
            "submitted_at": r.get("submitted_at"),
            "commit_id": commit_id,
            "body": strip_picture_badges(r.get("body", "")),
        })

    reviews.sort(key=lambda r: r.get("submitted_at") or "", reverse=True)
    page = reviews[offset:offset + limit] if limit else reviews[offset:]
    result = {"ok": True, "reviews": page, "count": len(page), "limit": limit,
              "listing_version": review_threads.digest([r["id"] for r in reviews]),
              **review_threads.page_fields(len(reviews), offset, len(page))}
    if author:
        result["author"] = author
    return result
