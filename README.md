# deskmouse

Turn an Android phone's rear camera into a real-time optical desk mouse (Kotlin Camera2 + 2D FFT phase correlation + Rust `/dev/uinput` receiver).

## Architecture

```
Android Phone (Camera2 Y-plane)
  └─ 1:1 center ROI (64x64 or 96x96)
       ├─ Laplacian variance (sharpness) + pixel stddev gating
       ├─ Hann window + regularized 2D FFT phase correlation
       ├─ Gaussian 3-point log sub-pixel peak refinement
       ├─ PSR + R_peak peak-to-second-peak confidence gating
       └─ Auto portrait rotation (SENSOR_ORIENTATION)
            └─ 32-byte little-endian UDP packet (port 9000)
                 └─ Linux Host Receiver (host-rs/ Rust or host/ Python)
                      ├─ Sub-pixel fractional remainder accumulators
                      ├─ Optional --scale & --accel velocity curve
                      └─ Virtual relative mouse via /dev/uinput
```

### Repo Layout

- `android/` — Pure Kotlin + Gradle Android app (`minSdk 29`, zero heavy dependencies)
  - `CameraInfoHelper.kt` — Probes public & hidden physical camera IDs, `LOGICAL_MULTI_CAMERA`, `CONTROL_ZOOM_RATIO_RANGE`, `SENSOR_ORIENTATION`, and YUV min frame durations
  - `OpticalTracker.kt` — 1:1 center crop (or downsampled-wide), sharpness + stddev gates, regularized 2D FFT phase correlation, Gaussian 3-point (`ln`) sub-pixel peak refinement, PSR + `rPeak` gating
  - `UdpMouseSender.kt` — Background single-thread UDP sender emitting immediately on clicks/scrolls and valid tracked frames
  - `MotionCompensator.kt` — Clean v2 interface seam for future gyro/accel IMU fusion (`NoOpMotionCompensator` in v1.2)
  - `RoiPreviewView.kt` — Nearest-neighbor miniature grayscale preview of the exact tracked ROI
  - `MainActivity.kt` — Diagnostic HUD, manual shutter/ISO/focus/gate sliders, torch heat-safety banner, rotation override, click & scroll touch zones
- `host-rs/` — Minimal Rust `/dev/uinput` receiver (`evdev` 0.13 + `ctrlc`)
- `host/` — Lightweight Python fallback (`python-evdev`) and synthetic packet tester (`test_send.py`)

## Features (v1.2)

- **Hidden physical ultrawide access** via `SessionConfiguration` + `OutputConfiguration.setPhysicalCameraId(...)` (plus `CONTROL_ZOOM_RATIO` `< 1.0x` and experimental direct `openCamera("2")` modes).
- **Locked manual camera pipeline:** `CONTROL_AF_MODE_OFF` (with manual diopter focus slider on AF lenses), `LENS_OPTICAL_STABILIZATION_MODE_OFF`, `CONTROL_VIDEO_STABILIZATION_MODE_OFF` (also via `setPhysicalCameraKey`), `NOISE_REDUCTION_MODE_OFF`, `EDGE_MODE_OFF`, manual shutter (`0.25–33.0 ms`), dynamic camera-clamped ISO.
- **Safe torch control** strictly inside `CaptureRequest` (`FLASH_MODE_TORCH`), auto-disabled in `onPause`/`onDestroy` with a visible heat-safety banner and an `AE_MODE_ON + TORCH` fallback toggle.
- **Native DPI & sub-pixel tracking:** `1:1` center crop by default (`64x64` or `96x96` padded to `128x128`) on `640x480` YUV (`320x240` and `1280x720` also selectable), Gaussian 3-point (`ln`) sub-pixel refinement eliminating linear parabolic peak-locking bias.
- **Robust false-motion rejection:** ROI `stddev`, minimum Laplacian variance (`sharpness`), magnitude-scaled cross-power spectrum regularization, PSR, and peak-to-second-peak ratio (`rPeak`) with explicit `gateReason` telemetry (`warmup` | `dark` | `blur` | `low_conf` | `low_rpeak` | `ok`).
- **Portrait-ready controls:** Auto-rotation from `SENSOR_ORIENTATION` with manual override (`Auto / 0° / 90° / 180° / 270°`), X/Y invert, axis swap, sensitivity up to `80x`.
- **Host-side tuning:** `--scale <float>` and `--accel <float>` velocity curve applied before fractional sub-pixel remainder accumulation; `--dry-run`, `--verbose`, and clean stuck-button release on `SIGINT`/`SIGTERM`.

## UDP Packet Format (32 bytes, little-endian, default port `9000`)

| Offset | Type | Field | Notes |
| --- | --- | --- | --- |
| 0 | `u16` | `magic` | `0x434D` |
| 2 | `u8` | `version` | `1` |
| 3 | `u8` | `buttons` | `bit0=LMB`, `bit1=RMB`, `bit2=MMB` |
| 4 | `u32` | `seq` | Monotonic sequence counter |
| 8 | `f32` | `dx` | Horizontal delta |
| 12 | `f32` | `dy` | Vertical delta |
| 16 | `f32` | `wheel` | Scroll delta |
| 20 | `f32` | `confidence` | `[0, 1]` peak/PSR confidence |
| 24 | `u64` | `timestamp_ns` | Frame/event timestamp |

## Measured PoC Benchmarks (Nothing A069, Android 17)

Tested on hidden fixed-focus ultrawide sensor (`Phys 2 via 0`, `focal=1.64 mm`, `minFocusDist=0.0`, `ISO 50–800`) at `640x480` YUV with `1:1` `64x64` center crop and `rot=90°`:

| Metric | Measured Result |
| --- | --- |
| Frame rate | **`29.9 – 30.3 fps`** steady |
| Pure Kotlin 2D FFT latency | **`1.18 – 4.51 ms`** typical (`~12 ms` occasional GC spike) |
| Lit texture gating | **`12/12` frames `gate=ok`** (`sharp=901–3174`, `std=12.7–50.5`, `rPeak=1.37–10.19`, `conf=0.453–0.762`) |
| Covered / dark lens gating | **`5/5` frames `gate=dark`** (`std=2.2–2.4`, `conf=0.000`, `dx=0.00, dy=0.00`) |

## Honest Limitations & Why Hovering Matters

- **Focus floor (~10–20 cm) vs mouse optics (~2 mm):** Smartphone lenses cannot focus flat on a desk surface (`0 mm`) without external optics, so v1.2 is designed to hover ~10–20 cm above a textured surface.
- **30 fps YUV cap:** Even on `LEVEL_3` hardware, Camera2 YUV streams on the tested device report `minFrameDuration = 33.3 ms` (`30 fps`), compared to thousands of fps on dedicated optical mouse sensors.
- **Ultrawide ISO ceiling:** The fixed-focus ultrawide sensor caps ISO at `800` (vs `51200` on the main camera), so short shutter times (`~2 ms`) need good ambient light or the torch.

## Quickstart

### 1. Rust Host Receiver (Linux, recommended)

```bash
cd host-rs
cargo build --release

# Dry-run first (logs parsed packets & remainders without moving cursor)
./target/release/cam-mouse-host --scale 1.5 --accel 0.08 --dry-run --verbose

# Live mode (creates virtual relative mouse via /dev/uinput)
./target/release/cam-mouse-host --scale 1.5 --accel 0.08 --verbose
```

If `/dev/uinput` is not writable:

```bash
echo 'KERNEL=="uinput", GROUP="input", MODE="0660", OPTIONS+="static_node=uinput"' | sudo tee /etc/udev/rules.d/99-uinput.rules && sudo usermod -aG input "$USER" && sudo udevadm control --reload-rules && sudo udevadm trigger
```

*(Then log out/in or run `newgrp input`.)*

### 2. Python Fallback & Synthetic Packet Tester

```bash
# Requires python-evdev
python3 host/cam_mouse_host.py --dry-run --verbose

# Send 6 synthetic test packets (sub-pixel deltas, skipped seq, LMB, wheel)
python3 host/test_send.py 9000
```

### 3. Android App Build & Install

Requires JDK 17 (recommended for AGP 8.7), Android SDK (`platforms;android-35`, `build-tools;34.0.0`), and Gradle.

Create `android/local.properties` (git-ignored):

```properties
sdk.dir=/path/to/Android/Sdk
```

Build, install, grant permission, and launch:

```bash
cd android
JAVA_HOME=/path/to/jdk-17 gradle assembleDebug --no-daemon

adb -s <DEVICE_SERIAL> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <DEVICE_SERIAL> shell pm grant com.cammouse.app android.permission.CAMERA
adb -s <DEVICE_SERIAL> shell am start -n com.cammouse.app/.MainActivity
```

Enter `<PC_LAN_IP>` and port `9000` in the app, tap **Start UDP**, and monitor telemetry with:

```bash
adb -s <DEVICE_SERIAL> logcat -s CamMouse
```

## Roadmap

- Macro lens / 45° mirror mount for true `0 mm` desk contact
- IMU gyro + accelerometer fusion (via `MotionCompensator`) for rotation compensation and fast flick bridging
- `1280x720` native DPI benchmarks
- Face-down ceiling-tracking mode
- Bluetooth HID profile (no host receiver daemon required)

## License

MIT — see [LICENSE](LICENSE).

## One-Line Install

```bash
curl -fsSL https://raw.githubusercontent.com/Rutytoi220/deskmouse/main/install.sh | bash
```
