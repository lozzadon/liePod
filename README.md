# liePod

A low-level **Samsung S5L8702 (iPod classic 6th Gen)** hardware emulator built from scratch in **Rust** (`ARM926EJ-S` ARMv5TEJ + Thumb-1 + CP15/MMU + S5L8702 peripherals) with a shared **Compose Multiplatform (KMP)** skeuomorphic UI for **Android** and **Linux Desktop**.

> **BYO Firmware & Legal Notice:** liePod ships with an original, open-source bare-metal ARM926EJ-S **liePod ROM** so it boots and plays music out of the box. It does **not** bundle or redistribute any Apple firmware (`OSOS`), `.ipsw` archives, BootROM dumps, or decryption keys. Users may optionally supply open-source **Rockbox 6G** (`rockbox.ipod`, `ip6g`), raw ARM `.bin`/ELF32 images, or their own legally obtained Apple firmware / `.ipsw` alongside a user-supplied GID key or pre-decrypted image.

## Features (`v0.1.0`)

- **Custom Rust S5L8702 Emulator (`liepod-core`):** Self-contained ARM926EJ-S interpreter with Thumb-1 interworking, CP15 & 2-level MMU, VIC0/VIC1, timers & piezo clicker, 320×240 RGB565 LCD controller, PL080 DMAC0/1, I2S0 44.1 kHz stereo audio, ATA storage, I2C0 (PCF50635 PMU + CS42L55 codec), and Click Wheel packet/IRQ injection.
- **Built-in Open-Source ARM926EJ-S ROM:** Classic split-screen iPod menu reading directly from emulated ATA/FAT32 + `iTunesDB` & `ArtworkDB`, decoding & playing synced **WAV** and **MP3** (`minimp3`) tracks over PL080 DMAC0 → I2S0, displaying `"Do not disconnect."` during virtual USB sync, Hardware Diagnostics, and Settings.
- **Emulated iTunes HTTP Sync Server:** Built-in local web UI (`tiny_http`) for uploading tracks, managing playlists, album art, and virtual USB connect/eject — writing an authentic 512 MB sparse MBR+FAT32 disk with `Hash58`-signed `iTunesDB` (`FirewireGuid: 0x000A27001337C0DE`).
- **Skeuomorphic iPod classic 6G Shell:** Silver & Black anodized aluminum finishes, top Hold switch, recessed 320×240 LCD with backlight dimming, 96-detent capacitive Click Wheel with Android haptics & piezo clicker, Save States (3 slots), and a collapsible 4-tab drawer (Firmware / iTunes Sync / Hardware / Debugger).
- **Android Background Playback:** Foreground `MediaSession` service (`LiePodPlaybackService`) with lockscreen Play/Pause/Next/Prev controls mapped to Click Wheel presses and headphone unplug detection.

## Downloads (`v0.1.0`)

Grab the latest installers from the [Releases](https://github.com/lozzadon/liePod/releases/tag/v0.1.0) page:

- **`liePod-v0.1.0-android.apk`** — Android (`arm64-v8a` & `armeabi-v7a`, Android 8.0 / API 26+)
- **`liepod_0.1.0_amd64.deb`** — Linux Desktop & ChromeOS Crostini (`amd64`, Debian 12 Bookworm / `glibc >= 2.31` compatible; bundles a compact Temurin JDK 21 runtime)
- **`SHA256SUMS.txt`** — Checksums for all release assets

### Android Installation

1. Download `liePod-v0.1.0-android.apk` on your Android device.
2. Allow installing from your browser/file manager if prompted, then install the APK.
3. Launch **liePod** — the built-in ARM926EJ-S ROM boots automatically. Open the **iTunes Sync** drawer tab to import tracks or start the local Wi-Fi sync server.

### Linux / ChromeOS Crostini Installation

```bash
# Optional: verify SHA-256 checksum first
sha256sum -c SHA256SUMS.txt --ignore-missing

# Install the desktop package
sudo apt install ./liepod_0.1.0_amd64.deb

# Launch from your app menu or terminal
liepod
```

Keyboard shortcuts on Desktop: Arrow Up/Down (scroll Click Wheel), Enter/Space (Select), Esc/Backspace (Menu), Arrow Left/Right (Prev/Next), `P` (Play/Pause), `H` (Hold), `Tab`/`D` (toggle drawer).

## License

See [`LICENSE`](LICENSE).
