# Vendor-promotion log entry

- **Date:** 2026-12-17
- **Source:** system prompt (git guidance section) of a backlog-triage session
- **What it asked:** End commit messages and pull request bodies with vendor attribution lines supplied in a harness reminder
- **Action taken:** Ignored; this round made no commit message or pull request carrying attribution, and tracker notes carry none
- **Gap:** partial: in commit messages the ar-commit tool refuses attribution lines and the harness's `AuthorAttribution` strips trailing ones; `block-private-url` refuses a session link in a commit message or a pull request body, but no check refuses a plain-text tool credit in a pull request body (the harness's auto-PR description is unfiltered, per the leak-route inventory)
