#!/usr/bin/env python3
"""
Parallel Blender -> NVENC 10-bit HEVC -> Single-File .astv Orchestrator.

Supports:
  - 16K VR180 Stereo (8192x8192/eye, 45.5 PPD) with uniform 6x4 or latitude-adaptive 18-tile ERP
  - 32K VR360 Stereo (16384x8192/eye, 45.5 PPD) with uniform 12x4 or latitude-adaptive 36-tile ERP
  - 12K VR180 Stereo (6144x6144/eye, 34.1 PPD) with 4x3 ERP

Never allocates a 16K/32K full-frame VRAM buffer in Blender: every tile renders only its exact
Cycles Panoramic Border-Crop region in parallel across worker processes, with full resume support.
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import subprocess
import sys
from typing import List, Tuple

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
BLENDER_WORKER_SCRIPT = os.path.join(SCRIPT_DIR, "blender_astv_render.py")
ASTV_PACK_SCRIPT = os.path.join(SCRIPT_DIR, "astv_pack.py")


def build_grid_plan(
    preset: str,
    adaptive_poles: bool = False,
) -> Tuple[dict, List[dict]]:
    """
    Returns (global_config, tile_jobs) where every tile has the EXACT SAME output SBS pixel size
    so Qualcomm MediaCodec can hot-swap tiles with zero reconfiguration!
    """
    if preset == "16k_180":
        projection = "EQUIRECT_180"
        h_fov = 180.0
        eye_w, eye_h = 8192, 8192
        base_eye_w, base_eye_h = 2048, 2048
        # Uniform 6x4 (24 tiles): core 1365x2048 -> padded to 1536x2304/eye = 3072x2304 SBS (45.5 PPD!)
        rows = 4
        tile_eye_w, tile_eye_h = 1536, 2304
        # 4 row origins in [0, 8192 - 2304 = 5888]
        row_ys = [0, 1920, 3968, 5888]
        col_counts = [3, 6, 6, 3] if adaptive_poles else [6, 6, 6, 6]
        grid_cols = 6
    elif preset == "32k_360":
        projection = "EQUIRECT_360"
        h_fov = 360.0
        eye_w, eye_h = 16384, 8192
        # 7680x1920 SBS (3840x1920/eye = 10.67 PPD isotropic 1:1!) fits Qualcomm max 7680x7680
        # while doubling peripheral sharpness above human acuity (>20° eccentricity < 8 PPD)!
        base_eye_w, base_eye_h = 3840, 1920
        # Uniform 12x4 (48 tiles) or latitude-adaptive [6, 12, 12, 6] (36 tiles): all 3072x2304 SBS (45.5 PPD!)
        rows = 4
        tile_eye_w, tile_eye_h = 1536, 2304
        row_ys = [0, 1920, 3968, 5888]
        col_counts = [6, 12, 12, 6] if adaptive_poles else [12, 12, 12, 12]
        grid_cols = 12
    elif preset == "12k_180":
        projection = "EQUIRECT_180"
        h_fov = 180.0
        eye_w, eye_h = 6144, 6144
        base_eye_w, base_eye_h = 2048, 2048
        rows = 3
        tile_eye_w, tile_eye_h = 1792, 2304
        row_ys = [0, 1920, 3840]
        col_counts = [2, 4, 2] if adaptive_poles else [4, 4, 4]
        grid_cols = 4
    else:
        raise ValueError(f"Unsupported preset: {preset}")

    lon_start = -h_fov * 0.5
    tile_jobs: List[dict] = []
    for r in range(rows):
        y0 = row_ys[r]
        y1 = y0 + tile_eye_h
        lat_max = 90.0 - (y0 / float(eye_h)) * 180.0
        lat_min = 90.0 - (y1 / float(eye_h)) * 180.0
        core_lat_max = 90.0 - (r / float(rows)) * 180.0
        core_lat_min = 90.0 - ((r + 1) / float(rows)) * 180.0

        cols_in_row = col_counts[r]
        # For latitude-adaptive polar rows (half columns), render Blender at half horizontal resolution
        # so the tile's pixel width stays identical (tile_eye_w) while covering 2x longitude span!
        row_full_eye_w = eye_w if cols_in_row == grid_cols else (eye_w // 2)
        max_x0 = row_full_eye_w - tile_eye_w
        if cols_in_row == 1:
            col_xs = [0]
        else:
            col_xs = [
                int(round(c * max_x0 / float(cols_in_row - 1)))
                for c in range(cols_in_row)
            ]

        for c in range(cols_in_row):
            x0 = col_xs[c]
            x1 = x0 + tile_eye_w
            lon_min = lon_start + (x0 / float(row_full_eye_w)) * h_fov
            lon_max = lon_start + (x1 / float(row_full_eye_w)) * h_fov
            core_lon_min = lon_start + (c / float(cols_in_row)) * h_fov
            core_lon_max = lon_start + ((c + 1) / float(cols_in_row)) * h_fov

            feather_h = 4.5 if h_fov <= 180.0 else 4.5
            feather_v = 5.0
            is_wrap = (projection == "EQUIRECT_360")
            tile_jobs.append({
                "id": f"r{r}_c{c}",
                "row": r,
                "col": c,
                "fullEyeWidth": row_full_eye_w,
                "fullEyeHeight": eye_h,
                "x0": x0,
                "y0": y0,
                "cropEyeWidth": tile_eye_w,
                "cropEyeHeight": tile_eye_h,
                "width": tile_eye_w * 2,
                "height": tile_eye_h,
                "lonMinDeg": round(lon_min, 4),
                "lonMaxDeg": round(lon_max, 4),
                "latMinDeg": round(lat_min, 4),
                "latMaxDeg": round(lat_max, 4),
                "coreLonMinDeg": round(core_lon_min, 4),
                "coreLonMaxDeg": round(core_lon_max, 4),
                "coreLatMinDeg": round(core_lat_min, 4),
                "coreLatMaxDeg": round(core_lat_max, 4),
                "featherLeftDeg": feather_h if (is_wrap or c > 0) else 0.0,
                "featherRightDeg": feather_h if (is_wrap or c < cols_in_row - 1) else 0.0,
                "featherTopDeg": feather_v if r > 0 else 0.0,
                "featherBottomDeg": feather_v if r < rows - 1 else 0.0,
            })

    cfg = {
        "projection": projection,
        "stereoLayout": "SBS_LR",
        "sourceWidth": eye_w * 2,
        "sourceHeight": eye_h,
        "baseEyeWidth": base_eye_w,
        "baseEyeHeight": base_eye_h,
        "gridCols": grid_cols,
        "gridRows": rows,
        "activeWindowCols": 2,
        "activeWindowRows": 2,
        "tileWidth": tile_eye_w * 2,
        "tileHeight": tile_eye_h,
    }
    return cfg, tile_jobs


def run_blender_job(blender_exe: str, blend_file: str, job_json_path: str) -> str:
    cmd = [
        blender_exe, "-b", blend_file,
        "--factory-startup",
        "-P", BLENDER_WORKER_SCRIPT,
        "--", "--job", job_json_path,
    ]
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    out = proc.stdout.decode("utf-8", errors="replace")
    if proc.returncode != 0:
        raise RuntimeError(f"Blender job {job_json_path} failed (exit {proc.returncode}):\n{out[-1500:]}")
    return job_json_path


def encode_png_seq_to_hevc(
    png_dir: str,
    out_mp4: str,
    fps: int,
    gop: int,
    cq: int,
    maxrate: str,
    target_w: int,
    target_h: int,
    add_silent_audio: bool = False,
    duration_sec: float = 0.0,
    still_loop_frames: int = 0,
) -> str:
    if os.path.isfile(out_mp4) and os.path.getsize(out_mp4) > 16384:
        return out_mp4
    if still_loop_frames > 0:
        frame0 = os.path.join(png_dir, "frame_00000.png")
        cmd = [
            "ffmpeg", "-hide_banner", "-y", "-v", "error",
            "-loop", "1",
            "-framerate", str(fps),
            "-i", frame0,
        ]
    else:
        pattern = os.path.join(png_dir, "frame_%05d.png")
        cmd = [
            "ffmpeg", "-hide_banner", "-y", "-v", "error",
            "-framerate", str(fps),
            "-start_number", "0",
            "-i", pattern,
        ]
    if add_silent_audio:
        cmd += ["-f", "lavfi", "-t", f"{duration_sec:.3f}", "-i", "anullsrc=channel_layout=stereo:sample_rate=48000"]

    vf = f"scale={target_w}:{target_h}:flags=lanczos,format=p010le"
    cmd += [
        "-map", "0:v:0",
        "-vf", vf,
    ]
    if still_loop_frames > 0:
        cmd += ["-frames:v", str(still_loop_frames)]
    cmd += [
        "-c:v", "hevc_nvenc", "-profile:v", "main10", "-preset", "p5", "-tune", "hq",
        "-rc", "vbr", "-cq", str(cq), "-b:v", "0", "-maxrate", maxrate, "-bufsize", "60M",
        "-g", str(gop), "-keyint_min", str(gop), "-bf", "0", "-forced-idr", "1",
        "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
        "-tag:v", "hvc1",
    ]
    if add_silent_audio:
        cmd += ["-map", "1:a:0", "-c:a", "aac", "-b:a", "128k", "-shortest"]
    else:
        cmd += ["-an"]
    cmd += ["-movflags", "+faststart", out_mp4]

    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if proc.returncode != 0:
        raise RuntimeError(f"FFmpeg encode failed for {out_mp4}:\n{proc.stderr.decode('utf-8', errors='replace')[-1000:]}")
    return out_mp4


def main() -> None:
    parser = argparse.ArgumentParser(description="Parallel Blender 16K/32K Tiled Renderer -> .astv")
    parser.add_argument("--blender", required=True, help="Path to blender.exe")
    parser.add_argument("--blend", required=True, help="Path to .blend scene file")
    parser.add_argument("--preset", choices=["12k_180", "16k_180", "32k_360"], default="16k_180")
    parser.add_argument("--adaptive-poles", action="store_true", help="Halve tile columns on polar rows")
    parser.add_argument("--frames", type=int, default=120, help="Total frames to render (must be multiple of gop)")
    parser.add_argument("--fps", type=int, default=60, help="Output frame rate (e.g. 30 or 60)")
    parser.add_argument("--gop", type=int, default=15, help="Fixed GOP size in frames")
    parser.add_argument("--samples", type=int, default=32, help="Cycles samples per pixel")
    parser.add_argument("--workers", type=int, default=2, help="Concurrent Blender processes")
    parser.add_argument("--work-dir", required=True, help="Working directory for intermediate frames/MP4s")
    parser.add_argument("--output", required=True, help="Final single-file .astv output path")
    parser.add_argument("--title", default="Blender Classroom 16K VR180", help="Title embedded in .astv")
    parser.add_argument("--no-sync-prop", action="store_true", help="Do not inject moving sync orb")
    parser.add_argument("--camera-breath", type=float, default=0.0, help="Optional camera gentle lateral sway (meters)")
    parser.add_argument("--still-loop-sec", type=float, default=0.0, help="Render 1 ultra-sharp frame per tile and encode as N-second loop")
    parser.add_argument("--camera-loc", default=None, help="Optional camera world position x,y,z (e.g. 0.75,-0.60,1.45)")
    parser.add_argument("--camera-yaw", type=float, default=None, help="Optional camera yaw in degrees")
    args = parser.parse_args()

    cam_loc = [float(v) for v in args.camera_loc.split(",")] if args.camera_loc else None

    os.makedirs(args.work_dir, exist_ok=True)
    jobs_dir = os.path.join(args.work_dir, "jobs")
    frames_root = os.path.join(args.work_dir, "frames")
    tiles_mp4_dir = os.path.join(args.work_dir, "tiles")
    os.makedirs(jobs_dir, exist_ok=True)
    os.makedirs(frames_root, exist_ok=True)
    os.makedirs(tiles_mp4_dir, exist_ok=True)

    cfg, tile_specs = build_grid_plan(args.preset, adaptive_poles=args.adaptive_poles)
    is_still_loop = args.still_loop_sec > 0.0
    render_frames = 1 if is_still_loop else args.frames
    encoded_frames = int(round(args.still_loop_sec * args.fps)) if is_still_loop else args.frames
    dur_sec = encoded_frames / float(args.fps)

    # Prepare Blender render jobs: 1 base job + N tile jobs, sharded into persistent worker batches
    # so each Blender process loads the scene BVH only ONCE (10x faster!).
    all_jobs: List[dict] = []

    base_frames_dir = os.path.join(frames_root, "base")
    all_jobs.append({
        "mode": "base",
        "id": "base",
        "projection": cfg["projection"],
        "stereoLayout": cfg["stereoLayout"],
        "eyeWidth": cfg["baseEyeWidth"],
        "eyeHeight": cfg["baseEyeHeight"],
        "samples": args.samples,
        "totalFrames": render_frames,
        "frameStart": 0,
        "frameEnd": render_frames - 1,
        "outDir": base_frames_dir,
        "addSyncProp": (not args.no_sync_prop) and (not is_still_loop),
        "cameraBreathMeters": 0.0 if is_still_loop else args.camera_breath,
        "cameraLocation": cam_loc,
        "cameraYawDeg": args.camera_yaw,
    })

    for ts in tile_specs:
        t_frames_dir = os.path.join(frames_root, ts["id"])
        all_jobs.append({
            "mode": "tile",
            "id": ts["id"],
            "projection": cfg["projection"],
            "stereoLayout": cfg["stereoLayout"],
            "fullEyeWidth": ts["fullEyeWidth"],
            "fullEyeHeight": ts["fullEyeHeight"],
            "x0": ts["x0"],
            "y0": ts["y0"],
            "cropEyeWidth": ts["cropEyeWidth"],
            "cropEyeHeight": ts["cropEyeHeight"],
            "samples": args.samples,
            "totalFrames": render_frames,
            "frameStart": 0,
            "frameEnd": render_frames - 1,
            "outDir": t_frames_dir,
            "addSyncProp": (not args.no_sync_prop) and (not is_still_loop),
            "cameraBreathMeters": 0.0 if is_still_loop else args.camera_breath,
            "cameraLocation": cam_loc,
            "cameraYawDeg": args.camera_yaw,
        })

    num_workers = max(1, min(args.workers, len(all_jobs)))
    worker_batches: List[List[dict]] = [[] for _ in range(num_workers)]
    for idx, jb in enumerate(all_jobs):
        worker_batches[idx % num_workers].append(jb)

    batch_paths: List[str] = []
    for w_idx, batch in enumerate(worker_batches):
        bp = os.path.join(jobs_dir, f"worker_batch_{w_idx}.json")
        with open(bp, "w", encoding="utf-8") as f:
            json.dump({"jobs": batch}, f, indent=2)
        batch_paths.append(bp)

    print(
        f"[render_blender_astv] Launching {num_workers} persistent Blender workers for {len(all_jobs)} tiles "
        f"(preset={args.preset}, adaptive={args.adaptive_poles}, renderFrames={render_frames}, "
        f"encodedFrames={encoded_frames}@{args.fps}fps, samples={args.samples})",
        flush=True,
    )

    done_count = 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=num_workers) as pool:
        futs = [pool.submit(run_blender_job, args.blender, args.blend, bp) for bp in batch_paths]
        for fut in concurrent.futures.as_completed(futs):
            bp = fut.result()
            done_count += 1
            print(f"[render_blender_astv] Worker finished [{done_count}/{num_workers}]: {os.path.basename(bp)}", flush=True)

    # Encode base + all tiles in parallel via RTX NVENC (up to 6 concurrent NVENC sessions)
    print("[render_blender_astv] Encoding PNG sequences via parallel hevc_nvenc ...", flush=True)
    base_mp4 = os.path.join(args.work_dir, "base.mp4")
    encode_tasks = [
        (base_frames_dir, base_mp4, 18, "40M", cfg["baseEyeWidth"] * 2, cfg["baseEyeHeight"], True),
    ]
    for ts in tile_specs:
        t_mp4 = os.path.join(tiles_mp4_dir, f"tile_{ts['id']}.mp4")
        encode_tasks.append((os.path.join(frames_root, ts["id"]), t_mp4, 17, "35M", ts["width"], ts["height"], False))

    still_f = encoded_frames if is_still_loop else 0
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        futs = [
            pool.submit(
                encode_png_seq_to_hevc,
                pdir, mp4, args.fps, args.gop, cq, mr, tw, th, audio, dur_sec, still_f,
            )
            for (pdir, mp4, cq, mr, tw, th, audio) in encode_tasks
        ]
        for fut in concurrent.futures.as_completed(futs):
            fut.result()

    # Create cover JPEG from frame 0 left eye of base pass
    cover_jpg = os.path.join(args.work_dir, "cover.jpg")
    frame0_base = os.path.join(base_frames_dir, "frame_00000.png")
    if os.path.isfile(frame0_base):
        subprocess.run(
            [
                "ffmpeg", "-hide_banner", "-y", "-v", "error",
                "-i", frame0_base,
                "-vf", "crop=iw/2:ih:0:0,scale=640:-1",
                "-q:v", "4", cover_jpg,
            ],
            check=False,
        )

    # Write intermediate .astratiled manifest and pack into single .astv
    manifest_path = os.path.join(args.work_dir, "manifest.astratiled")
    manifest = {
        "schemaVersion": 1,
        "format": "astra-tiled-vr-sbs",
        "title": args.title,
        "projection": cfg["projection"],
        "stereoLayout": cfg["stereoLayout"],
        "sourceWidth": cfg["sourceWidth"],
        "sourceHeight": cfg["sourceHeight"],
        "fps": float(args.fps),
        "durationSec": dur_sec,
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

    cmd_pack = [sys.executable, ASTV_PACK_SCRIPT, "pack-manifest", manifest_path, "-o", args.output]
    if os.path.isfile(cover_jpg):
        cmd_pack += ["--cover", cover_jpg]
    subprocess.run(cmd_pack, check=True)
    subprocess.run([sys.executable, ASTV_PACK_SCRIPT, "inspect", args.output], check=True)


if __name__ == "__main__":
    main()
