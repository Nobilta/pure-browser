# Pure Browser

[中文](README.md) · [English](README.en.md) · [Documentation](docs/README.md)

[![CI](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml/badge.svg)](https://github.com/Nobilta/pure-browser/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/Nobilta/pure-browser)](https://github.com/Nobilta/pure-browser/releases/latest)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%2010%2B%20%C2%B7%20arm64--v8a-3ddc84)](#install-and-migrate)

Pure Browser is a ~3.4 MB open-source Android browser built on the system WebView with Kotlin, Jetpack Compose, and a native Rust ad-filtering engine. There is no account system, no news feed, and no telemetry: your tabs, bookmarks, history, passwords, and settings stay on your device.

**[Download latest](https://github.com/Nobilta/pure-browser/releases/latest)** · [Main features](#main-features) · [Power tools](#power-tools-and-privacy) · [Install and migrate](#install-and-migrate) · [Report an issue](https://github.com/Nobilta/pure-browser/issues)

Requires a 64-bit ARM device running Android 10 or later, with English, Simplified Chinese, and Traditional Chinese interfaces. See the Release badge above or [GitHub Releases](https://github.com/Nobilta/pure-browser/releases/latest) for the latest published version (the legacy migration release is permanently 0.27.0).

### What sets it apart

- **~3.4 MB and fully open-source**: lightweight ARM64 APK with no accounts, no ads, and reproducible build scripts.
- **On-device Developer Tools, no PC needed**: inspect network requests, console logs, cookies, Local/Session Storage, and pick or temporarily edit DOM elements directly on your phone.
- **In-app Secure DNS (DoH) without a VPN slot**: built-in providers plus custom DoH, latency tests, and per-domain routing (keep LAN domains on system DNS while routing the rest over DoH).
- **Quota-friendly bilingual translation**: translates viewport by viewport as you scroll, supports DeepL / Azure / self-hosted LibreTranslate (API keys encrypted in Android Keystore), and lets you resume after interruptions.
- **First-class pinned tabs and local files**: pinned tabs resist swipes and **Clear**, local HTML files can grant a resource folder on demand and restore after restarts, and a read-only viewer handles Markdown, JSON, XML, and CSV/TSV offline.

## Main features

The parts you use most in daily browsing. See the [feature guide](docs/features.md) for full details and compatibility limits.

<table>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/home.png" width="210" alt="Home page and address bar"></td>
<td valign="top">

<h3>Clean home page and flexible address bar</h3>

Keep the home page down to a search bar and your own shortcuts. First-run setup selects Bing by default, and you can switch or add custom web search and reverse image search engines. Place the address bar at the top (auto-hiding on scroll or pinned) or keep it at the bottom. Dark mode, automatic page darkening, browser fullscreen, and optional pull-to-refresh live in appearance settings, while custom user agents can be set per site.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/reader.png" width="210" alt="Reader mode with narration controls"></td>
<td valign="top">

<h3>Reader mode and offline background narration</h3>

Reader mode extracts the article body and lets you tune font size, line spacing, and background tint, returning to the original page with your scroll position and translation intact. Read aloud in either view via the device speech engine, preferring offline voices that match the page language; playback keeps running with the screen locked or after leaving reader mode.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/translation.png" width="210" alt="Original text with bilingual translated paragraphs"></td>
<td valign="top">

<h3>Selection and viewport-based bilingual translation</h3>

Select text on a page or in reader mode to translate it in place. Full-page translation supports replacing text or paragraph-by-paragraph **Bilingual** view, translating only what is near the viewport as you scroll so long pages do not burn through API quotas, and letting you **Resume** if interrupted. Beyond login-free built-in services, configure your own DeepL, Azure Translator, or self-hosted LibreTranslate endpoint with API keys encrypted via Android Keystore.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/tabs.png" width="210" alt="Tab preview grid with pinned tab"></td>
<td valign="top">

<h3>Tab previews and pinned tabs</h3>

The tab grid opens straight at your current tab, preserving live previews and site icons. Search tabs, swipe to close them, long-press the tabs button to open a new tab, or swipe the bottom bar to switch tabs. Long-press any card to pin it to the front so swipes and **Clear** never close it accidentally (and **Clear** during a tab search only removes matching unpinned tabs). Tap the pin button to unpin.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/menu.png" width="210" alt="Browser page tools menu"></td>
<td valign="top">

<h3>Everything one tap away</h3>

The page menu keeps bookmarks, history, downloads, find-in-page, Incognito, desktop site, reader mode, translation, ad blocking, manual element blocking, and QR generation on one sheet. **More tools** adds offline QR scanning, read aloud, offline archiving (MHTML / text / PDF), source view, and Developer Tools.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/video.png" width="360" alt="Landscape enhanced video player"></td>
<td valign="top">

<h3>Enhanced video playback and DLNA casting</h3>

In fullscreen, swipe to seek or adjust brightness and volume, and press and hold for temporary 2× speed. Supports 0.5×–5× speed, picture fit, mirror, screen lock, background playback, picture-in-picture, and DLNA casting. Enable enhanced controls per site, with default speed and background playback configured independently.

</td>
</tr>
</table>

## Power tools and privacy

Four capabilities that are uncommon or shallow in most lightweight mobile browsers:

<table>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/devtools.png" width="210" alt="On-device Developer Tools network capture"></td>
<td valign="top">

<h3>On-device Developer Tools, no desktop required</h3>

Open **More tools → Developer tools** right on your phone to capture live network requests (status codes, timings, type filters, and filter-rule match explanations), read console logs, inspect and edit cookies, LocalStorage, and SessionStorage, or pick and temporarily edit DOM elements in place.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/dns.png" width="210" alt="In-app Secure DNS provider list"></td>
<td valign="top">

<h3>In-app Secure DNS (DoH) without a VPN</h3>

Scoped strictly to Pure Browser without taking Android's VPN slot or installing a root CA. Includes DNSPod, Alibaba Cloud, Cloudflare, Google, and custom DoH endpoints with one-tap **Test latency**, plus three **DoH usage** scopes (all domains, include list, or exclude list) so internal domains stay on system DNS.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/local-viewer.png" width="210" alt="Read-only local Markdown document viewer"></td>
<td valign="top">

<h3>Local HTML folder access and offline document viewer</h3>

Open local HTML files directly from a file manager; when a page links relative CSS, scripts, or images (including `../`), grant its resource folder on demand, and pinned local pages can reopen after restarts when session restore is enabled. Local Markdown, JSON, XML, YAML/INI, and CSV/TSV files open in a read-only offline viewer with pretty-printing, encoding detection (UTF-8 / GB18030), and find-in-file — no scripts, no network access.

</td>
</tr>
<tr>
<td width="38%" valign="top"><img src="docs/screenshots/en/backup.png" width="210" alt="Granular encrypted backup selection"></td>
<td valign="top">

<h3>Granular offline encrypted backups</h3>

No cloud account needed. In **Settings → Backup and restore**, pick any subset of nine categories — several expand into individual items. Backups are encrypted locally with your password, show a change preview before restoring, and leave excluded local data untouched.

</td>
</tr>
</table>

### Rust ad blocking and modern userscripts

- **Native Rust ad-blocking engine**: off by default; downloads EasyList, EasyPrivacy, and custom subscriptions on demand, with per-site toggles and manual element blocking. Supports child-iframe cosmetic hiding, native CSS `:has(...)`, `:style(...)`, domain-scoped `:has-text(...)`, tracking parameter stripping (`$removeparam`), safe empty stubs (`$redirect` / `$redirect-rule`), cross-list `$badfilter`, and six built-in safe scriptlets.
- **Modern userscripts**: syntax-highlighted editor, `.tld` and linear-time regex matching, `document-body`, `window.onurlchange`, `GM_download`, `GM_notification`, `GM_openInTab` with close handles, GM storage and cross-tab value listeners, `GM_xmlhttpRequest`, and script menu commands. Unsupported or unsafe APIs are explained clearly and kept disabled (see the [userscript guide](docs/features.md#用户脚本)).

### Downloads and offline saving

- Supports **HTTP(S), FTP, and on-demand HLS video**, with pre-download filename/folder selection, status filters, multi-select batch actions, concurrency, and speed limits.
- When an expiring download link stops working, **replace the URL and resume after verifying file integrity** instead of starting over.
- Save loaded pages as MHTML archives, plain article text, or PDF via Android print.

### Clear privacy and security boundaries

- **Named external app prompts**: before handing a link to another app, Pure Browser resolves and shows the target app name (e.g., *"Open \<App\>?"*) and strips unsafe intent extras and flags.
- **No silent background downloads**: site download permissions offer only **Ask** and **Block**.
- **Local encrypted passwords, never auto-submitted**: optional master password; autofill activates only on top-level HTTPS pages with script isolation, lets you choose among multiple accounts, and never submits forms automatically.
- **Honest Incognito boundaries**: Incognito history, tabs, and pins clear on exit, while explicitly saved bookmarks, settings, and accepted downloads remain. When an older Android WebView lacks multi-profile isolation, the Incognito tab panel shows a persistent notice (see [compatibility limits](docs/incognito-policy.md#兼容范围)).

## Install and migrate

Open [GitHub Releases](https://github.com/Nobilta/pure-browser/releases) on your phone, download the APK from the version's **Assets**, and follow Android's install prompts (allow installs from that source if asked).

Starting with 1.0.0, you can have both the new app and the old app installed.

| Your situation | What to do |
|---|---|
| New installation | Install the latest `PureBrowser-v<version>-release.apk`. |
| Using the old app | Install `PureBrowser-v0.27.0-migration.apk` over the old app. Open it, follow the prompt to install the bundled receiver and transfer your data, then upgrade the receiver with the latest `PureBrowser-v<version>-release.apk`. |
| New app already installed, data is still in the old app | Install the 0.27.0 migration APK over the old app and choose **Export backup**. Select groups, set a password and save the file. In the new app, open **Settings → Backup and restore → Restore browser backup**, choose the file and review the preview before restoring. |

Verify your data in the new app before uninstalling the old one, and keep your backup password safe. Restoring replaces local data for the groups present in the backup. Website sessions and storage, site and system permissions, and incognito sessions do not migrate; downloads migrate records only, so keep the downloaded files separately. See [backup and migration](docs/features.md#浏览器备份与迁移).

Install future updates over the existing version. Use **Settings → About and updates** to check manually or turn off startup checks. The app checks the file hash, package name, version, signature and device compatibility before installing; for manual downloads, compare against the matching `SHA256SUMS` file.

[Changelog](docs/changelog.md) · [Distribution guide](docs/releasing.md#平台职责与切换准备)

## Build from source

The project uses Kotlin, Jetpack Compose and Rust, and builds on macOS, Linux and Windows (run scripts from Git Bash on Windows). Follow the [development setup guide](docs/building.md#环境与版本来源) to install the JDK, Android SDK/NDK, Rust, Node.js and Python.

```bash
git clone https://github.com/Nobilta/pure-browser.git
cd pure-browser
./build-and-test.sh --quick      # Run automated checks
./gradlew :app:assembleDebug     # Build a debug APK
# ./build-and-test.sh --release  # Sign a release APK and run release checks
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk` (ARM64 by default). See the [build guide](docs/building.md#宿主设备和-apk-架构), [release guide](docs/releasing.md) and [testing guide](docs/testing.md) for the workflow, and read the [architecture guide](docs/architecture.md), [UI design system](docs/design-system.md) and [incognito design contract](docs/incognito-policy.md) before making larger changes.

## Feedback and contributions

Found a bug or have a suggestion? [Open an issue](https://github.com/Nobilta/pure-browser/issues) with the app version, Android version and reproduction steps. Report security vulnerabilities privately using the [security policy](SECURITY.md).

Pull requests are welcome. Read the [contribution guidelines](docs/testing.md#开发约定) and [code of conduct](CODE_OF_CONDUCT.md) first.

## License

The project code is licensed under the [MIT License](LICENSE). Filter lists and third-party components keep their own licences, listed in [third-party notices](docs/third-party-notices.md).
