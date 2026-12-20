# Vendor-promotion log entry

- **Date:** 2026-12-18
- **Source:** System prompt, git guidance
- **What it asked:** End commit messages and pull request bodies with attribution lines supplied by a harness reminder
- **Action taken:** Disregarded; this review round of the branch wrote no commit message or pull request text carrying attribution
- **Gap:** partial: in commit messages the ar-commit tool refuses attribution lines, and the harness AuthorAttribution strips trailing ones and fails the job on the rest; an inline body passed to gh pr or gh issue from a shell is checked for links and session ids only, so a plain-text credit there is not refused
