# Camera2 capture on the D27 guest

The Android app exports the selected front and rear YUV cameras to
`files/camera-capabilities.json`. The native Camera experiment uses the D27
capture graph from the supported iPhone14,7 firmware. Build the provider with
`sh spikes/camera/build-provider.sh` using the iPhoneOS SDK.

With the app in the foreground, copy its inventory and generate the profile
from the original firmware file. Set `ANDROID_SERIAL` and `pkg` for the target.

```sh
mkdir -p build/camera
adb -s "$ANDROID_SERIAL" exec-out run-as "$pkg" cat files/camera-capabilities.json > build/camera/cameras.json
python3 spikes/camera/profile.py --capabilities build/camera/cameras.json \
  "$root/System/Library/PrivateFrameworks/CMCapture.framework/D27/AVCaptureSession.plist" \
  build/camera/AVCaptureSession.plist
```

Generate the experimental registry from the target firmware with
`fwprep registry -camera DeviceTree build/camera/registry.bin`.
With the guest stopped, install the registry at
`/System/Library/Caches/idroid/registry.bin`, the generated
profile at the path above and the built provider at
`/System/Library/MediaCapture/ISP.mediacapture`. Use **Most Compatible** in
the guest Camera settings for JPEG capture.

The app opens Camera2 after Android grants camera access. The provider opens a
duplex stream for the chosen lens. The host sends four little-endian 32-bit
dimensions (preview width and height, then still width and height). Each frame
starts with a kind byte (0 preview, 1 still) and a 64-bit sensor timestamp in
nanoseconds, followed by packed NV12. A byte of value 1 requests a still.
If Camera2 rejects paired outputs, the bridge takes the still from the next
preview frame and announces the preview dimensions for both outputs.

The bridge reads sensor orientation and supported rotate-and-crop modes.
It rotates as it packs the YUV planes when the hardware lacks the requested
mode. The guest applies its own preview mirroring. The D27 preview converter
runs on the camera preview queue.

With the panel in the foreground and the guest Camera closed, run
`python3 spikes/camera/test-stream.py --package "$pkg"` to exercise the
Android bridge. It reads previews, requests a still from each available lens
and reopens the first lens. Android may ask for camera permission.
