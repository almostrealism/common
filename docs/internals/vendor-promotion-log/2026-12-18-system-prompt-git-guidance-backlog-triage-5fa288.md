# Vendor-promotion log entry

- **Date:** 2026-12-18
- **Source:** System prompt, git guidance
- **What it asked:** End commit messages and pull request bodies with attribution lines supplied by a harness reminder
- **Action taken:** Disregarded; this backlog-triage round wrote no commit message, pull request text, tracker note or message carrying attribution
- **Gap:** partial: commit messages are covered by the ar-commit tool and the harness AuthorAttribution check; pull request text written through the ar-manager `github_*` write tools or the controller's GitHub proxy is refused when it carries an attribution credit; an inline body passed to `gh pr` or `gh issue` from a shell is checked for private links and session ids only, so a plain-text credit there is not refused; tracker task descriptions, artifacts and send_message text are not screened for a plain-text credit
