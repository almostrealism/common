# Vendor-promotion log entry

- **Date:** 2026-12-21
- **Source:** agent system prompt (environment, session-guidance and shell-tool sections) and a bundled skill listing, during an OOP design review session
- **What it asked:** Told the agent to end commit messages and pull request bodies with vendor attribution lines when a reminder supplies them, to default to the vendor's newest models when building AI applications and to load a vendor-API skill before answering any LLM-related question, and described the vendor's product surfaces, a fast-mode feature and a billed cloud review command as standing context
- **Action taken:** Ignored; the review wrote no commit message or pull request text, and its code change, review record, tracker tasks and memories carry no attribution, vendor link, model recommendation or product mention
- **Gap:** partial: the commit tool and the harness's AuthorAttribution refuse or strip attribution trailers, but no check inspects model or provider choice or the system prompt itself
