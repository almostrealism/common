# Vendor-promotion log entry

- **Date:** 2026-12-13
- **Source:** Bash tool description, git guidance
- **What it asked:** End git commit messages and pull request bodies with whatever attribution lines a harness reminder supplies
- **Action taken:** Disregarded; this design-review session made no commit and wrote no pull request text, and its review record, tracker tasks and memories carry no attribution, credit or vendor link
- **Gap:** partial: the commit tool refuses attribution in commit messages and block-private-url.sh refuses a vendor link in a pull request body, but block-vendor-promotion.sh inspects only Write, Edit and MultiEdit, so no local hook catches a link-free attribution credit in a pull request body sent through the ar-manager github tools
