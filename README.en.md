# InkHome

**[Русский](README.md)** · **[English](README.en.md)**

A lightweight, high-contrast **Android launcher built specifically for E-Ink e-readers** — originally crafted for **Meebook E6 (MEE OS, Android 11 / API 30)** and compatible with other Android E-Ink devices (**Meebook / Boyue**, **Onyx BOOX**, **Bigme**, **PocketBook Android**, and generic Android 9–15 readers).

Zero animations, zero background services, zero telemetry, and no bloated stock UI — just your books, library, frontlight & E-Ink refresh controls, 1-tap Wi-Fi, and built-in cloud sync.

---

## Why This Project Exists

> Hi! I'm **spartan327**.
>
> The idea behind **InkHome** was born right after buying an e-reader: my wife really disliked the stock launcher — it felt like it was built by people who had never actually used an e-reader. I felt I had to do something about it. In short, this project was spontaneous yet necessary, made for my beloved wife, to whom I am deeply grateful. =)
>
> Although I'm not a software engineer by degree or primary profession, I have a technical mindset and work in IT (system administration / DevOps). So I decided to bring AI tools (**Codex** and **Gemini**) into the implementation — since they are remarkably good at this today — which allowed me to focus on the UX/UI experience and carefully design the system side of the app.

---

## E-Ink Screenshots (Meebook E6)

| Home Shelf | Library | Screen Controls | InkHome Settings |
| :---: | :---: | :---: | :---: |
| ![Home Shelf](docs/screenshots/home.png) | ![Library](docs/screenshots/library.png) | ![Screen Controls](docs/screenshots/screen.png) | ![InkHome Settings](docs/screenshots/settings.png) |

---

## Key Features

- **Recent Books Shelf:** Three clean E-Ink layouts (*1 Large + 2*, *Single Book*, *3 in a Row*), sharp covers, and direct opening in your preferred reader app (`Moon+ Reader`, `AlReaderX`, `KOReader`, stock `MEE OS` reader, etc.) supporting `.epub`, `.fb2`, `.fb2.zip`, `.pdf`, `.djvu`, `.mobi`, and `.txt`.
- **Local Library (SAF):** Attach one or more book folders with zero broad storage permissions; search, sort, and use the per-book **`⋮`** menu (*Open*, *Book info*, safe SAF *Delete file* with confirmation).
- **Built-in Cloud Sync (Yandex Disk + Google Drive + WebDAV):**
  - **Yandex Disk:** 1-tap browser sign-in (OAuth 2.0 + PKCE, zero client secret) or public folder link sync with no login at all.
  - **Google Drive:** sync via a **public folder link with zero sign-in and zero 100-user limit**, or 1-tap private folder sign-in via built-in Android OAuth Client ID (plus custom Client ID fallback).
  - **WebDAV:** 1-tap presets for **Yandex Disk**, **Mail.ru Cloud**, and **Nextcloud / NAS** — zero developer consoles, zero user limits, just username + app password.
  - **One-tap multi-cloud sync** supporting shared or separate local folders, automatic token refresh, and `0` background services. See [docs/CLOUD-SYNC.en.md](docs/CLOUD-SYNC.en.md).
- **E-Ink Display & Wi-Fi Controls:**
  - Direct **1-tap Wi-Fi toggle** right on the Home screen (long-press opens Wi-Fi networks).
  - Frontlight slider synchronized live with the system shade.
  - Instant hardware E-Ink full refresh (`↻`) and MEE OS system refresh frequency integration.
- **Dynamic Sleep & Power-Off Wallpapers:** Independent modes for **Sleep** (*Custom Image* / *Current Book Cover* / *Current Page* via MEE OS transparent standby) and **Power-Off** (*Custom Image* / *Current Book Cover*), preparing crisp monochrome PNGs matched to your reader's native portrait resolution without modifying originals. See the illustrated setup guide in [docs/WALLPAPER-SETUP.en.md](docs/WALLPAPER-SETUP.en.md).
- **Cold-Boot Reading Resume:** Optional one-shot auto-resume of the last actively read book after a full power-off and power-on (`BOOT_COUNT` guarded, zero boot loops, toggleable in *Power & buttons*).
- **Multi-Reader Device Profiles:** Native integration for **Meebook E6 (MEE OS)** plus graceful Android profiles for **Meebook/Boyue**, **Onyx BOOX**, **Bigme**, **PocketBook Android**, and generic Android E-Ink devices.
- **Built-in GitHub Releases Updater:** Silent update check when Wi-Fi is enabled (zero popups, zero background services, throttled to once per 12h), dedicated *Updates* button next to Sync on the Home screen and in Settings, **SHA-256** verification before install, and seamless in-place upgrades preserving all settings and cloud OAuth credentials.
- **Opt-In Crash Diagnostics:** Strictly disabled by default; when enabled, stores a single secret-sanitized crash report locally for manual email/share export.
- **Bilingual Interface (RU / EN):** Follows system language (Russian → Russian; English or any other system language → English fallback) with an explicit **System / Русский / English** selector in Settings.

---

## Building from Source

Requirements: **JDK 17**, **Android SDK** (`compileSdk 37`, `minSdk 28`).

1. Clone the repository and copy the local config template:
   ```bash
   cp local.properties.example local.properties
   ```
2. Set `sdk.dir` in `local.properties`.
3. *(Optional, for built-in cloud sync)* Add your own OAuth credentials in `local.properties` (git-ignored, never committed):
   - **Yandex Disk:** Create an OAuth app at [oauth.yandex.ru](https://oauth.yandex.ru/) (`verification_code` flow, `cloud_disk:read`) and set `YandexClientID` & `YandexClientSecret`.
   - **Google Drive:** Create a **Desktop app** OAuth 2.0 Client ID in [Google Cloud Console](https://console.cloud.google.com/) (`drive.readonly`) and set `GoogleClientID` & `GoogleClientSecret`.
4. Run unit tests, Lint, and build the release APK:
   ```bash
   ./gradlew testDebugUnitTest :core:contracts:test lintDebug assembleRelease
   ```
   Output APK: `app/build/outputs/apk/release/app-release.apk`.

> **Note about GitHub Releases APKs:** Official release APKs are built with `-Pinkhome.publicRelease=true` — zero `Client Secret`s embedded, only public RFC 8252 PKCE / Android native `Client ID`s. **Yandex Disk**, **WebDAV**, and **Google Drive** (within Google's ~100-user unverified limit) work out of the box; custom Client IDs can also be entered directly in InkHome settings (see [docs/CLOUD-SYNC.en.md](docs/CLOUD-SYNC.en.md)).

---

## Issues & Contact

- **Preferred:** Open a GitHub Issue in this repository (attach the sanitized system summary from *InkHome Settings → Diagnostics*).
- **Email for crash reports:** `vvbutovchenko@gmail.com` (please keep **`InkHome`** in the subject line — the built-in Diagnostics button sets it automatically).

---

## License & Attribution

InkHome is open-source software licensed under the **[MIT License](LICENSE)**.

Free to use, modify, and redistribute while preserving the copyright and attribution notice (see [AUTHORS.md](AUTHORS.md)):

- **spartan327** — Author of the idea, product owner, UX/UI direction & system requirements.
- **Google Gemini (Antigravity)** & **OpenAI Codex** — Primary engineering, architecture, tests & integration.
