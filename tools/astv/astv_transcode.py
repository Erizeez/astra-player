#!/usr/bin/env python3
"""
Parallel RTX NVENC Transcoder: Monolithic 12K/16K/32K VR180/VR360 MP4 -> Single-File .astv.

Supports uniform grids and latitude-adaptive polar column reduction (saves ~25-30% size with
identical effective PPD across the hemisphere/sphere, while keeping all tiles at uniform pixel
dimensions for zero-reconfigure Qualcomm MediaCodec hot-swapping).
"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from typing import List

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
ASTV_PACK_SCRIPT = os.path.join(SCRIPT_DIR, "astv_pack.py")
sys.path.insert(0, SCRIPT_DIR)
from render_blender_astv import build_grid_plan  # noqa: E402
from astv_pack import probe_stream_info  # noqa: E402

COLOR_ARGS = [
    "-colorspace", "bt709",
    "-color_primaries", "bt709",
    "-color_trc", "bt709",
    "-color_range", "tv",
]


def run_nvenc_batch(
    in_file: str,
    start_time: str | None,
    duration_sec: float | None,
    batch_tiles: List[dict],
    cfg: dict,
    work_dir: str,
    include_base: bool,
    gop: int,
    base_cq: int,
    tile_cq: int,
    base_maxrate: str,
    tile_maxrate: str,
) -> None:
    info = probe_stream_info(in_file)
    vstream = next(s for s in info["streams"] if s["codec_type"] == "video")
    src_w = int(vstream["width"])
    src_h = int(vstream["height"])
    src_eye_w = src_w // 2
    src_eye_h = src_h
    has_audio = any(s["codec_type"] == "audio" for s in info["streams"])

    n_split = len(batch_tiles) * 2 + (1 if include_base else 0)
    labels = [f"s{i}" for i in range(n_split)]
    fc = [f"[0:v]split={n_split}" + "".join(f"[{l}]" for l in labels)]
    idx = 0

    cmd = ["ffmpeg", "-hide_banner", "-y", "-v", "warning"]
    if start_time:
        cmd += ["-ss", start_time]
    if duration_sec is not None:
        cmd += ["-t", f"{duration_sec:.3f}"]
    cmd += ["-i", in_file]
    out_args: List[str] = []

    if include_base:
        bl = labels[idx]; idx += 1
        bw, bh = cfg["baseEyeWidth"] * 2, cfg["baseEyeHeight"]
        fc.append(f"[{bl}]scale={bw}:{bh}:flags=lanczos,format=p010le[vbase]")
        out_args += ["-map", "[vbase]"]
        if has_audio:
            out_args += ["-map", "0:a:0", "-c:a", "aac", "-b:a", "192k"]
        else:
            out_args += ["-an"]
        out_args += [
            "-c:v", "hevc_nvenc", "-profile:v", "main10", "-preset", "p5", "-tune", "hq",
            "-rc", "vbr", "-cq", str(base_cq), "-b:v", "0", "-maxrate", base_maxrate, "-bufsize", "50M",
            "-g", str(gop), "-keyint_min", str(gop), "-bf", "0", "-forced-idr", "1",
            "-tag:v", "hvc1", "-movflags", "+faststart", *COLOR_ARGS,
            os.path.join(work_dir, "base.mp4"),
        ]

    for ts in batch_tiles:
        ll = labels[idx]; idx += 1
        rl = labels[idx]; idx += 1
        tid = ts["id"]
        # Map tile's normalized longitude/latitude crop onto source eye dimensions
        h_fov = 180.0 if cfg["projection"] == "EQUIRECT_180" else 360.0
        lon_start = -h_fov * 0.5
        cx0 = int(round((ts["lonMinDeg"] - lon_start) / h_fov * src_eye_w))
        cx1 = int(round((ts["lonMaxDeg"] - lon_start) / h_fov * src_eye_w))
        cy0 = int(round((90.0 - ts["latMaxDeg"]) / 180.0 * src_eye_h))
        cy1 = int(round((90.0 - ts["latMinDeg"]) / 180.0 * src_eye_h))
        cw = max(64, min(src_eye_w - cx0, cx1 - cx0))
        ch = max(64, min(src_eye_h - cy0, cy1 - cy0))
        tw_eye = ts["cropEyeWidth"]
        th_eye = ts["cropEyeHeight"]

        scale_l = f",scale={tw_eye}:{th_eye}:flags=lanczos" if (cw != tw_eye or ch != th_eye) else ""
        scale_r = scale_l
        fc.append(f"[{ll}]crop={cw}:{ch}:{cx0}:{cy0}{scale_l}[l_{tid}]")
        fc.append(f"[{rl}]crop={cw}:{ch}:{src_eye_w + cx0}:{cy0}{scale_r}[r_{tid}]")
        fc.append(f"[l_{tid}][r_{tid}]hstack=inputs=2,format=p010le[v_{tid}]")
        out_args += [
            "-map", f"[v_{tid}]", "-an",
            "-c:v", "hevc_nvenc", "-profile:v", "main10", "-preset", "p5", "-tune", "hq",
            "-rc", "vbr", "-cq", str(tile_cq), "-b:v", "0", "-maxrate", tile_maxrate, "-bufsize", "60M",
            "-g", str(gop), "-keyint_min", str(gop), "-bf", "0", "-forced-idr", "1",
            "-tag:v", "hvc1", "-movflags", "+faststart", *COLOR_ARGS,
            os.path.join(work_dir, "tiles", f"tile_{tid}.mp4"),
        ]

    cmd += ["-filter_complex", ";".join(fc)] + out_args
    print(f"[astv_transcode] Running NVENC batch (base={include_base}, tiles={[t['id'] for t in batch_tiles]})", flush=True)
    subprocess.run(cmd, check=True)


def main() -> None:
    parser = argparse.ArgumentParser(description="Transcode monolithic 12K/16K/32K SBS VR MP4 -> single-file .astv")
    parser.add_argument("input", help="Source SBS VR180/VR360 MP4 file")
    parser.add_argument("-o", "--output", required=True, help="Output .astv path")
    parser.add_argument("--preset", choices=["12k_180", "16k_180", "32k_360"], default="12k_180")
    parser.add_argument("--adaptive-poles", action="store_true", help="Halve tile columns on polar rows")
    parser.add_argument("--ss", default=None, help="Optional start timestamp (e.g. 00:05:00)")
    parser.add_argument("--duration", type=float, default=None, help="Optional duration in seconds")
    parser.add_argument("--gop", type=int, default=15, help="Fixed GOP frames (default 15)")
    parser.add_argument("--batch-size", type=int, default=6, help="Concurrent NVENC tiles per FFmpeg pass")
    parser.add_argument("--work-dir", required=True, help="Temporary working directory")
    parser.add_argument("--title", default=None, help="Display title embedded in .astv")
    args = parser.parse_args()

    os.makedirs(os.path.join(args.work_dir, "tiles"), exist_ok=True)
    cfg, tile_specs = build_grid_plan(args.preset, adaptive_poles=args.adaptive_poles)

    for i in range(0, len(tile_specs), args.batch_size):
        batch = tile_specs[i : i + args.batch_size]
        run_nvenc_batch(
            in_file=args.input,
            start_time=args.ss,
            duration_sec=args.duration,
            batch_tiles=batch,
            cfg=cfg,
            work_dir=args.work_dir,
            include_base=(i == 0),
            gop=args.gop,
            base_cq=19,
            tile_cq=17,
            base_maxrate="25M",
            tile_maxrate="35M",
        )

    manifest_path = os.path.join(args.work_dir, "manifest.astratiled")
    title = args.title or os.path.splitext(os.path.basename(args.output))[0]
    manifest = {
        "schemaVersion": 1,
        "format": "astra-tiled-vr-sbs",
        "title": title,
        "projection": cfg["projection"],
        "stereoLayout": cfg["stereoLayout"],
        "sourceWidth": cfg["sourceWidth"],
        "sourceHeight": cfg["sourceHeight"],
        "gopFrames": args.gop,
        "gridCols": cfg["gridCols"],
        "gridRows": cfg["gridRows"],
        "activeWindowCols": cfg["activeWindowCols"],
        "activeWindowRows": cfg["activeWindowRows"],
        "base": {
            "file": "base.mp4",
            "width": cfg["baseEyeWidth"] * 2,
            "height": cfg["baseEyeHeight"],
        },
        "tiles": [
            {
                "id": ts["id"],
                "row": ts["row"],
                "col": ts["col"],
                "file": f"tiles/tile_{ts['id']}.mp4",
                "width": ts["width"],
                "height": ts["height"],
                "lonMinDeg": ts["lonMinDeg"],
                "lonMaxDeg": ts["lonMaxDeg"],
                "latMinDeg": ts["latMinDeg"],
                "latMaxDeg": ts["latMaxDeg"],
                "coreLonMinDeg": ts["coreLonMinDeg"],
                "coreLonMaxDeg": ts["coreLonMaxDeg"],
                "coreLatMinDeg": ts["coreLatMinDeg"],
                "coreLatMaxDeg": ts["coreLatMaxDeg"],
                "featherLeftDeg": ts["featherLeftDeg"],
                "featherRightDeg": ts["featherRightDeg"],
                "featherTopDeg": ts["featherTopDeg"],
                "featherBottomDeg": ts["featherBottomDeg"],
            }
            for ts in tile_specs
        ],
    }
    with open(manifest_path, "w", encoding="utf-8") as f:
        json.dump(manifest, f, indent=2, ensure_ascii=False)

    subprocess.run([sys.executable, ASTV_PACK_SCRIPT, "pack-manifest", manifest_path, "-o", args.output], check=True)
    subprocess.run([sys.executable, ASTV_PACK_SCRIPT, "inspect", args.output], check=True)


if __name__ == "__main__":
    main()
