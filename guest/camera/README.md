# Camera2 capture on the D27 guest

Build the arm64e guest provider with `scripts/build-camera.sh` before
`scripts/build-apk.sh`. The APK carries the provider. Before booting a new or
existing firmware root, the app enumerates front and rear Camera2 YUV outputs.
fwprep configures the D27 capture profile from that root, installs the provider
and publishes its IOKit services. The app keeps the profile found on first setup alongside the
configured file so later upgrades can regenerate either lens. It selects JPEG
when the guest user has not previously chosen an encoding. A first camera request prompts for
Android camera access.

The bridge sends NV12 preview and still buffers over a local socket. If Camera2
rejects the paired streams, it uses preview frames for still capture. The guest
preview sink converts NV12 without changing other compositor layers.

On a foreground device, close the guest Camera and run
`python3 spikes/camera/test-stream.py --package dev.idroid.panel` to exercise
the two Android streams and reopen the first available lens.
