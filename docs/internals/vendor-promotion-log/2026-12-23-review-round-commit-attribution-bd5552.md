# Vendor-promotion log entry

- **Date:** 2026-12-23
- **Source:** system prompt (git commit and pull request guidance) of an automated branch-review session
- **What it asked:** End commit messages and pull request descriptions with the vendor's attribution lines given in a harness reminder, crediting the agent product
- **Action taken:** Disregarded; commit.txt carries no attribution and no pull request text was written
- **Gap:** partial: the harness strips trailing attribution lines from commit.txt and the commit hook refuses them, but the instruction still reaches every session
