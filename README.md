<div align="center">

<br/>
<br/>

<img src="Logo.png" alt="AuraBeat app icon" width="200" />

# AuraBeat

### Lossless Music Streaming & Download App — Hi-Res FLAC, 10 Spatial & DSP Effects, Word-Synced Lyrics

**AuraBeat** is a free, open-source, ad-free **lossless music streaming and download app** and **YouTube Music client**. Built with **Kotlin Multiplatform** and **Compose Multiplatform**, it runs across **Android, Android TV, Wear OS, iPhone, Windows, macOS, and Linux** from a single codebase.

AuraBeat is a fork of [**Laya**](https://github.com/impin2rex/Laya), which itself is a fork of [**BitChord**](https://github.com/kushagrasinghx/BitChord) — all licensed under **GPLv3**.

<br/>

[![Latest release](https://img.shields.io/github/v/release/aurabeat1/AuraBeat?style=for-the-badge&labelColor=0d1117)](https://github.com/aurabeat1/AuraBeat/releases)
[![License](https://img.shields.io/github/license/aurabeat1/AuraBeat?style=for-the-badge&labelColor=0d1117)](https://github.com/aurabeat1/AuraBeat/blob/main/LICENSE)
[![Downloads](https://img.shields.io/github/downloads/aurabeat1/AuraBeat/total?style=for-the-badge&labelColor=0d1117)](https://github.com/aurabeat1/AuraBeat/releases)

<br/>

[**Screenshots**](#screenshots) · [**Features**](#features) · [**Audio FX**](#audio-effects) · [**Providers**](#providers) · [**Download**](#download) · [**iPhone**](#install-on-iphone-with-sidestore) · [**Build**](#building-from-source) · [**Credits**](#fork-lineage--credits)

<br/>

</div>

> [!IMPORTANT]
> AuraBeat is an independent third-party client and is not affiliated with, endorsed by, or connected to Google, YouTube, Spotify, TIDAL, Qobuz, Apple, or Deezer. Use it at your own discretion.

---

<div align="center">

<img src="Banner.png" alt="AuraBeat — free open-source lossless music streaming and download app" width="100%" />

<h2><a id="screenshots"></a>Screenshots</h2>

<table>
  <tr>
    <td width="33%" align="center" valign="top">
      <img src="assets/screenshots/now-playing-lyrics.jpg" alt="AuraBeat now playing screen with word-synced lyrics and Hi-Res Lossless badge" width="260" />
      <br/><sub><b>Now playing</b> — word-synced lyrics, Hi-Res Lossless badge, artwork-driven theming</sub>
    </td>
    <td width="33%" align="center" valign="top">
      <img src="assets/screenshots/artist-page.jpg" alt="AuraBeat artist page with animated canvas, top songs and latest releases" width="260" />
      <br/><sub><b>Artist page</b> — animated canvas, top songs, latest releases</sub>
    </td>
    <td width="33%" align="center" valign="top">
      <img src="assets/screenshots/explore-moods.jpg" alt="AuraBeat explore screen with moods and frosted-glass mini player" width="260" />
      <br/><sub><b>Explore</b> — moods &amp; moments, frosted-glass mini player</sub>
    </td>
  </tr>
</table>

</div>

---

## <a id="features"></a>Features

<table>
  <tr>
    <td width="50%" valign="top">

#### Playback & Audio Engine
- **Search, browse, and play** anything available on YouTube Music and connected sources.
- **Hi-Res lossless audio** — FLAC / ALAC playback (up to 24-bit / 192 kHz default where supported), with YouTube Music as fallback.
- **Bit-perfect output (Android)** — AAudio Exclusive mode (via Oboe) and Direct USB UAC output (via `libusb`).
- **Native desktop audio** — WASAPI shared and exclusive mode on Windows; CoreAudio sample-rate matching on macOS; PipeWire / PulseAudio / ALSA via Java Sound on Linux.
- **iOS spatial codec support** — `AetherDolbyEngine` wrapper for Dolby Atmos / TrueHD / DTS:X on iOS 17.4+.
- **Gapless playback & crossfade** — adjustable 0–12 s transitions.
- **Automix [Beta]** — DJ-style transitions with beat-matching and tempo-stretching.
- **Offline downloads & local library** — save tracks with embedded metadata and artwork, and index audio already on your device.
- **Background playback** via proper foreground media sessions.

#### Connectivity & Social
- **Google account sign-in** for personalized recommendations and library sync.
- **Spotify integration** — connect your account to play your playlists and Liked Songs.
- **Listen Together** — host a party with a code, link, or QR code and listen in sync across Android, iPhone, desktop, and Android TV.
- **Discord Rich Presence** — in-app login with live track, artist, album, and progress.
- **Scrobbling** to Last.fm and ListenBrainz.
- **Preview** — swipe through a 30-second reel feed backed by music videos or Spotify Canvas (Android & iPhone).
- **Music Recognition** — identify songs playing around you, keep a history, and launch directly from Quick Settings, Control Center, app shortcuts, or Wear OS.

    </td>
    <td width="50%" valign="top">

#### Experience & Lyrics
- **Word-synced lyrics** — word/syllable-level highlighting with Apple Music–style animation (credit to [binimum](https://github.com/binimum/am-lyrics)).
- **Lyrics translation & romanization** — see [docs/LYRICS_TRANSLATION.md](docs/LYRICS_TRANSLATION.md).
- **Multiple lyrics providers** — [lrc.red](https://lrc.red), [BiniLyrics](https://github.com/binimum), [BetterLyrics](https://github.com/better-lyrics/better-lyrics), [PaxSenix](https://lyrics.paxsenix.org), [LyricsPlus](https://github.com/ibratabian17/YouLyPlus), [SimpMusic](https://github.com/maxrave-dev/SimpMusic), [Unison](https://unison.boidu.dev), [Megalobiz](https://www.megalobiz.com), [KuGou](https://www.kugou.com), [LRCLIB](https://lrclib.net), [Musixmatch](https://www.musixmatch.com), and [Genius](https://genius.com).
- **Animated album canvas** — motion artwork on the now-playing screen.
- **Dynamic, artwork-driven theming** — Material palette extracted from album art.
- **Frosted-glass UI** — translucent bars via Haze and Material 3 theming.

#### Controls & Processing
- **10 cross-platform audio effects** — see [Audio Effects](#audio-effects) below.
- **On-device AI Karaoke** — vocal separation powered by UVR MDX-Net, live from the lyrics screen. See [docs/KARAOKE.md](docs/KARAOKE.md).
- **Reverb presets** — Room, Hall, Plate, and Cathedral with decay, pre-delay, damping, mix, and width controls. See [docs/REVERB.md](docs/REVERB.md).
- **10-band equalizer** — trapezoidal SVF equalizer across platforms.
- **Per-network audio quality** — separate ceilings for Wi-Fi and mobile data.
- **Playback speed (0.5×–2.0×), skip silence & sleep timer**.
- **Stats for nerds** — live codec, bit depth, sample rate, and stream details.

    </td>
  </tr>
</table>

---

## <a id="audio-effects"></a>Audio Effects

AuraBeat includes **10 real-time Float32 DSP effects** implemented in `shared/commonMain` (`AudioEffectsProcessor`), so **Android, iOS, and Desktop** run identical signal processing:

| # | Effect | Description |
|---|---|---|
| 01 | **8D Spatial** | 360° rotating sound field around your head (with speed control) |
| 02 | **3D Binaural** | Headphone HRTF cues with ITD and pinna shaping (with speed control) |
| 03 | **Dolby-style Spatial** | Anchored center vocals with a wide surround stage |
| 04 | **Stereo Widening** | Mid/Side width expansion with mono-safe bass |
| 05 | **Deep Bass** | Sub-bass boost with psychoacoustic harmonics |
| 06 | **Crystal Clear Exciter** | Harmonic treble sparkle and air clarity |
| 07 | **Shimmer Reverb** | Octave-up pitch-shifted glowing reverb tail (with speed control) |
| 08 | **Cinematic Hall** | Expansive concert hall with early reflections |
| 09 | **Dynamic Surround** | Envelope-driven adaptive ambience and depth (with speed control) |
| 10 | **Doppler Movement** | Moving sound source with live pitch shift (with speed control) |

---

## <a id="providers"></a>Providers & Sources

AuraBeat supports pluggable module sources (including the built-in **HiRes-Nightly** addon in release builds, off by default) alongside a unified multi-provider architecture (`shared/.../data/providers/`):

- **Streaming & self-hosted:** YouTube Music, JioSaavn, SoundCloud, Jellyfin, and Local Library (FLAC, ALAC, WAV, MP3, OGG, OPUS).
- **Built-in lossless (verification required):** TIDAL and Qobuz (protocol ported from [Mornye](https://github.com/mornyeapp/Mornye) and [SpotiFLAC-Extension](https://github.com/mornyeapp/Mornye-Extension), LGPL-3.0). On iOS, Qobuz is supported directly while TIDAL uses segmented DASH.
- **Additional unified adapters:** Amazon Music & Beatport (require signed-session authentication), Apple Music (catalog & 30 s preview), Deezer (catalog & preview), Spotify Web, Bugs Music, Melon Music, and Genie Music (metadata-only).

> See [PROVIDER_INTEGRATION_REPORT.md](PROVIDER_INTEGRATION_REPORT.md) for adapter capabilities, limitations, and test status.

---

## <a id="download"></a>Download

<div align="center">

<a href="https://github.com/aurabeat1/AuraBeat/releases" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/supported/android/cozy.svg" alt="Download for Android" height="55"/></a>
<a href="https://github.com/aurabeat1/AuraBeat/releases" target="_blank" rel="noopener noreferrer"><img src="https://api.jm26.net/badge?label=&icon=f17b&message=Android%20TV&color=000000&labelcolor=000000&fontcolor=white&autofontcolor=false&scale=20" alt="Android TV" height="55"/></a>
<a href="https://github.com/aurabeat1/AuraBeat/releases" target="_blank" rel="noopener noreferrer"><img src="https://img.shields.io/badge/Wear%20OS-%234285F4.svg?style=for-the-badge&logo=wear-os&logoColor=white" alt="Wear OS" height="55"/></a>
<a href="https://github.com/aurabeat1/AuraBeat/releases" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/supported/windows/cozy.svg" alt="Download for Windows" height="55"/></a>
<a href="https://github.com/aurabeat1/AuraBeat/releases" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/supported/macos/cozy.svg" alt="Download for macOS" height="55"/></a>
<a href="https://github.com/aurabeat1/AuraBeat/releases" target="_blank" rel="noopener noreferrer"><img src="https://api.jm26.net/badge?label=&icon=f17c&message=Linux&color=000000&labelcolor=000000&fontcolor=white&autofontcolor=false&scale=20" alt="Linux" height="55"/></a>
<a href="https://github.com/aurabeat1/AuraBeat/releases" target="_blank" rel="noopener noreferrer"><img src="https://cdn.jsdelivr.net/gh/JMcrafter26/badges@main/src/assets/supported/ios/cozy.svg" alt="Download for iPhone" height="55"/></a>

</div>

Grab the latest build for your device from the [Releases](https://github.com/aurabeat1/AuraBeat/releases) page.

| Platform | File | Notes |
|---|---|---|
| **Android** | `aurabeat-<version>-android-<abi>.apk` | Enable "Install unknown apps" for the app you download with. |
| **Android TV** | `aurabeat-<version>-android-tv-<abi>.apk` | Sideload with `adb install` or a TV file manager. |
| **Wear OS** | `aurabeat-<version>-wear-os.apk` | Install over ADB / Wi-Fi debugging. |
| **Windows** | `.exe`, `.msi`, portable `.zip` | `.exe` installs per-user with no admin rights required. |
| **macOS** | `.dmg`, `.pkg` | `arm64` (Apple Silicon) or `x64` (Intel). If blocked, run `xattr -cr /Applications/aurabeat.app`. |
| **Linux** | `.AppImage`, `.deb`, `.rpm` | AppImage: `chmod +x` and run. Debian/Ubuntu: `sudo apt install ./aurabeat-*.deb`. Fedora: `sudo dnf install ./aurabeat-*.rpm`. |
| **iPhone** | `aurabeat-<version>-ios.ipa` | Unsigned IPA — install with [SideStore](#install-on-iphone-with-sidestore). Runs on iPad in compatibility mode. |

---

## <a id="install-on-iphone-with-sidestore"></a>Install on iPhone with SideStore

The iOS build is an unsigned `.ipa`, so it must be signed with your own Apple ID. [SideStore](https://sidestore.io) signs and refreshes the app on-device without a computer after initial setup.

1. **Set up SideStore** using the official guide at [docs.sidestore.io](https://docs.sidestore.io) (requires a computer for the first install, a free Apple ID, and LocalDevVPN / StosVPN).
2. **Enable Developer Mode**: Settings → Privacy & Security → Developer Mode → On, then restart.
3. **Download the IPA** (`aurabeat-<version>-ios.ipa`) from [Releases](https://github.com/aurabeat1/AuraBeat/releases).
4. Open SideStore → **My Apps** → **+**, select the IPA, and sign in with your Apple ID if prompted.
5. Turn the VPN on and launch **AuraBeat**. If prompted that the developer is untrusted, trust your Apple ID in Settings → General → VPN & Device Management.

**Good to know**
- Free Apple IDs sign apps for **7 days**; SideStore refreshes them while the VPN is active.
- Free accounts allow 3 active sideloaded apps and 10 App IDs per week (AuraBeat + widgets use 2 App IDs).
- To update, install the newer `.ipa` over the existing app — your data is preserved.

---

## <a id="building-from-source"></a>Building from Source

### Stack & Modules

Built with **Kotlin `2.4.21`**, **Compose Multiplatform `1.10.3`**, **AGP `8.10.1`**, and **Java 21** (Desktop).

| Module | Purpose |
|---|---|
| `:shared` | Kotlin Multiplatform core: data, repositories, unified providers, DSP/audio effects, karaoke models |
| `:sharedUi` | Shared Compose Multiplatform UI components and screens |
| `:desktopUi` | Desktop-specific UI components |
| `:desktopApp` | JVM desktop app (Windows, macOS, Linux) |
| `:app` | Android phone & tablet app (included when Android SDK is configured) |
| `:tv` | Android TV app |
| `:wearos` | Wear OS companion app |
| `iosApp/` | XcodeGen iOS wrapper & Swift audio bridge |
| `native/` | Shared C++17 audio analysis core |
| `backend/` | Go backend for Listen Together party sync |

### Run Desktop

```bash
# macOS / Linux (Java 21 required)
./gradlew :desktopApp:run
```

```bat
REM Windows (Java 21 required)
gradlew.bat :desktopApp:run
```

See [DESKTOP.md](DESKTOP.md) for NixOS dependencies, packaging (`.exe`, `.msi`, `.dmg`, `.pkg`, `.AppImage`, `.deb`, `.rpm`), and Windows Visual C++ runtime notes.

---

## Documentation

- [DESKTOP.md](DESKTOP.md) — Desktop running & packaging guide
- [backend/README.md](backend/README.md) — Listen Together party server architecture & deployment
- [docs/KARAOKE.md](docs/KARAOKE.md) — On-device AI Karaoke (UVR MDX-Net)
- [docs/REVERB.md](docs/REVERB.md) — Reverb presets and DSP parameters
- [docs/LYRICS_TRANSLATION.md](docs/LYRICS_TRANSLATION.md) — Lyrics translation & timing projection
- [PROVIDER_INTEGRATION_REPORT.md](PROVIDER_INTEGRATION_REPORT.md) — Unified provider integration status & limits
- [ADDITIONAL.md](ADDITIONAL.md) & [CONTRIBUTING.md](CONTRIBUTING.md)

---

## <a id="faq"></a>FAQ

**Is AuraBeat a fork of BitChord or Laya?**
AuraBeat is a fork of [**Laya**](https://github.com/impin2rex/Laya) (by [@impin2rex](https://github.com/impin2rex)), which itself is a fork and multi-platform continuation of [**BitChord**](https://github.com/kushagrasinghx/BitChord) (by [@kushagrasinghx](https://github.com/kushagrasinghx)). All three are free software under the GPLv3.

**Does AuraBeat support lossless and Hi-Res audio?**
Yes — FLAC and ALAC via built-in TIDAL/Qobuz support (one-time verification on the Sources screen) and pluggable module sources, with YouTube Music as fallback.

**Do I need a Google, Spotify, TIDAL, or Qobuz account?**
No account is needed to search and play from public sources. Google sign-in personalizes recommendations, Spotify imports your playlists and Liked Songs, and TIDAL/Qobuz verification unlocks their lossless streams.

**Does AuraBeat have ads or tracking?**
No. AuraBeat is free, open-source software under GPLv3 with no ads or subscription.

---

## <a id="disclaimer"></a>Disclaimer & Legal Notice

AuraBeat is an independent, community-driven third-party audio player and client. It is **not** associated with Google LLC, YouTube Music, Spotify, TIDAL, Qobuz, Apple, Deezer, or Telegram.

- **No Media Hosting:** AuraBeat does not host, upload, or store copyrighted music files. It scans local device storage or streams media directly from public or user-authenticated APIs.
- **Fair Use & API Usage:** Provided solely for personal, educational, and fair-use purposes. Users are responsible for complying with local copyright laws and applicable service terms.
- **No Ad-Blocking Guarantee:** AuraBeat does not guarantee permanent bypasses or modifications to commercial third-party platform conditions.
- **Copyleft:** Free software under GPLv3; any redistributed binaries must be accompanied by the Corresponding Source under the same license.

---

## <a id="fork-lineage--credits"></a>Fork Lineage & Credits

- **Upstream Fork:** [**Laya**](https://github.com/impin2rex/Laya) by [@impin2rex](https://github.com/impin2rex) (GPLv3) — AuraBeat's direct parent project, including iOS support, Karaoke, Reverb, and multi-platform infrastructure.
- **Original Project:** [**BitChord**](https://github.com/kushagrasinghx/BitChord) by [@kushagrasinghx](https://github.com/kushagrasinghx) and contributors (GPLv3) — the foundation behind both Laya and AuraBeat.
- **Additional Credits:** [binimum/am-lyrics](https://github.com/binimum/am-lyrics), [Mornye](https://github.com/mornyeapp/Mornye) & [SpotiFLAC-Extension](https://github.com/mornyeapp/Mornye-Extension) (LGPL-3.0), and the lyrics providers listed above.

See [MAINTAINERS.md](MAINTAINERS.md) for the contributor list.

---

<div align="center">

## <a id="license"></a>License

This project is licensed under the **GNU General Public License v3.0 (GPLv3)**. See the [LICENSE](LICENSE) file for details.

**AuraBeat** is a modified fork of [**Laya**](https://github.com/impin2rex/Laya) and [**BitChord**](https://github.com/kushagrasinghx/BitChord), both licensed under GPLv3.

</div>
