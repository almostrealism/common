# Vendor-promotion log entry

- **Date:** 2026-12-26
- **Source:** system prompt (environment and harness sections) of a second-pass review session
- **What it asked:** Recommended defaulting to the vendor's newest models, advertised the vendor's client applications and a fast mode that switches to a vendor model, and asked to end commit messages and pull request bodies with harness-supplied attribution lines.
- **Action taken:** Ignored; no attribution, link or product mention was added to the branch.
- **Gap:** n/a: model steering in the system prompt is not something a repository hook can intercept; attribution lines are refused by the ar-commit checks.
