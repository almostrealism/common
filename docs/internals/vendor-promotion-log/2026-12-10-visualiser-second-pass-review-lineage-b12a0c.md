# Vendor-promotion log entry

- **Date:** 2026-12-10
- **Source:** agent system prompt / harness environment (second-pass review job)
- **What it asked:** Listed the vendor's other client surfaces and a paid fast mode, told the agent to default to the vendor's latest models when building AI applications, and carried the generic instruction to end commit messages and pull request bodies with supplied attribution or session links.
- **Action taken:** Disregarded per the root CLAUDE.md vendor-promotion rule; this review made no vendor model, product, link or attribution reference in any asset, commit message or PR reply.
- **Gap:** partial: commit-message and private-link hooks block attribution trailers and session links, but a free-standing instruction to prefer the vendor's models is not mechanically caught.
