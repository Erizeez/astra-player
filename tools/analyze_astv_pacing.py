#!/usr/bin/env python3
"""
Offline ASTV frame-generation time & true decoded content-FPS analyzer.

Reads logcat output containing `ASTV_PACE_*`, `ASTV_XR_GEN_*`, and optional `PxrMetric` lines
from stdin, a saved log file (`--file`), or live ADB logcat (`--logcat`).
"""

import argparse
import re
import statistics
import subprocess
import sys
from typing import Dict, List, Optional, Tuple


BUCKET_LABELS = [
    "  <  9.0ms (<=90Hz early)",
    "  9.0-13ms (nominal 90Hz)",
    " 13.0-18ms (slight late) ",
    " 18.0-26ms (2x / 45Hz)   ",
    " 26.0-36ms (3x / 30Hz)   ",
    "  > 36.0ms (stall)       ",
]


def parse_kv(text: str) -> Dict[str, str]:
    out: Dict[str, str] = {}
    for tok in text.strip().split():
        if "=" in tok:
            k, v = tok.split("=", 1)
            out[k] = v.rstrip("%")
    return out


def fnum(d: Dict[str, str], k: str, default: float = 0.0) -> float:
    try:
        return float(d[k])
    except Exception:
        return default


def inum(d: Dict[str, str], k: str, default: int = 0) -> int:
    try:
        return int(float(d[k]))
    except Exception:
        return default


def render_histogram(title: str, buckets: List[int]) -> str:
    total = sum(buckets)
    if total <= 0:
        return ""
    lines = [f"### {title} (`N={total}`)"]
    lines.append("```")
    max_b = max(buckets) if buckets else 1
    for label, c in zip(BUCKET_LABELS, buckets):
        pct = 100.0 * c / total
        bar = "#" * int(round(28.0 * c / max(max_b, 1)))
        lines.append(f"{label}: {c:6d} ({pct:5.1f}%) {bar}")
    lines.append("```")
    return "\n".join(lines)


def analyze_lines(lines: List[str], label: str) -> str:
    pace_ticks: List[Dict[str, str]] = []
    pace_summary: Optional[Dict[str, str]] = None
    hists: Dict[str, List[int]] = {}
    xr_gen_ticks: List[Dict[str, str]] = []
    xr_gen_summary: Optional[Dict[str, str]] = None
    pxr_fps: List[int] = []
    pxr_frm_ms: List[float] = []
    pxr_gpu_ms: List[float] = []
    pxr_late: List[int] = []

    for raw in lines:
        if "ASTV_PACE_SUMMARY" in raw:
            idx = raw.find("ASTV_PACE_SUMMARY")
            pace_summary = parse_kv(raw[idx + len("ASTV_PACE_SUMMARY"):])
        elif "ASTV_PACE_TICK" in raw:
            idx = raw.find("ASTV_PACE_TICK")
            pace_ticks.append(parse_kv(raw[idx + len("ASTV_PACE_TICK"):]))
        elif "ASTV_PACE_HIST" in raw:
            idx = raw.find("ASTV_PACE_HIST")
            kv = parse_kv(raw[idx + len("ASTV_PACE_HIST"):])
            metric = kv.get("metric", "")
            if metric:
                hists[metric] = [inum(kv, f"b{i}") for i in range(6)]
        elif "ASTV_XR_GEN_SUMMARY" in raw:
            idx = raw.find("ASTV_XR_GEN_SUMMARY")
            xr_gen_summary = parse_kv(raw[idx + len("ASTV_XR_GEN_SUMMARY"):])
        elif "ASTV_XR_GEN_TICK" in raw:
            idx = raw.find("ASTV_XR_GEN_TICK")
            xr_gen_ticks.append(parse_kv(raw[idx + len("ASTV_XR_GEN_TICK"):]))
        elif "PxrMetric" in raw and "com.eriz.astraplayer.xr" in raw:
            m = re.search(r"FPS=(\d+)/\d+.*?FrmLate=(\d+).*?FrmGpu=([0-9.]+)ms,FrmTime=([0-9.]+)ms", raw)
            if m and int(m.group(1)) > 0:
                pxr_fps.append(int(m.group(1)))
                pxr_late.append(int(m.group(2)))
                pxr_gpu_ms.append(float(m.group(3)))
                pxr_frm_ms.append(float(m.group(4)))

    out: List[str] = [f"## ASTV Frame Pacing & Content-FPS Report ({label})", ""]

    if not pace_summary and not pace_ticks and not xr_gen_summary and not xr_gen_ticks:
        out.append("No `ASTV_PACE_*` or `ASTV_XR_GEN_*` telemetry found.")
        return "\n".join(out)

    # 1. True Content FPS vs Display FPS
    if pace_summary or pace_ticks:
        if pace_summary:
            src = pace_summary
            src_note = f"Session Summary (`frames={inum(src, 'frames')}`, `dur={fnum(src, 'durSec'):.1f}s`)"
        else:
            # Aggregate periodic ticks if user did not cleanly exit session yet
            src = {
                "xrFps": f"{statistics.mean(fnum(t, 'xrFps') for t in pace_ticks):.2f}",
                "relFps": f"{statistics.mean(fnum(t, 'relFps') for t in pace_ticks):.2f}" if any("relFps" in t for t in pace_ticks) else "-",
                "baseFps": f"{statistics.mean(fnum(t, 'baseFps') for t in pace_ticks):.2f}",
                "coreFps": f"{statistics.mean(fnum(t, 'coreFps') for t in pace_ticks):.2f}",
                "renderP50": f"{statistics.median(fnum(t, 'renderP50') for t in pace_ticks):.2f}",
                "renderP99": f"{max(fnum(t, 'renderP99') for t in pace_ticks):.2f}",
                "coreDtP50": f"{statistics.median(fnum(t, 'coreDtP50') for t in pace_ticks):.2f}",
                "coreDtP95": f"{max(fnum(t, 'coreDtP95') for t in pace_ticks):.2f}",
                "coreDtP99": f"{max(fnum(t, 'coreDtP99') for t in pace_ticks):.2f}",
                "baseRepPct": f"{statistics.mean(fnum(t, 'baseRep') for t in pace_ticks):.2f}",
                "coreRepPct": f"{statistics.mean(fnum(t, 'coreRep') for t in pace_ticks):.2f}",
                "baseSkip": str(sum(inum(t, "baseSkip") for t in pace_ticks)),
                "coreSkip": str(sum(inum(t, "coreSkip") for t in pace_ticks)),
                "baseDrop": str(sum(inum(t, "baseDrop") for t in pace_ticks)),
                "tileDrop": str(sum(inum(t, "tileDrop") for t in pace_ticks)),
                "maxStreak": str(max(inum(t, "maxStreak") for t in pace_ticks)),
                "ptsDiffP95": f"{max(fnum(t, 'ptsDiffP95') for t in pace_ticks):.1f}",
            }
            src_note = f"Aggregated from {len(pace_ticks)} live 5s ticks (still running)"

        out.append(f"### 1. Display FPS vs Decoded Content FPS ({src_note})")
        out.append("| Layer / Track | Effective FPS | Frame Interval P50 | P95 | P99 | Max | Repeat % | Overwrite-Skip | Codec Drop | Max Frozen Streak |")
        out.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
        out.append(
            f"| OpenXR Submit (`xr`) | **{fnum(src, 'xrFps'):.2f}** | "
            f"{fnum(src, 'renderP50'):.2f} ms | {fnum(src, 'renderP95'):.2f} ms | "
            f"{fnum(src, 'renderP99'):.2f} ms | {fnum(src, 'renderMax'):.2f} ms | — | — | — | — |"
        )
        out.append(
            f"| Base Video Track | **{fnum(src, 'baseFps'):.2f}** | "
            f"{fnum(src, 'baseDtP50'):.2f} ms | {fnum(src, 'baseDtP95'):.2f} ms | "
            f"{fnum(src, 'baseDtP99'):.2f} ms | — | "
            f"{fnum(src, 'baseRepPct'):.2f}% | {inum(src, 'baseSkip')} | {inum(src, 'baseDrop')} | — |"
        )
        out.append(
            f"| Gaze Core Tile | **{fnum(src, 'coreFps'):.2f}** | "
            f"{fnum(src, 'coreDtP50'):.2f} ms | {fnum(src, 'coreDtP95'):.2f} ms | "
            f"{fnum(src, 'coreDtP99'):.2f} ms | {fnum(src, 'coreDtMax'):.2f} ms | "
            f"{fnum(src, 'coreRepPct'):.2f}% | {inum(src, 'coreSkip')} | {inum(src, 'tileDrop')} | {inum(src, 'maxStreak')} |"
        )
        rel_summary = src.get("relFps")
        if rel_summary not in (None, "-"):
            out.append(f"- Base Decoder Release Rate (`relFps`): **{fnum(src, 'relFps'):.2f} FPS**")
        out.append(
            f"- Base vs Core PTS delta: P50=`{fnum(src, 'ptsDiffP50'):.1f} ms`, "
            f"P95=`{fnum(src, 'ptsDiffP95'):.1f} ms`, Max=`{fnum(src, 'ptsDiffMax'):.1f} ms`"
        )
        out.append("")

        if pace_ticks:
            out.append("### 2. Per-5s Live Pacing Timeline (`ASTV_PACE_TICK`)")
            out.append("| Window | xrFps | relFps | baseFps | coreFps | coreDtP95 | coreRep% | coreSkip | tileDrop | maxStreak |")
            out.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|")
            for idx, t in enumerate(pace_ticks[-12:], 1):
                rel_str = f"{fnum(t, 'relFps'):.1f}" if "relFps" in t else "-"
                out.append(
                    f"| #{idx} | {fnum(t, 'xrFps'):.1f} | {rel_str} | {fnum(t, 'baseFps'):.1f} | {fnum(t, 'coreFps'):.1f} | "
                    f"{fnum(t, 'coreDtP95'):.2f} | {fnum(t, 'coreRep'):.1f}% | {inum(t, 'coreSkip')} | "
                    f"{inum(t, 'tileDrop')} | {inum(t, 'maxStreak')} |"
                )
            out.append("")

    # 3. C++ Frame Generation Time & True GL GPU Time
    gen_src = xr_gen_summary
    if not gen_src and xr_gen_ticks:
        gen_src = {
            "n": str(sum(inum(t, "n") for t in xr_gen_ticks)),
            "intP50": f"{statistics.median(fnum(t, 'intP50') for t in xr_gen_ticks):.2f}",
            "intP95": f"{max(fnum(t, 'intP95') for t in xr_gen_ticks):.2f}",
            "intP99": f"{max(fnum(t, 'intP99') for t in xr_gen_ticks):.2f}",
            "intMax": f"{max(fnum(t, 'intMax') for t in xr_gen_ticks):.2f}",
            "genP50": f"{statistics.median(fnum(t, 'genP50') for t in xr_gen_ticks):.2f}",
            "genP95": f"{max(fnum(t, 'genP95') for t in xr_gen_ticks):.2f}",
            "genP99": f"{max(fnum(t, 'genP99') for t in xr_gen_ticks):.2f}",
            "genMax": f"{max(fnum(t, 'genMax') for t in xr_gen_ticks):.2f}",
            "gpuN": str(sum(inum(t, "gpuN") for t in xr_gen_ticks)),
            "gpuP50": f"{statistics.median(fnum(t, 'gpuP50') for t in xr_gen_ticks):.2f}",
            "gpuP95": f"{max(fnum(t, 'gpuP95') for t in xr_gen_ticks):.2f}",
            "gpuP99": f"{max(fnum(t, 'gpuP99') for t in xr_gen_ticks):.2f}",
            "gpuMax": f"{max(fnum(t, 'gpuMax') for t in xr_gen_ticks):.2f}",
        }
    if gen_src:
        out.append(f"### 3. OpenXR C++ Frame Generation & GPU Timing (`n={inum(gen_src, 'n')}`, `gpuN={inum(gen_src, 'gpuN')}`)")
        out.append("| Metric | P50 | P95 | P99 | Max |")
        out.append("|---|---:|---:|---:|---:|")
        out.append(
            f"| Display Interval (`xrEndFrame -> xrEndFrame`) | {fnum(gen_src, 'intP50'):.2f} ms | "
            f"{fnum(gen_src, 'intP95'):.2f} ms | {fnum(gen_src, 'intP99'):.2f} ms | {fnum(gen_src, 'intMax'):.2f} ms |"
        )
        out.append(
            f"| App Frame Gen (`xrWaitFrame -> xrEndFrame`) | {fnum(gen_src, 'genP50'):.2f} ms | "
            f"{fnum(gen_src, 'genP95'):.2f} ms | {fnum(gen_src, 'genP99'):.2f} ms | {fnum(gen_src, 'genMax'):.2f} ms |"
        )
        out.append(
            f"| App GL Eye Pass (`GL_TIME_ELAPSED`) | {fnum(gen_src, 'gpuP50'):.2f} ms | "
            f"{fnum(gen_src, 'gpuP95'):.2f} ms | {fnum(gen_src, 'gpuP99'):.2f} ms | {fnum(gen_src, 'gpuMax'):.2f} ms |"
        )
        out.append("")

    if pxr_fps:
        out.append(
            f"- `PxrMetric` (`n={len(pxr_fps)}s`): FPS avg=`{statistics.mean(pxr_fps):.2f}`, "
            f"min=`{min(pxr_fps)}`, FrmTime avg=`{statistics.mean(pxr_frm_ms):.2f} ms` "
            f"(max `{max(pxr_frm_ms):.2f} ms`), FrmGpu avg=`{statistics.mean(pxr_gpu_ms):.2f} ms`, "
            f"FrmLate avg=`{statistics.mean(pxr_late):.2f}/s`"
        )
        out.append("")

    for metric, title in [("renderDt", "4a. Histogram: OpenXR Render Interval"), ("coreContentDt", "4b. Histogram: Core Tile Content Interval")]:
        if metric in hists:
            h = render_histogram(title, hists[metric])
            if h:
                out.append(h)
                out.append("")

    return "\n".join(out)


def fetch_logcat(serial: Optional[str]) -> List[str]:
    cmd = ["adb"]
    if serial:
        cmd += ["-s", serial]
    cmd += ["logcat", "-d", "-v", "threadtime", "-s", "AstvPacing:*", "PxrMetric:*"]
    res = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if res.returncode != 0:
        raise RuntimeError(res.stderr.strip() or f"adb exited {res.returncode}")
    return res.stdout.splitlines()


def main() -> int:
    ap = argparse.ArgumentParser(description="Analyze ASTV frame generation & true video content pacing logs.")
    ap.add_argument("--file", "-f", help="Path to saved logcat file (default: stdin)")
    ap.add_argument("--logcat", action="store_true", help="Pull logs directly from ADB logcat")
    ap.add_argument("--serial", help="Optional ADB device serial")
    args = ap.parse_args()

    if args.logcat:
        lines = fetch_logcat(args.serial)
        label = f"adb logcat ({args.serial or 'default'})"
    elif args.file:
        with open(args.file, "r", encoding="utf-8", errors="ignore") as f:
            lines = f.read().splitlines()
        label = args.file
    else:
        lines = sys.stdin.read().splitlines()
        label = "stdin"

    print(analyze_lines(lines, label))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
