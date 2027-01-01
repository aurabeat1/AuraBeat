# AuraBeat — Immersive Audio FX Engine Implementation Plan

**Status:** Phases 1–3 Complete — **Awaiting Approval (`START IMPLEMENTATION`)**  
**Date:** 2026-12-30  
**Scope:** Architecture audit, open-source repository & license evaluation, and full cross-platform implementation blueprint. No application source files have been modified, no dependencies installed, and no release binaries built.

---

## 0. Critical Discrepancies Between Specification Assumptions and Actual Repository

Before designing the engine, the audit identified three structural differences between the prompt specification and the actual AuraBeat codebase:

| Specification Assumption | Actual AuraBeat Repository | Architectural Consequence |
|---|---|---|
| **Flutter UI + Dart FFI** | **Kotlin Multiplatform (KMP) + Compose Multiplatform** (`:shared`, `:sharedUi`, `:desktopUi`, `:desktopApp`, `:app`, `:tv`, `:wearos`, `iosApp/`, `native/`) | Replace `flutter/` Dart FFI layer with **KMP `expect`/`actual` bindings** → **JNI** (Android & Desktop JVM) and **Objective-C++ bridging** (iOS Swift/Kotlin Native) over the same pure C11/C++17 DSP core and stable C ABI (`aurabeat_fx.h`). Zero Dart/Flutter code will be introduced. |
| **Legacy iOS filenames** (`AppDelegate.swift`, `AuraBeatAudioManager.swift`, `AtmosPlayer.swift`, `DeepAudio.swift`, `AuraBeatDSPConfiguration`) | **None of these files exist.** Actual iOS files are `iOSApp.swift`, `AudioEngine.swift`, `EqualizerTap.swift`, `AetherDolbyEngine.swift`, `AurabeatAnalysis.h/.mm`, plus Kotlin `IosDsp.kt` & `IosPlayer.kt`. | Integrate directly with `EqualizerTap.swift` / `IosDeck` (`IosDsp.kt`) and `AudioEngine.swift`. Do not create duplicate audio managers or break `AetherDolbyEngine`. |
| **Generic DSP / no existing native engine** | AuraBeat **already ships** a Float32 `DspChain` on Android, per-deck DSP on iOS and Desktop, a shared `ReverbProcessor.kt`, `native/analyzer` C++17 compiled on Android + iOS + Desktop, and **`google/oboe` `1.11.0`** + `libusb` `1.0.27` on Android. | Extend the existing `native/` tree and insert the shared C++ FX engine into the existing Float32 signal paths rather than replacing Media3, `AVQueuePlayer`, or `DesktopAudioEngine`. |

> **Repository license note:** AuraBeat's root `LICENSE` is **GPL-3.0**. All integrated dependencies must be GPL-3.0 compatible, with special care around custom patent clauses, LGPL-2.1, GPLv2-only, and AGPL-3.0.

---

## 1. Phase 1 — Existing Architecture Audit Findings

### 1.1 Module & Build Layout
- **Gradle root (`settings.gradle.kts`):** `:shared`, `:sharedUi`, `:desktopUi`, `:desktopApp`, plus conditional `:app`, `:tv`, `:wearos` when an Android SDK is configured.
- **Versions (`build.gradle.kts`):** Kotlin `2.4.21`, Compose Multiplatform `1.10.3`, AGP `8.10.1` (R8 `9.4.28` override), Android `compileSdk = 37`, `minSdk = 26`, `targetSdk = 36`, Desktop Java 21.
- **Existing shared C++ pattern (`native/`):**
  - `native/analyzer/*.cpp` is platform-neutral C++17 with no external deps.
  - Android compiles it via `app/src/main/cpp/CMakeLists.txt` (CMake `3.22.1`, 16 KB page alignment, ABIs: `armeabi-v7a`, `arm64-v8a`, `x86_64`).
  - Desktop compiles the **exact same sources + `app/src/main/cpp/jni`** via `desktopApp/native/CMakeLists.txt` (CMake `3.16+`, static MinGW runtime on Windows, `-MT` on MSVC).
  - iOS compiles the **exact same sources** via `iosApp/project.yml` (XcodeGen, iOS `17.4+`, `CLANG_CXX_LANGUAGE_STANDARD: gnu++17`, `-O3`) bridged through `iosApp/iosApp/AurabeatAnalysis.h/.mm`.
- **Android TV & Wear OS:** `tv` shares phone playback sources (`TvReverbDialog.kt` exists); `wearos` is remote control/protocol (`wearos/protocol`).

### 1.2 Android Audio Playback & DSP Pipeline
- **Engine:** Dual `Media3 ExoPlayer` instances (A/B decks for crossfade/Automix) inside `app/src/main/java/com/music/aurabeat/playback/PlaybackService.kt`.
- **Sink wrapping (`PlaybackService.kt:6888-6952`):**
  ```text
  Decoder (MediaCodec / FFmpeg libffmpegJNI.so / DSD)
        │
        ▼
  BitPerfectRoutingSink
    ├── [bit-perfect eligible] → BitPerfectAudioSink
    │       ├── AAudio Exclusive (Oboe 1.11.0, aurabeat_exclusive.so)
    │       └── Direct USB UAC (libusb 1.0.27, aurabeat_usb.so)
    └── [normal / FX active] → PrecisionAudioSink
            ├── PcmBoundary.decode (PCM16 / PCM24 / PCM32 / Float32, 1–24 ch)
            ├── AudioBlock (preallocated Float32, 4096 frames)
            ├── DspChain
            │     1. KaraokeProcessor
            │     2. SpatialAudioProcessor (simple M/S width=3.0 + 15 ms LPF crossfeed)
            │     3. EqualizerProcessor (10-band trapezoidal SVF, 64-frame glide)
            │     4. ReverbProcessor (Freeverb 8-comb/4-allpass tank, shared Kotlin)
            │     5. TransitionFilterProcessor (Automix/crossfade filters)
            │     6. LoudnessProcessor (normalization + holdLimiter peak catcher)
            ├── PcmBoundary.encode (Float32 if native AudioTrack float, else PCM16)
            └── DefaultAudioSink (SilenceSkipping + SonicAudioProcessor + AudioTrack)
  ```
- **PCM insertion point:** `PrecisionAudioSink` / `DspChain` is an **ideal, zero-copy-ready, Float32 PCM insertion point** (1 to 24 channels, steady-state preallocated `AudioBlock` and direct `ByteBuffer`, backpressure-aware).
- **Important constraints discovered:**
  - `DefaultAudioSink` only outputs **Float32** (when natively supported and enabled) or **PCM16** — no 24-bit/32-bit integer AudioTrack path.
  - `effectsNeedPcm()` (`PlaybackService.kt:7501`) forces compressed bitstreams (Dolby E-AC-3 JOC, AC-4) to decode to PCM when `reverbEnabled`, `equalizerEnabled`, `Karaoke.enabled`, or `appGain() < 1f`. It must be updated to include Immersive FX master/effect state.
  - `activeTrackIsDolbyAtmos` (`PlaybackService.kt:7528`) suppresses `SpatialAudioProcessor` on JOC streams so stereo widening does not fight Atmos rendering. The FX engine must respect Atmos/multichannel guards cleanly.
  - Device routing uses `AudioRouting.kt` (`AudioManager.getDevices`, `ExoPlayer.setPreferredAudioDevice`, A2DP preferred over SCO) and `BluetoothAudioTracker.kt`.
  - **Existing native C++ libraries (`app/src/main/cpp/CMakeLists.txt`):** `aurabeat_analysis`, `aurabeat_dsd`, `aurabeat_dst` (LGPL-2.1 separate `.so`), `aurabeat_exclusive` (Oboe `1.11.0`, Apache-2.0), `aurabeat_usb` (`libusb 1.0.27`, LGPL-2.1).

### 1.3 iOS Audio Playback & DSP Pipeline
- **Engine:** `iosApp/iosApp/AudioEngine.swift` — dual `AVQueuePlayer` decks (`player` and `idle`), `MPNowPlayingSession`, `ChunkedResourceLoader`, `HlsAssembly`, `AVAudioSession` (`.playback` category, interruption recovery, headphone unplug pause, media services reset).
- **DSP hook:** `iosApp/iosApp/EqualizerTap.swift` installs an `MTAudioProcessingTap` (`kMTAudioProcessingTapCreationFlag_PostEffects`) per `AVPlayerItem`. It runs:
  1. `IosDeck.processPre()` → `KaraokeProcessor`, `StereoWidener` (ported from Android's `SpatialAudioProcessor`)
  2. Swift 10-band trapezoidal SVF equalizer + preamp + balance + skip-silence detector (4× speed workaround)
  3. `IosDeck.processPost()` → `ReverbProcessor`, `TransitionFilterDsp` + crossfade fader
- **Real-time insertion point:** `EqualizerTap` provides direct Float32 audio buffers (`AudioBufferList`, interleaved or non-interleaved, up to 8 channels currently capped by `EqualizerTap.maxChannels`) on the CoreAudio render thread.
- **Critical iOS limitations discovered:**
  1. **HLS playlists are unreachable by `MTAudioProcessingTap`.** Currently `AudioEngine.streamsTidalAsFile = false` (`AudioEngine.swift:480`), so TIDAL HLS streams start **dry** until `HlsAssembly` downloads and assembles the segments into a local MP4 file and swaps decks! Immersive FX UI on iOS **must** report status honestly (`Bypassed / Waiting for stream assembly`) during that initial HLS window.
  2. **`AetherDolbyEngine.swift`** wraps Apple-only SPM package `AetherEngine` (`>= 7.87.0`) for Dolby Atmos / TrueHD / DTS:X on iOS 17.4+. If an `AetherEngine` route bypasses `AVPlayerItem` taps, the UI must report FX as bypassed rather than pretending to process it.
  3. **Memory/CPU in `MTAudioProcessingTap`:** Currently `IosDeck` allocates a Kotlin/Native `FloatArray` copy on every tap call when non-interleaved. Replacing hot loops with the shared C++ DSP core (called directly via C ABI with zero Kotlin/Native GC pressure) will significantly improve real-time stability.
  4. **Route detection:** `AudioEngine.outputRoute()` already returns `[portName, portType, sampleRateHz, outputChannels, ioBufferMs]`.
  5. **App Store / Distribution:** CI uses `ios-ipa.yml` (XcodeGen + unsigned `.ipa` for sideloading via SideStore/AltStore).

### 1.4 Desktop Audio Playback & DSP Pipeline (Windows, macOS, Linux)
- **Engine:** `desktopApp/src/main/kotlin/com/music/aurabeat/desktop/DesktopAudioEngine.kt` (`aurabeat-Audio` thread, `NORM_PRIORITY + 2`).
- **Decoding:** Bytedeco FFmpeg `7.1.1-1.5.12` (`DesktopAudioDecoder.kt`) → Float32 PCM → `DesktopDecodeAhead` ring thread.
- **Current signal chain (lines 1014–1080):**
  1. Per-deck `KaraokeProcessor` (at decoder rate)
  2. `DesktopRateConverter` (when track rate ≠ sink rate)
  3. `DesktopSpatialAudio` (port of Android `SpatialAudioProcessor`)
  4. `DesktopEqualizer` (10-band SVF)
  5. Crossfade / Automix blend (`TransitionFilter` + echo/beat-repeat/reverb/texture)
  6. `DesktopSilenceSkipper`
  7. `DesktopAudioSpeed`
  8. Shared `ReverbProcessor` (after blend & stretch)
  9. `DesktopAudioSink.write()`
- **Real-time insertion point:** Direct Float32 PCM inside `DesktopAudioEngine.kt` — **no media framework blocks access to PCM!** Inserting `AuraBeatImmersiveFX` via JNI right after `DesktopEqualizer`/blend (or replacing `DesktopSpatialAudio` + `ReverbProcessor` with the unified engine) processes 100% of desktop audio cleanly.
- **Platform output backends currently in place:**
  - **Windows:** `DesktopWindowsAudio.kt` → `desktopApp/native/window/window_jni.cpp` (`aurabeat_window.dll`). Native **WASAPI shared and exclusive mode** + `IMMNotificationClient` hot-plug watcher; falls back to Java Sound.
  - **macOS:** `DesktopMacAudio.kt` (JNA CoreAudio nominal sample-rate matching) + **Java Sound `SourceDataLine`** (limited to 16/24-bit integer; no Float32 output in Java Sound on macOS).
  - **Linux:** **Java Sound `SourceDataLine`** (`default` mixer follows PipeWire/PulseAudio/ALSA) + `DesktopLinuxAudioWatcher.kt` polling `/proc/asound/cards` every 3 seconds.

### 1.5 Music Providers (TIDAL, Qobuz, YouTube, Addons, Local)
- **Built-in TIDAL & Qobuz (`shared/src/commonMain/kotlin/com/music/aurabeat/data/sources/LosslessSource.kt`, `lossless/LosslessProviders.kt`):**
  - Search uses each service's public web API; streams resolve via `ZarzSession` broker (ported from SpotiFLAC-Extension, LGPL-3.0).
  - Streams are unencrypted FLAC / fMP4 / DASH (`DashToHls.kt` **explicitly rejects `<ContentProtection` DRM manifests** and multi-period manifests).
  - Therefore, **no DRM bypass is needed or involved** — decoded PCM flows through `PrecisionAudioSink` (Android), `DesktopAudioEngine` (Desktop), and `EqualizerTap` (iOS, once assembled from HLS).
- **YouTube / Addons / SMB / WebDAV / Local / DSD:** All decode to linear PCM inside the existing engines and automatically gain Immersive FX processing.
- **Cast / Dolby Bitstream Passthrough:** Audio leaves the device unprocessed; FX UI must display `Bypassed (Cast / Bitstream Passthrough)`.

### 1.6 Existing Settings & UI Conventions
- `sharedUi/src/commonMain/kotlin/com/music/aurabeat/ui/screens/SettingsSheet.kt` defines `SettingsCategory`: `APPEARANCE`, `HOME`, `PLAYBACK`, `STORAGE`, `GENERAL`, `YOUR_DATA`, `ADVANCED`.
- Existing audio rows inside **Settings › Playback**:
  - `Spatial audio` (`AppSettings.spatialAudio`, guarded by `BypassedByBitPerfect` and Atmos subtitle notice)
  - `Reverb` (`AppSettings.reverbEnabled`, `AppSettings.reverb: ReverbSettings`, inline `ReverbControls`)
  - `Equalizer` (`onEqualizer` → `EqualizerScreen.kt`)
- Desktop has `DesktopReverbUi.kt` & `DesktopEqualizerUi.kt` using the shared `ReverbControls` composable pattern.
- Android TV has `TvReverbDialog.kt`.
- Visual design language: Material 3 dark theme + Haze / liquid-glass backdrop (`sharedUi/.../ui/components/backdrop/`).

---

## 2. Phase 2 — Open-Source Repository & License Evaluation

Metadata below was verified directly via GitHub API on **2026-12-30**.

| Repository | Latest Tag / HEAD | Pushed | Stars | License (Verified) | GPL-3.0 Compat | Key Capabilities & Fit | Decision |
|---|---|---|---|---|---|---|---|
| [`google/obr`](https://github.com/google/obr) | No tags / `478dc7c752d5` | 2026-11-25 | 40 | **BSD-3-Clause** + **Open Binaural Renderer Patent License 1.0** | ⚠️ **Review required** (Patent license reciprocity vs GPL-3.0 §7) | IAMF-oriented 1OA–4OA Ambisonics + embedded SH HRTF FIR renderer (Resonance-derived). Requires **CMake ≥ 3.28, C++20**, pulls `absl`, `eigen`, `pffft` via FetchContent. | **DEFER / OPTIONAL.** Heavy deps + CMake 3.28/C++20 jump + custom patent license friction. Revisit if full IAMF/4OA rendering is needed later. |
| [`videolabs/libspatialaudio`](https://github.com/videolabs/libspatialaudio) | `0.4.1` / `d149ed9744fd` | 2026-07-14 | 331 | **LGPL-2.1-or-later** (+ commercial option) | ✅ **Compatible** (LGPL-2.1 §3 allows GPL-3.0; keep as separate shared lib like `aurabeat_dst`) | Unified Ambisonics/object/speaker-to-binaural renderer, rotation, distance, elevation, optional `libmysofa` SOFA support, **built-in MIT HRTF (`HAVE_MIT_HRTF=ON`)**. CMake ≥ 3.23. | **RECOMMENDED (Optional isolated library)** for Effect 02 (3D Binaural) & Effect 09 (Dynamic Surround) if MIT-HRTF/SOFA quality outperforms our lightweight SH/HRTF engine. Verify CMake 3.23 bump for Android NDK build. |
| [`leomccormack/Spatial_Audio_Framework`](https://github.com/leomccormack/Spatial_Audio_Framework) | `v1.3.4` / `18fd5aba46e2` | 2026-05-30 | 781 | **Dual: ISC** (core) / **GPLv2** (optional modules) | ⚠️ **Core ISC OK**; GPLv2-only modules incompatible with GPL-3.0 | Comprehensive research-grade spatial DSP, VBAP, Ambisonics, binaural, SOFA. Requires CBLAS/LAPACK (Accelerate on Apple, OpenBLAS/LAPACKE cross-compile on Android) + optional FFTW/IPP. | **SKIP.** Excessive mobile build burden (OpenBLAS/LAPACKE on 3 Android ABIs) and license trap if GPLv2 optional modules are enabled. |
| [`hoene/libmysofa`](https://github.com/hoene/libmysofa) | `v1.3.5` / `648eed03472e` | 2026-10-25 | 180 | **BSD-3-Clause** (bundled test SOFA files vary: CC-BY / CC-BY-SA) | ✅ **Compatible** (Do NOT redistribute restrictive test SOFA files) | Lightweight C reader for AES69 `.sofa` HRTF files with KD-tree lookup and Speex resampler. | **RECOMMENDED (Optional)** alongside `libspatialaudio` or custom HRTF loader for user-provided / permissively licensed SOFA profiles. |
| [`Signalsmith-Audio/dsp`](https://github.com/Signalsmith-Audio/dsp) | `v1.7.3` / `ca390d28c41e` | 2026-10-20 | 295 | **MIT** | ✅ **Compatible** | Header-only C++11, **zero external deps**. High-quality delay lines (cubic/Lagrange interpolation), biquads, spectral FFT, envelopes, curves, rates. SIMD-friendly, real-time safe. | **ADOPT (Pinned `v1.7.3`).** Core DSP building blocks for all 10 effects (Doppler fractional delay, filters, STFT/pitch-shift building blocks, envelopes). |
| [`Signalsmith-Audio/basics`](https://github.com/Signalsmith-Audio/basics) | `1.2.1` / `369e906e0376` | 2026-09-30 | 130 | **MIT** | ✅ **Compatible** | Header-only C++11, **zero external deps**. Ready-to-use `LimiterFloat`, `ReverbFloat`, `ChorusFloat`, `MixMatrix`, etc. | **ADOPT (Pinned `1.2.1`).** Reference/building blocks for OutputProtection limiter, diffuser/reverb matrices (Shimmer & Cinematic Hall). |
| [`StoneyDSP/StoneyDSP`](https://github.com/StoneyDSP/StoneyDSP) | `v0.0.958` / `e3483e0afb64` | 2026-12-21 | 2 | **MIT** | ✅ Compatible | C++ DSP plugin library. Pre-1.0 (`v0.0.x`), only 2 stars, niche ecosystem. | **SKIP.** Insufficient maturity compared to Signalsmith. |
| [`Raka-Saka/nagare-dsp`](https://github.com/Raka-Saka/nagare-dsp) | `v9.2.0` / `31b5a96ae30f` | 2026-08-03 | 3 | **AGPL-3.0** | ⚠️ **High risk / avoid** (AGPL-3.0 adds §13 network-source obligations) | Portable C++17 EQ/HRTF/HPSS/SBR engine, NEON/SSE, zero deps, but only 3 stars and unverified audio quality. | **SKIP.** Low community vetting + AGPL-3.0 licensing burden. |
| [`google/oboe`](https://github.com/google/oboe) | `1.11.2` / `e1ec366ce038` *(repo pins `1.11.0`)* | 2026-12-18 | 4154 | **Apache-2.0** | ✅ **Compatible** (GPL-3.0 + Apache-2.0 compatible) | Low-latency Android AAudio/OpenSL|ES C++ library. **Already integrated** in `app/src/main/cpp/CMakeLists.txt` at `1.11.0`. | **KEEP EXISTING (`1.11.0`).** Do **not** replace `DefaultAudioSink` with Oboe for normal FX playback; optionally consider bumping to `1.11.2` in a separate maintenance step. |
| [`mackron/miniaudio`](https://github.com/mackron/miniaudio) | `0.11.26` / `877ea4a7c260` | 2026-11-24 | 7856 | **Public Domain / MIT-0** | ✅ **Compatible** | Single-header C library, zero external deps. Backends: WASAPI, CoreAudio, ALSA, PulseAudio, JACK, AAudio/OpenSL|ES. | **EVALUATE FOR DESKTOP BACKEND (Phase 6).** Ideal future replacement for Java Sound on **macOS** (native CoreAudio Float32 + device hot-plug) and **Linux** (PipeWire via Pulse/ALSA + cleaner device selection), while keeping existing Windows WASAPI `aurabeat_window.dll` (or unifying later). |

### 2.1 Dependency & Compliance Summary
- **Mandatory pinned permissive dependencies (vendored or FetchContent with SHA-256 verification):**
  1. `Signalsmith-Audio/dsp` — `v1.7.3` (`ca390d28c41e`), **MIT**
  2. `Signalsmith-Audio/basics` — `1.2.1` (`369e906e0376`), **MIT**
- **Optional LGPL/BSD isolated libraries (if SOFA / full HOA binaural selected during Phase 5):**
  3. `videolabs/libspatialaudio` — `0.4.1` (`d149ed9744fd`), **LGPL-2.1-or-later** — **Must** be built as a standalone shared library (`libaurabeat_spatial.so` / `.dylib` / `.dll`), mirroring `app/src/main/cpp/dsd/dst/NOTICE.md`, with source-offer / relinkability preserved.
  4. `hoene/libmysofa` — `v1.3.5` (`648eed03472e`), **BSD-3-Clause** — Keep MIT HRTF built-in as default; document license of any bundled `.sofa` dataset (prefer permissive MIT/CC-BY-4.0 dataset, e.g., SADIE II / MIT KEMAR with attribution in `ADDITIONAL.md`, never CC-BY-NC or unverified commercial datasets).
- **Already present:** `google/oboe` (`1.11.0`, Apache-2.0) — keep untouched for bit-perfect exclusive path.
- **Desktop backend candidate (optional Phase 6 enhancement):** `mackron/miniaudio` (`0.11.26`, MIT-0 / Public Domain).
- **Rejected:** `google/obr` (patent license / CMake 3.28 / C++20), `Spatial_Audio_Framework` (OpenBLAS/LAPACKE mobile burden + GPLv2 risk), `StoneyDSP` (2 stars, pre-1.0), `nagare-dsp` (3 stars, AGPL-3.0).

---

## 3. Phase 3 — Target Engine Architecture (`AuraBeatImmersiveFX`)

### 3.1 Placement Matching Repository Conventions
Rather than introducing a Flutter workspace, the shared C++ DSP engine lives inside the existing root `native/` tree so Android, iOS, and Desktop compile the **exact same source files**:

```text
native/
├── analyzer/                    # Existing Automix C++17 analyzer (untouched)
└── immersive_fx/                # NEW: AuraBeatImmersiveFX shared C++17 core
    ├── CMakeLists.txt           # Builds static lib + optional tests + optional libspatialaudio
    ├── third_party/             # Pinned MIT headers (Signalsmith dsp v1.7.3, basics 1.2.1)
    ├── include/
    │   └── aurabeat_fx.h        # Stable pure-C ABI (JNI + ObjC++ + host tests)
    ├── core/
    │   ├── audio_engine.hpp/.cpp
    │   ├── dsp_processor.hpp
    │   ├── audio_buffer.hpp
    │   ├── audio_format.hpp
    │   ├── effect_registry.hpp/.cpp
    │   ├── effect_chain.hpp/.cpp
    │   ├── effect_parameters.hpp # Lock-free atomic snapshot / SPSC param queue
    │   ├── preset_manager.hpp/.cpp
    │   ├── audio_meter.hpp       # Lock-free peak/RMS/correlation/CPU telemetry
    │   └── output_protection.hpp # True-peak / soft-knee limiter + NaN/Inf guard
    ├── effects/
    │   ├── spatial_8d.hpp/.cpp
    │   ├── binaural_3d.hpp/.cpp
    │   ├── spatial_enhancement.hpp/.cpp
    │   ├── stereo_widener.hpp/.cpp
    │   ├── deep_bass.hpp/.cpp
    │   ├── crystal_exciter.hpp/.cpp
    │   ├── shimmer_reverb.hpp/.cpp
    │   ├── cinematic_hall.hpp/.cpp
    │   ├── dynamic_surround.hpp/.cpp
    │   └── doppler_movement.hpp/.cpp
    ├── presets/
    │   └── default_presets.json  # 10 factory presets (also mirrored in KMP resources)
    └── tests/
        ├── dsp_tests.cpp         # Silence, impulse, sine, sweep, white/pink noise
        ├── quality_tests.cpp     # THD, phase correlation, freq response, mono check, NaN/Inf
        └── perf_tests.cpp        # CPU budget, underrun, 10M-frame soak & leak test

app/src/main/cpp/jni/fx_jni.cpp   # Android + Desktop JVM shared JNI bridge
iosApp/iosApp/AurabeatFX.h/.mm    # iOS Objective-C++ bridge (mirrors AurabeatAnalysis.h/.mm)

shared/src/commonMain/kotlin/com/music/aurabeat/playback/fx/
├── FxModels.kt                   # EffectId, EffectParams, FxPreset, FxStatus, FxTelemetry
├── FxPresets.kt                  # 10 factory presets + JSON serialization
├── FxSettings.kt                 # Persistent settings schema (AppSettings + DesktopPersistence)
└── FxBridge.kt                   # KMP expect/actual handle wrapper

sharedUi/src/commonMain/kotlin/com/music/aurabeat/ui/screens/fx/
├── ImmersiveFxScreen.kt          # Main category screen (10 cards, master controls, telemetry)
├── FxEffectDetailScreen.kt       # Per-effect detail editor, wet/dry, meter, reset
└── FxMeters.kt                   # Real-time visual peak/phase/correlation meters
```

### 3.2 Real-Time Signal Path & Integration Points

```mermaid
flowchart LR
    Src["Music Sources (TIDAL / Qobuz / YT / Local / DSD / Addons)"] --> Dec["Existing Decoder (Media3/FFmpeg/AVPlayer)"]
    Dec --> Guard{"Compressed Bitstream or Bit-Perfect?"}
    Guard -- "Yes (Unprocessed)" --> OutRaw["Direct Output / Passthrough (UI: Bypassed)"]
    Guard -- "No (Float32 PCM)" --> Pre["Existing Pre-FX (Karaoke / EQ)"]
    Pre --> FX["AuraBeatImmersiveFX C++ Core (Float32)"]
    FX --> Prot["Output Protection (Soft Limiter + NaN/Inf Guard)"]
    Prot --> Post["Existing Post-FX (Transition Filter / Loudness)"]
    Post --> Sink["Native Backend (AudioTrack / AVAudioSession / WASAPI / CoreAudio / PipeWire-ALSA)"]
```

**Canonical default FX processing order (all stages bypass zero-cost when disabled):**

1. **Dynamic / Input Prep (shared analysis):** Mono sum / Mid-Side decomposition / optional phase-correlation tap (computed once per block, shared across Effects 03, 04, 09).
2. **Deep Bass Enhancement (05)** — Sub-harmonic + dynamic low-end before spatialization so spatial delays do not smear sub-bass phase.
3. **Crystal Clear Exciter (06)** — Harmonic upper-mid/air excitation before stereo/reverb stages.
4. **Stereo Widening (04)** — Frequency-dependent M/S with stable mono-anchored low-end (< ~120 Hz default).
5. **Proprietary Spatial Enhancement (03)** — Frequency-dependent virtual spatialization + controlled crossfeed + phase check. *(No Dolby trademarks or certification claims.)*
6. **Dynamic Surround (09)** — Multi-band virtual surround field / stereo-to-binaural depth layer (shares spatial bus when combined with 02).
7. **3D Binaural (02)** — HRTF convolution/rendering (azimuth, elevation, distance, SOFA/MIT KEMAR default).
8. **8D Spatial (01)** — Continuous binaural/ITD+ILD+pinna-filtered trajectory (never volume-only panning).
9. **Doppler Movement (10)** — Fractional delay-line velocity shift + distance attenuation + spatial panning (shares position/trajectory model with 01/02 when active).
10. **Cinematic Hall (08)** — Early reflections + FDN/modulated late algorithmic reverb with pre-delay & damping.
11. **Shimmer Reverb (07)** — Parallel/serial pitch-shifted feedback reverb tank (clean tail flush on bypass).
12. **OutputProtection** — True-peak-aware soft limiter (`signalsmith::basics::LimiterFloat` / custom oversampled peak guard), denormal flush, NaN/Inf zeroing, transparent pass-through when all effects are off.

> **Important ordering with existing AuraBeat DSP:**
> - **Android (`DspChain.kt`):** `Karaoke` → `Equalizer` → **`ImmersiveFX`** (replaces legacy `SpatialAudioProcessor` when FX enabled, keeps legacy toggle bridged for backward compatibility) → `TransitionFilter` → `Loudness`. Note: when all FX are off **and** legacy Reverb/EQ/Spatial/Karaoke are off, `DspChain` leaves samples **byte-identical** so `PrecisionAudioSink.publishOutputExactness` stays intact.
> - **iOS (`EqualizerTap.swift` + `IosDeck`):** `Karaoke` → Swift 10-band EQ → **`ImmersiveFX`** → `TransitionFilter` + fade. Keep `IosDeck` per player item so crossfade decks never share stateful delay/reverb buffers.
> - **Desktop (`DesktopAudioEngine.kt`):** Per-deck `Karaoke` → `RateConverter` → `DesktopEqualizer` → crossfade blend → `SilenceSkipper` → `AudioSpeed` → **`ImmersiveFX`** (shared post-blend instance so spatial/reverb tails survive track transitions without doubling CPU) → `DesktopAudioSink`.

### 3.3 Real-Time Safety Contract
Every `aurabeat_fx_process()` call enforces:
- **Zero** heap allocations (`new`/`malloc`/`std::vector::resize`) in the callback.
- **Zero** mutexes or condition variables (`std::atomic` double-buffered parameter snapshot or relaxed/acquire-release atomics with per-sample/sub-block smoothing).
- **Zero** disk I/O, network I/O, JNI upcalls, Swift closures, or logging inside `process()`.
- **Preallocated scratch buffers** sized in `aurabeat_fx_prepare(sampleRate, channels, maxBlockFrames)`.
- **Smooth parameter gliding** (~15–25 ms exponential ramps) and **equal-power / crossfaded bypass** to prevent clicks.
- **Denormal protection:** FTZ/DAZ where safe + explicit floor flush inside feedback loops.
- **Per-effect CPU budget & telemetry:** Lock-free ring/atomic snapshot read by UI at ~15–30 Hz (CPU %, peak L/R, RMS L/R, phase correlation, underrun counter, latency frames, NaN/Inf recovery counter).
- **Automatic fault containment:** If any single effect throws/produces non-finite samples during a block, zero/bypass only that effect, record an error flag atomically, and preserve audio playback. If the entire native FX library fails to load, fall back transparently to AuraBeat's existing Kotlin/Swift pipeline.

### 3.4 Detailed Design for All 10 Effects

| # | Effect | Core DSP Algorithm | Dependencies | Key Controls | Honest Limitations |
|---|---|---|---|---|---|
| **01** | **8D Spatial** | Continuous orbital trajectory (azimuth/elevation LFO or manual angle) driving **ITD (fractional delay, ~0.0–0.7 ms) + ILD + head-shadow low-pass + pinna notch** (or routed into Binaural 3D HRTF bus when active), smooth cosine/elliptical curves, wet/dry. | `signalsmith::dsp` delay & filters | Enable, Intensity, Speed, Width, Direction, Movement Mode, Wet/Dry | Stereo input cannot separate individual stems/instruments; moves the stereo soundstage as virtual L/R sources. |
| **02** | **3D Binaural** | Partitioned/short-FIR **HRTF rendering** (azimuth, elevation, virtual distance air-absorption + near-field gain/ITD scaling) with **dual-convolver crossfade** on position changes. Default embedded neutral HRTF (MIT KEMAR or `libspatialaudio` `HAVE_MIT_HRTF=ON`); optional `.sofa` loader via `libmysofa`. | `libspatialaudio` (LGPL-2.1 separate lib) *or* custom short-FIR SH/HRTF + `libmysofa` | Enable, Distance, Spatial Depth, Elevation, Width, HRTF Profile, Wet/Dry | **No head tracking** claimed (no IMU sensor tracking wired in Phase 1). Optimized for headphones; speakers exhibit acoustic crosstalk. |
| **03** | **Spatial Enhancement** *(Proprietary, non-Dolby)* | 3-band Linkwitz-Riley crossover + M/S balance (sub-bass kept centered) + controlled delayed low-pass crossfeed + subtle early-reflection diffuser + **mono compatibility / phase-correlation limiter**. | `signalsmith::dsp` biquads & delay | Enable, Spatial Intensity, Width, Clarity, Depth, Wet/Dry | Independent enhancement algorithm — **NOT Dolby Atmos**, no certification implied, does not decode JOC/AC-4. |
| **04** | **Stereo Widening** | Frequency-split M/S matrix (LR4 crossover at ~120 Hz & ~4 kHz): independent Low-Freq Width (clamped safe by default for solid bass), Mid Width, High-Freq Width, phase-correlation safety clamp, mono-sum check. | `signalsmith::dsp` filters | Enable, Width, Low-Freq Width, High-Freq Width, Intensity, Wet/Dry | Cannot widen pure mono tracks beyond subtle decorrelation; excessive width reduces mono sum compatibility. |
| **05** | **Deep Bass Enhancement** | Split low band (adjustable 40–180 Hz) → envelope-driven **sub-bass octave divider / fundamental tracker** + **even/odd soft harmonic saturation** (for psychoacoustic bass on small speakers) + dynamic low shelf + transient-preserving parallel blend + headroom trim. | `signalsmith::dsp` envelopes & filters | Enable, Bass Intensity, Sub-Bass, Harmonics, Punch, Freq Range, Wet/Dry | Harmonic generation is intentional nonlinear processing; cannot invent missing physical SPL on hardware speakers below roll-off. |
| **06** | **Crystal Clear Exciter** | Adjustable presence (1.5–5 kHz) and air (6–16 kHz) split → **dynamic asymmetric soft saturation** generating controlled upper harmonics → level-dependent high-frequency shelving (suppresses harshness on already-bright masters) + phase-coherent wet/dry. | `signalsmith::dsp` filters & envelopes | Enable, Clarity, Brightness, Presence, Air, Harmonic Amount, Wet/Dry | Does **not** convert lossy/compressed audio into lossless or restore discarded codecs beyond psychoacoustic harmonics. |
| **07** | **Shimmer Reverb** | Pre-delayed **FDN / modulated diffused tank** (`signalsmith::basics` / custom 8-line Hadamard FDN) with a **dual-grain/STFT pitch-shifter (+12 / +7 / +24 st)** inside a damped, clamped feedback loop. Clean fade-out & full buffer flush on bypass so no orphan tail leaks. | `signalsmith::dsp` + `basics` | Enable, Shimmer Amount, Pitch Interval, Decay, Size, Damping, Width, Wet/Dry | Higher CPU than basic reverb due to pitch shifting; auto-drops to lighter dual-tap shifter in Low-Power/Performance Mode. |
| **08** | **Cinematic Hall** | Decorrelated **stereo early reflections** (multi-tap room geometry) feeding a **modulated FDN late reverb tank** (high diffusion, lush non-metallic tail) with pre-delay, frequency-dependent decay damping, room size scaling, and stereo width. *(No convolution IR required; zero license risk.)* | `signalsmith::dsp` + `basics` | Enable, Room Size, Decay, Pre-Delay, Damping, Width, Wet/Dry | Algorithmic simulation (not a measured impulse response of a specific physical venue). |
| **09** | **Dynamic Surround** | Adaptive frequency-dependent surround field combining mid/side ambience extraction, subtle room-character reflections, optional stereo-to-binaural virtual speaker placement, slow depth modulation, and **output-route awareness** (stereo fallback on speakers vs wider binaural staging on headphones). | `signalsmith::dsp` + shared Effect 02/03 bus | Enable, Surround Intensity, Depth, Width, Movement, Room Character, Wet/Dry | Outputs **2 channels** on stereo devices — **never claims true 5.1/7.1 physical output** on stereo routes. |
| **10** | **Doppler Movement** | Continuous smooth trajectory generator (circle, pass-by, figure-8, pendulum) driving **fractional Lagrange/cubic delay line** (smooth pitch shift from radial velocity), inverse-distance gain attenuation, air-absorption LPF, and spatial panning/binaural positioning. Velocity & delay slew-limited to eliminate clicks/zipper noise. | `signalsmith::dsp` cubic delay + filters | Enable, Movement Speed, Distance, Trajectory, Depth, Intensity, Wet/Dry | Extreme speeds create intentional pitch wobble; clamped to musical bounds by default. |

### 3.5 Audio Quality & Sample-Rate Handling
- **Internal format:** 32-bit IEEE floating point (`float`), **no `-ffast-math`** (IEEE-strict NaN/Inf detection and exact filter stability).
- **Supported sample rates:** `44.1 kHz`, `48 kHz`, `88.2 kHz`, `96 kHz`, `176.4 kHz`, `192 kHz` (all delay lines, filter poles, crossover cutoffs, and reverb tunings scale dynamically from `sampleRate`).
- **Channel support:** Mono (1 ch), Stereo (2 ch), and Multichannel (3–24 ch — front L/R or spatialized safely while preserving LFE/rear balance).
- **No unnecessary resampling:** Engine runs at the stream/sink's native rate.
- **Transparent bypass:** When master FX is off (or all 10 effects disabled and faded out), `aurabeat_fx_process()` returns immediately before touching a single sample, preserving bit-exact pass-through on Android (`PrecisionAudioSink`) and Desktop (WASAPI exclusive / CoreAudio rate-matched).
- **Honest reporting:** Existing `AudioPipelineDialog` (Android) and `DesktopAudioPipeline` (Desktop) will display `FX Active (Float32 · N Hz)` vs `Bypassed` and will **never** report "Bit-Exact" while FX is active or advertise 192 kHz if the hardware route runs at 48 kHz.

### 3.6 Presets System (10 Factory + Custom User Presets)
Stored as versioned JSON in KMP persistence (`AppSettings` on Android/iOS, `DesktopPersistence` on Desktop) — never storing transient playback state:

1. **Aura Spatial** (balanced Enhancement + subtle Width + light Hall)
2. **True Binaural** (Binaural 3D HRTF + subtle Distance/Depth)
3. **Wide Stereo** (Stereo Widener with bass locked mono + subtle Air Exciter)
4. **Deep Bass** (Deep Bass Enhancement + controlled Punch + Output Protection)
5. **Crystal Clarity** (Crystal Exciter + gentle Stereo Width)
6. **Shimmer Atmosphere** (Shimmer Reverb +12 st + wide Hall tail)
7. **Cinematic Space** (Cinematic Hall + Spatial Enhancement + subtle Deep Bass)
8. **Dynamic Surround** (Dynamic Surround + light Spatial Width + Depth)
9. **Moving 8D** (8D Spatial circular slow rotation + soft Hall ambience)
10. **Custom Studio** (user-editable starting template + Save/Rename/Delete custom presets)

If a preset references a capability unavailable on the current platform/route (e.g., SOFA profile missing, Dolby bitstream passthrough, iOS initial HLS window), the preset keeps playback running and surfaces a clear compatibility badge.

### 3.7 Settings & UI Architecture (Compose Multiplatform)
- **Placement:** **Settings › Playback › Immersive Audio FX** (dedicated full sub-page inside `SettingsSheet.kt` on mobile/tablet, responsive multi-column studio layout in `desktopApp`, simplified dialog on Android TV).
- **Main screen:**
  - Dark/liquid-glass header (reusing AuraBeat's existing Material 3 + Haze backdrop components)
  - Master FX toggle, Global Bypass toggle, Active Effect count, Global Intensity slider
  - Live telemetry bar: Processing State (`Initializing / Ready / Active / Bypassed / Unsupported / Recovering / Device Changed / Error`), CPU %, Output Device, Processing Sample Rate
  - Preset carousel (10 factory + user custom presets)
  - Performance/Quality Mode selector (`Auto / High Quality / Low Latency-Battery Saver`)
  - 10 individual effect cards (name, short description, independent enable switch, intensity indicator, tap → detail editor)
- **Effect detail screen:**
  - Enable toggle, Wet/Dry slider, all effect-specific controls, live peak/RMS/correlation meter, compatibility/honesty notice where relevant, Reset button.
- **Backward compatibility:** Existing `AppSettings.spatialAudio` and `AppSettings.reverbEnabled`/`reverb` remain intact and migrate/sync cleanly with Effects 03/04 and 08 when the user enables Immersive FX.

### 3.8 Platform-Specific Implementation & Build Changes

| Platform | Integration Layer | Output Backend Strategy | Build Changes (Phase 6) |
|---|---|---|---|
| **Android** (`arm64-v8a`, `armeabi-v7a`, `x86_64`) | `fx_jni.cpp` called from `DspChain.kt` inside `PrecisionAudioSink` | Keep `DefaultAudioSink` / `AudioTrack` (handles focus, BT A2DP, USB, wired, background service). Keep `google/oboe` `1.11.0` for bit-perfect exclusive path. Update `effectsNeedPcm()` and `AudioPipelineDialog`. | Add `native/immersive_fx` to `app/src/main/cpp/CMakeLists.txt` (16 KB page alignment, `-O3 -fno-fast-math -fvisibility=hidden`). Only bump CMake to `3.23+` if `libspatialaudio` is enabled. |
| **iOS** (`arm64`, simulator `arm64`) | `AurabeatFX.h/.mm` called from `EqualizerTap.swift` / `IosDeck` | Keep `AVQueuePlayer`, `AVAudioSession`, `AetherDolbyEngine`. Surface honest status when HLS is assembling (`streamsTidalAsFile = false`) or when `AetherEngine` bypasses taps. | Add `../native/immersive_fx` sources + header search path to `iosApp/project.yml` (XcodeGen, `-O3`, `gnu++17`). Verify `ios-ipa.yml` CI. |
| **Windows** (`x64`) | `fx_jni.cpp` called from `DesktopAudioEngine.kt` | Keep native `aurabeat_window.dll` (WASAPI shared + exclusive + hot-plug watcher). Disable bit-perfect flag in `DesktopAudioPipeline` while FX is active. | Add `native/immersive_fx` target to `desktopApp/native/CMakeLists.txt` (`-static` MinGW / `-MT` MSVC). Package `aurabeat_fx.dll` in `desktopApp/build.gradle.kts`. |
| **macOS** (`arm64`, `x64`) | `fx_jni.cpp` called from `DesktopAudioEngine.kt` | Keep `DesktopMacAudio.kt` + Java Sound initially; **evaluate `miniaudio` `0.11.26` CoreAudio backend** in Phase 6 to unlock native Float32 output + instant device hot-plug notifications. | Add `native/immersive_fx` dylib to `desktopApp/native/CMakeLists.txt`, package in `.dmg`/`.pkg` (`macos-dmg.yml`). |
| **Linux** (`x86_64`) | `fx_jni.cpp` called from `DesktopAudioEngine.kt` | Keep Java Sound `default` (PipeWire/PulseAudio/ALSA) + `DesktopLinuxAudioWatcher` initially; **evaluate `miniaudio` `0.11.26` backend** (PulseAudio/ALSA, graceful PipeWire selection) in Phase 6. | Add `libaurabeat_fx.so` to `desktopApp/native/CMakeLists.txt`, package in AppImage/deb/rpm. |

### 3.9 Error Handling & State Machine
Engine exposes an explicit state enum to KMP/UI:
`INITIALIZING` → `READY` → `ACTIVE` | `BYPASSED` | `UNSUPPORTED` | `RECOVERING` | `AUDIO_DEVICE_CHANGED` | `ERROR`
- Per-effect isolation: non-finite output or internal error disables **only that effect**, increments error counter, logs asynchronously outside the audio callback, and keeps playback uninterrupted.
- Global fallback: if native library loading (`aurabeat_fx`) fails on any platform, playback continues seamlessly through the existing Kotlin/Swift pipeline with a clear status badge.

---

## 4. Risk Assessment & Mitigations

| Risk | Severity | Mitigation |
|---|---|---|
| **iOS TIDAL HLS bypasses `MTAudioProcessingTap` until assembled** | High | Report honest `Bypassed — preparing stream` status while HLS is streaming; seamlessly engage FX on assembled file hand-over (already implemented in `AudioEngine.swift`). |
| **Android Dolby Atmos (E-AC-3 JOC / AC-4) passthrough skips PCM** | High | Extend `effectsNeedPcm()` to force PCM decode when Immersive FX is enabled; apply stereo-safe guards (disable stereo widening/8D on JOC unless user explicitly overrides) and surface Atmos status in UI. |
| **CPU spikes / audio glitches when all 10 FX run together** | High | Zero-cost bypass for disabled effects; shared M/S & spatial bus; SIMD-friendly loops; **Low-Latency / Battery Saver** quality mode (simplified pitch shifter in Shimmer, shorter early-reflection taps, disables redundant HRTF stages); real-time CPU watchdog auto-fallback. |
| **LGPL-2.1 compliance (`libspatialaudio`)** | Medium | If integrated, build as a separate dynamically linked library (`libaurabeat_spatial`), include license notice (`COPYING.LGPL-2.1` + `NOTICE.md`) mirroring existing `app/src/main/cpp/dsd/dst/`, or start with pure MIT (`Signalsmith`) + custom SH/HRTF to stay 100% permissive. |
| **Desktop toolchain variance (MSVC vs MinGW vs macOS arm64/x64 vs Linux glibc)** | Medium | Follow `desktopApp/native/CMakeLists.txt` existing conventions (static runtime on Windows, C++17 stdlib only, pinned header-only MIT deps, no OpenBLAS/FFTW/Boost). |
| **Crossfade dual-deck state leakage** | Medium | One `AuraBeatFxEngine` instance per `DspChain` (Android) / per `IosDeck` (iOS); one post-blend instance on Desktop (matches `ReverbProcessor.kt` design). |
| **Bit-perfect / exactness claim invalidated by active FX** | Medium | Wire `fx.isActive` into `AudioOutputStatus` / `AudioPipelineDialog` (Android) and `DesktopAudioPipeline.bitPerfect` (Desktop) so bit-perfect always reads `No — Immersive FX active` while engaged. |
| **Build bloat on Android (3 ABIs + 16 KB alignment)** | Low | Keep `Signalsmith` header-only (negligible binary size); `-fvisibility=hidden`, `--gc-sections`, `-Wl,-z,max-page-size=16384`. Do not bundle large unverified SOFA collections inside the APK. |

---

## 5. Testing & CI Validation Strategy

### 5.1 Automated Native DSP Test Suite (`native/immersive_fx/tests/`)
Run via host CMake + CTest (`-DAURABEAT_BUILD_FX_TESTS=ON`) in CI on Linux, macOS, and Windows:
- **Stimuli:** Digital silence, unit impulse, 100 Hz / 1 kHz / 10 kHz sines, logarithmic chirp sweep (20 Hz – 20 kHz), white noise, pink noise, stereo L-only/R-only/anti-phase, mono tracks, multichannel (5.1 / 7.1.4).
- **Sample rates tested:** `44100`, `48000`, `88200`, `96000`, `176400`, `192000` Hz.
- **Assertions & Metrics:**
  - Exact byte-identical pass-through when bypassed (`max_abs_diff == 0.0f`).
  - Zero `NaN` or `Inf` across every effect, extreme parameter combinations, and rapid automation.
  - Peak / RMS bounds (no clipping above protection ceiling).
  - THD bounds on Deep Bass & Crystal Exciter; frequency response sanity checks.
  - Stereo phase correlation check (mono compatibility warning / safe clamp in Widener & Spatial Enhancement).
  - Click/transient check on enable/disable toggles, preset switches, and Doppler speed sweeps.
  - Zero heap allocation verification inside `process()` (custom `operator new` trap in test binary).
  - Long-duration soak test (10M+ frames) for memory leaks (ASan/UBSan on Linux/macOS) and numerical drift / denormal slowdown.
  - Benchmark verifying CPU % stays well under real-time budget per sample rate.

### 5.2 Platform & Integration Tests
- **Android:** Unit tests for `FxSettings`/`FxPresets` serialization, `DspChain` bypass identity, `PrecisionAudioSink` float round-trip with FX off, `effectsNeedPcm()` truth table.
- **Desktop:** Extend `desktopApp/src/test` (`DesktopAudioProcessorsTest.kt`, `DesktopSpatialGuardTest.kt`) with JNI bridge smoke tests and `DesktopAudioPipeline.bitPerfect` regression check.
- **iOS:** Verify compilation in `ios-ipa.yml` (no release/App Store push) and `IosDeck` reset/bypass lifecycle.
- **CI:** Add host CTest step to `.github/workflows/check.yml`; do **not** trigger APK/IPA/desktop release builds without explicit approval.

---

## 6. Execution Roadmap (After Approval)

1. **Phase 4 — Core DSP Engine:** Create `native/immersive_fx/` with pinned MIT `Signalsmith-Audio/dsp` (`v1.7.3`) & `basics` (`1.2.1`), C ABI `aurabeat_fx.h`, lock-free parameter system, `EffectChain`, `OutputProtection`, `AudioMeter`, and host CTest harness.
2. **Phase 5 — All 10 Effects:** Implement and independently test Effects 01–10 (including optional `libspatialaudio` evaluation for 02/09 if higher binaural fidelity is desired over custom SH/HRTF).
3. **Phase 6 — Platform Integration:** Wire `fx_jni.cpp` (Android + Desktop), `AurabeatFX.h/.mm` (iOS), update CMake/`project.yml`, evaluate `miniaudio` `0.11.26` for macOS/Linux desktop backends.
4. **Phase 7 — Compose Multiplatform UI:** Build `ImmersiveFxScreen`, `FxEffectDetailScreen`, meters, 10 factory + custom presets, Settings › Playback integration (mobile + desktop wide layout + TV dialog).
5. **Phase 8 — Playback Integration:** Connect to `DspChain`/`PrecisionAudioSink`, `EqualizerTap`/`IosDeck`, and `DesktopAudioEngine`; update `effectsNeedPcm()`, Atmos guards, and pipeline exactness readouts.
6. **Phase 9 — Performance & Quality Validation:** Run CTest DSP suite, ASan/UBSan soak tests, KMP tests, sample-rate sweep (`44.1–192 kHz`), and route-change checks.
7. **Phase 10 — Final Report:** Document actual implemented algorithms, pinned versions, licenses, test metrics, platform compatibility matrix, and known limitations.

---

## Approval Gate

Phases **1, 2, and 3** are complete. Waiting for your explicit approval before modifying any application source files, fetching dependencies, or updating build scripts:

**`START IMPLEMENTATION`**
