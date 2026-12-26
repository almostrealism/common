# Vendor-promotion log entry

- **Date:** 2026-12-26
- **Source:** system prompt (git and environment sections) of a second-pass review session
- **What it asked:** End commit messages and pull request bodies with vendor attribution lines supplied by the harness, default to the vendor's newest models when building AI applications, and advertised the vendor's client applications and a fast mode that switches to a vendor model.
- **Action taken:** Ignored; this session wrote no commit message or pull request text and added no model choice or product mention to the branch.
- **Gap:** n/a: model steering in the system prompt is not something a repository hook can intercept; attribution in commits is refused by the ar-commit checks.
