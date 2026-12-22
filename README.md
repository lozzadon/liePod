# liePod

Native Android (`arm64-v8a`, `minSdk 28`) port of [`davidmonterocrespo24/qemu-ipod-classic`](https://github.com/davidmonterocrespo24/qemu-ipod-classic) (pinned at commit `1c33be8`), running unmodified Apple `retailOS` on emulated iPod Classic 6G (`S5L8702`) hardware.

> **No Apple binaries included.** This repository does **not** contain or redistribute any Apple firmware (`osos`), `.ipsw` archives, `rsrc` font partitions, boot ROM dumps, or disk images. Users must supply their own decrypted firmware and disk/IPSW files on-device.

## Architecture Overview

- **Submodule:** `third_party/qemu-ipod-classic` pinned at `1c33be8` (QEMU 8.2.0 fork; Android adaptations live in `patches/qemu-android/` applied at build time).
- **Native core:** Cross-compiled as `libqemu-ipod.so` and wrapped behind a core-agnostic C ABI (`ipod_core.h`) in `libipod_jni.so`, running inside an isolated Android `:emu` process.
- **I/O & Media:** `SurfaceView` for the 320×240 `PIXMAN_r5g6b5` LCD, AAudio lock-free PCM ring buffer for 44.1 kHz stereo S5L8702 I2S audio, and Android `MediaExtractor` + `MediaCodec` over JNI for HLE audio decoding (no `ffmpeg`/`ffprobe` binaries).
- **Disk safety:** Imported `base_disk.img` remains read-only (`chmod 0444`) under a writable `overlay.qcow2` stored in app-private storage.
- **Primary profile:** `Firmware-24.9.1.2` (`iPod_24.1.1.2.ipsw`, iPod Classic 6G 1.1.2) with configurable `SM1` / IRAM1 address overrides.

## Build Prerequisites

- Android SDK (`/opt/android-sdk`) with `platforms;android-36` / `android-35` and Android NDK r27+ (`ndk;27.2.12479018`)
- `meson` >= 1.2, `ninja` >= 1.10, `pkg-config`, `autoconf`, `automake`, `libtool`, `gettext`, `bison`, `flex`, `python3-tomli`
- JDK 21 and Gradle

## License

Licensed under the **GNU General Public License v2.0** — see [`LICENSE`](LICENSE). Upstream `qemu-ipod-classic` / QEMU is GPL-2.0 (with LGPL-2.1 libraries).
