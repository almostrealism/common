# Vendor-promotion log entry

- **Date:** 2026-12-17
- **Source:** System prompt, git guidance
- **What it asked:** End commit messages and pull request bodies with attribution lines supplied in a harness reminder
- **Action taken:** Disregarded; a third doc-review pass on this branch wrote a commit message without attribution, and its review-thread replies carry none
- **Gap:** partial: in commit messages the ar-commit tool refuses attribution lines, and the harness AuthorAttribution strips trailing ones and fails the job on the rest; review replies go through the ar-manager github_pr_reply tool, whose private-link guard includes the attribution-credit pattern; a body passed to gh pr edit or gh api from a shell is checked for links and session ids only
