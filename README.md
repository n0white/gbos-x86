# gbos-x86 — Surface Laptop 7 (Intel) Edition

Personal fork of [`linuxkid473/gbos-x86`](https://github.com/linuxkid473/gbos-x86) tailored for the **Microsoft Surface Laptop 7 (Intel, Lunar Lake / Core Ultra Series 2)**.

This repository is pre-configured to build bootable USB/installer images and publish **1-click signed OTA updates** from **`n0white/gbos-x86`** directly to the **gbOS86 Updater** app on the laptop.

---

## What Works Out of the Box (Surface Laptop 7 Intel)

Everything below is built into `./build.sh` and kernel + initramfs (`usb/out/BOOTX64.EFI`):

| Feature | Details |
|---|---|
| **Display & GPU** | Intel Xe2 / Lunar Lake (`XE_PARAMS="enable_psr=0 enable_fbc=0"` in `usb/gbos.cfg`), fixed colourimetry/gamma, `DEVICE_MODEL="Surface Laptop 7"` shown in Android Settings |
| **Internal Keyboard (USB + Android)** | Surface Aggregator (`surface_sl7_sam.sh`) + HID modules bundled in `stage0` (`kernel/stage0_modules.txt`), so the built-in laptop keyboard works in the USB boot menu (`MODE=ask`) as well as in Android |
| **Precision Touchpad & Touchscreen** | Multi-touch gestures and physical click via `iptsd` + Surface calibration (`usb/surface/`, `sl7-r2` release) |
| **Audio & Screen Recorder** | RT1320 speakers, RT721 headset jack, internal DMICs (`sdw_sl7.py`, `mixer_paths_surface_laptop_7.xml`, SurfaceAPO DSP). Built-in Screen Recorder is patched (`tools/patch_audio_capture.py`) to capture internal system audio across **all** apps. *(HDMI audio is not supported)* |
| **RGB Camera** | Front OV02C10 sensor on IPU7 via `surface-webcam` + `v4l2loopback` (`sl7-r2`) |
| **IR Face Unlock** | OV7251 / `vd55g0` IR sensor + IR emitter + ONNX Runtime (YuNet + SFace) working in complete darkness with upright live enrollment preview |
| **Connectivity & Power** | Wi-Fi 7 (`BE201`, `CONFIG_IWLMLD`), Bluetooth, ACPI battery/charger, fan/platform profile, suspend/resume & lid guard (`usb/surface/sleep-guard.sh`) |
| **System & OTA** | KernelSU root (`CONFIG_KSU=y`), Software Gatekeeper (`soft_gk`), Play Store (`libcrypto` patch), custom signed OTA updates via `gbos86-updater.apk` targeting `n0white/gbos-x86` |

---

## Building a USB / Installer Image

### Prerequisites (Ubuntu / WSL2)

- **Docker**, **Python 3**, **lz4**, **curl**, and **~30 GB free disk space**
- **JDK 17+** (`openjdk-17-jdk-headless`), **Android SDK Platform 35 + Build Tools 35.0.0**, and **`gh`** (GitHub CLI) — only needed when rebuilding `gbos86-updater.apk` or publishing OTA releases

### Build & Flash

```sh
# Standard live & SSD installer/updater image (dist/gbOS86-YYYYMMDD.img)
./build.sh --standard -y

# Or portable persistent USB image (dist/gbOS86-looper-YYYYMMDD.img)
./build.sh --looper --data-size 64
```

`./build.sh` automatically fetches:
- Prebuilt SL7 kernel modules & `iptsd` / `surface-webcam` binaries (`sl7-r2` from `n0white/gbos-x86`)
- Prebuilt signed `gbos86-updater.apk` pointing to `n0white/gbos-x86` (`updater-r1`)
- Google's `lapis` recovery partitions pinned in [`lapis/BUILD`](lapis/BUILD)
- Firmware, KernelSU manager, ONNX / YuNet / SFace models, and open thermal HAL

Flash the resulting `.img` in `dist/` using **Rufus**, **balenaEtcher**, or `dd`, then boot via UEFI with **Secure Boot off** (**Vol Down + Power** on Surface, or **Restart-to-gbOS86** / rEFInd).

---

## 1-Click OTA Updates (`tools/release.sh`)

[`tools/release.conf`](tools/release.conf) sets `REPO=n0white/gbos-x86` and [`usb/sysupdate.pub`](usb/sysupdate.pub) holds your RSA-3072 public key. The **gbOS86 Updater** app on the laptop downloads signed bundles from `sysupdate-feed` and `sysupdate-<seq>` on `n0white/gbos-x86`.

### Private Signing Keys (Keep Outside Git + Back Up!)

Two signing keys live outside the repository (typically under `~/.config/gbos86/`) and must **never** be committed to git:

1. **OTA update signing key**: `~/.config/gbos86/sysupdate-key/sysupdate-private.pem` (matches [`usb/sysupdate.pub`](usb/sysupdate.pub))
2. **Updater APK keystore**: `~/.config/gbos86/updater-app.p12` (Android rejects OTA app upgrades signed with a different key — back this up!)

If running on WSL/Linux with `tools/release.sh`, configure your local paths once:
```sh
sh tools/release.sh setup
```
Ensure `gh` is authenticated (`gh auth status`, or export `GH_TOKEN` in your shell) and the `gbos-erofs` Docker image is built once:
```sh
docker build -t gbos-erofs tools/erofs-docker
```

### Preparing the Release Tree (`--tree`)

`tools/release.sh` packages everything git commits (`usb/`, `lapis/BUILD`) plus untracked runtime blobs (`super.img`, `super.layout`, `modules/`, `firmware/`, `ksu/`, `surface/`, `face/`, `gbos_thermal_hal`, `patched/`, `gbos86-updater.apk`) from the `TREE` directory configured in `~/.config/gbos86/release.conf` (either a mounted USB stick's `gbos/` folder, or a local staging directory such as `~/ir_build/release-tree`):

```sh
TREE="$HOME/ir_build/release-tree"
mkdir -p "$TREE"
cp usb/gbos86-updater.apk usb/gbos_thermal_hal "$TREE/"
cp -a usb/modules usb/firmware usb/ksu usb/surface usb/face "$TREE/"
mkdir -p "$TREE/patched"
[ -f usb/patched/vulkan.swiftshader.so ] && cp usb/patched/vulkan.swiftshader.so "$TREE/patched/"

# Only needed once per Google build (when lapis/BUILD changes):
python3 usb/make_super.py "$TREE/super.img" "$TREE/super.layout" \
  $(for p in system_a vendor_a product_a system_ext_a system_dlkm_a vendor_dlkm_a; do echo "$p=lapis/parts/$p.img"; done)
```

### Checking & Publishing an OTA Release

```sh
sh tools/release.sh check
sh tools/release.sh publish
```

Once published, open **Settings → System → gbOS86 Updater** on the Surface Laptop 7 and tap **Check for updates → Install**. Both delta (~few MB for script/kernel updates) and full updates are generated and signed automatically. See [`docs/system-update.md`](docs/system-update.md) for architecture details.

---

## Rebuilding Releases After Changes

### 1. After local changes to scripts, configs, or audio/camera fixes (`usb/`, `tools/`)

```sh
git add -A && git commit -m "your change" && git push origin main
# Sync updated untracked/runtime files into $TREE if needed
sh tools/release.sh check
sh tools/release.sh publish
```

### 2. After changes to the Updater app (`updater-app/`)

`tools/release.sh` requires `usb/gbos86-updater.apk` to be built from the committed `HEAD:updater-app` tree:

```sh
git add updater-app && git commit -m "updater: your change" && git push origin main
GBOS86_APP_KEYSTORE_PASS=<your-pass> sh updater-app/build.sh
cp usb/gbos86-updater.apk "$TREE/gbos86-updater.apk"
# Optional: also update asset gbos86-updater-2.0.apk in release updater-r1 and UPD_SHA in build.sh
sh tools/release.sh check && sh tools/release.sh publish
```

### 3. After kernel or Surface driver changes (`kernel/`)

1. Rebuild the kernel, modules, and `stage0` initramfs:
   ```sh
   sh kernel/build_kernel.sh
   ```
2. Verify QEMU ISA & KernelSU self-tests pass:
   ```sh
   python3 kernel/isa_emu_test/run_isa_qemu.py usb/out/BOOTX64.EFI
   python3 kernel/isa_emu_test/run_ksu_qemu.py usb/out/BOOTX64.EFI
   ```
3. If module versions/files changed, package updated tarballs (`gbos86-modules-<krel>-<tag>.tar.xz`, `gbos86-surface-tools-<tag>.tar.xz`), upload them to a new GitHub release tag (e.g. `sl7-r3`), and update `REL`/`MODS_SHA`/`REL_ST`/`ST_SHA` in `build.sh`.
4. Commit & push `usb/out/BOOTX64.EFI` + `build.sh`, sync `$TREE/modules` & `$TREE/surface`, then run `sh tools/release.sh publish` (and `./build.sh --standard -y` to update your `.img`).

---

## Syncing Upstream Releases (`linuxkid473/gbos-x86`)

When upstream publishes a new Google build or fixes:

1. **Merge upstream into your fork:**
   ```sh
   git fetch upstream
   git merge upstream/main
   ```
   During merge conflict resolution, keep:
   - [`tools/release.conf`](tools/release.conf) (`REPO=n0white/gbos-x86`)
   - [`usb/sysupdate.pub`](usb/sysupdate.pub) (your public key)
   - SL7 & fork release pins (`REL`, `REL_ST`, `REL_UPD`) in [`build.sh`](build.sh)
   - Surface Laptop 7 kernel/initramfs/IR/audio patches (`kernel/stage0_modules.txt`, `tools/patch_audio_capture.py`, `usb/patched/libaudiopolicycomponents.so`, etc.)

2. **If [`lapis/BUILD`](lapis/BUILD) changed (new Googlebook OS build):**
   - Run `./build.sh --standard -y` (or `python3 tools/fetch_google_parts.py`) to download the new Google `lapis/parts/*.img`.
   - Re-apply and verify all binary patches (including `libz`, `libcrypto`, `libkm_compat`, VINTF manifest, and Screen Recorder `libaudiopolicycomponents.so`):
     ```sh
     sh tools/port_build.sh --isa
     # Once 0 FAIL:
     sh tools/port_build.sh --isa --write
     sh tools/test_port_scripts.sh
     ```
     See [`porting.md`](porting.md) if any anchor or instruction scan needs attention.
   - Rebuild `$TREE/super.img` and `$TREE/super.layout` from the new `lapis/parts/*.img` with `usb/make_super.py`.

3. **If upstream touched kernel sources/configs:**
   - Rebuild with `sh kernel/build_kernel.sh` (ensuring `kernel/surface/apply.sh`, `surface_sl7_sam.sh`, `sdw_sl7.py`, IR `vd55g0`, and `kernel/stage0_modules.txt` remain applied), test via QEMU, and update the modules release in `build.sh`.

4. **Verify, commit, and publish OTA:**
   ```sh
   sh tools/test_updater_core.sh
   sh tools/test_system_update.sh
   sh tools/test_release_app_check.sh
   sh tools/test_device_model.sh
   sh tools/test_audio_config.sh
   sh tools/test_iptsd_run.sh

   git add -A && git commit -m "Sync upstream + rebuild for SL7" && git push origin main
   sh tools/release.sh check
   sh tools/release.sh publish
   ```
   Then open **gbOS86 Updater** on your Surface Laptop 7 and update in 1 click (when a new Google build is included, the app automatically downloads Google's recovery delta and rebuilds `super.img` on-device).

---

## Safety & Notes

- A full clean SSD install erases the target drive (dual-boot mode uses only unallocated space).
- SELinux runs **permissive**, with software Gatekeeper/KeyMint stand-ins.
- Upstream history & architecture docs: [`porting.md`](porting.md), [`docs/system-update.md`](docs/system-update.md), [`CHANGELOG.md`](CHANGELOG.md), [`HANDOFF.md`](HANDOFF.md).
