# M51 CrystalClear ProCam

A Camera2 pro-camera built specifically for the **Samsung Galaxy M51** (Snapdragon 730G,
64 MP ISOCELL GW1 main sensor with **no OIS and no telephoto lens**).

**Current version: 4.8.2** — the *Crystal multi-frame* release.

> **4.8.1 and 4.8.2 are required fixes over 4.8.0** (stuck camera / shutter stops working).
>
> - **4.8.1** — 4.8.0 issued its multi-frame burst with `session.captureBurst()`, which wedges
>   the Galaxy M51 Camera2 HAL (the same deadlock that already forces `needsYuvBurst()` to
>   return `false`). Now issued as N ordinary `session.capture()` calls, and the viewfinder
>   restart is retried instead of silently swallowed.
> - **4.8.2** — closed the last way the reader thread could die. `acquireNextImage()` *blocks*
>   on an empty queue; if two JPEGs ever queued at once, the second listener invocation found
>   an empty queue and hung `readerHandler` forever, taking every later photo with it. All
>   readers now use the non-blocking `acquireLatestImage()`, and `awaitJpegBurst` gives up
>   early once frames stop arriving instead of burning the whole timeout.

## Modes

| Mode | What makes it special on the M51 |
| --- | --- |
| **Photo** | 3-frame hardware-JPEG burst fused with sub-pixel alignment → ~1.7× less noise and recovered micro-detail, then Tri-Engine colour (TRUE / VIVID / HDR+), XML tuning, LUT bake. |
| **Portrait** | 2-frame clean-up before the ML Kit selfie matting, then linear-light circular disc bokeh with guided-filter matting and ground-plane depth continuity. |
| **Night** | 3-frame burst (2 while thermally throttled) fused first, then the Night Sight black-floor / shadow-recovery / ACES polish. The M51 has no OIS, so multi-frame is the only way to a clean hand-held night shot. |
| **Zoom 2×–10×** | 4-frame "Crystal Zoom" burst on the hardware `CONTROL_ZOOM_RATIO` crop. Hand-held micro-shake becomes extra sampling positions, so the merge is genuine super-resolution rather than a stretched single JPEG. |

Ultra-high-resolution streams (native 64 MP / 32 MP) and DNG+JPEG RAW shots deliberately
stay single-frame so they remain instant and stay inside the device heap budget.

## The Crystal multi-frame engine

`app/src/main/java/com/m51/crystalcam/camera/MultiFrameJpegEngine.kt`

The M51 Camera2 HAL deadlocks `YUV_420_888` `captureBurst` under load, but the JPEG
surface accepts short bursts reliably. The engine therefore:

1. decodes each JPEG to compact byte planes and recycles the bitmap immediately,
2. picks the sharpest frame as anchor,
3. aligns every frame with pyramid block matching to sub-pixel precision,
4. merges with huber weights plus a hard outlier gate (moving subjects never ghost),
5. runs the luminance-guided chroma bilateral filter,
6. runs edge-masked adaptive deconvolution (flat sky / skin are protected),
7. streams BT.601 YUV → RGB straight into the output bitmap.

It is intentionally **colour-neutral**, so the existing single-frame ISP chain still runs
exactly once on the fused result. Peak memory for a 4-frame 16 MP burst is ~210 MB, which
is what makes it safe on a 6 GB M51; a naive `IntArray` pipeline would need ~420 MB.

Every burst degrades gracefully: if the HAL refuses `captureBurst` the capture falls back
to a single still, and if only some frames arrive the engine fuses what it got.

## Repository layout

- `build_src/` — the readable Gradle source tree (**source of truth**).
- `M51CrystalClearProCam.zip` — the same tree packaged for the historical CI step;
  regenerate it with `build_src` whenever sources change:
  ```bash
  rm -f M51CrystalClearProCam.zip && (cd build_src && zip -rq ../M51CrystalClearProCam.zip .)
  ```
- `.github/workflows/main.yml` — builds the debug APK on every push/PR and, on `main`,
  publishes a versioned release plus the `latest` OTA release consumed by the in-app
  `OtaUpdateManager`.

## Building locally

```bash
cd build_src
gradle wrapper --gradle-version 8.5
./gradlew assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

Requires JDK 17 and an Android SDK with `compileSdk 34`.
