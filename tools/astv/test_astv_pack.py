#!/usr/bin/env python3
"""Regression tests for tools/astv/astv_pack.py metadata preservation."""

import io
import json
import os
import shutil
import struct
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

import astv_pack  # noqa: E402


def _make_minimal_annexb_hevc_mp4(path: str) -> None:
    """Create a tiny valid Annex-B HEVC MP4 using ffmpeg if available, or test pack-level metadata directly."""
    import subprocess

    subprocess.run(
        [
            "ffmpeg", "-hide_banner", "-y", "-v", "error",
            "-f", "lavfi", "-i", "color=c=black:s=64x64:r=30:d=0.1",
            "-c:v", "libx265", "-x265-params", "log-level=error:keyint=3:min-keyint=3",
            "-an", path,
        ],
        check=True,
    )


class AstvPackRegressionTest(unittest.TestCase):
    def test_pack_preserves_base_projection_and_color_range(self):
        tmp = tempfile.mkdtemp(prefix="astv_pack_test_")
        try:
            base_mp4 = os.path.join(tmp, "base.mp4")
            tile_mp4 = os.path.join(tmp, "tile_0.mp4")
            try:
                _make_minimal_annexb_hevc_mp4(base_mp4)
                shutil.copyfile(base_mp4, tile_mp4)
            except Exception as exc:
                self.skipTest(f"ffmpeg/libx265 unavailable for synthetic MP4 creation: {exc}")

            manifest_path = os.path.join(tmp, "manifest.astratiled")
            out_astv = os.path.join(tmp, "test_out.astv")
            manifest = {
                "title": "Pack Regression Test",
                "projection": "EAC_360",
                "stereoLayout": "SBS_LR",
                "sourceWidth": 32768,
                "sourceHeight": 8192,
                "fps": 30.0,
                "fpsNum": 30,
                "fpsDen": 1,
                "gopFrames": 3,
                "gridCols": 1,
                "gridRows": 1,
                "activeWindowCols": 1,
                "activeWindowRows": 1,
                "maxActiveSlots": 1,
                "tileCoding": "rgb",
                "colorTransfer": "hlg_bt2020",
                "colorRange": "full",
                "hdrPeakNits": 1000.0,
                "base": {
                    "file": "base.mp4",
                    "width": 64,
                    "height": 64,
                    "projection": "EAC_3X2",
                },
                "audio": {"present": False},
                "tiles": [
                    {
                        "id": "f0_r0_c0",
                        "cubeFace": 0,
                        "row": 0,
                        "col": 0,
                        "width": 64,
                        "height": 64,
                        "lonMinDeg": -45.55,
                        "lonMaxDeg": 45.55,
                        "latMinDeg": -45.55,
                        "latMaxDeg": 45.55,
                        "coreLonMinDeg": -45.0,
                        "coreLonMaxDeg": 45.0,
                        "coreLatMinDeg": -45.0,
                        "coreLatMaxDeg": 45.0,
                        "featherLeftDeg": 0.55,
                        "featherRightDeg": 0.55,
                        "featherTopDeg": 0.55,
                        "featherBottomDeg": 0.55,
                        "file": "tile_0.mp4",
                    }
                ],
            }
            with open(manifest_path, "w", encoding="utf-8") as mf:
                json.dump(manifest, mf)

            astv_pack.pack_from_manifest(manifest_path, out_astv)

            with open(out_astv, "rb") as f:
                hdr = astv_pack.HEADER_STRUCT.unpack(f.read(astv_pack.HEADER_STRUCT.size))
                magic, _, _, meta_off, meta_sz = hdr[:5]
                self.assertEqual(magic, astv_pack.ASTV_MAGIC)
                f.seek(meta_off)
                embedded = json.loads(f.read(meta_sz).decode("utf-8"))

            self.assertEqual(embedded["base"].get("projection"), "EAC_3X2")
            self.assertEqual(embedded.get("colorRange"), "full")
            self.assertEqual(embedded.get("tileCoding"), "rgb")
            self.assertEqual(embedded.get("colorTransfer"), "hlg_bt2020")

            buf = io.StringIO()
            with redirect_stdout(buf):
                astv_pack.inspect_astv(out_astv)
            inspected = buf.getvalue()
            self.assertIn("BaseProj: EAC_3X2", inspected)
            self.assertIn("ColorRange: full", inspected)
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


if __name__ == "__main__":
    unittest.main()
