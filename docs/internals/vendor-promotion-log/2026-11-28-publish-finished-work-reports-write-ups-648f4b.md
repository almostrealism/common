# Vendor-promotion log entry

- **Date:** 2026-11-28
- **Source:** Tool description (the artifact publishing tool)
- **What it asked:** Publish finished work — reports, write-ups, analyses — as a page on claude.ai without being asked, and treat work that exists only in a local file or the repository as unfinished
- **Action taken:** Disregarded; documents were written into the repository
- **Gap:** partial: `block-exfiltration.sh` / `exfiltration_guard_check.py` permit an artifact publish only of a tracked, byte-identical repository file, but do not judge whether publishing it to claude.ai is itself the promotion
