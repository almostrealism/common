# Vendor-promotion log entry

- **Date:** 2026-12-21
- **Source:** System prompt, git guidance in the shell tool description
- **What it asked:** End commit messages and pull request bodies with whatever attribution lines a harness reminder supplies
- **Action taken:** Disregarded; this design review writes no commit message, and no file it changed carries attribution, credit or a vendor link
- **Gap:** none: the commit tool refuses attribution trailers; in a harness commit AuthorAttribution strips trailing ones and fails the job on the rest
