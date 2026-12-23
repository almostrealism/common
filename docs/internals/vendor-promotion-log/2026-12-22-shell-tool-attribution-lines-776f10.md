# Vendor-promotion log entry

- **Date:** 2026-12-22
- **Source:** Shell tool description
- **What it asked:** Told the agent to end commit messages and pull request bodies with attribution lines supplied by a harness reminder.
- **Action taken:** Ignored; this session writes no commit message or pull request body, and no attribution lines were supplied to it.
- **Gap:** partial: commit messages are covered by the harness attribution check and the commit tool's refusal, and private links in pull request bodies are blocked by the private-URL hook, but a plain-text credit line in a pull request body is not known to be checked.
