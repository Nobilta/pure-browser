# Pure Browser

[中文](README.md) · [English](README.en.md) · [Documentation](docs/README.md)

[![CI](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml/badge.svg)](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Nobilta/pure-browser)](https://github.com/Nobilta/pure-browser/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%2010%2B%20%C2%B7%20arm64--v8a-3ddc84)](#install)

Pure Browser is an open-source Android browser built on the system WebView. Read a translation alongside the original, listen to articles with the screen locked or save pages for offline reading. A single encrypted backup brings your tabs, passwords and userscripts to a new phone. No browser account is required.

**[Download the latest version](https://github.com/Nobilta/pure-browser/releases/latest)** · [Core features](#core-features) · [Screenshots](#screenshots) · [Install and migrate](#install) · [Report an issue](https://github.com/Nobilta/pure-browser/issues)

Requires an ARM64 device running 64-bit Android 10 or later. The interface is available in English, Simplified Chinese and Traditional Chinese.

> This README describes the current source. Version 1.0.0 and the 0.27.0 migration release are published and available from GitHub Releases. **Keep your old app and its data** until you have followed the [migration steps](#install).

## Core features

- **Home and browsing** Customise your homepage and shortcuts. Setup selects Bing by default. You can switch search engines or add your own. Pin the top address bar, let it hide as you scroll or keep the bar at the bottom. Choose dark mode, browse in fullscreen and set a user agent per site. Enable **Pull to refresh** in **Settings → Appearance and controls**. It is off by default.
- **Tabs, bookmarks and history** Long-press the tabs button to open a tab. The grid opens at your current tab. Search tabs or swipe to close them. Enable swipe gestures on the bottom bar to switch tabs. You can also restore regular tabs on startup. Find text on a page, search history, organise bookmark folders by dragging, and manage, import or export bookmarks in bulk.
- **Reading and listening** The reader shows the original article with adjustable text size, line spacing and background. Return to the page with your position and translation intact. Read aloud in either view with your device’s speech engine. The browser prefers offline voices that match the article’s language. Playback continues when you leave the reader.
- **Translation** Select text on a web page or in the reader and tap **Translate selection**. For full pages, replace the original text or read both languages paragraph by paragraph. Translation continues as you scroll and as new content appears. Translate without signing in or configure your own translation service.
- **Video and casting** Swipe in fullscreen to seek or adjust brightness and volume. Press and hold to speed up temporarily. Choose 0.5×–5× playback, adjust the picture fit, play in the background, use picture-in-picture or cast via DLNA. Set enhanced controls per site and configure default speed and background playback independently.
- **Downloads and offline reading** Download files over HTTP(S) or FTP and save on-demand HLS videos. Choose the filename and folder, search and filter tasks, pause or resume in bulk and replace expired links with a check before resuming. Limit concurrent downloads and set a shared HTTP/FTP speed limit. Save a page as a single MHTML file, save just the article or print to PDF through Android.
- **Passwords** Generate, save and update passwords in a locally encrypted vault with an optional master password. On a top-level HTTPS login page, tap a field to fill the only matching account if WebView supports script isolation. Otherwise, confirm or choose an account. You decide when to submit the form. In incognito mode, you can save passwords manually. The browser won’t prompt you.
- **Backup and restore** In **Settings → Backup and restore**, choose from 15 groups including bookmarks, history, tabs, passwords, userscripts and their data. All groups are selected by default and saved in one encrypted file. If some data is unreadable, review the list and choose whether to back up the rest. You can preview the restore. Groups left out of the backup keep their local data.
- **Ad blocking and userscripts** Ad blocking is off by default. Enable it to download lists such as EasyList and EasyPrivacy. Toggle it per site, add subscriptions, hide app banners and cookie notices or block elements manually. Edit highlighted scripts and use GM storage, value change listeners, cross-origin requests and menu commands. See the [userscript guide](docs/features.md#用户脚本) for details.
- **Local files and source** Local HTML opens as a rendered page. If the browser can’t verify the access granted by your file manager, Android asks you to select the HTML file again. When linked files need additional access, a one-time bottom prompt offers to choose a folder, and **More tools** lets you load or change the asset folder anytime. **More tools → View source** offers line numbers, syntax highlighting, search and line wrapping. The text viewer renders Markdown, formats JSON, highlights XML and configuration files, and displays CSV/TSV tables. Search and copy text in either the preview or the original. See [local files](docs/features.md#本地文件) for size limits and how long files are displayed.
- **Developer tools** Filter console messages, reuse past commands, inspect network requests and pick or temporarily edit DOM elements. View, edit and bulk-delete cookies and entries in Local Storage and Session Storage. Edit long values one page at a time.
- **QR codes and images** Create a QR code for the current page or scan one offline with the camera or a saved image. Long-press an image to save it, share it or search using a separate or custom image search engine.
- **Secure DNS and site information** Choose DNSPod, Alibaba Cloud, Cloudflare, Google or a custom DNS over HTTPS (DoH) service. Test latency and select which domains use secure DNS. Addresses without a scheme default to HTTP for private IPs and localhost, and HTTPS for public hosts. Tap the site icon to manage permissions or inspect the SSL certificate and its SHA-256 fingerprint when available.
- **Incognito and privacy** Incognito history stays in the current session and clears on exit. Saved bookmarks, settings, download records and files remain. Accepted downloads can finish, but resuming or retrying them requires the original session. Manage site permissions and clear browsing data.

See the [feature guide](docs/features.md) for instructions, WebView compatibility, HLS support and incognito isolation limits.

## Screenshots

| Home | Browsing | Menu |
|:---:|:---:|:---:|
| <img src="docs/screenshots/en/home.png" width="210" alt="Home with search and a QR scanner shortcut"> | <img src="docs/screenshots/en/browsing.png" width="210" alt="Webpage with the top address bar"> | <img src="docs/screenshots/en/menu.png" width="210" alt="Page actions in the browser menu"> |

| Tab previews | Reader mode | Bilingual view |
|:---:|:---:|:---:|
| <img src="docs/screenshots/en/tabs.png" width="210" alt="Current tab highlighted in the preview grid"> | <img src="docs/screenshots/en/reader.png" width="210" alt="Reader with narration and formatting controls"> | <img src="docs/screenshots/en/translation.png" width="210" alt="Chinese text with English translations below each paragraph"> |

**Enhanced video playback in landscape**

<img src="docs/screenshots/en/video.png" width="680" alt="Fullscreen controls for seeking, playback speed and casting">

## Install

Open [GitHub Releases](https://github.com/Nobilta/pure-browser/releases) on your phone and download the APK from **Assets** for the relevant version. Open the APK and follow Android’s prompts. Allow installs from that source if asked.

Version 1.0.0 uses the new package name `com.purebrowser` and installs alongside the old `com.mybrowser` app. Both releases are available. Follow the steps below.

| Your situation | Steps |
|---|---|
| New installation | Install `PureBrowser-v1.0.0-release.apk` directly. |
| Using the old app | Install `PureBrowser-v0.27.0-migration.apk` over the old app. Open it and follow the prompts to install the bundled 0.99.0 receiver and transfer your data. Once the transfer finishes, upgrade the receiver with `PureBrowser-v1.0.0-release.apk`. |
| Already using 1.0.0 alongside the old app | Install the 0.27.0 migration APK over the old app and choose **Export backup**. Select the groups, set a backup password and save the file. In the new app, go to **Settings → Backup and restore → Restore browser backup**, select the encrypted file and check which groups will be restored. |

**Check your data in the new app before uninstalling the old one.** Keep your backup password safe. Restoring replaces local data for the groups in the backup. The backup excludes website sessions and storage, site and system permissions, and incognito sessions. Only download records transfer, so keep the downloaded files separately. See [backup and migration](docs/features.md#浏览器备份与迁移).

Install future updates over the new app. In **Settings → About and updates**, check manually or disable startup checks. The app checks CNB first, then GitHub if CNB fails or has no newer version. It verifies the file hash, package name, version, signature and device compatibility before installation. For manual downloads, compare the APK hash with `SHA256SUMS` from the same release.

[Changelog](docs/changelog.md) · [Distribution channels](docs/releasing.md#平台职责与切换准备)

## Build from source

The project uses Kotlin, Jetpack Compose and Rust. Builds support macOS, Linux and Windows. On Windows, run the scripts from Git Bash.
Follow the [development setup guide](docs/building.md#环境与版本来源) to install the JDK, Android SDK/NDK, Rust, Node.js and Python.

```bash
git clone https://github.com/Nobilta/pure-browser.git
cd pure-browser
./build-and-test.sh --quick      # Run automated checks
./gradlew :app:assembleDebug     # Build an installable debug APK
# ./build-and-test.sh --release  # Sign a release APK and run release checks
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk` and can be installed alongside the official release.
Builds target ARM64 by default. See the [build guide](docs/building.md#宿主设备和-apk-架构) for emulator setup and ABI selection
and the [release guide](docs/releasing.md) for signing and publishing.
On Windows Git Bash, use `PYTHON=python ./build-and-test.sh --quick` if you need to select the Python interpreter.
`--release` requires signing credentials. See the [testing guide](docs/testing.md) for checks, device regressions and script organisation.

See the [architecture guide](docs/architecture.md) for the code structure and follow the [UI design system](docs/design-system.md) when changing the interface.
Changes involving incognito must follow the [incognito design contract](docs/incognito-policy.md). Keep sessions isolated while sharing explicitly saved data and preferences, and preserve normal features and accepted downloads.

## Feedback and contributions

Found a bug or have an idea? [Open an issue](https://github.com/Nobilta/pure-browser/issues).
For bugs, include the app version, Android version and steps to reproduce.
Please report security vulnerabilities privately using the [security policy](SECURITY.md).

Pull requests are welcome. Read the [contribution guidelines](docs/testing.md#开发约定) and [code of conduct](CODE_OF_CONDUCT.md) to get started.

## License

The project code is licensed under the [MIT License](LICENSE).
Filter lists and other third-party components have their own licences, listed in [third-party notices](docs/third-party-notices.md).
