# Media Compressor (Android)

Re-encodes photos to **AVIF**, **JPEG XL** or **HEIC**, and videos to **H.265/HEVC** or **AV1**, aiming for
near-lossless quality at a smaller size. Kotlin + Jetpack Compose UI, native C++ for the codecs that Android
doesn't provide.

> **Status: prototype under active validation.** Unit tests pass and CI has successfully built the pinned native codec libraries and compiled the Android JNI library. The APK has not yet been built or validated on a physical device. The APK workflow remains manual-only.

## Samsung Galaxy S25 Ultra target

The app is configured for 64-bit ARM (`arm64-v8a`), which is the relevant ABI for the S25 Ultra. It does not
hard-code a Snapdragon encoder assumption: it queries Android's `MediaCodecList` at runtime and shows which
HEVC / AV1 encoders the installed firmware exposes. Codec availability, supported dimensions and actual
export speed can vary with One UI updates and thermal state.

For high-resolution camera photos, the current native AVIF/JXL path still needs a full decoded bitmap and
additional native frame buffers. The app now rejects inputs above a conservative runtime memory budget before
decoding, rather than risking an out-of-memory process crash. This is a safety guard, not a tiled 200 MP encoder;
use a lower-resolution source until a streaming/tiled pipeline is implemented.

## How each format is produced

| Output | Engine | Notes |
|---|---|---|
| AVIF | libavif + libaom, built from source (native) | 4:4:4, 10-bit, quality 90 by default. Supports an F16-to-10/12-bit path for supported HDR sources; that path is lossy and rejects out-of-range samples rather than clipping. Archive preset is mathematically lossless for the 8-bit path. |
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

## Engineering hardening in the current review branch

- Selected media URI grants are persisted where Android permits it, so queued items do not depend on the picker screen remaining alive.
- Foreground service type is selected by Android version: `mediaProcessing` on Android 15+ and the declared `dataSync` fallback on older supported versions. Android can still enforce foreground-service time budgets.
- Native AVIF/JXL encoder and parallel-runner allocations are checked before use; failures return actionable errors instead of dereferencing null allocations.
- Video bitrate calculation is isolated as a pure policy and rejects unreadable dimensions. Regression tests cover bitrate ceilings, low-bitrate sources, preset ordering and malformed/endianness-sensitive EXIF.
- The manual `Build APK` workflow runs `testDebugUnitTest` before assembling the APK and scopes the native-library cache to its NDK/API build inputs. It is not triggered by pushes or pull requests. Separate pull-request workflows validate Kotlin unit tests and native JNI compilation without assembling an APK.

The queue now uses Room plus WorkManager foreground workers. Queue records and conversion settings survive Activity recreation and process death; stale RUNNING records are recovered and queued work is rescheduled on app startup. Jobs are chained serially to limit simultaneous high-memory encodes. This is a first durable implementation, not exactly-once processing: a process death around output publication can still cause a repeated encode, and source URI access depends on persistable provider grants.

## Validation status and remaining device checks

- **Passed in CI:** 35 Kotlin/Android unit tests; pinned libaom, libavif and libjxl native dependency builds; Android JNI CMake compilation for arm64-v8a.
- **Not yet done:** run the manual APK workflow and install the APK on a Galaxy S25 Ultra.
- Test AVIF, JPEG XL, HEIC, HEVC and AV1 independently on-device.
- Verify 4K/8K video, HDR clips, variable frame rate, audio passthrough, metadata round-trip, cancellation, process death and thermal throttling.

## Safe rollback and versioning

The unmodified source snapshot is preserved on `backup/original-main`. The v2 UI and reliability changes are a separate commit on `main`; no history rewrite is needed to back them out.

To inspect the untouched baseline:

```bash
git switch backup/original-main
```

To revert the initial v2 change on `main` while preserving history:

```bash
git switch main
git revert d07edd76f07c7758fc65973d2ec83ec3cb4dbb07
```

Continue development on feature branches and merge through pull requests. Avoid force-pushing `main`.

## Unverified (check these first)

- `scripts/build_native.sh` has now completed successfully in CI with NDK r28c/API 29 for arm64-v8a, and the JNI CMake target has compiled. Re-run it after changing codec versions or native build flags.
- AndroidX HEIFWriter and Media3 dependencies compile under this project's minSdk 29 / compileSdk 36 configuration; their hardware behaviour and output metadata still require physical-device validation.
- EXIF in HEIC: passed to `HeifWriter.addExifData` as a TIFF-header-first payload. Check the output with an EXIF viewer.
- Media3 only picks a bitrate; encoder behavior varies by chipset. Test your device.

## Known limitations

- **Metadata:** JPEG/PNG/WebP readers extract supported EXIF, ICC and standard XMP. HEIF/AVIF EXIF/XMP item extraction requires a seekable file descriptor and a primary-image `cdsc` relationship; non-seekable providers fall back to the stream parser and do not extract those item payloads. AVIF/JXL writers accept EXIF/ICC/XMP; the current HEIC writer accepts EXIF only. MakerNote/GPS round-trip fidelity is not yet verified.
- **Android 14+ Ultra HDR JPEGs and motion photos:** detected gain-map sources are rejected rather than flattened or silently dropping the auxiliary image. Motion-photo video preservation is not implemented.
- **Color/HDR:** JPEG XL and AVIF have guarded F16 paths for supported BT.2020 PQ/HLG sources. AVIF converts normalized binary16 samples to 16-bit integer RGB before libavif's 10/12-bit YUV conversion; non-finite or out-of-range samples are rejected. Profileless HDR requires matching Android BT.2020 PQ/HLG colour spaces and CICP signalling; otherwise an ICC profile is required. HEIC remains an SDR platform path. Mastering-display and content-light metadata are not yet propagated.
- **Memory:** photos are decoded at full resolution. The admission guard reserves more working memory for F16 and wide-gamut paths (24 estimated bytes per pixel versus 16 for the standard path); very large panoramas may still be rejected or exceed actual codec needs.
- **Output location:** `Downloads/Compressed` (MediaStore's image collection rejects `image/jxl`).
- **Google Photos / camera originals** may have location stripped by the system photo picker.
- **Licensing:** libaom, libavif, libjxl are BSD-style; HeifWriter and Media3 are Apache-2.0. No GPL code is bundled.
  HEVC and AVC are covered by patent pools; shipping an app that encodes HEVC commercially is your call to evaluate.


## Durable queue architecture (WorkManager + Room)

The queue is stored in Room (`media-queue.db`) rather than only in the Activity-scoped ViewModel. Each selected item records its source URI, format settings, status and output details. A WorkManager worker performs each encode as a foreground task, so Android can reschedule work after process death and the app can restore queue state after restart.

- Jobs are persisted before they are scheduled.
- Each job uses unique WorkManager work to avoid duplicate scheduling.
- Startup changes stale `RUNNING` rows back to `QUEUED` and schedules queued work again.
- User cancellation cancels active WorkManager requests and marks active queue rows cancelled.
- Work is offline and does not require network access.

This is a first durable-queue implementation, not a claim of exactly-once encoding. A process can die after a file is written but before the database commit; the job may be encoded again. Output naming and MediaStore cleanup should be reviewed for duplicate handling. URI access also depends on the source provider granting persistable read access; providers that do not support it may become unavailable after process death.

Room schema migrations must be added before changing the database entity in future releases. The queue currently uses one worker per item; concurrency is governed by WorkManager and should be explicitly bounded after measuring memory and thermal behavior on target devices.


## Image memory safety and high-resolution roadmap

The current AVIF/JXL pipeline is still full-frame: Android decodes one full-resolution ARGB_8888 bitmap, and the native codecs may allocate additional frame buffers. The app therefore uses conservative pre-decode admission control rather than claiming to support arbitrary 200 MP inputs. Unit tests cover large-source rejection, normal-source admission, low-free-heap rejection and invalid dimensions.

True tiled encoding is not a safe drop-in change for the current JNI API: AVIF and JPEG XL encoders are currently fed a complete frame, and simply encoding independent tiles would create multiple images rather than one standards-compliant image. A real streaming/tiled implementation needs codec-specific frame/tile integration, metadata and color-profile handling, edge-tile tests, and image-quality validation. Keep the existing full-frame path as fallback until that implementation passes device benchmarks.

### APK build policy

The `Build APK` workflow is manual-only (`workflow_dispatch`). Commits and pull requests no longer assemble APKs automatically. Start a build from GitHub Actions → Build APK → Run workflow when an installable artifact is needed. The separate `Unit tests` workflow runs `testDebugUnitTest` on pull requests and by manual dispatch; it does not assemble an APK. The `Native codec validation` workflow builds codec dependencies and compiles JNI without assembling an APK. The `Build APK` workflow remains manual-only.


## Image quality, metadata and HDR preservation

The quality/metadata work is being introduced conservatively:

- AVIF and JPEG XL native entry points accept the original JPEG EXIF TIFF payload, complete assembled ICC profile, and standard XMP packet. JPEG XL also retains the existing reversible JPEG-to-JXL path, which stores the JPEG reconstruction data.
- JPEG XL can encode supported CICP RGB primaries/transfer metadata directly when no ICC profile is present. The F16 path accepts PQ/HLG only when Android supplies the matching BT.2020 PQ/HLG colour space; mastering-display/content-light metadata remains unimplemented.
- Display P3 (CICP primaries 12) is emitted with P3-D65 chromaticities. It is not mapped to libjxl's built-in cinema DCI-P3 primaries, which use a different white point.
- EXIF orientation is reset only because Android's decoder applies the orientation to the pixel buffer. Other EXIF fields are retained.
- JPEG ICC APP2 chunks are reassembled in sequence order. The metadata reader parses only header segments and does not buffer the compressed image stream.
- Encoder thread count is capped to leave CPU capacity for Android and is reduced when Android reports moderate, severe, or critical thermal status. It does not attempt to force the phone beyond its thermal limits.
- The encoder still uses CPU-based libaom/libjxl for AVIF/JXL. GPU acceleration is not claimed; the platform HEIC path is delegated to Android's hardware/software codec implementation.

**HDR is not yet encoded end-to-end.** The current bitmap/JNI path is 8-bit RGBA and cannot preserve HDR pixel precision, PQ/HLG transfer functions, or Ultra HDR gain maps. Known PQ/HLG colour spaces and standard XMP gain-map markers are rejected rather than silently converted to SDR. This is a safety guard, not full HDR support. Extended XMP, gain-map variants without the standard markers, HEIF/AVIF source metadata, and non-JPEG EXIF/ICC extraction are not yet covered.

The next HDR milestone must replace the 8-bit bitmap bridge with a high-bit-depth frame path, carry source CICP and ICC data into the codec, preserve mastering-display/content-light metadata and gain maps where the destination format supports them, and verify decoded HDR output on real devices. Until that work and round-trip tests exist, do not treat this branch as HDR-preserving.

The Archive preset is mathematically lossless only for the codecs/paths that explicitly implement lossless encoding. It does not guarantee a smaller file than the source, and the HEIC platform encoder remains lossy even at its highest quality setting.


### High-precision JPEG XL path (experimental)

The JPEG XL path now has a separate JNI entry point for Android `RGBA_F16` bitmaps. It passes IEEE-754 binary16 channel samples to libjxl as `JXL_TYPE_FLOAT16`, advertises 16-bit samples with 5 exponent bits, and carries the EXIF/XMP/ICC payloads through the JXL container. This avoids the previous unconditional conversion of every decoded source to 8-bit ARGB.

For sources that Android exposes as BT.2020 PQ/HLG, the app requests the source colour space from ImageDecoder and requires an F16 bitmap plus an extractable ICC profile. If either condition is missing, conversion stops rather than silently treating the pixels as SDR. This is a guarded first HDR-capable route, not a complete guarantee for every HDR container: ImageDecoder may not expose container mastering-display/content-light metadata or gain maps, and the current JPEG metadata reader does not parse HEIF/AVIF CICP or auxiliary images. Standard JPEG Ultra HDR gain-map XMP remains rejected.

For any JPEG XL source colour space, the encoder now requires either an extractable ICC profile or one of the explicitly supported built-in sRGB/Display P3 profiles. Unsupported wide-gamut or transfer-function spaces are rejected instead of being mislabeled as sRGB. The F16 bridge also rejects NaN/infinity samples before handing them to libjxl.

The AVIF path is still 8-bit RGBA and does not yet support HDR. No GPU encoding path is claimed. The F16 JPEG XL path needs native compilation, sample round-trip tests, and real-device validation before it should be considered production-ready.


### Universal metadata reader — implementation status

A format-neutral metadata model and bounded container reader are implemented on `feature/universal-metadata-hdr-pipeline`:

- **JPEG:** existing APP1/APP2 parser supplies EXIF, standard XMP and fully reassembled ICC; gain-map XMP marker detection is retained.
- **PNG:** reads eXIf, iCCP (including bounded decompression), Adobe XMP in iTXt, and cICP primaries/transfer/matrix/range signalling.
- **WebP:** reads EXIF, ICCP and XMP RIFF chunks.
- **HEIC/AVIF:** parses the bounded `meta` box, `pitm`, `ipco` and `ipma`; extracts primary-item `colr` ICC and `nclx` CICP signalling; and detects linked gain-map auxiliary markers. With a seekable descriptor, it resolves `iloc` method 0 (`mdat`) and method 1 (`idat`) extents, follows `cdsc` links to the primary image, extracts Exif TIFF and XMP payloads, and applies the HEIF Exif offset prefix. Metadata items without a primary-image relationship are not copied.
- EXIF orientation is normalized after Android has applied pixel orientation. Raw container wrappers are not copied blindly between formats.

The encoder now asks this reader for source metadata instead of only parsing JPEG. The current codec writers still have different capabilities: AVIF/JXL accept EXIF/ICC/XMP, while HEIC currently receives EXIF only. Metadata extraction for PNG/WebP is implemented in the reader, but end-to-end preservation must still be verified for each output codec.

**Not complete yet:** HEIF/AVIF Exif/XMP extraction is available only through seekable descriptors and remains unvalidated against a broad corpus of real camera files; extended XMP; full GPS/MakerNote round-trip verification; 10-bit/16-bit source decode and AVIF/HEIC high-bit-depth frame submission; mastering-display/content-light metadata propagation; actual gain-map image extraction, association and encoding. Gain-map auxiliary type detection is a safety signal only, not gain-map preservation. The new parser tests have not yet been run in this environment.
