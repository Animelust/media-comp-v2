# Media Compressor (Android)

Re-encodes photos to **AVIF**, **JPEG XL** or **HEIC**, and videos to **H.265/HEVC** or **AV1**, aiming for
near-lossless quality at a smaller size. Kotlin + Jetpack Compose UI, native C++ for the codecs that Android
doesn't provide.

> **Status: written but never compiled or run.** It was authored in an environment with no Android SDK/NDK,
> so expect to fix some compile errors and tweak the native build script on first run. The riskiest parts are
> listed under "Unverified" below.

## How each format is produced

| Output | Engine | Notes |
|---|---|---|
| AVIF | libavif + libaom, built from source (native) | 4:4:4, 10-bit, quality 90 by default. Archive preset is mathematically lossless. |
| JPEG XL | libjxl, built from source (native) | Distance 0.5 by default. JPEG inputs can use **reversible recompression**: smaller file, original JPEG recoverable bit-for-bit. |
| HEIC | `androidx.heifwriter` (platform HEVC encoder) | Hardware encoder: fast, but never bit-exact and sRGB only. Chosen over x265 to avoid GPL. |
| H.265 / HEVC | Media3 Transformer (MediaCodec) | Bitrate target = pixels × fps × bits-per-pixel, capped at the source bitrate. Audio passed through. |
| AV1 | Media3 Transformer if the phone has a hardware AV1 encoder; otherwise optional software libaom through an FFmpegKit-compatible library | Android has no built-in software AV1 encoder. |

Presets (all in `codec/Models.kt`):

| Preset | AVIF | JPEG XL | HEIC | HEVC/AV1 hardware | AV1 software |
|---|---|---|---|---|---|
| Archive | lossless | lossless | q100 | 0.20 bpp | CRF 16 |
| Near-lossless (default) | q90, 4:4:4, 10-bit | d 0.5 | q95 | 0.12 bpp | CRF 22 |
| High quality | q80, 4:2:0, 10-bit | d 1.0 | q90 | 0.08 bpp | CRF 27 |

"Lossless" video is not offered: it would be larger than the original. Video presets are visually-lossless-ish
lossy encodes, and every re-encode is a generation of loss, so **keep your originals**.

## Build

1. Install Android Studio, the NDK (**r28 or newer** so native libs are 16 KB page-size aligned), CMake 3.22+, Ninja.
2. Build the native codec libraries once:
   ```bash
   export ANDROID_NDK_HOME=$HOME/Android/Sdk/ndk/<version>
   ./scripts/build_native.sh
   ```
   This cross-compiles libaom, libavif and libjxl for `arm64-v8a` into `app/src/main/cpp/prebuilt/`.
3. Open the folder in Android Studio and let it sync (this also creates the Gradle wrapper; or run
   `gradle wrapper --gradle-version 8.14.3`). Run on a physical arm64 phone, Android 10+ (API 29).

### Optional: software AV1
Set `ffmpegKit=<maven coordinate>` in `gradle.properties` to a build that includes `libaom-av1` and exposes
the `com.arthenica.ffmpegkit` API. Upstream FFmpegKit was retired; community forks exist (for example
`dev.ffmpegkit-maintained` on Maven Central), but I did not verify any fork's API, package name or encoder
list. Only `src/main/ffmpeg/java/.../Av1SoftwareEngine.kt` touches it, so it is easy to adapt or replace.
Software AV1 on a phone is very slow.

## Unverified (check these first)

- `scripts/build_native.sh`: library flags and the pinned tags (aom v3.12.1, libavif v1.3.0, libjxl v0.11.1) are
  from memory and docs, not a run. The libavif-finds-libaom step and the highway/brotli static-lib names are the
  likeliest to need edits.
- `androidx.heifwriter:heifwriter:1.2.0` and `androidx.media3:*:1.11.1` exist, but I didn't confirm their `minSdk`
  / `compileSdk` requirements against this project (minSdk 29, compileSdk 36). Bump AGP/compileSdk if Gradle complains.
- EXIF in HEIC: passed to `HeifWriter.addExifData` as a TIFF-header-first payload. Check the output with an EXIF viewer.
- Media3 only picks a bitrate; encoder behavior varies by chipset. Test your device.

## Known limitations

- **Metadata:** EXIF is carried over for JPEG sources only. HEIC/PNG sources lose EXIF. XMP is not copied.
- **Android 14+ Ultra HDR JPEGs and motion photos:** only the base SDR image is converted; gain map / video are dropped.
- **Color:** only sRGB and Display P3 are tagged; other color spaces are converted to sRGB. HEIC is always sRGB.
- **Memory:** photos are decoded at full resolution (RGBA, 4 bytes/pixel); very large panoramas may run out of memory.
- **Output location:** `Downloads/Compressed` (MediaStore's image collection rejects `image/jxl`).
- **Google Photos / camera originals** may have location stripped by the system photo picker.
- **Licensing:** libaom, libavif, libjxl are BSD-style; HeifWriter and Media3 are Apache-2.0. No GPL code is bundled.
  HEVC and AVC are covered by patent pools; shipping an app that encodes HEVC commercially is your call to evaluate.
