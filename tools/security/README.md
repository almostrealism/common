# Dependency audit tools

Scripts that repeat the audit recorded in `docs/security/DEPENDENCY_AUDIT.md`. None of them changes the repository.

| Script | Purpose |
|--------|---------|
| `dependency-audit.sh [WORK_DIR]` | Runs the whole audit: pins, per-module resolved set, SBOMs, OSV-Scanner, summary |
| `list_pinned_dependencies.py` | Prints every pinned or declared third-party dependency (`git ls-files '*/pom.xml' \| xargs python3 tools/security/list_pinned_dependencies.py .`) |
| `resolved_to_sbom.py OUT_DIR MODULE_DIR...` | Converts `mvn dependency:list` output into one CycloneDX SBOM per module |
| `summarize_osv.py RESULT.json` | Aggregates OSV-Scanner JSON into one row per vulnerable component version |
| `list_embedded_components.py JAR...` | Lists native libraries and shaded Maven components inside jars, which coordinate-based scanners cannot see |

Requirements for `dependency-audit.sh`: Maven with the framework modules installed (`mvn install -DskipTests`), Docker (it uses the `ghcr.io/google/osv-scanner` image), and network access. Native and shaded components must still be checked by hand against upstream advisories.

`embedded-components.cdx.json` is a hand-made CycloneDX SBOM of the Maven components shaded into `jython-standalone`, which `list_embedded_components.py` and the Jython build file identify. Scan it with the same image (`docker run --rm -v DIR:/s:ro ghcr.io/google/osv-scanner:latest scan source -r /s`, with the file copied into `DIR`) and update it whenever the Jython pin changes.
