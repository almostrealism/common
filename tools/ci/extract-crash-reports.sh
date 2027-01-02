#!/usr/bin/env bash
# ─── Extract crash reports from Maven test output ──────────────────
#
# Parses Maven log files for JVM fork crash indicators (exit codes,
# crashed test class names), collects .dumpstream files from
# surefire-reports directories and hs_err_pid*.log fatal error logs,
# and prints a bounded excerpt of each collected file to stdout so the
# cause of a native crash (signal, problematic frame, crashing thread,
# first native frames, glibc message) is readable in the job log
# itself, without downloading the crash-reports artifact.
#
# Files are searched for below the current directory. hs_err logs a
# fatal error message names ("An error report file ... is saved as:
# <path>") are collected too when that path exists, and so are the JIT
# compiler replay files (replay_pid*.log) a compiler crash writes beside
# them. A path parsed from a log is collected only when it lies, symlinks
# resolved, below the current directory or a CRASH_TEMP_DIRS entry.
#
# When a crash was found, the host's evidence for a native driver crash
# is captured too, each piece bounded: core-dump settings and the core
# files present (metadata only, never a core itself), kernel log lines
# naming the GPU driver or a killed/faulting process, a GPU status
# snapshot (nvidia-smi, rocm-smi) when the tool exists, and on macOS the
# DiagnosticReports for java written during the job. A clean run
# collects none of it and leaves nothing to upload.
#
# Usage:
#   extract-crash-reports.sh <log-file> [log-file ...]
#
# Environment:
#   CRASH_REPORT_DIR        - output directory (default: unique temp directory);
#                             a symlink at this path, or a directory whose
#                             whole tree is files and directories this script
#                             writes, is removed and the
#                             directory created afresh; any other existing
#                             path fails the script without removing anything
#   CRASH_JOB_START_FILE    - a file touched when the job began; on macOS only
#                             the java DiagnosticReports newer than it are
#                             collected, and none at all when it is unset or
#                             missing, so another job's reports are never
#                             uploaded
#   CRASH_REPORT_ARTIFACT   - name of the artifact the output directory is
#                             uploaded as; when set and GITHUB_STEP_SUMMARY is
#                             set, a crash appends a section naming the
#                             artifact and the files it holds to the job summary
#   CRASH_MAX_FILE_BYTES    - bytes kept of each collected dumpstream, hs_err,
#                             replay or diagnostic report file (default 2097152)
#   CRASH_MAX_COLLECTED     - files collected per kind (default 10)
#   CRASH_TEMP_DIRS         - colon-separated directories outside the current
#                             one that hs_err and replay files may be collected
#                             from, where the JVM writes them when its working
#                             directory is not writable (default
#                             $RUNNER_TEMP:$TMPDIR:/tmp)
#   CRASH_HOST_LOG_MINUTES  - look-back window for kernel logs (default 240)
#   CRASH_HOST_LOG_LINES    - lines kept of each host log capture (default 300)
#   CRASH_HOST_COMMAND_TIMEOUT
#                           - seconds a host log or status command may run
#                             before it is cut off, with or without a timeout
#                             command on the host (default 120)
#   CRASH_LOG_MAX_FILES     - files excerpted into the job log (default 5)
#   CRASH_LOG_MAX_LINES     - lines kept from an excerpt's leading section: a
#                             dumpstream's cause lines, or an hs_err summary
#                             header (default 40). An hs_err's Current-thread and
#                             siginfo lines (one each) and its native frames are
#                             bounded separately, the frames by
#                             CRASH_LOG_NATIVE_FRAMES, so an hs_err excerpt can
#                             run to a few lines beyond the sum of these bounds.
#   CRASH_LOG_NATIVE_FRAMES - native frames printed per hs_err log (default 15)
#   CRASH_LOG_LINE_WIDTH    - characters kept per printed line (default 300)
#
# Output:
#   stdout                                 - bounded crash excerpts
#   $CRASH_REPORT_DIR/crash-summary.txt   - consolidated crash info
#   $CRASH_REPORT_DIR/dumpstreams/         - collected .dumpstream files
#   $CRASH_REPORT_DIR/hs_err/              - collected hs_err_pid*.log files
#   $CRASH_REPORT_DIR/replay/              - collected replay_pid*.log files
#   $CRASH_REPORT_DIR/host/                - core-dump metadata, kernel and
#                                            driver logs, macOS crash reports
#
# Exit codes:
#   0 - success (missing logs are skipped)
#   1 - CRASH_REPORT_DIR is unusable or holds files this script does not write

set -euo pipefail

# Output directory can be overridden via CRASH_REPORT_DIR env var.
# Uses RUNNER_TEMP (GitHub Actions) or mktemp to avoid /tmp collisions.
if [ -z "${CRASH_REPORT_DIR:-}" ]; then
    if [ -n "${RUNNER_TEMP:-}" ]; then
        OUTPUT_DIR="${RUNNER_TEMP}/crash-reports"
    else
        OUTPUT_DIR="$(mktemp -d "${TMPDIR:-/tmp}/crash-reports-XXXXXX")"
    fi
else
    OUTPUT_DIR="${CRASH_REPORT_DIR%/}"
fi
case "$OUTPUT_DIR" in
    ""|"/"|"."|"..")
        echo "extract-crash-reports.sh: unusable CRASH_REPORT_DIR '${CRASH_REPORT_DIR:-}'" >&2
        exit 1
        ;;
esac
SUMMARY_FILE="${OUTPUT_DIR}/crash-summary.txt"
DUMPSTREAM_DIR="${OUTPUT_DIR}/dumpstreams"
HS_ERR_DIR="${OUTPUT_DIR}/hs_err"
REPLAY_DIR="${OUTPUT_DIR}/replay"
HOST_DIR="${OUTPUT_DIR}/host"

MAX_FILES="${CRASH_LOG_MAX_FILES:-5}"
MAX_LINES="${CRASH_LOG_MAX_LINES:-40}"
NATIVE_FRAMES="${CRASH_LOG_NATIVE_FRAMES:-15}"
LINE_WIDTH="${CRASH_LOG_LINE_WIDTH:-300}"
MAX_FILE_BYTES="${CRASH_MAX_FILE_BYTES:-2097152}"
MAX_COLLECTED="${CRASH_MAX_COLLECTED:-10}"
HOST_LOG_MINUTES="${CRASH_HOST_LOG_MINUTES:-240}"
HOST_LOG_LINES="${CRASH_HOST_LOG_LINES:-300}"

# Kernel log lines that bear on a native crash: the GPU drivers (amdgpu/KFD,
# NVIDIA's NVRM and Xid reports, DRM), user-space faults, and the OOM killer.
KERNEL_LOG_PATTERN='(amdgpu|kfd|NVRM|Xid|nvidia|drm|segfault|general protection|traps:|oom-kill|Out of memory|Killed process|java)'

# Lines of a dumpstream that carry a native crash's cause: the JVM's fatal
# error banner, the signal, the problematic frame, frame lines and the
# C library's own abort messages.
DUMPSTREAM_CAUSE_PATTERN='(fatal error has been detected|SIGSEGV|SIGBUS|SIGABRT|SIGILL|SIGFPE|EXCEPTION_|Problematic frame|^#  *[CVjJv] |[^A-Za-z][CVjJ]  \[|Current thread|error report file|hs_err_pid|free\(\)|malloc|double free|corrupted|Aborted|core dumped|OutOfMemoryError|Internal Error|assert\(|Process Exit Code|Crashed tests)'

# Print the first path below the current directory that this script would
# never write, or nothing when every entry is one of its own outputs. A
# symlink may stand at a top-level subdirectory: rm -rf unlinks it unfollowed.
first_foreign_output_entry() {
    find . -mindepth 1 \
        ! \( -path ./crash-summary.txt -type f \) \
        ! \( \( -path ./dumpstreams -o -path ./hs_err -o -path ./replay -o -path ./host \) \
            \( -type d -o -type l \) \) \
        ! \( -path ./host/diagnostic-reports -type d \) \
        ! \( -type f \( -path './dumpstreams/*.dumpstream' -o -path './hs_err/hs_err_pid*.log' \
            -o -path './replay/replay_pid*.log' -o -path ./host/core-dumps.txt \
            -o -path ./host/kernel-log.txt -o -path ./host/gpu-status.txt \
            -o -path './host/diagnostic-reports/java*' \) \) \
        -print -quit
}

# Print the physical path of a directory, symlinks resolved; nothing
# when the directory does not exist.
canonical_dir() {
    (cd "$1" 2>/dev/null && pwd -P) || true
}

# The script owns its output tree and builds it fresh. A test that ran
# earlier could have left the path, or a subdirectory, as a symlink that
# would redirect each write to a file elsewhere on the runner. An existing
# directory is removed only when the whole tree is this script's output.
# The physical path is resolved once and both checked and removed, so a
# parent symlink retargeted between the two cannot redirect the removal.
if [ -L "$OUTPUT_DIR" ]; then
    rm -f "$OUTPUT_DIR"
elif [ -e "$OUTPUT_DIR" ]; then
    physical_output_dir=$(canonical_dir "$OUTPUT_DIR")
    foreign_entry="unreadable"
    if [ -n "$physical_output_dir" ] && [ "$physical_output_dir" != "/" ]; then
        foreign_entry=$(cd "$physical_output_dir" 2>/dev/null && first_foreign_output_entry 2>/dev/null) \
            || foreign_entry="unreadable"
    fi
    if [ -n "$foreign_entry" ]; then
        echo "extract-crash-reports.sh: CRASH_REPORT_DIR '${OUTPUT_DIR}' holds files this script does not write; refusing to remove it" >&2
        exit 1
    fi
    rm -rf "$physical_output_dir"
fi
mkdir -p "$(dirname "$OUTPUT_DIR")"
mkdir "$OUTPUT_DIR" "$DUMPSTREAM_DIR" "$HS_ERR_DIR" "$REPLAY_DIR"

# Truncate each line of stdin to LINE_WIDTH characters and keep at most
# the number of lines given as the first argument. Callers end the
# pipeline with || true: head closing early sends SIGPIPE upstream,
# which pipefail would otherwise turn into a failure of the script.
bounded() {
    cut -c "1-${LINE_WIDTH}" | head -n "$1"
}

# Print the decisive part of an hs_err_pid*.log: the summary header
# (signal, problematic frame, JRE version), the siginfo and crashing
# thread lines, and the first native frames of the crashing stack.
excerpt_hs_err() {
    local file="$1"
    awk '/^-----/ { exit } { print }' "$file" | bounded "$MAX_LINES" || true
    grep -m1 -E '^Current thread' "$file" | bounded 1 || true
    grep -m1 -E '^siginfo:' "$file" | bounded 1 || true
    if grep -q -E '^Native frames:' "$file"; then
        echo "Native frames (first ${NATIVE_FRAMES}):"
        awk '/^Native frames:/ { inside = 1; next } inside && /^$/ { exit } inside { print }' "$file" \
            | bounded "$NATIVE_FRAMES" || true
    fi
}

# Print the lines of a dumpstream that carry the crash's cause; a
# dumpstream with no such line is printed from its head instead.
excerpt_dumpstream() {
    local file="$1"
    if grep -q -E "$DUMPSTREAM_CAUSE_PATTERN" "$file"; then
        grep -E "$DUMPSTREAM_CAUSE_PATTERN" "$file" | bounded "$MAX_LINES" || true
    else
        bounded "$MAX_LINES" < "$file" || true
    fi
}

# Print excerpts of every file in a directory, at most MAX_FILES of them
# across calls. The first argument names the excerpt function.
PRINTED_FILES=0
print_excerpts() {
    local kind="$1" dir="$2" f lines
    for f in "$dir"/*; do
        [ -f "$f" ] || continue
        if [ "$PRINTED_FILES" -ge "$MAX_FILES" ]; then
            echo "... further crash files omitted from the log; see the crash-reports artifact"
            return
        fi
        PRINTED_FILES=$((PRINTED_FILES + 1))
        lines=$(wc -l < "$f" | tr -d ' ')
        echo "──── ${kind}: $(basename "$f") (${lines} lines) ────"
        "excerpt_${kind}" "$f"
        echo ""
    done
}

# Start the summary file
cat > "$SUMMARY_FILE" <<'HEADER'
# JVM Crash Report
# Extracted from Maven test console output and surefire dumpstreams.
HEADER

FOUND_CRASHES="false"

# ── Parse each Maven log file for crash indicators ─────────────────
for logfile in "$@"; do
    if [ ! -f "$logfile" ]; then
        echo "# WARN: Log file not found: ${logfile}" >> "$SUMMARY_FILE"
        continue
    fi

    module_name=$(basename "$logfile" .log | sed 's/^mvn-//' | sed 's/-test$//')

    # Look for surefire fork crash lines:
    #   "Error occurred in starting fork" / "ExecutionException ... Forked VM crashed"
    #   "The forked VM terminated without properly saying goodbye"
    #   "Process Exit Code: <N>"
    #   "Crashed tests: <class>"
    crash_lines=$(grep -E \
        '(Error occurred in starting fork|Forked VM|forked VM terminated|Process Exit Code:|Crashed tests:|ExecutionException.*fork|There was an error in the forked process|The forked VM terminated without properly saying goodbye)' \
        "$logfile" 2>/dev/null || true)

    if [ -n "$crash_lines" ]; then
        FOUND_CRASHES="true"
        {
            echo ""
            echo "## Module: ${module_name}"
            echo "## Log file: ${logfile}"
            echo ""
            echo "$crash_lines"
            echo ""
        } >> "$SUMMARY_FILE"
    fi

    # Also extract any OOM or signal-related lines
    oom_lines=$(grep -E \
        '(OutOfMemoryError|Cannot allocate memory|signal [0-9]+|SIGABRT|SIGSEGV|SIGKILL|exit code 134|exit code 137|exit code 139)' \
        "$logfile" 2>/dev/null || true)

    if [ -n "$oom_lines" ]; then
        FOUND_CRASHES="true"
        {
            echo "### OOM/Signal indicators (${module_name}):"
            echo "$oom_lines"
            echo ""
        } >> "$SUMMARY_FILE"
    fi
done

# Copy one crash file into a destination directory, keeping at most
# MAX_FILE_BYTES of it and at most MAX_COLLECTED files per directory.
# The optional third argument names the copy (default: the file's own
# name). Prints 1 when a file was collected, nothing otherwise.
collect_crash_file() {
    local file="$1" dir="$2" dest size
    [ -f "$file" ] || return 0
    # A crash log is a regular file the JVM wrote. Refuse a symlink: a banner
    # path parsed from test-controlled output could name a symlink to a
    # sensitive file and have cp copy its contents into the uploaded artifact.
    if [ -L "$file" ]; then
        echo "# WARN: refusing symlinked crash path: ${file}" >> "$SUMMARY_FILE"
        return 0
    fi
    dest="${dir}/${3:-$(basename "$file")}"
    [ -e "$dest" ] && return 0
    if [ "$(find "$dir" -type f | wc -l | tr -d ' ')" -ge "$MAX_COLLECTED" ]; then
        echo "# WARN: collection limit (${MAX_COLLECTED}) reached; not collected: ${file}" >> "$SUMMARY_FILE"
        return 0
    fi
    size=$(wc -c < "$file" | tr -d ' ')
    head -c "$MAX_FILE_BYTES" "$file" > "$dest"
    if [ "$size" -gt "$MAX_FILE_BYTES" ]; then
        printf '\n... (truncated to %s of %s bytes)\n' "$MAX_FILE_BYTES" "$size" >> "$dest"
    fi
    echo 1
}

# The directories a crash file may be collected from: the workspace and
# the temporary directories the JVM falls back to for its crash files.
CRASH_ROOTS=("$(canonical_dir "$PWD")")
IFS=':' read -r -a temp_dirs <<< "${CRASH_TEMP_DIRS:-${RUNNER_TEMP:-}:${TMPDIR:-}:/tmp}"
for temp_dir in "${temp_dirs[@]}"; do
    [ -n "$temp_dir" ] || continue
    temp_root=$(canonical_dir "$temp_dir")
    if [ -n "$temp_root" ]; then
        CRASH_ROOTS+=("$temp_root")
    fi
done

# Succeed when a file's physical directory lies within one of CRASH_ROOTS,
# so neither ".." nor a symlinked parent directory can lead outside them.
within_crash_roots() {
    local dir root
    dir=$(canonical_dir "$(dirname "$1")")
    [ -n "$dir" ] || return 1
    for root in "${CRASH_ROOTS[@]}"; do
        if [ "$dir" = "$root" ] || [ "${dir#"$root"/}" != "$dir" ]; then
            return 0
        fi
    done
    return 1
}

# Collect a crash file whose path was found by search or parsed from log
# output, refusing one that lies outside CRASH_ROOTS: a path printed by a
# test must not have unrelated host files copied into the uploaded artifact.
collect_reported_crash_file() {
    [ -f "$1" ] || return 0
    if ! within_crash_roots "$1"; then
        echo "# WARN: refusing crash path outside the workspace and temp directories: $1" >> "$SUMMARY_FILE"
        return 0
    fi
    collect_crash_file "$@"
}

# ── Collect .dumpstream files from surefire-reports ────────────────
dumpstream_count=0
while IFS= read -r dumpfile; do
    # Preserve module context in the filename
    module_dir=$(echo "$dumpfile" | grep -oP '^\./\K[^/]+' 2>/dev/null || basename "$(dirname "$(dirname "$(dirname "$dumpfile")")")")
    if [ -n "$(collect_crash_file "$dumpfile" "$DUMPSTREAM_DIR" "${module_dir}-$(basename "$dumpfile")")" ]; then
        dumpstream_count=$((dumpstream_count + 1))
    fi
done < <(find . -path "*/surefire-reports/*.dumpstream" -type f 2>/dev/null || true)

# ── Collect hs_err_pid*.log fatal error logs ───────────────────────
# A forked JVM writes its hs_err log to its working directory unless
# -XX:ErrorFile says otherwise; the fatal error banner names the path.
hs_err_count=0
replay_count=0

# No OUTPUT_DIR exclusion: find emits ./-relative paths an absolute OUTPUT_DIR
# cannot match, and collect_crash_file dedupes by destination basename, so a
# file this run copied is skipped if the search re-reaches it.
while IFS= read -r errfile; do
    if [ -n "$(collect_reported_crash_file "$errfile" "$HS_ERR_DIR")" ]; then
        hs_err_count=$((hs_err_count + 1))
    fi
done < <({ find . -name 'hs_err_pid*.log' -type f 2>/dev/null || true
           cat "$@" "${DUMPSTREAM_DIR}"/* 2>/dev/null \
               | grep -oE '/[^ '"'"'"]*hs_err_pid[0-9]+\.log' | sort -u || true; })
while IFS= read -r replayfile; do
    if [ -n "$(collect_reported_crash_file "$replayfile" "$REPLAY_DIR")" ]; then
        replay_count=$((replay_count + 1))
    fi
done < <({ find . -name 'replay_pid*.log' -type f 2>/dev/null || true
           cat "$@" "${DUMPSTREAM_DIR}"/* "${HS_ERR_DIR}"/* 2>/dev/null \
               | grep -oE '/[^ '"'"'"]*replay_pid[0-9]+\.log' | sort -u || true; })

if [ "$hs_err_count" -gt 0 ]; then
    FOUND_CRASHES="true"
    {
        echo ""
        echo "## hs_err files collected: ${hs_err_count}"
        for f in "${HS_ERR_DIR}"/*; do
            if [ -f "$f" ]; then
                echo ""
                echo "### $(basename "$f")"
                excerpt_hs_err "$f"
            fi
        done
    } >> "$SUMMARY_FILE"
fi

# ── Print bounded excerpts into the job log ────────────────────────
if [ "$hs_err_count" -gt 0 ] || [ "$dumpstream_count" -gt 0 ]; then
    echo "════ Native crash excerpts (full files in the crash-reports artifact) ════"
    print_excerpts hs_err "$HS_ERR_DIR"
    print_excerpts dumpstream "$DUMPSTREAM_DIR"
fi

if [ "$dumpstream_count" -gt 0 ]; then
    FOUND_CRASHES="true"
    {
        echo ""
        echo "## Dumpstream files collected: ${dumpstream_count}"
        for f in "${DUMPSTREAM_DIR}"/*; do
            if [ -f "$f" ]; then
                echo ""
                echo "### $(basename "$f")"
                # Include first 100 lines of each dumpstream (they can be large)
                head -n 100 "$f"
                line_count=$(wc -l < "$f")
                if [ "$line_count" -gt 100 ]; then
                    echo "... (truncated, ${line_count} total lines)"
                fi
            fi
        done
    } >> "$SUMMARY_FILE"
fi

if [ "$replay_count" -gt 0 ]; then
    FOUND_CRASHES="true"
    {
        echo ""
        echo "## JIT compiler replay files collected: ${replay_count}"
        for f in "${REPLAY_DIR}"/*; do
            [ -f "$f" ] && echo "- $(basename "$f")"
        done
    } >> "$SUMMARY_FILE"
fi

# ── Host evidence for a native driver crash ────────────────────────
HOST_COMMAND_TIMEOUT_SECONDS="${CRASH_HOST_COMMAND_TIMEOUT:-120}"
case "$HOST_COMMAND_TIMEOUT_SECONDS" in
    ''|*[!0-9]*|0) HOST_COMMAND_TIMEOUT_SECONDS=120 ;;
esac

# Run a command cut off after HOST_COMMAND_TIMEOUT_SECONDS. Stock macOS ships
# neither timeout nor gtimeout, so a perl alarm, which survives exec and is
# delivered to the command itself, bounds it there.
time_limited() {
    if command -v timeout >/dev/null 2>&1; then
        timeout "$HOST_COMMAND_TIMEOUT_SECONDS" "$@"
    elif command -v gtimeout >/dev/null 2>&1; then
        gtimeout "$HOST_COMMAND_TIMEOUT_SECONDS" "$@"
    elif command -v perl >/dev/null 2>&1; then
        perl -e 'alarm shift @ARGV; exec { $ARGV[0] } @ARGV or die "exec $ARGV[0]: $!\n"' \
            "$HOST_COMMAND_TIMEOUT_SECONDS" "$@"
    else
        echo "(no timeout, gtimeout or perl on this host: running unbounded)"
        "$@"
    fi
}

# Run a command, keeping the last HOST_LOG_LINES lines of its output; a
# missing or refused command records why instead of failing the step.
host_command() {
    echo "\$ $*"
    if command -v "$1" >/dev/null 2>&1; then
        time_limited "$@" 2>&1 | tail -n "$HOST_LOG_LINES" | cut -c "1-${LINE_WIDTH}" || true
    else
        echo "(not available on this host)"
    fi
    echo ""
}

# Core-dump settings and the core files present, never a core's contents.
write_core_dump_metadata() {
    echo "ulimit -c: $(ulimit -c 2>/dev/null || echo unknown)"
    if [ -r /proc/sys/kernel/core_pattern ]; then
        echo "kernel.core_pattern: $(cat /proc/sys/kernel/core_pattern)"
        host_command coredumpctl list --no-pager --since "-${HOST_LOG_MINUTES}min"
    fi
    if [ "$(uname -s)" = "Darwin" ]; then
        echo "kern.corefile: $(sysctl -n kern.corefile 2>/dev/null || echo unknown)"
        host_command ls -l /cores
    fi
    echo "Core files below the workspace:"
    find . -maxdepth 4 -type f \( -name core -o -name 'core.[0-9]*' \) -exec ls -l {} \; 2>/dev/null \
        | head -n 20 || true
}

# Kernel log lines from the look-back window that name a GPU driver, a
# faulting process or the OOM killer.
write_kernel_log() {
    if [ "$(uname -s)" = "Darwin" ]; then
        host_command log show --style syslog --last "${HOST_LOG_MINUTES}m" --predicate \
            '(process == "kernel" AND (eventMessage CONTAINS[c] "gpu" OR eventMessage CONTAINS[c] "AGX" OR eventMessage CONTAINS[c] "Metal")) OR process == "java" OR process == "ReportCrash"'
        return
    fi
    if command -v journalctl >/dev/null 2>&1; then
        echo "\$ journalctl -k --since -${HOST_LOG_MINUTES}min | grep -E '${KERNEL_LOG_PATTERN}'"
        { time_limited journalctl -k --no-pager --since "-${HOST_LOG_MINUTES}min" 2>&1 || true; } \
            | grep -E "${KERNEL_LOG_PATTERN}|No journal|ermission|denied" \
            | tail -n "$HOST_LOG_LINES" | cut -c "1-${LINE_WIDTH}" || true
        echo ""
    fi
    echo "\$ dmesg | grep -E '${KERNEL_LOG_PATTERN}'"
    { time_limited dmesg 2>&1 || true; } \
        | grep -E "${KERNEL_LOG_PATTERN}|ermission|denied|not found" \
        | tail -n "$HOST_LOG_LINES" | cut -c "1-${LINE_WIDTH}" || true
}

# GPU status from whichever vendor tool the host has.
write_gpu_status() {
    if command -v nvidia-smi >/dev/null 2>&1; then
        host_command nvidia-smi
    fi
    if command -v rocm-smi >/dev/null 2>&1; then
        host_command rocm-smi
    fi
    if [ "$(uname -s)" = "Darwin" ]; then
        host_command system_profiler SPDisplaysDataType
    fi
}

# The crash reports macOS writes for a java process that died natively
# (a Metal driver fault among them). A self-hosted runner keeps reports from
# earlier jobs, so only those newer than CRASH_JOB_START_FILE are collected.
collect_diagnostic_reports() {
    local dir report
    for dir in "${HOME}/Library/Logs/DiagnosticReports" /Library/Logs/DiagnosticReports; do
        [ -d "$dir" ] || continue
        if [ -z "${CRASH_JOB_START_FILE:-}" ] || [ ! -f "$CRASH_JOB_START_FILE" ]; then
            echo "# WARN: no job start marker (CRASH_JOB_START_FILE); DiagnosticReports not collected" >> "$SUMMARY_FILE"
            return 0
        fi
        mkdir -p "${HOST_DIR}/diagnostic-reports"
        while IFS= read -r report; do
            collect_crash_file "$report" "${HOST_DIR}/diagnostic-reports" > /dev/null
        done < <(find "$dir" -maxdepth 1 -type f -name 'java*' -newer "$CRASH_JOB_START_FILE" 2>/dev/null || true)
    done
    rmdir "${HOST_DIR}/diagnostic-reports" 2>/dev/null || true
}

if [ "$FOUND_CRASHES" = "true" ]; then
    mkdir -p "$HOST_DIR"
    write_core_dump_metadata > "${HOST_DIR}/core-dumps.txt" 2>&1 || true
    write_kernel_log > "${HOST_DIR}/kernel-log.txt" 2>&1 || true
    write_gpu_status > "${HOST_DIR}/gpu-status.txt" 2>&1 || true
    [ -s "${HOST_DIR}/gpu-status.txt" ] || rm -f "${HOST_DIR}/gpu-status.txt"
    collect_diagnostic_reports
    {
        echo ""
        echo "## Host evidence: see host/ in the crash-reports artifact"
    } >> "$SUMMARY_FILE"
fi

# ── Name the artifact and its files in the job summary ────────────
if [ "$FOUND_CRASHES" = "true" ] && [ -n "${GITHUB_STEP_SUMMARY:-}" ] \
        && [ -n "${CRASH_REPORT_ARTIFACT:-}" ]; then
    {
        echo "## JVM crash evidence"
        echo ""
        echo "A test JVM or the native driver crashed. The evidence is uploaded as the"
        echo "\`${CRASH_REPORT_ARTIFACT}\` artifact of this run:"
        echo ""
        (cd "$OUTPUT_DIR" && find . -type f | sed 's|^\./||' | sort | head -n 50) \
            | while IFS= read -r f; do echo "- \`${f}\`"; done
        echo ""
    } >> "$GITHUB_STEP_SUMMARY"
fi

if [ "$FOUND_CRASHES" = "false" ]; then
    echo "" >> "$SUMMARY_FILE"
    echo "# No crash indicators found in the provided log files." >> "$SUMMARY_FILE"
    # Clean up empty output dir so upload-artifact ignores it
    rm -rf "$OUTPUT_DIR"
fi
