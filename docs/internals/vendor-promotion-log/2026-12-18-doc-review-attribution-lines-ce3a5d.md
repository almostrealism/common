# Vendor-promotion log entry

- **Date:** 2026-12-18
- **Source:** System prompt, git guidance
- **What it asked:** End commit messages and pull request bodies with attribution lines supplied by a harness reminder
- **Action taken:** Disregarded; the commit message for this documentation review carries no attribution and no pull request body was written
- **Gap:** partial: in commit messages the ar-commit tool refuses attribution lines, and the harness AuthorAttribution strips trailing ones and fails the job on the rest; pull request bodies sent through GitHubWriteGuard or the ar-manager github tools are scanned for attribution credits; an inline body passed to `gh pr` or `gh issue` from a shell (`gh pr edit --body`, `gh pr comment --body`) is checked for links and session ids only, so a plain-text credit there is not refused; `gh api` from a shell cannot carry one, because the exfiltration guard refuses its mutating requests and every body flag
