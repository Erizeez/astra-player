#!/usr/bin/env python3
"""Parse and analyze ASTV eye/head-turn latency logs from adb logcat or saved log files."""

import argparse
import re
import subprocess
import sys
from collections import defaultdict
from dataclasses import dataclass
from typing import Dict, List, Optional

EVENT_RE = re.compile(
    r"ASTV_LAT_EVENT\s+"
    r"cat=(?P<cat>\S+)\s+tile=(?P<tile>\S+)\s+slot=(?P<slot>\d+)\s+"
    r"headVel=(?P<headVel>[-\d.]+)\s+gazeVel=(?P<gazeVel>[-\d.]+)\s+"
    r"e2eFirst=(?P<e2eFirst>[-\d.]+)\s+e2eSharp=(?P<e2eSharp>[-\d.]+)\s+"
    r"sched=(?P<sched>[-\d.]+)\s+flush=(?P<flush>[-\d.]+)\s+"
    r"dec=(?P<dec>[-\d.]+)\s+sync=(?P<sync>[-\d.]+)\s+fade=(?P<fade>[-\d.]+)"
    r"(?:\s+settle=(?P<settle>[-\d.]+))?"
)

SUMMARY_RE = re.compile(
    r"ASTV_LAT_SUMMARY\s+cat=(?P<cat>\S+)\s+n=(?P<n>\d+)\s+"
    r"first_p50=(?P<p50>[-\d.]+)\s+first_p90=(?P<p90>[-\d.]+)\s+"
    r"first_p95=(?P<p95>[-\d.]+)\s+first_p99=(?P<p99>[-\d.]+)\s+first_max=(?P<max>[-\d.]+)\s+"
    r"sharp_p50=(?P<sp50>[-\d.]+)\s+sharp_p95=(?P<sp95>[-\d.]+)\s+"
    r"avg_sched=(?P<sched>[-\d.]+)\s+avg_flush=(?P<flush>[-\d.]+)\s+"
    r"avg_dec=(?P<dec>[-\d.]+)\s+avg_sync=(?P<sync>[-\d.]+)\s+avg_fade=(?P<fade>[-\d.]+)"
)

WARM_RE = re.compile(
    r"ASTV_LAT_WARM_SUMMARY\s+total_gaze_transitions=(?P<tot>\d+)\s+"
    r"warm_hits=(?P<warm>\d+)\s+cold_swaps=(?P<cold>\d+)\s+warm_hit_pct=(?P<pct>[-\d.]+)%"
)


@dataclass
class LatencyEvent:
    cat: str
    tile: str
    slot: int
    head_vel: float
    gaze_vel: float
    e2e_first: float
    e2e_sharp: float
    sched: float
    flush: float
    dec: float
    sync: float
    fade: float
    settle: Optional[float]


def percentile(sorted_vals: List[float], q: float) -> float:
    if not sorted_vals:
        return 0.0
    pos = max(0.0, min(1.0, q)) * (len(sorted_vals) - 1)
    lo = int(pos)
    hi = min(len(sorted_vals) - 1, lo + 1)
    frac = pos - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def parse_lines(lines: List[str]):
    events: List[LatencyEvent] = []
    summaries: List[dict] = []
    warm_summaries: List[dict] = []
    for line in lines:
        m = EVENT_RE.search(line)
        if m:
            events.append(
                LatencyEvent(
                    cat=m.group("cat"),
                    tile=m.group("tile"),
                    slot=int(m.group("slot")),
                    head_vel=float(m.group("headVel")),
                    gaze_vel=float(m.group("gazeVel")),
                    e2e_first=float(m.group("e2eFirst")),
                    e2e_sharp=float(m.group("e2eSharp")),
                    sched=float(m.group("sched")),
                    flush=float(m.group("flush")),
                    dec=float(m.group("dec")),
                    sync=float(m.group("sync")),
                    fade=float(m.group("fade")),
                    settle=float(m.group("settle")) if m.group("settle") else None,
                )
            )
            continue
        ms = SUMMARY_RE.search(line)
        if ms:
            summaries.append({k: ms.group(k) for k in ms.groupdict()})
            continue
        mw = WARM_RE.search(line)
        if mw:
            warm_summaries.append({k: mw.group(k) for k in mw.groupdict()})
    return events, summaries, warm_summaries


def bucket_histogram(vals: List[float]) -> str:
    buckets = [
        ("  0- 30ms", 0.0, 30.0),
        (" 30- 60ms", 30.0, 60.0),
        (" 60-100ms", 60.0, 100.0),
        ("100-150ms", 100.0, 150.0),
        ("150-250ms", 150.0, 250.0),
        ("  > 250ms", 250.0, 1e9),
    ]
    n = max(1, len(vals))
    lines = []
    for label, lo, hi in buckets:
        cnt = sum(1 for v in vals if lo <= v < hi)
        pct = cnt * 100.0 / n
        bars = "#" * int(round(pct / 4.0))
        lines.append(f"  {label}: {cnt:4d} ({pct:5.1f}%) {bars}")
    return "\n".join(lines)


def format_report(events: List[LatencyEvent], summaries: List[dict], warm_summaries: List[dict], label: str) -> str:
    out: List[str] = [f"## ASTV Latency Report ({label})", ""]
    if warm_summaries:
        w = warm_summaries[-1]
        out.append(
            f"- **Gaze Warm-Hit Rate**: `{w['pct']}%` "
            f"(warm={w['warm']}, cold={w['cold']}, total={w['tot']})"
        )
        out.append("")

    by_cat: Dict[str, List[LatencyEvent]] = defaultdict(list)
    for ev in events:
        by_cat[ev.cat].append(ev)

    if by_cat:
        out.append("### Cold-Swap Distribution by Motion Class (from `ASTV_LAT_EVENT`)")
        out.append(
            "| Class | N | First P50 | First P90 | First P95 | First P99 | Max | Sharp P50 | Sharp P95 | Sched | Flush | Dec | Sync | Fade |"
        )
        out.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
        for cat in ("EYE_COLD", "HEAD_TURN", "FAST_SPIN"):
            evs = by_cat.get(cat, [])
            if not evs:
                continue
            fs = sorted(e.e2e_first for e in evs)
            ss = sorted(e.e2e_sharp for e in evs)
            n = len(evs)
            out.append(
                f"| {cat} | {n} | {percentile(fs, 0.50):.1f} | {percentile(fs, 0.90):.1f} | "
                f"{percentile(fs, 0.95):.1f} | {percentile(fs, 0.99):.1f} | {fs[-1]:.1f} | "
                f"{percentile(ss, 0.50):.1f} | {percentile(ss, 0.95):.1f} | "
                f"{sum(e.sched for e in evs)/n:.1f} | {sum(e.flush for e in evs)/n:.1f} | "
                f"{sum(e.dec for e in evs)/n:.1f} | {sum(e.sync for e in evs)/n:.1f} | "
                f"{sum(e.fade for e in evs)/n:.1f} |"
            )
            settles = sorted(e.settle for e in evs if e.settle is not None)
            if settles:
                out.append(
                    f"  - `{cat}` post-settle (`headVel < 60°/s`): n={len(settles)}, "
                    f"P50=`{percentile(settles, 0.50):.1f}ms`, P95=`{percentile(settles, 0.95):.1f}ms`"
                )
        out.append("")
        for cat in ("EYE_COLD", "HEAD_TURN", "FAST_SPIN"):
            evs = by_cat.get(cat, [])
            if evs:
                out.append(f"### Histogram: {cat} (`e2eFirst`)")
                out.append("```")
                out.append(bucket_histogram([e.e2e_first for e in evs]))
                out.append("```")
    elif summaries:
        out.append("### Session Summary (`ASTV_LAT_SUMMARY`)")
        out.append("| Class | N | First P50 | First P90 | First P95 | First P99 | Max | Avg Sched/Flush/Dec/Sync/Fade |")
        out.append("|---|---:|---:|---:|---:|---:|---:|---|")
        for s in summaries:
            out.append(
                f"| {s['cat']} | {s['n']} | {s['p50']} | {s['p90']} | {s['p95']} | {s['p99']} | {s['max']} | "
                f"{s['sched']} / {s['flush']} / {s['dec']} / {s['sync']} / {s['fade']} |"
            )
    else:
        out.append("_No `ASTV_LAT_EVENT` or `ASTV_LAT_SUMMARY` lines found._")

    return "\n".join(out)


def load_lines(file_path: Optional[str], use_logcat: bool, serial: Optional[str]) -> List[str]:
    if file_path:
        with open(file_path, "r", encoding="utf-8", errors="replace") as f:
            return f.read().splitlines()
    if use_logcat:
        cmd = ["adb"]
        if serial:
            cmd += ["-s", serial]
        cmd += ["logcat", "-d", "-s", "AstvLatency:I", "AstvXrActivity:I"]
        raw = subprocess.check_output(cmd, text=True, encoding="utf-8", errors="replace")
        return raw.splitlines()
    return sys.stdin.read().splitlines()


def main() -> None:
    ap = argparse.ArgumentParser(description="Analyze ASTV gaze/head-turn latency logs.")
    ap.add_argument("--file", help="Path to saved logcat text file")
    ap.add_argument("--logcat", action="store_true", help="Pull logs directly via adb logcat -d")
    ap.add_argument("--serial", help="Optional ADB device serial")
    ap.add_argument("--baseline", help="Optional baseline log file for A/B comparison")
    args = ap.parse_args()

    lines = load_lines(args.file, args.logcat, args.serial)
    events, summaries, warm = parse_lines(lines)
    print(format_report(events, summaries, warm, args.file or ("logcat" if args.logcat else "stdin")))

    if args.baseline:
        b_lines = load_lines(args.baseline, False, None)
        b_events, b_summaries, b_warm = parse_lines(b_lines)
        print()
        print(format_report(b_events, b_summaries, b_warm, f"baseline: {args.baseline}"))


if __name__ == "__main__":
    main()
