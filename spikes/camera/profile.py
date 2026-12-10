#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Produce a Camera2 capture profile from the user's D27 firmware."""
import argparse
import json
import plistlib
from pathlib import Path


def configure(device, width, height):
    # Android supplies a processed YUV frame for each shutter request.
    device["stillImageNoiseReductionAndFusionScheme"] = 0
    presets = device["MultiStream"]["AVCaptureSessionPresets"]
    format_name = f"{width}x{height}"
    video_format = "720p30" if width >= 1280 and height >= 720 else format_name
    device["MultiStream"] = {
        "AVCaptureSessionPresets": {
            name: value if name == "Common" else {
                "DeviceFormat": format_name if "Photo" in name else video_format,
                "MinFrameRate": 15, "MaxFrameRate": 30,
            } for name, value in presets.items()
        },
        "FigCaptureStreamFormats": {
            format_name: {"SensorWidth": width, "SensorHeight": height, "MaxFrameRate": 30},
        },
        "AVCaptureDeviceFormats": {
            "Common": {},
            format_name: {"Width": width, "Height": height, "CaptureStreamFormat": format_name, "MaxFrameRateOverride": 30},
        },
    }
    if video_format != format_name:
        # The guest software encoder shares the sensor with the full-resolution photo graph.
        device["MultiStream"]["AVCaptureDeviceFormats"][video_format] = {
            "Width": 1280, "Height": 720, "CaptureStreamFormat": format_name, "MaxFrameRateOverride": 30,
        }


parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("original", type=argparse.FileType("rb"))
parser.add_argument("destination", type=Path)
parser.add_argument("--capabilities", type=argparse.FileType("r"), required=True,
                    help="camera-capabilities.json exported by the running Android app")
args = parser.parse_args()
profile = plistlib.load(args.original)
devices = {d["uniqueName"]: d for d in profile["AVCaptureDevices"]}
lenses = json.load(args.capabilities)
active = []
for name in ("Back Camera", "Front Camera"):
    if name not in lenses:
        continue
    lens = lenses[name]
    width, height = lens["width"], lens["height"]
    if not (isinstance(width, int) and isinstance(height, int) and width > 0 and height > 0
            and not ((width | height) & 1) and width * height <= 4096 * 3072):
        parser.error(f"invalid YUV dimensions for {name}")
    device = devices[name]
    if "hasAutoFocus" in lens:
        device["hasAutoFocus"] = lens["hasAutoFocus"]
        if not lens["hasAutoFocus"]:
            device["smoothAutoFocusSupported"] = False
    device["iDroidLensProperties"] = {k: lens[k] for k in ("PixelSize", "FocalLength", "LensFNumber") if k in lens}
    configure(device, width, height)
    active.append(device)
if not active:
    parser.error("no front or rear YUV camera in capability inventory")
profile["AVCaptureDevices"] = active
data = plistlib.dumps(profile, fmt=plistlib.FMT_BINARY)
with args.destination.open("xb") as output:
    output.write(data)
