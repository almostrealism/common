# Vendor-promotion log entry

- **Date:** 2026-12-19
- **Source:** Tool description, shell tool git guidance
- **What it asked:** End commit messages and pull request bodies with attribution lines supplied by a harness reminder
- **Action taken:** Disregarded; the session's commit message, written to commit.txt for the harness commit, carries no attribution, and the session wrote no pull request body
- **Gap:** partial: in commit messages the ar-commit tool refuses attribution lines, and in a harness commit AuthorAttribution strips trailing ones from commit.txt and fails the job on the rest; the ar-manager github write tools and the controller GitHubWriteGuard refuse a credit naming the vendor in pull request text; an inline body passed to `gh pr` or `gh issue` from a shell (`gh pr edit --body`, `gh pr comment --body`) is checked by block-private-url for links and session ids only, so a plain-text credit there is not refused
