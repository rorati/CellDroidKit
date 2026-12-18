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
  <img alt="Status: In Development" src="https://img.shields.io/badge/Status-In%20Development-5E35B1?style=flat-square">
  <img alt="Android 8.0+" src="https://img.shields.io/badge/Android-8.0%2B-3DDC84?style=flat-square">
  <img alt="Material 3 Expressive" src="https://img.shields.io/badge/Material%203-Expressive-6750A4?style=flat-square">
  <img alt="Languages: EN / PT-BR" src="https://img.shields.io/badge/Languages-EN%20%2F%20PT--BR-0070D1?style=flat-square">
  <img alt="License GPL-3.0" src="https://img.shields.io/badge/License-GPL--3.0-blue?style=flat-square">
</p>

---

## Overview

**CellDroidKit** is a clean, modular Android application designed to bring console utilities, optional add-on modules, and local Console integration together in one unified hub.

Everything runs directly on your device with **Material 3 Expressive** visuals, smooth gesture navigation, and full English and Brazilian Portuguese support — no cloud accounts, no clutter, and no unnecessary background activity.

> [!NOTE]
> **Active Development — No Public Release Yet:** CellDroidKit is currently in active development. Official signed APK releases will be published on GitHub Releases as soon as **PKG Studio** is embedded directly inside the app.

---

## Highlights

- **Tools Hub & Smooth Navigation**
  - Clean home hub with quick-launch cards for built-in tools, installed modules, the **wMANdroid** companion shortcut, and **More modules**.
  - Interactive horizontal swipe between **Tools**, **Modules**, and **Settings** synchronized with the bottom navigation bar, plus an animated launch experience and guided first-open welcome screens.

- **Console Connection & Automatic Wi-Fi Scan**
  - Automatically scans your local Wi-Fi network when opened to find an active **webMAN MOD** Console.
  - Connects automatically when **wMANdroid** is already connected on the same device and network.
  - Supports manual connection by IP address, custom port, optional admin password, automatic Console nickname detection, and saving multiple Console profiles.

- **Optional Verified Modules**
  - Browse, install, update, or remove extra `.cdk` feature modules on demand.
  - Every module is verified with digital signature checks before it can be opened.

- **Performance Profiles**
  - Dedicated **Performance** tab in Settings allowing you to switch between **Power** (maximum processing speed) and **Light** (lower battery usage and less heat), ready to drive the upcoming embedded tools.

- **Organized Workspace Folder**
  - Creates a dedicated `/CellDroidKit` folder directly at the root of your phone's internal storage, automatically organizing files into subfolders per tool.

- **Appearance, Language & Notifications**
  - Light, Dark, and System themes, **Pure Black (AMOLED)** mode for OLED screens, and Dynamic Color support on Android 12+.
  - Built-in language switcher (**English** / **Português (Brasil)**) right inside Settings.
  - Clear, expanded in-app alerts paired with native Android system notifications for completed operations and updates.

- **Zero Idle Background Activity**
  - Keeps battery impact near zero: when you leave the app, nothing continues running in the background (including the Console connection) unless an active task is in progress.

---

## Coming Next

- **Embedded PKG Studio**: Full package creation, inspection, and management tools integrated natively into CellDroidKit and linked directly to the **Performance** profiles.
- **Direct Package Serving**: Send packages directly from your phone to your Console over local Wi-Fi.
- **First Official Release**: Signed release APKs and module catalog on GitHub Releases once PKG Studio integration is complete.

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

## Credits

- [**Morphe**](https://github.com/MorpheApp/morphe-manager) (`GPL-3.0`) — screen entry/exit transition animation (*Shared Axis Z*) adapted from Morphe, along with interface inspiration.
- [**Apache Commons Compress**](https://commons.apache.org/proper/commons-compress/) (`Apache-2.0`) and [**XZ for Java (Tukaani)**](https://tukaani.org/xz/java.html) — archive compression and extraction support.
- **AndroidX / Jetpack Compose & Material 3** (`Apache-2.0`) and **Kotlin** (`Apache-2.0`) — Android UI and core platform libraries.
- Full third-party license notices and open-source format references are listed in [`NOTICE`](NOTICE).

---

## License & Disclaimer

Licensed under the **[GNU General Public License v3.0](LICENSE)**.

**CellDroidKit** is an independent open-source project built for the [**webMAN MOD**](https://github.com/aldostools/webMAN-MOD) community ecosystem and is not affiliated with, sponsored by, or endorsed by any hardware or platform trademark holders.
