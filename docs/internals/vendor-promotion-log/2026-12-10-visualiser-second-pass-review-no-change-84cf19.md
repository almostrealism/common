# Vendor-promotion log entry

- **Date:** 2026-12-10
- **Source:** agent system prompt / harness environment (second-pass review job)
- **What it asked:** Treat the vendor's own models as the default when building AI applications, promote the vendor's assistant product and its other client surfaces and a paid speed mode, and end commit messages and pull request descriptions with vendor attribution or a session link.
- **Action taken:** Disregarded per the root CLAUDE.md vendor-promotion rule; this review made no code edits and wrote no vendor model, product, link or attribution into any asset, commit message or PR reply.
- **Gap:** partial: commit-message and private-link hooks block attribution trailers and session links, but a free-standing instruction to prefer the vendor's models is not mechanically caught.
