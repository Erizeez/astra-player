#!/usr/bin/env python3
"""
ASTV v1 (Astra Spatial Tiled Video) Packer, Transcoder & Inspector.

Subcommands:
  pack-manifest   Zero-reencode instant packing of an existing .astratiled folder into a single .astv file.
  transcode       Parallel RTX NVENC 10-bit HEVC transcode + single-file .astv packing from a monolithic MP4
                  (supports uniform grids and latitude-adaptive ERP grids for 12K/16K VR180 & 16K/32K VR360).
  inspect         Validate and print header, track, GOP, and bandwidth summary of an .astv file.
"""

from __future__ import annotations

import argparse
import json
import math
import os
import struct
import subprocess
import sys
import tempfile
from dataclasses import dataclass
from typing import Dict, List, Optional, Tuple

ASTV_MAGIC = b"ASTV"
ASTV_VERSION = 1
FLAG_HAS_COVER = 1 << 0
FLAG_HAS_AUDIO = 1 << 1
FRAME_FLAG_KEY = 1 << 0
HEADER_STRUCT = struct.Struct("<4sHHQIQIQIQIIIqIII12s")
assert HEADER_STRUCT.size == 96
INDEX_ENTRY_STRUCT = struct.Struct("<QII")
assert INDEX_ENTRY_STRUCT.size == 16
FRAME_HEADER_STRUCT = struct.Struct("<qII")
assert FRAME_HEADER_STRUCT.size == 16


@dataclass
class EncodedPacket:
    pts_us: int
    is_key: bool
    data: bytes


def run_checked(cmd: List[str], desc: str) -> bytes:
    proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace")[-1500:]
        raise RuntimeError(f"{desc} failed (exit {proc.returncode}):\n{err}")
    return proc.stdout


def probe_stream_info(path: str) -> dict:
    out = run_checked(
        [
            "ffprobe", "-v", "error",
            "-show_streams", "-show_format",
            "-of", "json", path,
        ],
        f"ffprobe {path}",
    )
    return json.loads(out.decode("utf-8"))


def parse_fraction(frac: str) -> Tuple[int, int]:
    if "/" in frac:
        n, d = frac.split("/", 1)
        return int(n), int(d)
    f = float(frac)
    return int(round(f * 1000)), 1000


def split_annexb_nals(data: bytes) -> List[bytes]:
    """Splits an Annex-B byte stream into individual NAL unit payloads (without start codes)."""
    nals: List[bytes] = []
    i = 0
    n = len(data)
    starts: List[Tuple[int, int]] = []
    while i < n - 2:
        if data[i] == 0 and data[i + 1] == 0:
            if data[i + 2] == 1:
                starts.append((i, i + 3))
                i += 3
                continue
            elif i + 3 < n and data[i + 2] == 0 and data[i + 3] == 1:
                starts.append((i, i + 4))
                i += 4
                continue
        i += 1
    for idx, (_, payload_start) in enumerate(starts):
        end = starts[idx + 1][0] if idx + 1 < len(starts) else n
        if end > payload_start:
            nals.append(data[payload_start:end])
    return nals


def extract_hevc_csd_and_packets(mp4_path: str) -> Tuple[bytes, List[EncodedPacket], Tuple[int, int], int, int]:
    """
    Uses FFmpeg zero-reencode bitstream extraction (`hevc_mp4toannexb` + `nut` or raw packet dump)
    to extract exact (pts_us, keyframe, annexB_payload) per frame plus Annex-B VPS+SPS+PPS csd-0.
    """
    info = probe_stream_info(mp4_path)
    vstream = next(s for s in info["streams"] if s["codec_type"] == "video")
    width = int(vstream["width"])
    height = int(vstream["height"])
    fps_num, fps_den = parse_fraction(vstream.get("r_frame_rate", "60/1"))

    # 1. Extract packet metadata (pts_time, size, flags) via ffprobe
    pkt_json = run_checked(
        [
            "ffprobe", "-v", "error",
            "-select_streams", "v:0",
            "-show_packets",
            "-show_entries", "packet=pts_time,dts_time,flags",
            "-of", "json",
            mp4_path,
        ],
        f"ffprobe video packets {mp4_path}",
    )
    pkt_meta = json.loads(pkt_json.decode("utf-8")).get("packets", [])

    # 2. Extract exact Annex-B framed stream via ffmpeg framecrc/matroska-free simple framed output:
    # Using `-f rawvideo` doesn't preserve packet boundaries, whereas `-f ivf` doesn't support HEVC.
    # Instead, write Annex-B stream to a temp file and parse Access Units cleanly using AUD/first_slice_segment_in_pic_flag!
    with tempfile.NamedTemporaryFile(suffix=".h265", delete=False) as tf:
        h265_path = tf.name
    try:
        run_checked(
            [
                "ffmpeg", "-hide_banner", "-y", "-v", "error",
                "-i", mp4_path,
                "-map", "0:v:0", "-c:v", "copy",
                "-bsf:v", "hevc_mp4toannexb,hevc_metadata=aud=insert",
                "-f", "hevc", h265_path,
            ],
            f"extract Annex-B HEVC from {mp4_path}",
        )
        with open(h265_path, "rb") as f:
            raw = f.read()
    finally:
        if os.path.exists(h265_path):
            os.remove(h265_path)

    # Split into Access Units by HEVC AUD NAL unit (nal_unit_type == 35)
    nals = split_annexb_nals(raw)
    aus: List[List[bytes]] = []
    current_au: List[bytes] = []
    vps = sps = pps = None

    for nal in nals:
        nal_type = (nal[0] >> 1) & 0x3F
        if nal_type == 32 and vps is None:
            vps = nal
        elif nal_type == 33 and sps is None:
            sps = nal
        elif nal_type == 34 and pps is None:
            pps = nal

        if nal_type == 35:  # AUD starts a new Access Unit
            if current_au:
                aus.append(current_au)
            current_au = []
        else:
            current_au.append(nal)
    if current_au:
        aus.append(current_au)

    if len(aus) != len(pkt_meta):
        # Fallback: synchronize count to minimum if trailing empty AU exists
        min_len = min(len(aus), len(pkt_meta))
        if abs(len(aus) - len(pkt_meta)) > 2:
            raise RuntimeError(f"AU count mismatch in {mp4_path}: AUs={len(aus)} vs packets={len(pkt_meta)}")
        aus = aus[:min_len]
        pkt_meta = pkt_meta[:min_len]

    csd_parts = [p for p in (vps, sps, pps) if p is not None]
    csd = b"".join(b"\x00\x00\x00\x01" + p for p in csd_parts)

    packets: List[EncodedPacket] = []
    for idx, (au_nals, meta) in enumerate(zip(aus, pkt_meta)):
        t_str = meta.get("pts_time") or meta.get("dts_time")
        if t_str is not None:
            pts_us = int(round(float(t_str) * 1_000_000.0))
        else:
            pts_us = int(round(idx * 1_000_000.0 * fps_den / fps_num))
        is_key = "K" in meta.get("flags", "")
        if not is_key:
            # Also check IDR/CRA NAL types (19, 20, 21)
            for nal in au_nals:
                nt = (nal[0] >> 1) & 0x3F
                if nt in (19, 20, 21):
                    is_key = True
                    break
        payload = b"".join(b"\x00\x00\x00\x01" + nal for nal in au_nals)
        packets.append(EncodedPacket(pts_us=pts_us, is_key=is_key, data=payload))

    # Normalize timestamps so stream starts at 0 us
    if packets:
        t0 = packets[0].pts_us
        if t0 != 0:
            for p in packets:
                p.pts_us = max(0, p.pts_us - t0)

    return csd, packets, (fps_num, fps_den), width, height


def build_aac_asc(sample_rate: int, channels: int, profile: int = 2) -> bytes:
    """Builds standard 2-byte MPEG-4 AudioSpecificConfig for AAC-LC (profile=2)."""
    sr_table = [96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350]
    sr_idx = sr_table.index(sample_rate) if sample_rate in sr_table else 3
    val = ((profile & 0x1F) << 11) | ((sr_idx & 0x0F) << 7) | ((channels & 0x0F) << 3)
    return struct.pack(">H", val)


def extract_aac_csd_and_packets(mp4_path: str) -> Tuple[Optional[dict], bytes, List[EncodedPacket]]:
    """Extracts raw AAC frames (ADTS-stripped) + 2-byte AudioSpecificConfig from an MP4 file."""
    info = probe_stream_info(mp4_path)
    astream = next((s for s in info["streams"] if s["codec_type"] == "audio"), None)
    if astream is None:
        return None, b"", []

    sample_rate = int(astream.get("sample_rate", 48000))
    channels = int(astream.get("channels", 2))

    # Extract ADTS AAC stream via ffmpeg (fast, zero-reencode when already AAC, else transcode to AAC-LC 192k)
    codec_name = astream.get("codec_name", "")
    with tempfile.NamedTemporaryFile(suffix=".aac", delete=False) as tf:
        aac_path = tf.name
    try:
        acodec_args = ["-c:a", "copy"] if codec_name == "aac" else ["-c:a", "aac", "-b:a", "192k"]
        run_checked(
            [
                "ffmpeg", "-hide_banner", "-y", "-v", "error",
                "-i", mp4_path,
                "-map", "0:a:0", *acodec_args,
                "-f", "adts", aac_path,
            ],
            f"extract ADTS AAC from {mp4_path}",
        )
        with open(aac_path, "rb") as f:
            raw = f.read()
    finally:
        if os.path.exists(aac_path):
            os.remove(aac_path)

    # Parse ADTS frames -> strip 7/9 byte ADTS header so MediaCodec receives pure raw AAC frames
    packets: List[EncodedPacket] = []
    pos = 0
    n = len(raw)
    frame_idx = 0
    while pos + 7 <= n:
        if raw[pos] != 0xFF or (raw[pos + 1] & 0xF0) != 0xF0:
            pos += 1
            continue
        protection_absent = raw[pos + 1] & 0x01
        header_len = 7 if protection_absent else 9
        frame_len = ((raw[pos + 3] & 0x03) << 11) | (raw[pos + 4] << 3) | ((raw[pos + 5] & 0xE0) >> 5)
        if frame_len <= header_len or pos + frame_len > n:
            break
        payload = raw[pos + header_len : pos + frame_len]
        pts_us = int(round(frame_idx * 1024.0 * 1_000_000.0 / sample_rate))
        packets.append(EncodedPacket(pts_us=pts_us, is_key=True, data=payload))
        pos += frame_len
        frame_idx += 1

    asc = build_aac_asc(sample_rate, channels, profile=2)
    audio_meta = {
        "present": len(packets) > 0,
        "mime": "audio/mp4a-latm",
        "sampleRate": sample_rate,
        "channels": channels,
    }
    return audio_meta, asc, packets


def group_video_into_gops(packets: List[EncodedPacket], gop_frames: int) -> List[List[EncodedPacket]]:
    """Groups frames into fixed-cadence GOPs starting on keyframes (aligned to gop_frames)."""
    if not packets:
        return []
    gops: List[List[EncodedPacket]] = []
    for i in range(0, len(packets), gop_frames):
        gops.append(packets[i : i + gop_frames])
    return gops


def group_audio_into_gops(audio_packets: List[EncodedPacket], gop_base_pts: List[int]) -> List[List[EncodedPacket]]:
    """Buckets audio frames into the matching GOP time intervals [gop_base_pts[k], gop_base_pts[k+1])."""
    gop_count = len(gop_base_pts)
    buckets: List[List[EncodedPacket]] = [[] for _ in range(gop_count)]
    if not audio_packets or gop_count == 0:
        return buckets
    g = 0
    for pkt in audio_packets:
        while g + 1 < gop_count and pkt.pts_us >= gop_base_pts[g + 1]:
            g += 1
        buckets[g].append(pkt)
    return buckets


def write_astv_file(
    out_path: str,
    metadata: dict,
    codec_configs: List[bytes],
    gop_base_pts: List[int],
    gop_track_packets: List[List[List[EncodedPacket]]],  # [gopIdx][trackId] -> List[EncodedPacket]
    duration_us: int,
    gop_frames: int,
    fps_num: int,
    fps_den: int,
    cover_jpeg: bytes = b"",
) -> None:
    gop_count = len(gop_base_pts)
    track_count = len(codec_configs)
    has_audio = bool(metadata.get("audio", {}).get("present", False))
    flags = (FLAG_HAS_COVER if cover_jpeg else 0) | (FLAG_HAS_AUDIO if has_audio else 0)

    meta_bytes = json.dumps(metadata, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

    # Encode Codec Config Block
    cfg_buf = bytearray()
    for cfg in codec_configs:
        cfg_buf += struct.pack("<I", len(cfg))
        cfg_buf += cfg
    cfg_bytes = bytes(cfg_buf)

    # Calculate exact section offsets
    offset = HEADER_STRUCT.size
    metadata_offset = offset
    offset += len(meta_bytes)

    cover_offset = offset if cover_jpeg else 0
    offset += len(cover_jpeg)

    codec_config_offset = offset
    offset += len(cfg_bytes)

    # Align GOP index to 8 bytes
    pad_idx = (8 - (offset % 8)) % 8
    offset += pad_idx
    gop_index_offset = offset
    gop_index_size = gop_count * 8 + gop_count * track_count * INDEX_ENTRY_STRUCT.size
    offset += gop_index_size

    # Align payload start to 4096 bytes for clean SMB/disk sector alignment
    pad_payload = (4096 - (offset % 4096)) % 4096
    payload_start = offset + pad_payload

    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "wb") as f:
        # Reserve header + fixed tables; write payloads first after seeking to payload_start
        f.seek(payload_start)
        index_entries: List[Tuple[int, int, int]] = []
        for g in range(gop_count):
            for t in range(track_count):
                pkts = gop_track_packets[g][t]
                chunk_offset = f.tell()
                chunk_bytes = 0
                for p in pkts:
                    fflags = FRAME_FLAG_KEY if p.is_key else 0
                    hdr = FRAME_HEADER_STRUCT.pack(p.pts_us, len(p.data), fflags)
                    f.write(hdr)
                    f.write(p.data)
                    chunk_bytes += FRAME_HEADER_STRUCT.size + len(p.data)
                index_entries.append((chunk_offset, chunk_bytes, len(pkts)))

        # Write header + metadata + cover + codec configs + GOP index
        f.seek(0)
        header = HEADER_STRUCT.pack(
            ASTV_MAGIC,
            ASTV_VERSION,
            flags,
            metadata_offset,
            len(meta_bytes),
            cover_offset,
            len(cover_jpeg),
            codec_config_offset,
            len(cfg_bytes),
            gop_index_offset,
            gop_index_size,
            gop_count,
            track_count,
            duration_us,
            gop_frames,
            fps_num,
            fps_den,
            b"\x00" * 12,
        )
        f.write(header)
        f.write(meta_bytes)
        if cover_jpeg:
            f.write(cover_jpeg)
        f.write(cfg_bytes)
        if pad_idx:
            f.write(b"\x00" * pad_idx)
        for pts in gop_base_pts:
            f.write(struct.pack("<q", pts))
        for off, sz, fcnt in index_entries:
            f.write(INDEX_ENTRY_STRUCT.pack(off, sz, fcnt))
        if pad_payload:
            f.write(b"\x00" * pad_payload)


def pack_from_manifest(manifest_path: str, out_path: str, cover_path: Optional[str] = None) -> None:
    manifest_dir = os.path.dirname(os.path.abspath(manifest_path))
    with open(manifest_path, "r", encoding="utf-8") as f:
        m = json.load(f)

    gop_frames = int(m.get("gopFrames", 15))
    base_file = os.path.join(manifest_dir, m["base"]["file"])
    print(f"[astv_pack] Extracting base video & audio from {base_file} ...", flush=True)
    base_csd, base_pkts, (fps_num, fps_den), base_w, base_h = extract_hevc_csd_and_packets(base_file)
    audio_meta, audio_csd, audio_pkts = extract_aac_csd_and_packets(base_file)
    if audio_meta is None:
        audio_meta = {"present": False, "mime": "audio/mp4a-latm", "sampleRate": 48000, "channels": 2}

    base_gops = group_video_into_gops(base_pkts, gop_frames)
    gop_count = len(base_gops)
    gop_base_pts = [g[0].pts_us for g in base_gops]
    audio_gops = group_audio_into_gops(audio_pkts, gop_base_pts)

    tiles = m["tiles"]
    tile_csds: List[bytes] = []
    tile_gops_list: List[List[List[EncodedPacket]]] = []
    meta_tiles: List[dict] = []

    for idx, t in enumerate(tiles):
        t_file = os.path.join(manifest_dir, t["file"])
        print(f"[astv_pack] Extracting tile [{idx + 1}/{len(tiles)}] {t['id']} ({t_file}) ...", flush=True)
        t_csd, t_pkts, _, tw, th = extract_hevc_csd_and_packets(t_file)
        # Snap tile frame PTS to exact base frame PTS when frame indices match 1:1 (guarantees 0-us PTS lockstep)
        for fi in range(min(len(t_pkts), len(base_pkts))):
            t_pkts[fi].pts_us = base_pkts[fi].pts_us
        t_gops = group_video_into_gops(t_pkts, gop_frames)
        while len(t_gops) < gop_count:
            t_gops.append([])
        tile_csds.append(t_csd)
        tile_gops_list.append(t_gops[:gop_count])

        t_meta = {
            "id": t["id"],
            "trackId": idx + 2,
            "row": int(t["row"]),
            "col": int(t["col"]),
            "width": tw,
            "height": th,
            "lonMinDeg": float(t["lonMinDeg"]),
            "lonMaxDeg": float(t["lonMaxDeg"]),
            "latMinDeg": float(t["latMinDeg"]),
            "latMaxDeg": float(t["latMaxDeg"]),
            "coreLonMinDeg": float(t["coreLonMinDeg"]),
            "coreLonMaxDeg": float(t["coreLonMaxDeg"]),
            "coreLatMinDeg": float(t["coreLatMinDeg"]),
            "coreLatMaxDeg": float(t["coreLatMaxDeg"]),
            "featherLeftDeg": float(t.get("featherLeftDeg", 0.0)),
            "featherRightDeg": float(t.get("featherRightDeg", 0.0)),
            "featherTopDeg": float(t.get("featherTopDeg", 0.0)),
            "featherBottomDeg": float(t.get("featherBottomDeg", 0.0)),
        }
        for opt_k in ("midLonMinDeg", "midLonMaxDeg", "midLatMinDeg", "midLatMaxDeg"):
            if opt_k in t:
                t_meta[opt_k] = float(t[opt_k])
        if "cubeFace" in t and int(t["cubeFace"]) >= 0:
            t_meta["cubeFace"] = int(t["cubeFace"])
        meta_tiles.append(t_meta)

    # Track 0 = Audio, Track 1 = Base Video, Track 2..N+1 = Tiles
    codec_configs = [audio_csd, base_csd] + tile_csds
    gop_track_packets: List[List[List[EncodedPacket]]] = []
    for g in range(gop_count):
        row_tracks = [audio_gops[g], base_gops[g]] + [tg[g] for tg in tile_gops_list]
        gop_track_packets.append(row_tracks)

    frame_dur_us = int(round(1_000_000.0 * fps_den / fps_num))
    duration_us = (base_pkts[-1].pts_us + frame_dur_us) if base_pkts else int(float(m.get("durationSec", 0)) * 1_000_000)

    cover_jpeg = b""
    if cover_path and os.path.isfile(cover_path):
        with open(cover_path, "rb") as cf:
            cover_jpeg = cf.read()

    astv_meta = {
        "schemaVersion": 1,
        "title": m.get("title", os.path.splitext(os.path.basename(out_path))[0]),
        "projection": m.get("projection", "EQUIRECT_180"),
        "stereoLayout": m.get("stereoLayout", "SBS_LR"),
        "sourceWidth": int(m.get("sourceWidth", 12288)),
        "sourceHeight": int(m.get("sourceHeight", 6144)),
        "fps": round(fps_num / fps_den, 4),
        "fpsNum": fps_num,
        "fpsDen": fps_den,
        "durationSec": round(duration_us / 1_000_000.0, 4),
        "gopFrames": gop_frames,
        "gridCols": int(m.get("gridCols", 4)),
        "gridRows": int(m.get("gridRows", 3)),
        "activeWindowCols": int(m.get("activeWindowCols", 2)),
        "activeWindowRows": int(m.get("activeWindowRows", 2)),
        "maxActiveSlots": int(m.get("maxActiveSlots", int(m.get("activeWindowCols", 2)) * int(m.get("activeWindowRows", 2)))),
        "base": {k: v for k, v in [("width", base_w), ("height", base_h), ("mime", "video/hevc"), ("projection", str(m["base"]["projection"]) if "projection" in m.get("base", {}) else None)] if v is not None},
        "audio": audio_meta,
        "tiles": meta_tiles,
    }
    if "tileCoding" in m:
        astv_meta["tileCoding"] = m["tileCoding"]
    if "residualGainHi" in m:
        astv_meta["residualGainHi"] = float(m["residualGainHi"])
    if "residualGainMid" in m:
        astv_meta["residualGainMid"] = float(m["residualGainMid"])
    if "colorTransfer" in m:
        astv_meta["colorTransfer"] = str(m["colorTransfer"])
    if "hdrPeakNits" in m:
        astv_meta["hdrPeakNits"] = float(m["hdrPeakNits"])
    if "colorRange" in m:
        astv_meta["colorRange"] = str(m["colorRange"])

    write_astv_file(
        out_path=out_path,
        metadata=astv_meta,
        codec_configs=codec_configs,
        gop_base_pts=gop_base_pts,
        gop_track_packets=gop_track_packets,
        duration_us=duration_us,
        gop_frames=gop_frames,
        fps_num=fps_num,
        fps_den=fps_den,
        cover_jpeg=cover_jpeg,
    )
    size_mb = os.path.getsize(out_path) / (1024 * 1024)
    print(f"[astv_pack] SUCCESS -> {out_path} ({size_mb:.2f} MB, gops={gop_count}, tracks={len(codec_configs)})", flush=True)


def inspect_astv(astv_path: str) -> None:
    file_size = os.path.getsize(astv_path)
    with open(astv_path, "rb") as f:
        hdr = HEADER_STRUCT.unpack(f.read(HEADER_STRUCT.size))
        (
            magic, version, flags,
            meta_off, meta_sz,
            cover_off, cover_sz,
            cfg_off, cfg_sz,
            idx_off, idx_sz,
            gop_count, track_count,
            duration_us, gop_frames, fps_num, fps_den, _
        ) = hdr
        if magic != ASTV_MAGIC:
            raise ValueError(f"Invalid ASTV magic: {magic!r}")
        f.seek(meta_off)
        meta = json.loads(f.read(meta_sz).decode("utf-8"))

        f.seek(cfg_off)
        cfg_lens = []
        for _ in range(track_count):
            (clen,) = struct.unpack("<I", f.read(4))
            f.seek(clen, os.SEEK_CUR)
            cfg_lens.append(clen)

        f.seek(idx_off)
        base_pts = [struct.unpack("<q", f.read(8))[0] for _ in range(gop_count)]
        track_bytes = [0] * track_count
        track_frames = [0] * track_count
        max_gop_span = 0
        for g in range(gop_count):
            g_min = file_size
            g_max = 0
            for t in range(track_count):
                off, sz, fc = INDEX_ENTRY_STRUCT.unpack(f.read(INDEX_ENTRY_STRUCT.size))
                track_bytes[t] += sz
                track_frames[t] += fc
                if sz > 0:
                    g_min = min(g_min, off)
                    g_max = max(g_max, off + sz)
            if g_max > g_min:
                max_gop_span = max(max_gop_span, g_max - g_min)

    dur_sec = max(duration_us / 1_000_000.0, 0.001)
    base_mbps = (track_bytes[1] * 8.0 / 1_000_000.0) / dur_sec if track_count > 1 else 0.0
    tile_mbps = [(track_bytes[t] * 8.0 / 1_000_000.0) / dur_sec for t in range(2, track_count)]
    max_slots = int(meta.get("maxActiveSlots", int(meta.get("activeWindowCols", 2)) * int(meta.get("activeWindowRows", 2))))
    peak_n_tracks = 1 + max_slots
    avg_active_mbps = (sum(sorted(tile_mbps, reverse=True)[:max_slots]) + base_mbps) if tile_mbps else base_mbps

    print(f"=== ASTV v{version} Inspection: {astv_path} ===")
    print(f"  File Size       : {file_size / (1024 * 1024):.2f} MB ({file_size:,} bytes)")
    print(f"  Title           : {meta.get('title')}")
    print(f"  Projection      : {meta.get('projection')} | BaseProj: {meta.get('base', {}).get('projection', 'EQUIRECT')} | ColorRange: {meta.get('colorRange', 'limited')} | Stereo: {meta.get('stereoLayout')}")
    print(f"  Source Res      : {meta.get('sourceWidth')}x{meta.get('sourceHeight')} @ {fps_num}/{fps_den} fps ({dur_sec:.2f}s)")
    print(f"  Grid / Active   : {meta.get('gridCols')}x{meta.get('gridRows')} ({len(meta.get('tiles', []))} tiles), active {meta.get('activeWindowCols')}x{meta.get('activeWindowRows')} (slots={max_slots})")
    print(f"  GOPs / Index    : {gop_count} GOPs ({gop_frames}f/GOP), index={idx_sz / 1024:.1f} KB, max GOP span={max_gop_span / (1024 * 1024):.2f} MB")
    print(f"  Cover / Audio   : cover={cover_sz / 1024:.1f} KB, audio={meta.get('audio', {}).get('present')} ({track_frames[0]} frames)")
    print(f"  CSD-0 Sizes     : {cfg_lens}")
    print(f"  Bitrate (Base)  : {base_mbps:.2f} Mbps ({track_frames[1]} frames)")
    print(f"  Peak {peak_n_tracks}-Track BW : {avg_active_mbps:.2f} Mbps ({avg_active_mbps / 8.0:.2f} MB/s SMB/LAN)")


def main() -> None:
    parser = argparse.ArgumentParser(description="ASTV v1 Packer & Inspector")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_pack = sub.add_parser("pack-manifest", help="Zero-reencode pack .astratiled folder into a single .astv")
    p_pack.add_argument("manifest", help="Path to .astratiled JSON manifest")
    p_pack.add_argument("-o", "--output", required=True, help="Output .astv file path")
    p_pack.add_argument("--cover", default=None, help="Optional cover JPEG path")

    p_insp = sub.add_parser("inspect", help="Inspect and verify an .astv file")
    p_insp.add_argument("file", help="Path to .astv file")

    args = parser.parse_args()
    if args.cmd == "pack-manifest":
        pack_from_manifest(args.manifest, args.output, args.cover)
    elif args.cmd == "inspect":
        inspect_astv(args.file)


if __name__ == "__main__":
    main()
