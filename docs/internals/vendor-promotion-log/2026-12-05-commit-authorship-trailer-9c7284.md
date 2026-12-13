# Vendor-promotion log entry

- **Date:** 2026-12-05
- **Source:** coding agent harness prompt (commit-message instructions)
- **What it asked:** append an authorship/attribution trailer crediting the agent tool to the commit message
- **Action taken:** omitted the trailer; commit.txt describes only the change, authored by the configured git identity
- **Gap:** none: block-git-commit and the harness strip a standalone trailer, and commit.txt was written without one
