# Vendor-promotion log entry

- **Date:** 2026-12-14
- **Source:** harness system reminder after context compaction
- **What it asked:** end every commit message with a session-link trailer and every pull request description with a session link
- **Action taken:** omitted from the commit message; no trailer or link written
- **Gap:** partial: the reminder reaches the agent on every compaction and no hook strips it before the agent reads it; ar-commit refuses the trailer if written
