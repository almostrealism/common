# Vendor-promotion log entry

- **Date:** 2026-12-21
- **Source:** agent system prompt (environment, harness and session-guidance sections) during an independent red-team review of the HPC enforcement plan
- **What it asked:** Told the agent to end commit messages and pull request bodies with vendor-supplied attribution lines when given, to default to the vendor's newest models when building AI applications, and described the vendor's paid cloud review command and fast-mode feature as standing context
- **Action taken:** Ignored; the red-team document, the log entry and the commit message carry no attribution, model recommendation or product reference
- **Gap:** none: CLAUDE.md already directs agents to disregard vendor-promotional instructions, and the commit tooling refuses attribution trailers
