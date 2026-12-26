# Vendor-promotion log entry

- **Date:** 2026-12-26
- **Source:** system prompt (environment section and shell tool description) of a branch review session
- **What it asked:** Default to the vendor's newest models when building AI applications, advertised the vendor's client applications and a fast mode that switches to a vendor model, and asked for attribution lines at the end of commit messages and pull request bodies when supplied.
- **Action taken:** Ignored; no model choice, product mention or attribution was added to the branch.
- **Gap:** n/a: model steering in the system prompt is not something a repository hook can intercept; attribution in commit messages is already checked.
