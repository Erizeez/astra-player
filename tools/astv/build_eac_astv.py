#!/usr/bin/env python3
"""
ASTV Trick-1 EAC Encoder: 100% Isotropic 54-Tile (6 Faces x 3x3) Equi-Angular Cubemap
Laplacian Multi-Band Y/U/V Residual Packer (D_EAC_6Tile_7inst topology).

Outputs 54 SBS tiles (3072x1536 = 1536x1536/eye @ 45.51 PPD) + 5760x1440 Base (8.0 PPD):
  - Zero polar over-sampling (~25% smaller file than 12x4 uniform ERP at identical 45.51 PPD!)
  - Identical 100% linear BT.709 OES laplacian_yuv_v3 encoding (ABS_Y_SPAN=0.54, ABS_MID_SPAN=0.22)
  - Strict 8-frame short GOP (133ms @ 60fps), bf=0, forced-idr, explicit bt709/tv VUI
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import os
import shutil
import subprocess
import sys
from typing import Dict, List, Tuple

import numpy as np
from PIL import Image

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
ASTV_PACK_SCRIPT = os.path.join(SCRIPT_DIR, "astv_pack.py")
sys.path.insert(0, SCRIPT_DIR)
from render_blender_astv import build_grid_plan  # noqa: E402
from build_laplacian_astv import (  # noqa: E402
    ABS_MID_SPAN,
    ABS_Y_SPAN,
    encode_base_constqp,
    rgb_to_luma_bt709,
    stitch_16k_luma_sphere,
)

# Must match TiledProjectionMeshFactory.EAC_FACE_BASES & AstvEglFeatherPipeline GLSL verbatim:
# faceId -> (uFace, vFace, nFace) with u x v = -n
EAC_FACE_BASES: Dict[int, Tuple[Tuple[float, float, float], Tuple[float, float, float], Tuple[float, float, float]]] = {
    0: ((1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, -1.0)),   # FRONT (-Z)
    1: ((0.0, 0.0, 1.0), (0.0, 1.0, 0.0), (1.0, 0.0, 0.0)),    # RIGHT (+X)
    2: ((-1.0, 0.0, 0.0), (0.0, 1.0, 0.0), (0.0, 0.0, 1.0)),   # BACK  (+Z)
    3: ((0.0, 0.0, -1.0), (0.0, 1.0, 0.0), (-1.0, 0.0, 0.0)),  # LEFT  (-X)
    4: ((1.0, 0.0, 0.0), (0.0, 0.0, 1.0), (0.0, 1.0, 0.0)),    # TOP   (+Y)
    5: ((1.0, 0.0, 0.0), (0.0, 0.0, -1.0), (0.0, -1.0, 0.0)),  # BOTTOM(-Y)
}


def stitch_32k_luma_sphere(
    tile_specs: List[dict],
    frames_root: str,
    frame_idx: int = 0,
    full_eye_w: int = 16384,
    full_eye_h: int = 8192,
) -> Tuple[np.ndarray, np.ndarray]:
    """Stitches all 48 uniform 32K ERP PNG tiles into seamless 16384x8192/eye luma canvases."""
    accum_l = np.zeros((full_eye_h, full_eye_w), dtype=np.float32)
    accum_r = np.zeros((full_eye_h, full_eye_w), dtype=np.float32)
    weight = np.zeros((full_eye_h, full_eye_w), dtype=np.float32)

    for ts in tile_specs:
        png_path = os.path.join(frames_root, ts["id"], f"frame_{frame_idx:05d}.png")
        img = np.asarray(Image.open(png_path).convert("RGB"), dtype=np.float32) / 255.0
        tw = img.shape[1] // 2
        th = img.shape[0]
        yl = rgb_to_luma_bt709(img[:, :tw, :])
        yr = rgb_to_luma_bt709(img[:, tw:, :])

        wx = np.minimum(np.linspace(0.05, 1.0, tw, dtype=np.float32), np.linspace(1.0, 0.05, tw, dtype=np.float32))
        wy = np.minimum(np.linspace(0.05, 1.0, th, dtype=np.float32), np.linspace(1.0, 0.05, th, dtype=np.float32))
        w2d = np.clip(wx[None, :] * 8.0, 0.05, 1.0) * np.clip(wy[:, None] * 8.0, 0.05, 1.0)

        x0 = ts["x0"]
        y0 = ts["y0"]
        xs = (x0 + np.arange(tw)) % full_eye_w
        ys = np.clip(y0 + np.arange(th), 0, full_eye_h - 1)
        accum_l[np.ix_(ys, xs)] += yl * w2d
        accum_r[np.ix_(ys, xs)] += yr * w2d
        weight[np.ix_(ys, xs)] += w2d

    safe_w = np.maximum(weight, 1e-5)
    return accum_l / safe_w, accum_r / safe_w


def sample_eac_from_equirect(
    full_eye: np.ndarray,
    face_id: int,
    alpha_min_deg: float,
    alpha_max_deg: float,
    beta_min_deg: float,
    beta_max_deg: float,
    out_w: int,
    out_h: int,
) -> np.ndarray:
    """Bilinearly reprojects an EAC angular rectangle [alpha_min..alpha_max] x [beta_min..beta_max] from ERP eye luma."""
    fh, fw = full_eye.shape[:2]
    u = (np.arange(out_w, dtype=np.float32) + 0.5) / float(out_w)
    v = (np.arange(out_h, dtype=np.float32) + 0.5) / float(out_h)
    alphas = np.deg2rad(alpha_min_deg + u * (alpha_max_deg - alpha_min_deg))
    betas = np.deg2rad(beta_max_deg - v * (beta_max_deg - beta_min_deg))  # row 0 = top (beta_max)

    ta = np.tan(alphas)[None, :].astype(np.float32)
    tb = np.tan(betas)[:, None].astype(np.float32)
    u_vec, v_vec, n_vec = EAC_FACE_BASES[face_id]

    dx = ta * u_vec[0] + tb * v_vec[0] + n_vec[0]
    dy = ta * u_vec[1] + tb * v_vec[1] + n_vec[1]
    dz = ta * u_vec[2] + tb * v_vec[2] + n_vec[2]
    inv_len = 1.0 / np.sqrt(dx * dx + dy * dy + dz * dz)

    lons = np.rad2deg(np.arctan2(dx * inv_len, -dz * inv_len))
    lats = np.rad2deg(np.arcsin(np.clip(dy * inv_len, -1.0, 1.0)))

    xs = (((lons + 180.0) % 360.0) / 360.0) * fw - 0.5
    ys = ((90.0 - lats) / 180.0) * fh - 0.5

    x0 = np.floor(xs).astype(np.int32) % fw
    x1 = (x0 + 1) % fw
    fx = (xs - np.floor(xs)).astype(np.float32)

    y0 = np.clip(np.floor(ys).astype(np.int32), 0, fh - 1)
    y1 = np.clip(y0 + 1, 0, fh - 1)
    fy = (ys - np.floor(ys)).astype(np.float32)

    r0 = (1.0 - fx) * full_eye[y0, x0] + fx * full_eye[y0, x1]
    r1 = (1.0 - fx) * full_eye[y1, x0] + fx * full_eye[y1, x1]
    return ((1.0 - fy) * r0 + fy * r1).astype(np.float32)


def build_eac_tile_specs(eye_px: int = 1536, core_deg: float = 30.0, pad_deg: float = 1.875) -> List[dict]:
    specs: List[dict] = []
    for face in range(6):
        for r in range(3):
            b0 = -45.0 + r * core_deg
            b1 = b0 + core_deg
            for c in range(3):
                a0 = -45.0 + c * core_deg
                a1 = a0 + core_deg
                a_min = a0 - pad_deg
                a_max = a1 + pad_deg
                b_min = b0 - pad_deg
                b_max = b1 + pad_deg
                c_alpha = 0.5 * (a_min + a_max)
                half_mid = a_max - a_min
                specs.append({
                    "id": f"f{face}_r{r}_c{c}",
                    "cubeFace": face,
                    "row": r,
                    "col": c,
                    "width": eye_px * 2,
                    "height": eye_px,
                    "lonMinDeg": round(a_min, 4),
                    "lonMaxDeg": round(a_max, 4),
                    "latMinDeg": round(b_min, 4),
                    "latMaxDeg": round(b_max, 4),
                    "coreLonMinDeg": round(a0, 4),
                    "coreLonMaxDeg": round(a1, 4),
                    "coreLatMinDeg": round(b0, 4),
                    "coreLatMaxDeg": round(b1, 4),
                    "midLonMinDeg": round(c_alpha - half_mid, 4),
                    "midLonMaxDeg": round(c_alpha + half_mid, 4),
                    "midLatMinDeg": round(b_min, 4),
                    "midLatMaxDeg": round(b_max, 4),
                    "featherLeftDeg": pad_deg,
                    "featherRightDeg": pad_deg,
                    "featherTopDeg": pad_deg,
                    "featherBottomDeg": pad_deg,
                })
    return specs


def encode_eac_laplacian_tile_worker(
    ts: dict,
    hi_l: np.ndarray,
    hi_r: np.ndarray,
    mid_l: np.ndarray,
    mid_r: np.ndarray,
    out_mp4: str,
    fps: int,
    gop: int,
    total_frames: int,
    qp: int = 22,
) -> str:
    face = int(ts["cubeFace"])
    tw = int(ts["width"]) // 2
    th = int(ts["height"])
    mw = tw // 2
    mh = th // 2

    a_min = float(ts["lonMinDeg"])
    a_max = float(ts["lonMaxDeg"])
    b_min = float(ts["latMinDeg"])
    b_max = float(ts["latMaxDeg"])
    c_alpha = 0.5 * (a_min + a_max)
    m_min = float(ts["midLonMinDeg"])
    m_max = float(ts["midLonMaxDeg"])

    y_sbs = np.empty((th, tw * 2), dtype=np.uint16)
    u_sbs = np.empty((mh, mw * 2), dtype=np.uint16)
    v_sbs = np.empty((mh, mw * 2), dtype=np.uint16)

    for eye_idx, (hi_eye, mid_eye) in enumerate(((hi_l, mid_l), (hi_r, mid_r))):
        mid_left = sample_eac_from_equirect(mid_eye, face, m_min, c_alpha, b_min, b_max, mw, mh)
        cb_norm = (mid_left - 0.5) * ABS_MID_SPAN
        u_eye = np.clip(np.round(512.0 + cb_norm * 896.0), 64, 960).astype(np.uint16)

        mid_right = sample_eac_from_equirect(mid_eye, face, c_alpha, m_max, b_min, b_max, mw, mh)
        cr_norm = (mid_right - 0.5) * ABS_MID_SPAN
        v_eye = np.clip(np.round(512.0 + cr_norm * 896.0), 64, 960).astype(np.uint16)

        fovea_32k = sample_eac_from_equirect(hi_eye, face, a_min, a_max, b_min, b_max, tw, th)
        y_norm = 0.5 + (fovea_32k - 0.5) * ABS_Y_SPAN
        y_eye = np.clip(np.round(64.0 + y_norm * 876.0), 64, 940).astype(np.uint16)

        y_sbs[:, eye_idx * tw : (eye_idx + 1) * tw] = y_eye
        u_sbs[:, eye_idx * mw : (eye_idx + 1) * mw] = u_eye
        v_sbs[:, eye_idx * mw : (eye_idx + 1) * mw] = v_eye

    raw_frame = y_sbs.tobytes() + u_sbs.tobytes() + v_sbs.tobytes()
    sbs_w = tw * 2
    tmp_yuv = out_mp4 + ".frame0.yuv"
    try:
        with open(tmp_yuv, "wb") as yf:
            yf.write(raw_frame)
        cmd = [
            "ffmpeg", "-hide_banner", "-y", "-v", "error",
            "-stream_loop", str(total_frames - 1),
            "-f", "rawvideo", "-pix_fmt", "yuv420p10le",
            "-s", f"{sbs_w}x{th}",
            "-r", str(fps),
            "-i", tmp_yuv,
            "-frames:v", str(total_frames),
            "-vf", "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709:range=tv,format=p010le",
            "-c:v", "hevc_nvenc", "-profile:v", "main10", "-preset", "p5", "-tune", "hq",
            "-rc", "constqp", "-qp", str(qp),
            "-g", str(gop), "-keyint_min", str(gop), "-bf", "0", "-forced-idr", "1",
            "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv",
            "-tag:v", "hvc1", "-an", "-movflags", "+faststart", out_mp4,
        ]
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        if proc.returncode != 0:
            err = proc.stderr.decode("utf-8", errors="replace")
            raise RuntimeError(f"FFmpeg EAC encode failed on {ts['id']} (exit {proc.returncode}):\n{err[-1000:]}")
    finally:
        if os.path.exists(tmp_yuv):
            os.remove(tmp_yuv)
    return out_mp4


def main() -> None:
    parser = argparse.ArgumentParser(description="Build 54-Tile (6 Faces x 3x3) EAC Trick-1 Laplacian v3 .astv")
    parser.add_argument("--erp-work-dir", required=True, help="Existing ERP work dir containing frames/ and optionally base.mp4")
    parser.add_argument("--work-dir", required=True, help="EAC output working dir")
    parser.add_argument("--output", required=True, help="Output .astv file path")
    parser.add_argument("--title", default="Classroom 32K EAC 6-Slot (8→22.8→45.5 PPD)")
    parser.add_argument("--tile-qp", type=int, default=22)
    parser.add_argument("--base-qp", type=int, default=22)
    parser.add_argument("--base-width", type=int, default=5760)
    parser.add_argument("--base-height", type=int, default=1440)
    parser.add_argument("--duration", type=float, default=10.0)
    parser.add_argument("--fps", type=int, default=60)
    parser.add_argument("--gop", type=int, default=8)
    parser.add_argument("--skip-existing-tiles", action="store_true")
    args = parser.parse_args()

    frames_root = os.path.join(args.erp_work_dir, "frames")
    tiles_mp4_dir = os.path.join(args.work_dir, "tiles")
    os.makedirs(args.work_dir, exist_ok=True)
    os.makedirs(tiles_mp4_dir, exist_ok=True)

    total_frames = int(round(args.duration * args.fps))
    total_frames = max(args.gop, (total_frames // args.gop) * args.gop)
    dur_sec = total_frames / float(args.fps)

    # 1. Reuse or encode 5760x1440 Base MP4
    base_dir = os.path.join(frames_root, "base")
    base_png = os.path.join(base_dir, "frame_00000.png")
    erp_base_mp4 = os.path.join(args.erp_work_dir, "base.mp4")
    eac_base_mp4 = os.path.join(args.work_dir, "base.mp4")
    if os.path.isfile(erp_base_mp4) and os.path.getsize(erp_base_mp4) > 1024 * 1024:
        print(f"[build_eac_astv] Reusing Base MP4 from {erp_base_mp4}", flush=True)
        shutil.copy2(erp_base_mp4, eac_base_mp4)
    else:
        print(f"[build_eac_astv] Encoding {args.base_width}x{args.base_height} Base (qp={args.base_qp}, gop={args.gop}) ...", flush=True)
        encode_base_constqp(
            base_dir, eac_base_mp4, args.fps, args.gop, args.base_qp,
            args.base_width, args.base_height,
            add_silent_audio=True, duration_sec=dur_sec, still_loop_frames=total_frames,
        )

    # 2. Prepare 54 EAC tile specs
    eac_tiles = build_eac_tile_specs(eye_px=1536, core_deg=30.0, pad_deg=1.875)
    pending = []
    reused = 0
    for ts in eac_tiles:
        out_mp4 = os.path.join(tiles_mp4_dir, f"tile_{ts['id']}.mp4")
        if args.skip_existing_tiles and os.path.isfile(out_mp4) and os.path.getsize(out_mp4) > 16384:
            reused += 1
        else:
            pending.append(ts)

    if pending:
        _, erp_specs = build_grid_plan("32k_360", adaptive_poles=False)
        print("[build_eac_astv] Stitching 32K (16384x8192/eye) + 16K (8192x4096/eye) ERP luma spheres ...", flush=True)
        hi_l, hi_r = stitch_32k_luma_sphere(erp_specs, frames_root, frame_idx=0)
        mid_l, mid_r = stitch_16k_luma_sphere(erp_specs, frames_root, frame_idx=0)

        print(f"[build_eac_astv] Encoding {len(pending)} EAC 3072x1536 tiles (qp={args.tile_qp}, gop={args.gop}) ...", flush=True)
        done = 0
        with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
            futs = [
                pool.submit(
                    encode_eac_laplacian_tile_worker,
                    ts, hi_l, hi_r, mid_l, mid_r,
                    os.path.join(tiles_mp4_dir, f"tile_{ts['id']}.mp4"),
                    args.fps, args.gop, total_frames, args.tile_qp,
                )
                for ts in pending
            ]
            for fut in concurrent.futures.as_completed(futs):
                fut.result()
                done += 1
                if done % 9 == 0 or done == len(pending):
                    print(f"[build_eac_astv] Encoded EAC tiles [{done}/{len(pending)}]", flush=True)
    else:
        print(f"[build_eac_astv] Reused all {reused} existing EAC tiles.", flush=True)

    # 3. Manifest & Pack .astv
    cover_jpg = os.path.join(args.work_dir, "cover.jpg")
    subprocess.run(
        ["ffmpeg", "-hide_banner", "-y", "-v", "error", "-i", base_png, "-vf", "crop=iw/2:ih:0:0,scale=640:-1", "-q:v", "4", cover_jpg],
        check=False,
    )

    manifest_tiles = [dict(ts, file=f"tiles/tile_{ts['id']}.mp4") for ts in eac_tiles]
    manifest_path = os.path.join(args.work_dir, "manifest.astratiled")
    manifest = {
        "schemaVersion": 1,
        "format": "astra-tiled-vr-sbs",
        "title": args.title,
        "tileCoding": "laplacian_yuv_v3",
        "residualGainHi": ABS_Y_SPAN,
        "residualGainMid": ABS_MID_SPAN,
        "projection": "EAC_360",
        "stereoLayout": "SBS_LR",
        "sourceWidth": 32768,
        "sourceHeight": 8192,
        "fps": float(args.fps),
        "durationSec": dur_sec,
        "gopFrames": args.gop,
        "gridCols": 3,
        "gridRows": 3,
        "activeWindowCols": 3,
        "activeWindowRows": 2,
        "maxActiveSlots": 6,
        "base": {"file": "base.mp4", "width": args.base_width, "height": args.base_height},
        "tiles": manifest_tiles,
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
