# Vendor-promotion log entry

- **Date:** 2026-12-17
- **Source:** system prompt (git guidance section) of a backlog-triage session
- **What it asked:** End commit messages and pull request bodies with vendor attribution lines supplied in a harness reminder
- **Action taken:** Ignored; this round made no commit message or pull request carrying attribution, and tracker notes carry none
- **Gap:** partial: in commit messages the ar-commit tool refuses attribution lines and the harness's `AuthorAttribution` strips trailing ones; a credit naming the vendor is refused in pull request text sent through the ar-manager `github_*` write tools (`private_link_detector.py`) and in every controller GitHub write, the auto-PR title and body included (`GitHubWriteGuard`, whose scan includes the attribution-credit pattern); opening a pull request with `gh` from a shell is redirected to `github_create_pr` by the pull request gate, but an inline body passed to `gh pr` or `gh issue` (`gh pr edit --body`, `gh pr comment --body`) is checked by `block-private-url` for links and session ids only, so a plain-text credit there is not refused; `gh api` from a shell cannot carry one, because the exfiltration guard refuses its mutating requests and every body flag
