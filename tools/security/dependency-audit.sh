#!/usr/bin/env bash
# Repeat the third-party dependency audit.
#
# Usage: tools/security/dependency-audit.sh [WORK_DIR]
#
# Needs: Maven with every framework module already installed (mvn install
# -DskipTests), Docker, and network access to Maven Central and osv.dev.
# Writes into WORK_DIR (default /tmp/dependency-audit): pins.tsv (what the poms
# pin), sbom/<module>.cdx.json (resolved runtime set per module),
# osv/all.json (OSV-Scanner results for every module SBOM) and summary.tsv (one row per
# vulnerable component). Changes nothing in the repository.
set -euo pipefail
cd "$(dirname "$0")/../.."
WORK="${1:-/tmp/dependency-audit}"
mkdir -p "$WORK/sbom" "$WORK/osv"

git ls-files '*/pom.xml' | xargs python3 -I tools/security/list_pinned_dependencies.py . > "$WORK/pins.tsv"

# TODO(review): -o (offline) contradicts the header's Maven Central requirement; fails if maven-dependency-plugin is not cached.
mvn -B -q -o dependency:list -DincludeScope=runtime \
    -DoutputFile=target/audit-deps.txt -DappendOutput=false

git ls-files '*/pom.xml' | xargs -n1 dirname | xargs python3 -I tools/security/resolved_to_sbom.py "$WORK/sbom"

docker run --rm -v "$WORK/sbom:/s:ro" -v "$WORK/osv:/o" ghcr.io/google/osv-scanner:latest \
    scan source -r /s --format json --output-file /o/all.json || true

python3 -I tools/security/summarize_osv.py "$WORK/osv/all.json" > "$WORK/summary.tsv"
docker run --rm ghcr.io/google/osv-scanner:latest --version | head -1
echo "summary written to $WORK/summary.tsv"
