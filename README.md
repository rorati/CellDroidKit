<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/banner-readme-dark.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/brand/banner-readme-light.svg">
    <img alt="CellDroidKit" src="docs/brand/banner-readme-light.svg" width="100%">
  </picture>
</p>

<h1 align="center">CellDroidKit</h1>

<p align="center">
  Modular Android hub built with <strong>Material 3 Expressive</strong> for console utilities, optional verified modules, and local <a href="https://github.com/aldostools/webMAN-MOD"><strong>webMAN MOD</strong></a> integration.
</p>

<p align="center">
  🇺🇸 <strong>English</strong> &nbsp;|&nbsp; <a href="README.pt-BR.md">🇧🇷 Português</a>
</p>

<p align="center">
  <a href="https://github.com/rorati/CellDroidKit/releases/latest"><img alt="Release: v1.3.1" src="https://img.shields.io/badge/Release-v1.3.1-5E35B1?style=flat-square"></a>
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square">
  <img alt="Material 3 Expressive" src="https://img.shields.io/badge/Material%203-Expressive-6750A4?style=flat-square">
  <img alt="Languages: EN / PT-BR / ES" src="https://img.shields.io/badge/Languages-EN%20%2F%20PT--BR%20%2F%20ES-0070D1?style=flat-square">
  <img alt="License GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square">
</p>

---

## Overview

**CellDroidKit** is a clean, modular Android toolkit that brings package, disc image, and save management tools, optional verified modules, and local Console integration together in one unified hub.

Everything runs directly on your device with **Material 3 Expressive** visuals, smooth gesture navigation, and full English, Brazilian Portuguese, and Spanish support — no cloud accounts, no clutter, and no idle background activity.

---

## Download

Download the **[signed APK](https://github.com/rorati/CellDroidKit/releases/latest)**. The same file supports `arm64-v8a`, `armeabi-v7a`, and `x86_64` devices.

---

## Highlights

Open detailed task history from any tab. In Settings, drag tools into your preferred order and search for a language or follow the system language. The folder button in Modules imports local `.cdk` files.

- **Unified Tools Hub**
  - Quick-launch cards for **PKG Studio**, **ISO Tools**, **Save Tools**, installed modules, the **wMANdroid** companion shortcut, and **More modules**.
  - Interactive horizontal swipe between **Tools**, **Modules**, and **Settings**, adaptive portrait/landscape layouts, Shared Axis transitions, and guided first-open welcome screens.

- **PKG Studio (built-in)**
  - Open any `.pkg` and see a clear summary: icon, title, content type, region, version, minimum firmware, size, and license requirements.
  - Inspect, verify, and audit packages before installing; extract everything or only selected files.
  - Create packages from folders, convert package type, patch, merge base + update + DLC, compare packages, and split/join large files for FAT32 drives.
  - Guided and advanced `PARAM.SFO` editor with automatic backups and report export.

- **ISO Tools (built-in)**
  - Inspect, audit, compare, and hash disc images, with verification against `.ird`, Redump `.dat`, and `.sfv` files.
  - Extract, create (from a folder, a custom file tree, IRD rebuild, or in batch), and split/join `.iso.0+` and `.66600+` sets.
  - Convert and maintain images: CSO, CHD, BIN/CUE merge, PPF patching, ECM/CCD/MDS/PBP, M3U playlists, PSARC, MSELF, and more.
  - Rename images with **webMAN MOD** tags and export cover/sidecar files.

- **Save Tools (built-in)**
  - Inspect save details, create and verify ZIP backups, and restore copies locally or to a Console on your network.
  - Manage virtual memory cards and edit copies of saves with the hex editor and value scanner.

- **Console Connection & Safe Uploads**
  - Finds your **webMAN MOD** Console on the local network when the app opens or when you tap **Connect** — never in the background.
  - Tap the Console chip to see its status and **CPU/RSX temperature**.
  - Direct, safe FTP upload to the Console (temporary file, size check, and backup with rollback before overwriting).

- **Live Tasks & History**
  - Progress notifications with percentage and **Cancel**, plus an in-app **Tasks & History** panel showing every running and recent operation.
  - Swipe to dismiss any alert or finished notification.

- **Optional Verified Modules**
  - Browse, install, update, or remove extra `.cdk` modules from the public, signed module catalog — no account or token required.
  - Every module is verified with a digital signature before it can run.

- **Encrypted Local Key Vault**
  - Functions that need cryptographic keys use **only keys you import yourself**. Keys are stored encrypted on your device and never leave it. **No keys are bundled with the app.**

- **Performance, Appearance & Language**
  - **Auto**, **Power**, **Balanced**, and **Light** performance profiles with thread controls.
  - Light, Dark, and System themes, **Pure Black (AMOLED)** mode, and Dynamic Color on Android 12+.
  - In-app language switcher: **English**, **Português (Brasil)**, and **Español**.

- **Organized Workspace & Zero Idle Activity**
  - A dedicated `/CellDroidKit` folder at the root of internal storage, with one subfolder per tool.
  - Nothing keeps running in the background unless a task is in progress.

---

## Optional tools

These modules use API 2 in CellDroidKit 1.3.1. PKG Studio, ISO Tools and Save Tools are already built into the app.

| Module | What you can do | Access |
|---|---|---|
| Trophy Tools | Edit your own TRP projects, icons and translations. Signed binary configurations are read-only. | Files |
| Downloads & Updates | Import authorized links or lists, queue downloads and check game updates. Legacy servers may be unavailable. | Files and network |
| Files & PKG Server | Move files between two panels and share selected packages over a trusted local network. Stop sharing when done. | Files and network |
| Backup Center | Create full or incremental backups and preview changes before restoring. Keep the base archive with its increments. | Files |
| Theme Editor | Edit images, rebuild P3T themes and create installer packages. | Files |

[Manage modules](https://github.com/rorati/celldroidkit-modules/blob/main/README.md)

---

## Companion App — wMANdroid

If you want full day-to-day remote control and monitoring of a Console running [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD), check out our companion app [**wMANdroid**](https://github.com/rorati/wMANdroid).

CellDroidKit includes a dedicated **wMANdroid** launch card on the Tools screen and automatically detects when wMANdroid is already connected to a Console on your Wi-Fi network.

---

## Requirements

- **Android 8.0** or higher.
- **Optional (for Console features):** A Console on the same local Wi-Fi network running [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD).

---

## Visual Identity (`docs/brand/`)

Official monochrome brand assets from the **CellDroidKit Media Kit** are available in [`docs/brand/`](docs/brand/):

<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/brand/logo-horizontal-white.svg">
    <source media="(prefers-color-scheme: light)" srcset="docs/brand/logo-horizontal-black.svg">
    <img alt="CellDroidKit Wordmark" src="docs/brand/logo-horizontal-black.svg" width="240">
  </picture>
</p>

| File | Purpose |
|---|---|
| `banner-readme-light.svg` / `banner-readme-dark.svg` | English README header banners (light / dark themes) |
| `banner-readme-pt-br-light.svg` / `banner-readme-pt-br-dark.svg` | Portuguese README header banners (light / dark themes) |
| `github-social-light.svg` / `github-social-dark.svg` | `1280×640` GitHub social preview banners (light / dark) |
| `logo-horizontal-white.svg` / `logo-horizontal-black.svg` | Horizontal logo with wordmark |
| `logo-vertical-white.svg` / `logo-vertical-black.svg` | Stacked vertical logo with wordmark |
| `symbol-white.svg` / `symbol-black.svg` | Compact standalone brand symbol |
| `adaptive-foreground.svg` / `adaptive-monochrome.svg` / `app-icon.svg` | Android adaptive launcher layers and `512×512` app icon |

---

## License & Disclaimer

Licensed under the **[GNU General Public License v3.0](LICENSE)**.

**CellDroidKit** is an independent open-source project built for the [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD) community ecosystem and is not affiliated with, sponsored by, or endorsed by any hardware or platform trademark holders.
