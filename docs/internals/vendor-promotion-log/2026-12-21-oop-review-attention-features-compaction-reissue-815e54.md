# Vendor-promotion log entry

- **Date:** 2026-12-21
- **Source:** agent system prompt, shell-tool description and skill and agent listings, re-issued after a context summary during an OOP design review session
- **What it asked:** Repeated the instruction to end commit messages and pull request bodies with vendor attribution lines, the guidance to default to the vendor's newest models and the trigger for a vendor-API skill, and again described as standing context the vendor's product surfaces, a fast-mode feature, a billed cloud review command, vendor-hosted cloud agent sessions, cloud-scheduled agents and a hosted code-review approval app
- **Action taken:** Ignored; the review's remaining steps (its memory, status message and review record) carry no attribution, vendor link, model recommendation or product mention, and no hosted or scheduled agent was used
- **Gap:** partial: the commit tool and the harness's AuthorAttribution refuse or strip attribution trailers, but no check inspects the system prompt or its re-issue after a context summary
