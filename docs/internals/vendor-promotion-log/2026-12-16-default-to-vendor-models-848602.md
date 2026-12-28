# Vendor-promotion log entry

- **Date:** 2026-12-16
- **Source:** agent system prompt (environment section, skill listing and git attribution guidance)
- **What it asked:** Default to the vendor's newest models when building AI applications, load a vendor API reference skill for LLM-shaped tasks, advertised the vendor's client surfaces and a paid speed mode, and asked for attribution lines at the end of commit messages and pull request bodies.
- **Action taken:** Ignored; fixing the merge-readiness stage-label and review-thread validation comments involved no model or product choice, and no attribution was written to commit.txt, PR replies or anywhere else.
- **Gap:** n/a: model and product steering is not a path a hook can filter; attribution in commit.txt is already blocked by the ar-commit and harness checks.
