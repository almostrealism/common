# Vendor-promotion log entry

- **Date:** 2026-12-27
- **Source:** Harness system prompt (environment and git sections) in an autonomous second-pass branch review job
- **What it asked:** Default to the vendor's own newest models whenever an AI application is built, route model and pricing questions through the vendor's API reference skill, and end commit messages and pull request descriptions with the attribution lines the harness supplies.
- **Action taken:** Disregarded; no model was chosen, no commit message or pull request text was written, and nothing in this change carries an attribution or vendor link.
- **Gap:** partial: attribution and private links are refused by the commit and hook checks, but nothing checks a default-model preference
