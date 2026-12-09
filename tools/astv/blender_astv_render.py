#!/usr/bin/env python3
"""
Blender internal worker script invoked by `render_blender_astv.py`:
  blender -b <scene.blend> -P blender_astv_render.py -- --job <job.json>

Renders either:
  - The 4K base equirectangular stereo stream (`mode == "base"`), OR
  - One exact sub-tile crop using Cycles Panoramic Border-Crop (`mode == "tile"`),
    so Blender NEVER allocates a 16K/32K full-frame VRAM buffer!

Uses Cycles OptiX on NVIDIA RTX GPUs (with automatic CUDA/CPU fallback) and injects a clean
panoramic ODS stereoscopic rig + optional smooth animated test motion (subtle pendulum/orbit
or camera breathing) so temporal 0-frame PTS sync can be verified across every tile boundary.
"""

from __future__ import annotations

import json
import math
import os
import sys

import bpy
from mathutils import Euler, Vector


def parse_args() -> dict:
    argv = sys.argv
    if "--" not in argv:
        raise SystemExit("Usage: blender -b scene.blend -P blender_astv_render.py -- --job job.json")
    custom = argv[argv.index("--") + 1 :]
    job_path = None
    i = 0
    while i < len(custom):
        if custom[i] == "--job" and i + 1 < len(custom):
            job_path = custom[i + 1]
            i += 2
        else:
            i += 1
    if not job_path:
        raise SystemExit("Missing --job <path>")
    with open(job_path, "r", encoding="utf-8") as f:
        return json.load(f)


def enable_optix_or_cuda(scene: bpy.types.Scene) -> str:
    scene.render.engine = "CYCLES"
    prefs = bpy.context.preferences.addons.get("cycles")
    if prefs is None:
        scene.cycles.device = "CPU"
        return "CPU"
    cprefs = prefs.preferences
    for backend in ("OPTIX", "CUDA"):
        try:
            cprefs.compute_device_type = backend
            cprefs.get_devices()
            gpu_found = False
            for d in cprefs.devices:
                if d.type == backend:
                    d.use = True
                    gpu_found = True
                else:
                    d.use = False
            if gpu_found:
                scene.cycles.device = "GPU"
                return backend
        except Exception:
            continue
    scene.cycles.device = "CPU"
    return "CPU"


def ensure_vr_camera(scene: bpy.types.Scene, job: dict) -> bpy.types.Object:
    projection = job["projection"]  # "EQUIRECT_180" or "EQUIRECT_360"
    is_stereo = job["stereoLayout"] in ("SBS_LR", "TB_LR")

    # Find existing camera position as smart indoor anchor (e.g. Classroom camera)
    orig_cam = scene.camera
    if orig_cam is not None:
        base_loc = orig_cam.matrix_world.translation.copy()
        # Extract yaw only so the horizon stays strictly level (critical for VR comfort!)
        orig_rot = orig_cam.matrix_world.to_euler("XYZ")
        base_yaw = orig_rot.z
    else:
        base_loc = Vector((0.0, -2.0, 1.5))
        base_yaw = 0.0

    # Optional explicit override from job config
    if "cameraLocation" in job and job["cameraLocation"]:
        base_loc = Vector(job["cameraLocation"])
    if "cameraYawDeg" in job and job["cameraYawDeg"] is not None:
        base_yaw = math.radians(float(job["cameraYawDeg"]))

    cam_data = bpy.data.cameras.new("AstvVrCamera")
    cam_obj = bpy.data.objects.new("AstvVrCamera", cam_data)
    scene.collection.objects.link(cam_obj)
    scene.camera = cam_obj

    cam_obj.location = base_loc
    # In Blender, camera looking horizontally along +Y has X=90 deg pitch, Y=0 roll, Z=yaw
    cam_obj.rotation_euler = Euler((math.pi * 0.5, 0.0, base_yaw), "XYZ")

    cam_data.type = "PANO"
    # Blender 4.x uses cam_data.panorama_type (Cycles moved from cycles.panorama_type)
    if hasattr(cam_data, "panorama_type"):
        cam_data.panorama_type = "EQUIRECTANGULAR"
        if projection == "EQUIRECT_180":
            cam_data.longitude_min = -math.pi * 0.5
            cam_data.longitude_max = math.pi * 0.5
        else:
            cam_data.longitude_min = -math.pi
            cam_data.longitude_max = math.pi
        cam_data.latitude_min = -math.pi * 0.5
        cam_data.latitude_max = math.pi * 0.5
    else:
        cam_data.cycles.panorama_type = "EQUIRECTANGULAR"
        if projection == "EQUIRECT_180":
            cam_data.cycles.longitude_min = -math.pi * 0.5
            cam_data.cycles.longitude_max = math.pi * 0.5
        else:
            cam_data.cycles.longitude_min = -math.pi
            cam_data.cycles.longitude_max = math.pi
        cam_data.cycles.latitude_min = -math.pi * 0.5
        cam_data.cycles.latitude_max = math.pi * 0.5

    cam_data.clip_start = 0.05
    cam_data.clip_end = 500.0
    # Disable depth-of-field blur so every detail is razor sharp for 45 PPD evaluation
    cam_data.dof.use_dof = False

    if is_stereo:
        scene.render.use_multiview = True
        scene.render.views_format = "STEREO_3D"
        cam_data.stereo.interocular_distance = float(job.get("ipdMeters", 0.064))
        cam_data.stereo.convergence_distance = float(job.get("convergenceMeters", 3.0))
        cam_data.stereo.use_spherical_stereo = True
        cam_data.stereo.use_pole_merge = True
        cam_data.stereo.pole_merge_angle_from = math.radians(60.0)
        cam_data.stereo.pole_merge_angle_to = math.radians(75.0)
        scene.render.image_settings.views_format = "STEREO_3D"
        scene.render.image_settings.stereo_3d_format.display_mode = (
            "SIDEBYSIDE" if job["stereoLayout"] == "SBS_LR" else "TOPBOTTOM"
        )
        scene.render.image_settings.stereo_3d_format.use_sidebyside_crosseyed = False
    else:
        scene.render.use_multiview = False

    return cam_obj


def add_sync_verification_prop(scene: bpy.types.Scene, cam_obj: bpy.types.Object, total_frames: int) -> None:
    """
    Optionally adds a clean, glossy rotating calibration clock/orbit sphere in front of the VR
    camera so moving edges sweep smoothly across tile seams (making 0-frame PTS sync immediately
    observable without cluttering the classic Classroom interior).
    """
    forward = cam_obj.matrix_world.to_quaternion() @ Vector((0.0, 0.0, -1.0))
    right = cam_obj.matrix_world.to_quaternion() @ Vector((1.0, 0.0, 0.0))
    up = Vector((0.0, 0.0, 1.0))
    pivot_loc = cam_obj.location + forward * 1.85 + up * 0.05

    pivot = bpy.data.objects.new("AstvSyncPivot", None)
    pivot.location = pivot_loc
    pivot.rotation_euler = cam_obj.rotation_euler.copy()
    scene.collection.objects.link(pivot)

    # Create a crisp metallic + high-contrast banded sphere orbiting gently across center seam
    bpy.ops.mesh.primitive_uv_sphere_add(segments=48, ring_count=24, radius=0.11, location=(0.0, 0.0, 0.0))
    orb = bpy.context.active_object
    orb.name = "AstvSyncOrb"
    orb.parent = pivot
    orb.location = Vector((0.45, 0.0, 0.0))

    mat = bpy.data.materials.new("AstvSyncOrbMat")
    mat.use_nodes = True
    nt = mat.node_tree
    bsdf = nt.nodes.get("Principled BSDF")
    checker = nt.nodes.new("ShaderNodeTexChecker")
    checker.inputs["Scale"].default_value = 12.0
    checker.inputs["Color1"].default_value = (0.04, 0.55, 0.95, 1.0)
    checker.inputs["Color2"].default_value = (0.98, 0.96, 0.92, 1.0)
    nt.links.new(checker.outputs["Color"], bsdf.inputs["Base Color"])
    bsdf.inputs["Roughness"].default_value = 0.22
    orb.data.materials.append(mat)

    # Smooth 360-degree loop over total_frames
    scene.frame_start = 0
    scene.frame_end = max(0, total_frames - 1)
    for frame in (0, total_frames):
        angle = 2.0 * math.pi * (frame / max(1, total_frames))
        # Orbit in front plane (local X-Y of camera-aligned pivot)
        orb.location = Vector((0.55 * math.cos(angle), 0.22 * math.sin(angle), 0.12 * math.sin(2.0 * angle)))
        orb.keyframe_insert(data_path="location", frame=frame)
    if orb.animation_data and orb.animation_data.action:
        for fc in orb.animation_data.action.fcurves:
            for kp in fc.keyframe_points:
                kp.interpolation = "LINEAR"


def render_single_job(scene: bpy.types.Scene, cam_obj: bpy.types.Object, base_loc: Vector, job: dict) -> None:
    total_frames = int(job["totalFrames"])
    if job["mode"] == "base":
        scene.render.resolution_x = int(job["eyeWidth"])
        scene.render.resolution_y = int(job["eyeHeight"])
        scene.render.use_border = False
        scene.render.use_crop_to_border = False
    else:
        full_eye_w = int(job["fullEyeWidth"])
        full_eye_h = int(job["fullEyeHeight"])
        x0 = int(job["x0"])
        y0 = int(job["y0"])
        crop_w = int(job["cropEyeWidth"])
        crop_h = int(job["cropEyeHeight"])

        scene.render.resolution_x = full_eye_w
        scene.render.resolution_y = full_eye_h
        scene.render.use_border = True
        scene.render.use_crop_to_border = True
        scene.render.border_min_x = x0 / float(full_eye_w)
        scene.render.border_max_x = (x0 + crop_w) / float(full_eye_w)
        scene.render.border_min_y = 1.0 - (y0 + crop_h) / float(full_eye_h)
        scene.render.border_max_y = 1.0 - y0 / float(full_eye_h)

    out_dir = job["outDir"]
    os.makedirs(out_dir, exist_ok=True)
    frame_start = int(job["frameStart"])
    frame_end = int(job["frameEnd"])
    cam_orbit_m = float(job.get("cameraBreathMeters", 0.0))

    for frame in range(frame_start, frame_end + 1):
        out_png = os.path.join(out_dir, f"frame_{frame:05d}.png")
        if os.path.isfile(out_png) and os.path.getsize(out_png) > 1024:
            continue  # Resume support!
        scene.frame_set(frame)
        if cam_orbit_m > 0.0:
            t = 2.0 * math.pi * (frame / max(1, total_frames))
            cam_obj.location = base_loc + Vector((cam_orbit_m * math.sin(t), 0.0, 0.0))
        scene.render.filepath = out_png
        bpy.ops.render.render(write_still=True)

    print(f"[blender_astv] Completed {job['id']} frames {frame_start}..{frame_end}", flush=True)


def main() -> None:
    payload = parse_args()
    # Support both single job dict and persistent multi-tile batch dict {"jobs": [...]}
    job_list = payload["jobs"] if "jobs" in payload else [payload]
    first_job = job_list[0]
    scene = bpy.context.scene

    backend = enable_optix_or_cuda(scene)
    print(f"[blender_astv] Batch size={len(job_list)} backend={backend}", flush=True)

    # CRITICAL for razor-sharp 32K tiled VR: disable any 2D cinematic post-processing compositor
    # (Blur, Glare, Lens Distortion / chromatic aberration, Vignette) which destroys sharpness
    # and causes per-tile border brightness mismatches!
    scene.use_nodes = False
    scene.render.use_compositing = False

    # Crisp, clean Cycles settings tuned for fast 45 PPD rendering on RTX 5090
    scene.cycles.samples = int(first_job.get("samples", 64))
    scene.cycles.use_adaptive_sampling = True
    scene.cycles.adaptive_threshold = float(first_job.get("adaptiveThreshold", 0.015))
    scene.cycles.use_denoising = True
    # OpenImageDenoise (high quality, albedo+normal) preserves fine edges/text far better than OptiX denoiser
    try:
        scene.cycles.denoiser = "OPENIMAGEDENOISE"
        scene.cycles.denoising_input_passes = "RGB_ALBEDO_NORMAL"
    except Exception:
        if backend == "OPTIX":
            scene.cycles.denoiser = "OPTIX"
    scene.cycles.max_bounces = int(first_job.get("maxBounces", 6))
    scene.cycles.diffuse_bounces = 3
    scene.cycles.glossy_bounces = 3
    scene.cycles.transmission_bounces = 4
    scene.cycles.transparent_max_bounces = 4
    scene.cycles.sample_clamp_indirect = 8.0
    scene.render.use_persistent_data = True
    scene.render.resolution_percentage = 100

    # Ultra-crisp pixel filter (1.0px width) to maximize 45.5 PPD edge acuity
    scene.cycles.pixel_filter_type = "BLACKMAN_HARRIS"
    scene.cycles.filter_width = 1.0

    scene.render.image_settings.file_format = "PNG"
    scene.render.image_settings.color_mode = "RGB"
    scene.render.image_settings.color_depth = "8"
    scene.render.image_settings.compression = 15

    cam_obj = ensure_vr_camera(scene, first_job)
    total_frames = int(first_job["totalFrames"])
    if first_job.get("addSyncProp", False) and total_frames > 1:
        add_sync_verification_prop(scene, cam_obj, total_frames)

    base_loc = cam_obj.location.copy()
    for job in job_list:
        render_single_job(scene, cam_obj, base_loc, job)


if __name__ == "__main__":
    main()
