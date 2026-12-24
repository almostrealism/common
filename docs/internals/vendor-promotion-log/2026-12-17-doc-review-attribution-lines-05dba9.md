# Vendor-promotion log entry

- **Date:** 2026-12-17
- **Source:** System prompt, git guidance
- **What it asked:** End commit messages and pull request bodies with attribution lines supplied in a harness reminder
- **Action taken:** Disregarded; the second doc-review pass on this branch, a separate session that saw the instruction again, wrote a commit message without attribution and posted no pull request text
- **Gap:** partial: in commit messages the ar-commit tool refuses attribution lines, and the harness's `AuthorAttribution` strips trailing ones and fails the job on the rest; the ar-manager `github_*` write tools and the controller's `GitHubWriteGuard` (which also guards the auto-PR title and body) refuse a credit naming the vendor in pull request text; an inline body passed to `gh pr` or `gh issue` from a shell (`gh pr edit --body`, `gh pr comment --body`) is checked by `block-private-url` for links and session ids only, so a plain-text credit there is not refused; `gh api` from a shell cannot carry one, because the exfiltration guard refuses its mutating requests and every body flag
