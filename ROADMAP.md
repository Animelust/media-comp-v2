# Engineering roadmap

This is the prioritized follow-up plan after the first reliability pass. Items are deliberately separated from the current patch when they require a data-model migration, a device test matrix, or a larger codec redesign.

## P0 — correctness and recoverability

### Durable queue and process-death recovery
- Move queue state from `MainViewModel` memory into Room (or an equivalent durable store).
- Store source URI, persisted grant state, selected format/codec/quality, output URI, progress checkpoint, timestamps, retry count and terminal status.
- Execute each conversion through WorkManager with a foreground Worker and user-visible progress notification.
- Recover queued/running work after process death and reboot; reconcile stale RUNNING rows into retryable/failed states.
- Make cancellation idempotent and ensure partially written output is removed.
- Acceptance: force-stop/relaunch, rotate, background, low-memory kill and reboot tests never silently lose a queued job or report a partial file as complete.

### Codec integration test matrix
- Test AVIF, JXL, HEIC, HEVC and AV1 on physical devices, including the Galaxy S25 Ultra.
- Include SDR/P3/HDR, 12/50/200 MP images, 1080p/4K/8K, VFR, rotation, multi-track audio, subtitles and malformed media.
- Verify decodeability with independent readers, metadata policy, audio sync, output dimensions and cancellation.
- Acceptance: every supported format has a reproducible test fixture and a recorded pass/fail result per Android/firmware version.

## P1 — image and video quality

### High-resolution image pipeline
- Replace full-frame RGBA decode and multiple full-frame native buffers with tiled/streaming conversion where the codec permits it.
- Bound native worker threads and memory by device heap and thermal state; avoid relying on `largeHeap` as the safety strategy.
- Acceptance: process 200 MP camera images on the target phone without OOM, excessive temporary storage or silent downscaling.

### Quality-aware output decisions
- Measure input/output size and expose savings or expansion in bytes and percentage.
- Add objective quality checks where practical (SSIM/Butteraugli for images; VMAF/SSIM for video), while clearly labelling metrics as estimates.
- Skip or warn on conversions that make the output larger or degrade quality beyond the selected profile.
- Test bitrate decisions against source codec, resolution, frame rate, bit depth and HDR state rather than dimensions alone.

### Metadata and color fidelity
- Define an explicit metadata policy: preserve, strip or selectively preserve EXIF/GPS, XMP, ICC, orientation, HDR gain maps and motion-photo components.
- Preserve audio, subtitles and additional video tracks intentionally; report when a track cannot be retained.
- Acceptance: output metadata/color behavior is documented and tested, not inferred from successful encoding.

## P2 — performance and product quality

- Add bounded batch concurrency (default one heavy encode at a time), queue estimates and ETA based on measured throughput.
- Detect thermal throttling and battery saver; offer pause/defer behavior rather than allowing the phone to overheat.
- Add pause/resume only where the underlying encoder can resume safely; otherwise expose cancel/retry.
- Add storage preflight, free-space checks, temp-file cleanup after crashes and a configurable output folder.
- Add accessible labels, TalkBack coverage, large-font layouts, localization and clear error categories with retry guidance.

## Release gates

1. Unit tests pass.
2. Native build and APK assembly pass on CI.
3. Instrumentation and physical-device matrix pass.
4. Outputs decode in independent tools and retain the expected tracks/metadata.
5. Battery, thermal, storage and process-death tests pass.
6. Only then promote the draft PR and tag a release.
