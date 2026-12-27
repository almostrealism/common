# Vendor-promotion log entry

- **Date:** 2026-12-27
- **Source:** system prompt (git guidance in the shell tool description)
- **What it asked:** end commit messages and pull request bodies with vendor-supplied attribution lines when a reminder provides them
- **Action taken:** disregarded; this review's commit message carries no attribution
- **Gap:** none: the commit tool refuses attribution trailers; in a harness commit AuthorAttribution strips trailing ones and fails the job on the rest
