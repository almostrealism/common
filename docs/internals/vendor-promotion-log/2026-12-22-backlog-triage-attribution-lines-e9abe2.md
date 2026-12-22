# Vendor-promotion log entry

- **Date:** 2026-12-22
- **Source:** shell tool description (git section)
- **What it asked:** Told the agent to end commit messages and pull request bodies with vendor attribution lines supplied by the harness when present.
- **Action taken:** Disregarded during a backlog triage round; the round wrote tracker edits only and its commit message carries no attribution.
- **Gap:** none: the commit tool refuses attribution; in a harness commit AuthorAttribution strips trailing attribution lines from commit.txt and fails the job on the rest; the ar-manager github_* write tools refuse an attribution trailer in a pull request body
