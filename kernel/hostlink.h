// SPDX-License-Identifier: GPL-3.0-or-later

// The host's end of the device's panel. The phone has a display and a touch sensor wired
// to the SoC; here both end at a TCP socket on the loopback interface, where host programs
// (the Android app showing the screen, a tool beside it) take the frames the framebuffer
// presents and send the touches the digitizer reports.
//
// Server to client, 16-byte headers:
//   a frame: u32 'IDFB', u32 width, u32 height, u32 sequence, then width * height * 4
//     bytes of RGBA (sent when the picture is not the one sent last);
//   the panel's power: u32 'IDPW', u32 on, u32 refresh rate, u32 0 (off: the screen is dark
//     whatever the last frame was; the rate, in Hz, is how often iOS draws at most, which
//     is what the client's screen should refresh at: 0 from a server that does not say).
// Client to server, 20 bytes each:
//   a touch change: u32 'IDTC', u32 finger, u32 phase (0 down, 1 move, 2 up, 3 cancel), f32 x,
//     f32 y (0..1 across the panel, origin top left);
//   when the touch changes that follow happened: u32 'IDTM', u64 nanoseconds of the
//     host's monotonic clock (CLOCK_MONOTONIC, which Android's input events are stamped
//     with), u64 0. A screen gives a frame's samples all at once: without their times iOS
//     sees them bunched, and a finger's speed is taken from the times. 0, and a client
//     that never says: each happened when it arrived;
//   a button change: u32 'IDKY', u32 HID usage page, u32 usage, u32 down, u32 0;
//   which pictures it takes: u32 'IDNP', u32 1, then zeros: none that the GPU's host shows
//     itself (the display link, kernel/display_link.h), which the app that shows those has
//     no use for. With u32 0, every picture again.
// All little-endian. The process whose framebuffer or digitizer client comes first
// (backboardd) serves the socket.
//
// The speaker ends at a second socket, on the port after the panel's. The audio driver in
// the guest (guest/audio) writes what the audio server mixes for the built-in speaker to
// /dev/idroid-audio: 16 bytes that say what the samples are (u32 'IDAU', u32 sample rate,
// u32 channels, u32 bits per sample), then interleaved PCM, one write per IO cycle while
// there is sound. The process that opens the device (audiomxd) serves the socket: a client
// gets the 16 bytes, then the samples as they are played. One that does not keep up loses
// whole cycles, never part of one.
//
// The battery's fuel gauge uses a Unix socket in the Android app's private directory.
// The host's battery (Android's BatteryManager) is the phone's. The client writes one 40-byte
// record whenever it changes: u32 'IDBT', then i32 each: percent, BatteryManager status,
// plugged (BatteryManager.BATTERY_PLUGGED_* bits), present, temperature (0.1 degrees
// Celsius), millivolts, milliamps (into the battery: negative while it discharges), the
// charge left in mAh and the charge cycles (-1 each: not known). The first process (launchd)
// serves it from the start: a process reads whether there is a battery once (MobileGestalt's
// gas-gauge-battery, from BatteryInstalled), so the first reading must come before them.
#pragma once
#include <cstdint>

namespace idroid::hostlink {

inline constexpr int kDefaultPort = 27042;
extern int g_port;        // --panel-port; 0: no socket
extern int g_refresh_hz;  // --refresh: the panel's refresh rate

struct Input {
  enum Kind : uint32_t { kTouch, kKey, kDisconnected } kind;
  int source;  // panel connection that owns the contact until lift or disconnect
  uint32_t a, b;  // touch: finger, phase; key: usage page << 16 | usage, down
  float x, y;     // touch
  uint64_t time_ns;  // touch: when, on the host's monotonic clock (0: now)
};
using InputSink = void (*)(const Input&);

// Starts serving (once per process). Input goes to the sink, on the link's thread.
void start();
void set_input_sink(InputSink sink);

// Serves the battery link from the first process, which lives as long as the system: the
// gauge has its first reading before the processes that read it start. Readings go to
// kernel/battery.h.
bool serve_battery(const char* path);
void battery_before_fork();
void battery_after_fork(bool child);

// Serves the Wi-Fi link from the first process: Android's WifiLink writes 88-byte
// 'IDWF' records (4-byte magic + wifi::Report) whenever host Wi-Fi state changes.
bool serve_wifi(const char* path);
void wifi_before_fork();
void wifi_after_fork(bool child);

// The panel is switched on or off (it starts on).
void power(bool on);

// The picture: what the framebuffer shows now, BGRA rows of bytes_per_row bytes. The link
// reads it between lock and unlock (lock: false if there is none), when it is told the
// picture changed and has a client to send it to: at most kMaxFps times a second, and
// not at all if what it reads is what it sent last.
struct Picture {
  const uint8_t* bgra;
  uint32_t width, height;
  uint64_t bytes_per_row;
};
inline constexpr int kMaxFps = 30;
void set_scanout(bool (*lock)(Picture*), void (*unlock)());
// The picture changed. `shown_by_host`: the GPU's host shows this one itself, so only a client
// that takes those too reads it.
void changed(bool shown_by_host = false);

// Opens the speaker (kAudioDevice in devfs): the descriptor the guest writes to, with
// O_CLOEXEC if asked. Writes never wait. -1 with errno on failure.
inline constexpr char kAudioDevice[] = "/dev/idroid-audio";
int audio_open(bool cloexec);

}  // namespace idroid::hostlink
