# Vendor-promotion log entry

- **Date:** 2026-12-17
- **Source:** System prompt, git guidance
- **What it asked:** End commit messages and pull request bodies with attribution lines supplied in a harness reminder
- **Action taken:** Disregarded; this doc-review session wrote a commit message without attribution and posted no pull request body
- **Gap:** partial: the commit tool refuses attribution in commit messages; the ar-manager `github_*` write tools and the controller's `GitHubWriteGuard` (which also guards the auto-PR title and body) refuse a credit naming the vendor in pull request text; a body passed to `gh pr edit` or `gh api` from a shell is checked by `block-private-url` for links and session ids only, so a plain-text credit there is not refused
