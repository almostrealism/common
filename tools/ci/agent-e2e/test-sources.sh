#!/usr/bin/env bash
# ─── Find a test class's source wherever its module is ─────────────
#
# Sourced by run-fault-catalogue.sh and check-seam.sh. Both used to name the
# end-to-end suite and its fault catalogue by their path in flowtree/runtime.
# The FlowTree controller separation moves the coding-agent jobs, and their
# tests with them, into another module, and a path written into CI would then
# point at nothing. These look a class up by name instead, so the scripts
# follow the class when it moves and still refuse when it is gone.

# test_source_paths CLASS [ROOT]
#
# Prints, one per line and relative to ROOT (default: the repository root),
# every file <module>/src/test/java/.../CLASS.java. CLASS is a simple name, in
# any package, or a fully qualified one, whose package path must start right
# at src/test/java. Build output, .git and node_modules are not searched, so a
# compiled or copied file never counts as a source.
test_source_paths() {
    local cls="$1" root="${2:-${REPO_ROOT:-.}}" path found
    local -a match
    path="${cls//.//}"
    match=(-path "*/src/test/java/${path}.java")
    if [ "$path" = "$cls" ]; then
        match+=(-o -path "*/src/test/java/*/${path}.java")
    fi
    find "$root" \( -name target -o -name .git -o -name node_modules \) -prune -o \
            -type f \( "${match[@]}" \) -print 2>/dev/null \
        | while IFS= read -r found; do
              printf '%s\n' "${found#"$root"/}"
          done | sort
}

# module_of_test_source PATH
#
# Prints the module directory of a path test_source_paths printed: the part
# before /src/test/java/, or "." for the reactor root.
module_of_test_source() {
    local found="/$1"
    found="${found%%/src/test/java/*}"
    found="${found#/}"
    printf '%s\n' "${found:-.}"
}
