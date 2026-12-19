# HandBrake Mobile (Android)

Compose app that re-encodes videos to smaller files using HandBrake-style presets.

## Open & run
1. Open this folder in Android Studio (Ladybug or newer). Let it sync; it generates the Gradle wrapper.
2. Run on a device or emulator with Android 10+ (minSdk 29).

## How it maps to HandBrake
- HandBrake itself (libhb, x264/x265, GPL) has no official Android build. This app uses
  Android's hardware encoders (MediaCodec via Jetpack Media3 Transformer) instead.
- Preset names and RF ranges follow HandBrake's "Adjusting quality" docs.
- Hardware encoders have no CRF mode, so RF is converted to a bitrate (bits-per-pixel
  halves every +6 RF) and capped at 85% of the source bitrate.
- Output: MP4, H.264 or H.265, AAC audio, saved to Movies/HandBrakeMobile.

## Limits
- No 2-pass, no deinterlace/denoise filters, no subtitles/chapters.
- H.265 needs device encoder support (fallback to H.264 is enabled).
- Frame rate isn't capped, and the estimate assumes 30 fps if the file doesn't report one.

## Get an installable APK
- **GitHub (no Android Studio needed):** push this folder to a new GitHub repo. The
  "Build APK" action runs automatically; download `HandBrakeMobile-debug-apk` from the
  run's Artifacts, unzip it, and install `app-debug.apk`.
- **Android Studio:** Build > Build APK(s). The file is at app/build/outputs/apk/debug/app-debug.apk.
- Installing: copy the APK to your phone, open it, and allow "Install unknown apps" if asked.
