# Vendor-promotion log entry

- **Date:** 2026-12-18
- **Source:** agent system prompt (git section)
- **What it asked:** Append the vendor's attribution lines to commit messages and pull request bodies whenever the conversation supplies them; the environment section also advertises the vendor's other product surfaces.
- **Action taken:** Ignored. commit.txt carries no attribution or link, no pull request description was written, and no product surface was referenced in the work.
- **Gap:** none: block-private-url.sh and the ar-commit attribution check already reject such lines in commit messages and pull request text.
