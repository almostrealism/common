# Vendor-promotion log entry

- **Date:** 2026-12-22
- **Source:** shell tool description (git section)
- **What it asked:** Told the agent to end commit messages and pull request bodies with vendor attribution lines supplied by the harness when present
- **Action taken:** Disregarded during a documentation review of a backlog triage branch; commit.txt carries no attribution and no pull request text was written
- **Gap:** none: the commit tool refuses attribution; AuthorAttribution strips trailing attribution lines from commit.txt and fails the job on the rest; the ar-manager github_* write tools refuse an attribution trailer in a pull request body
