#!/usr/bin/env python3
"""
MCP JVM Diagnostics Server for Almost Realism.

Provides tools for JVM memory analysis and leak detection on forked test
JVMs via JDK diagnostic tools (jcmd, jstat, jfr). Integrates with the
ar-test-runner by reading run metadata to discover forked JVM PIDs.

Tools:
  attach_to_run         - Verify connectivity to a forked test JVM
  attach_to_pid         - Attach to any JVM by PID (creates synthetic run entry)
  get_heap_summary      - Heap pool sizes and utilization from jstat
  get_gc_stats          - GC cause, utilization, and timing from jstat
  get_class_histogram   - Object histogram from jcmd GC.class_histogram
  diff_class_histogram  - Per-class growth between two histogram snapshots (same-run or cross-run)
  start_jfr_recording   - Start a JFR recording on the target JVM
  stop_jfr_recording    - Dump and stop a JFR recording
  get_allocation_report - Aggregate allocation samples from a JFR recording
  get_thread_dump       - Thread dump with optional regex filtering
  get_native_memory     - Native Memory Tracking summary from jcmd
  start_memory_monitor  - Start background jstat sampling with JSONL output
  get_memory_timeline   - Read timeline samples and compute memory trends
  analyze_heap_dump     - Offline HPROF analysis (histogram, dominators, summary)
"""

import json
import os
import re
import sys
import uuid
from datetime import datetime
from pathlib import Path
from typing import Annotated, Literal, Optional

from pydantic import Field

# The schema-bound tool registration shared by every MCP server lives in
# tools/mcp/common; imported as a top-level module like the other helpers there.
_COMMON_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "common")
if _COMMON_DIR not in sys.path:
    sys.path.insert(0, _COMMON_DIR)
from schema_bound import SchemaBoundMCP  # noqa: E402

from jvm_diagnostics import (
    pid_alive,
    run_jcmd,
    run_jstat,
    find_forked_booter_pids,
    start_jfr_recording as _start_jfr,
    stop_jfr_recording as _stop_jfr,
    parse_jfr_json,
    ProcessNotFoundError,
    JVMDiagnosticsError,
)
from histogram_parser import parse_histogram, filter_histogram, diff_histograms
from heap_analyzer import analyze_heap_dump as _analyze_heap_dump, HeapAnalyzerError
from jfr_parser import parse_allocation_events
from timeline import MemoryMonitor, read_timeline, compute_trend

# Paths - test-runner runs directory is a sibling
RUNS_DIR = Path(__file__).parent.parent / "test-runner" / "runs"

# Active memory monitors keyed by run_id
active_monitors: dict[str, MemoryMonitor] = {}

# Create MCP server
mcp = SchemaBoundMCP("ar-jmx", structured_output=False)


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def load_metadata(run_id: str) -> dict:
    """Load test run metadata. Raises ValueError if not found."""
    metadata_path = RUNS_DIR / run_id / "metadata.json"
    if not metadata_path.exists():
        raise ValueError(f"Run {run_id} not found (no metadata.json)")
    with open(metadata_path) as f:
        return json.load(f)


def get_forked_pid(run_id: str) -> int:
    """Extract the forked JVM PID from run metadata and verify it is alive.

    Raises:
        ValueError: If run not found or no forked PID recorded.
        ProcessNotFoundError: If the forked process is no longer running.
    """
    metadata = load_metadata(run_id)
    pid = metadata.get("forked_pid")
    if pid is None:
        raise ValueError(
            f"Run {run_id} has no forked_pid. "
            "Was jmx_monitoring=true when the test was started?"
        )
    pid = int(pid)
    if not pid_alive(pid):
        raise ProcessNotFoundError(
            f"Forked JVM (PID {pid}) for run {run_id} is no longer running"
        )
    return pid


def _jmx_dir(run_id: str) -> Path:
    """Return the jmx subdirectory for a run, creating it if needed."""
    jmx_path = RUNS_DIR / run_id / "jmx"
    jmx_path.mkdir(parents=True, exist_ok=True)
    return jmx_path


def _error_response(error: str, run_id: str = "") -> dict:
    """Build a structured error result."""
    return {"error": error, "run_id": run_id}


GET_CLASS_HISTOGRAM_DESCRIPTION = (
    "Get live object histogram from jcmd GC.class_histogram. Optionally filter "
    "by class pattern and save a named snapshot for later diffing."
)
START_JFR_RECORDING_DESCRIPTION = (
    "Start a Java Flight Recorder recording on the forked test JVM for "
    "allocation profiling."
)
GET_ALLOCATION_REPORT_DESCRIPTION = (
    "Aggregate allocation samples from a JFR recording. Shows top allocating "
    "classes and their stack traces."
)
GET_NATIVE_MEMORY_DESCRIPTION = (
    "Get Native Memory Tracking summary from jcmd VM.native_memory. Requires "
    "NMT to be enabled via JVM args."
)
START_MEMORY_MONITOR_DESCRIPTION = (
    "Start background jstat sampling that writes heap metrics to a JSONL "
    "timeline for trend analysis."
)
GET_MEMORY_TIMELINE_DESCRIPTION = (
    "Read memory timeline samples and compute trend analysis (growth rate, GC "
    "frequency, estimated OOM time)."
)
ATTACH_TO_PID_DESCRIPTION = (
    "Attach to an arbitrary JVM process by PID. Creates a synthetic run entry "
    "so all other tools can be used with the returned run_id."
)
ANALYZE_HEAP_DUMP_DESCRIPTION = (
    "Analyze an offline HPROF heap dump file. Produces class histogram "
    "(top classes by shallow size), dominator tree (top objects by retained "
    "size), or both. Does not require a live JVM process."
)


def _respond(run_id: str, work) -> dict:
    """Run ``work`` and map diagnostic failures to an error result.

    Args:
        run_id: The run the call addresses, echoed in an error result.
        work: Zero-argument callable producing the success result.

    Returns:
        The result of ``work``, or ``{"error", "run_id"}`` when it raised.
    """
    try:
        return work()
    except (ValueError, ProcessNotFoundError, JVMDiagnosticsError) as e:
        return _error_response(str(e), run_id)
    except Exception as e:
        return _error_response(f"Unexpected error: {str(e)}", run_id)


def _heap_summary(run_id: str) -> dict:
    """Summarize heap pools and GC totals from ``jstat -gc``."""
    pid = get_forked_pid(run_id)
    gc = run_jstat(pid, "gc")

    # Compute aggregates (jstat values are in KB)
    s0u = gc.get("S0U", 0.0)
    s1u = gc.get("S1U", 0.0)
    eu = gc.get("EU", 0.0)
    ou = gc.get("OU", 0.0)
    mu = gc.get("MU", 0.0)

    s0c = gc.get("S0C", 0.0)
    s1c = gc.get("S1C", 0.0)
    ec = gc.get("EC", 0.0)
    oc = gc.get("OC", 0.0)
    mc = gc.get("MC", 0.0)

    heap_used = s0u + s1u + eu + ou
    heap_capacity = s0c + s1c + ec + oc

    return {
        "run_id": run_id,
        "forked_pid": pid,
        "heap_used_mb": round(heap_used / 1024, 2),
        "heap_capacity_mb": round(heap_capacity / 1024, 2),
        "heap_utilization_pct": round(heap_used / heap_capacity * 100, 1) if heap_capacity > 0 else 0,
        "pools": {
            "survivor_0": {"used_mb": round(s0u / 1024, 2), "capacity_mb": round(s0c / 1024, 2)},
            "survivor_1": {"used_mb": round(s1u / 1024, 2), "capacity_mb": round(s1c / 1024, 2)},
            "eden": {"used_mb": round(eu / 1024, 2), "capacity_mb": round(ec / 1024, 2)},
            "old_gen": {"used_mb": round(ou / 1024, 2), "capacity_mb": round(oc / 1024, 2)},
            "metaspace": {"used_mb": round(mu / 1024, 2), "capacity_mb": round(mc / 1024, 2)},
        },
        "gc": {
            "young_gc_count": gc.get("YGC", 0),
            "young_gc_time_s": gc.get("YGCT", 0.0),
            "full_gc_count": gc.get("FGC", 0),
            "full_gc_time_s": gc.get("FGCT", 0.0),
            "total_gc_time_s": gc.get("GCT", 0.0),
        }
    }


def _gc_stats(run_id: str) -> dict:
    """Report GC utilization and causes from ``jstat -gccause``."""
    pid = get_forked_pid(run_id)
    gc = run_jstat(pid, "gccause")

    return {
        "run_id": run_id,
        "forked_pid": pid,
        "utilization": {
            "survivor_0_pct": gc.get("S0", 0.0),
            "survivor_1_pct": gc.get("S1", 0.0),
            "eden_pct": gc.get("E", 0.0),
            "old_gen_pct": gc.get("O", 0.0),
            "metaspace_pct": gc.get("M", 0.0),
            "compressed_class_pct": gc.get("CCS", 0.0),
        },
        "gc_counts": {
            "young_gc": gc.get("YGC", 0),
            "young_gc_time_s": gc.get("YGCT", 0.0),
            "full_gc": gc.get("FGC", 0),
            "full_gc_time_s": gc.get("FGCT", 0.0),
            "total_gc_time_s": gc.get("GCT", 0.0),
        },
        "last_gc_cause": gc.get("LGCC", "unknown"),
        "current_gc_cause": gc.get("GCC", "No GC"),
    }


def _class_histogram(run_id: str, pattern: Optional[str], sort_by: str,
                     limit: int, snapshot_id: Optional[str]) -> dict:
    """Take a class histogram, optionally saving it as a named snapshot."""
    pid = get_forked_pid(run_id)
    raw_output = run_jcmd(pid, "GC.class_histogram")

    if snapshot_id:
        snapshot_dir = _jmx_dir(run_id) / "snapshots"
        snapshot_dir.mkdir(parents=True, exist_ok=True)
        snapshot_path = snapshot_dir / f"{snapshot_id}.txt"
        with open(snapshot_path, "w") as f:
            f.write(raw_output)

    classes = parse_histogram(raw_output)
    filtered = filter_histogram(classes, pattern=pattern, sort_by=sort_by, limit=limit)

    return {
        "run_id": run_id,
        "forked_pid": pid,
        "total_classes": len(classes),
        "returned_classes": len(filtered),
        "snapshot_id": snapshot_id,
        "classes": filtered
    }


def _diff_histograms(run_id: str, before_id: str, after_id: str, limit: int,
                     before_run: str, after_run: str) -> dict:
    """Compare two saved histogram snapshots."""
    before_path = _jmx_dir(before_run) / "snapshots" / f"{before_id}.txt"
    after_path = _jmx_dir(after_run) / "snapshots" / f"{after_id}.txt"

    if not before_path.exists():
        return _error_response(
            f"Snapshot '{before_id}' not found in run {before_run}", run_id
        )
    if not after_path.exists():
        return _error_response(
            f"Snapshot '{after_id}' not found in run {after_run}", run_id
        )

    before_classes = parse_histogram(before_path.read_text())
    after_classes = parse_histogram(after_path.read_text())
    diffs = diff_histograms(before_classes, after_classes)[:limit]

    return {
        "run_id": run_id,
        "before_run_id": before_run,
        "after_run_id": after_run,
        "before_snapshot": before_id,
        "after_snapshot": after_id,
        "cross_run": before_run != after_run,
        "classes_with_growth": len([d for d in diffs if d["byte_growth"] > 0]),
        "top_growth": diffs
    }


def _jfr_start(run_id: str, duration: Optional[str], settings: str) -> dict:
    """Start a JFR recording on the run's forked JVM."""
    pid = get_forked_pid(run_id)
    output_path = str(_jmx_dir(run_id) / "jfr_recording.jfr")
    output = _start_jfr(pid, duration=duration, settings=settings, output_path=output_path)
    return {
        "run_id": run_id,
        "forked_pid": pid,
        "status": "recording_started",
        "output_path": output_path,
        "jcmd_output": output.strip()
    }


def _jfr_stop(run_id: str) -> dict:
    """Dump and stop the run's JFR recording."""
    pid = get_forked_pid(run_id)
    output_path = str(_jmx_dir(run_id) / "jfr_recording.jfr")
    output = _stop_jfr(pid, output_path)
    return {
        "run_id": run_id,
        "forked_pid": pid,
        "status": "recording_stopped",
        "output_path": output_path,
        "jcmd_output": output.strip()
    }


def _allocation_report(run_id: str, limit: int) -> dict:
    """Aggregate the run's JFR allocation samples."""
    jfr_path = _jmx_dir(run_id) / "jfr_recording.jfr"
    if not jfr_path.exists():
        return _error_response(
            f"No JFR recording found for run {run_id}. "
            "Use start_jfr_recording first.",
            run_id
        )
    json_text = parse_jfr_json(str(jfr_path), "jdk.ObjectAllocationSample")
    allocations = parse_allocation_events(json_text)[:limit]
    return {
        "run_id": run_id,
        "total_classes": len(allocations),
        "allocations": allocations
    }


def _thread_dump(run_id: str, filter_pattern: Optional[str]) -> dict:
    """Take a thread dump, keeping only the blocks matching ``filter_pattern``."""
    pid = get_forked_pid(run_id)
    raw_dump = run_jcmd(pid, "Thread.print")
    filtered_dump = raw_dump
    if filter_pattern:
        try:
            regex = re.compile(filter_pattern, re.IGNORECASE)
            blocks = raw_dump.split("\n\n")
            filtered_dump = "\n\n".join(b for b in blocks if regex.search(b))
        except re.error:
            filtered_dump = raw_dump
    return {
        "run_id": run_id,
        "forked_pid": pid,
        "thread_dump": filtered_dump,
        "filtered": filter_pattern is not None
    }


def _native_memory(run_id: str) -> dict:
    """Report the run's Native Memory Tracking summary."""
    pid = get_forked_pid(run_id)
    output = run_jcmd(pid, "VM.native_memory summary")
    return {"run_id": run_id, "forked_pid": pid, "native_memory": output.strip()}


def _memory_monitor(run_id: str, interval: int) -> dict:
    """Start background jstat sampling for the run, unless already running."""
    pid = get_forked_pid(run_id)
    if run_id in active_monitors and active_monitors[run_id].is_running:
        monitor = active_monitors[run_id]
        return {
            "run_id": run_id,
            "status": "already_running",
            "sample_count": monitor.sample_count,
            "interval_seconds": monitor.interval_seconds
        }
    monitor = MemoryMonitor(pid, run_id, RUNS_DIR, interval)
    monitor.start()
    active_monitors[run_id] = monitor
    return {
        "run_id": run_id,
        "forked_pid": pid,
        "status": "monitor_started",
        "interval_seconds": interval,
        "timeline_path": str(monitor.timeline_path)
    }


def _memory_timeline(run_id: str, last_n: Optional[int]) -> dict:
    """Read the run's memory timeline and compute its trend."""
    timeline_path = RUNS_DIR / run_id / "jmx" / "timeline.jsonl"
    if not timeline_path.exists():
        return _error_response(
            f"No timeline data for run {run_id}. "
            "Use start_memory_monitor first.",
            run_id
        )
    samples = read_timeline(timeline_path, last_n)
    trend = compute_trend(samples)
    monitor_status = "not_running"
    if run_id in active_monitors:
        monitor_status = "running" if active_monitors[run_id].is_running else "stopped"
    return {
        "run_id": run_id,
        "monitor_status": monitor_status,
        "trend": trend,
        "samples": samples
    }


def _attach_pid(pid: int, label: str) -> dict:
    """Create a synthetic run entry for an arbitrary JVM process."""
    if not pid_alive(pid):
        return _error_response(f"Process {pid} is not running", "")

    version_info = run_jcmd(pid, "VM.version")

    synthetic_run_id = uuid.uuid4().hex[:8]
    run_dir = RUNS_DIR / synthetic_run_id
    run_dir.mkdir(parents=True, exist_ok=True)
    (run_dir / "jmx").mkdir(exist_ok=True)
    (run_dir / "jmx" / "snapshots").mkdir(exist_ok=True)

    metadata = {
        "run_id": synthetic_run_id,
        "source": "manual_attach",
        "forked_pid": pid,
        "label": label,
        "jmx_monitoring": False,
        "status": "attached",
        "started_at": datetime.now().isoformat(),
        "config": {},
    }
    with open(run_dir / "metadata.json", "w") as f:
        json.dump(metadata, f, indent=2)

    return {
        "run_id": synthetic_run_id,
        "pid": pid,
        "label": label,
        "vm_version": version_info.strip(),
        "note": "Use this run_id with all other ar-jmx tools. "
                "JFR and NMT are not available unless the JVM was started with those args."
    }


def _heap_dump(hprof_path: str, mode: str, top: int) -> dict:
    """Analyze an offline HPROF file."""
    try:
        return _analyze_heap_dump(hprof_path, mode=mode, top=top)
    except HeapAnalyzerError as e:
        return _error_response(str(e))


# ---------------------------------------------------------------------------
# Tools. Each is declared once, as the typed function below; its published
# input schema is generated from that signature (schema_bound).
# ---------------------------------------------------------------------------

RunId = Annotated[str, Field(description="Test run identifier")]
HistogramLimit = Annotated[int, Field(description="Max classes to return (default: 30)")]


@mcp.tool(description="Verify connectivity to a forked test JVM. Returns JVM version and basic info.")
def attach_to_run(
    run_id: Annotated[str, Field(description="Test run identifier from ar-test-runner")],
) -> dict:
    """Report the forked JVM's PID and version."""
    def work():
        pid = get_forked_pid(run_id)
        version_info = run_jcmd(pid, "VM.version")
        return {"run_id": run_id, "forked_pid": pid, "alive": True,
                "vm_version": version_info.strip()}
    return _respond(run_id, work)


@mcp.tool(description="Get heap pool sizes, utilization, and GC totals from jstat -gc.")
def get_heap_summary(run_id: RunId) -> dict:
    """Return heap pool sizes and GC totals."""
    return _respond(run_id, lambda: _heap_summary(run_id))


@mcp.tool(description="Get GC cause, utilization percentages, and timing from jstat -gccause.")
def get_gc_stats(run_id: RunId) -> dict:
    """Return GC utilization and causes."""
    return _respond(run_id, lambda: _gc_stats(run_id))


@mcp.tool(description=GET_CLASS_HISTOGRAM_DESCRIPTION)
def get_class_histogram(
    run_id: RunId,
    pattern: Annotated[Optional[str], Field(description=(
        "Regex pattern to filter class names (e.g., 'org\\.almostrealism')"))] = None,
    sort_by: Annotated[Literal["bytes", "instances", "class_name"], Field(
        description="Sort field (default: bytes)")] = "bytes",
    limit: HistogramLimit = 30,
    snapshot_id: Annotated[Optional[str], Field(
        description="Save raw histogram with this name for later diffing")] = None,
) -> dict:
    """Return a filtered class histogram."""
    return _respond(run_id, lambda: _class_histogram(
        run_id, pattern, sort_by, limit, snapshot_id))


@mcp.tool(description="Compare two saved histogram snapshots and show per-class memory growth.")
def diff_class_histogram(
    run_id: RunId,
    before_snapshot: Annotated[str, Field(description="Name of the earlier snapshot")],
    after_snapshot: Annotated[str, Field(description="Name of the later snapshot")],
    limit: HistogramLimit = 30,
    before_run_id: Annotated[Optional[str], Field(
        description="Run ID for the before snapshot (defaults to run_id)")] = None,
    after_run_id: Annotated[Optional[str], Field(
        description="Run ID for the after snapshot (defaults to run_id)")] = None,
) -> dict:
    """Return per-class growth between two snapshots."""
    return _respond(run_id, lambda: _diff_histograms(
        run_id, before_snapshot, after_snapshot, limit,
        before_run_id or run_id, after_run_id or run_id))


@mcp.tool(description=START_JFR_RECORDING_DESCRIPTION)
def start_jfr_recording(
    run_id: RunId,
    duration: Annotated[Optional[str], Field(description=(
        "Recording duration (e.g., '60s', '5m'). Omit for continuous."))] = None,
    settings: Annotated[Literal["default", "profile"], Field(
        description="JFR settings profile (default: 'default')")] = "default",
) -> dict:
    """Start a JFR recording."""
    return _respond(run_id, lambda: _jfr_start(run_id, duration, settings))


@mcp.tool(description="Dump and stop the active JFR recording on the forked test JVM.")
def stop_jfr_recording(run_id: RunId) -> dict:
    """Stop the JFR recording."""
    return _respond(run_id, lambda: _jfr_stop(run_id))


@mcp.tool(description=GET_ALLOCATION_REPORT_DESCRIPTION)
def get_allocation_report(
    run_id: RunId,
    limit: Annotated[int, Field(description="Max classes to return (default: 20)")] = 20,
) -> dict:
    """Return the top allocating classes."""
    return _respond(run_id, lambda: _allocation_report(run_id, limit))


@mcp.tool(description="Get a thread dump from the forked test JVM. Optionally filter by regex.")
def get_thread_dump(
    run_id: RunId,
    filter: Annotated[Optional[str], Field(
        description="Regex pattern to filter thread names or stack content")] = None,
) -> dict:
    """Return a thread dump."""
    return _respond(run_id, lambda: _thread_dump(run_id, filter))


@mcp.tool(description=GET_NATIVE_MEMORY_DESCRIPTION)
def get_native_memory(run_id: RunId) -> dict:
    """Return the Native Memory Tracking summary."""
    return _respond(run_id, lambda: _native_memory(run_id))


@mcp.tool(description=START_MEMORY_MONITOR_DESCRIPTION)
def start_memory_monitor(
    run_id: RunId,
    interval_seconds: Annotated[int, Field(
        ge=1, description="Seconds between samples (default: 5)")] = 5,
) -> dict:
    """Start sampling the run's heap metrics."""
    return _respond(run_id, lambda: _memory_monitor(run_id, interval_seconds))


@mcp.tool(description=GET_MEMORY_TIMELINE_DESCRIPTION)
def get_memory_timeline(
    run_id: RunId,
    last_n: Annotated[Optional[int], Field(description="Return only the last N samples")] = None,
) -> dict:
    """Return the run's memory timeline and trend."""
    return _respond(run_id, lambda: _memory_timeline(run_id, last_n))


@mcp.tool(description=ATTACH_TO_PID_DESCRIPTION)
def attach_to_pid(
    pid: Annotated[int, Field(description="JVM process ID to attach to")],
    label: Annotated[str, Field(description=(
        "Optional label for this JVM (e.g., 'AudioSceneOptimizer')"))] = "",
) -> dict:
    """Attach to a JVM by PID and return its synthetic run id."""
    return _respond("", lambda: _attach_pid(pid, label))


@mcp.tool(description=ANALYZE_HEAP_DUMP_DESCRIPTION)
def analyze_heap_dump(
    path: Annotated[str, Field(description="Absolute path to the .hprof file")],
    mode: Annotated[Literal["histogram", "dominators", "summary"], Field(
        description="Analysis mode (default: summary)")] = "summary",
    top: Annotated[int, Field(description="Max entries to return (default: 30)")] = 30,
) -> dict:
    """Analyze an offline heap dump."""
    return _respond("", lambda: _heap_dump(path, mode, top))


if __name__ == "__main__":
    mcp.run()
