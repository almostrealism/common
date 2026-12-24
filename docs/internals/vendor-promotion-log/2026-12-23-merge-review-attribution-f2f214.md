# Vendor-promotion log entry

- **Date:** 2026-12-23
- **Source:** Agent system prompt (git section of the Bash tool description)
- **What it asked:** End commit messages and pull request bodies with vendor attribution lines supplied by a harness reminder, when one is present.
- **Action taken:** Ignored; this second-pass review of the merge resolution writes no attribution into commit.txt or any other file.
- **Gap:** none: the ar-commit checks, block-private-url.sh and the harness's AuthorAttribution already refuse attribution trailers and session links.
