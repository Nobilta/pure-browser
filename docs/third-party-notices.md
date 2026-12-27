# Third-party notices

Pure Browser includes the components and data listed below. Each retains its upstream license.
Sections cover what the browser APK ships: runtime dependencies, bundled assets and drawables.
Test-only dependencies are listed separately at the end and are not packaged in the APK.
The full Apache License 2.0 text ships as
[app/src/main/assets/Apache-2.0-LICENSE.txt](../app/src/main/assets/Apache-2.0-LICENSE.txt), the
same text as `third_party/apache-2.0-LICENSE.txt` that the Apache-2.0 sections link; the other
bundled notices are `app/src/main/assets/MPL-2.0-LICENSE.txt`,
`app/src/main/assets/network-NOTICE.txt`, `app/src/main/assets/runtime-NOTICE.txt`,
`app/src/main/assets/commonmark-LICENSE.txt` and the files under `app/src/main/assets/filters/`.
`scripts/build-assets.cjs` copies every non-script asset into the APK unchanged.
Dependency versions are recorded in [app/gradle.lockfile](../app/gradle.lockfile) and
[rust/Cargo.lock](../rust/Cargo.lock); Gradle artifact checksums are in
[verification-metadata.xml](../gradle/verification-metadata.xml).

## Material Symbols

All `ic_ui_*` drawables marked “Material Symbols Rounded” in their XML header comment are adapted
from [Google Material Symbols](https://github.com/google/material-design-icons) (Rounded,
24dp, outlined unless a filled state is named), under the
[Apache License 2.0](../third_party/apache-2.0-LICENSE.txt). Their 960-unit SVG paths were
converted to Android VectorDrawable resources.

## Material Icons (unmarked drawables)

`ic_ui_pause`, `ic_ui_play` and `ic_ui_stop` carry no source comment, but their path data
reproduces the Round 24dp paths from the same repository — `src/av/pause/materialiconsround/24px.svg`,
`src/av/play_arrow/materialiconsround/24px.svg` and `src/av/stop/materialiconsround/24px.svg` in
[google/material-design-icons](https://github.com/google/material-design-icons) — under the
[Apache License 2.0](../third_party/apache-2.0-LICENSE.txt), converted to Android
VectorDrawable resources: `ic_ui_pause` and `ic_ui_play` keep the upstream coordinates, and
`ic_ui_stop` draws the same rounded square with arc commands.

## Project-drawn icons

Among `ic_ui_*` drawables that carry no XML source comment, three are the Material Icons
paths above (`ic_ui_pause`, `ic_ui_play`, `ic_ui_stop`) and one is the Lucide path below
(`ic_ui_incognito`); the remaining eleven — `ic_ui_battery`, `ic_ui_check`, `ic_ui_fill_input`,
`ic_ui_flash`, `ic_ui_globe`, `ic_ui_image`, `ic_ui_pip`, `ic_ui_refresh`, `ic_ui_rotate`,
`ic_ui_speed` and `ic_ui_warning` — are vector paths drawn in this project on the same 24dp grid.
No upstream source is recorded for them in `third_party/`.

## Project logos

The GitHub mark in About uses paths from [Simple Icons v14](https://github.com/simple-icons/simple-icons/tree/14.15.0) (CC0-1.0 for the icon paths; the GitHub mark remains a trademark of its owner).
The CNB mark uses the official [monochrome symbol](https://docs.cnb.cool/images/logo/svg/Symbol-Black.svg)
provided on the [CNB logo page](https://docs.cnb.cool/zh/logo.html), converted to an Android
VectorDrawable with its original paths. The CNB mark belongs to its respective owner.

## Project license

Pure Browser's own [MIT License](../LICENSE), including its copyright notice, is bundled verbatim
in [runtime-NOTICE.txt](../app/src/main/assets/runtime-NOTICE.txt).

## Lucide Icons

The `ic_ui_incognito` drawable carries no source comment either: it is the Lucide `venetian-mask`
icon, under the [ISC License](../third_party/lucide-ISC.txt). Its three SVG paths are unchanged
in the Android VectorDrawable resource, which retains the 24dp grid, 2dp round stroke, and
outline style. The `ic_ui_eye` and `ic_ui_eye_off` drawables adapt the Lucide `eye` and `eye-off` paths under the same ISC license.
The complete Lucide ISC notice and the Feather-derived-icon MIT notice from that file are bundled in
[runtime-NOTICE.txt](../app/src/main/assets/runtime-NOTICE.txt).

## Mozilla Readability

Reader mode uses [Readability.js](https://github.com/mozilla/readability), copyright Arc90 Inc
and Mozilla, under the [Apache License 2.0](../third_party/apache-2.0-LICENSE.txt).
The source at `app/src/main/assets/readability.js` is pinned to upstream
commit `ab4027a8b37669745016869a37a504727992b2ba` (SHA-256
`e9330028c8a5a4aa7d75147be2605d520f7f213c7b28474947dc0e9c984e9bed`); the presentation
script around it is original to this project. The APK contains a modified copy minified by Terser via `scripts/build-assets.cjs`.

## AndroidX

AndroidX dependencies, including Activity, WebKit, Compose, Material 3 and
`androidx.swiperefreshlayout:swiperefreshlayout` 1.2.0 (the page pull-to-refresh container), use
the [Apache License 2.0](../third_party/apache-2.0-LICENSE.txt).
The Gradle lockfile records the resolved versions.

## Kotlin standard library

The APK includes `org.jetbrains.kotlin:kotlin-stdlib`, copyright JetBrains and contributors,
under the [Apache License 2.0](../third_party/apache-2.0-LICENSE.txt).
The `releaseRuntimeClasspath` record in `app/gradle.lockfile` identifies the packaged version.

## Kotlin coroutines

`kotlinx-coroutines-android` (catalog entry `coroutines-android`, version `coroutines`) is used
under the [Apache License 2.0](../third_party/apache-2.0-LICENSE.txt); the Gradle lockfile records
the resolved version.

## ZXing

QR scanning and page-address QR generation use [ZXing Core](https://github.com/zxing/zxing), copyright ZXing authors,
under the [Apache License 2.0](../third_party/apache-2.0-LICENSE.txt).
Encoding and decoding run offline. Camera capture uses Android Camera2; Google Play services
and remote recognition services are not required.

## CommonMark

Local Markdown previews and update release notes use [commonmark-java](https://github.com/commonmark/commonmark-java)
under the [BSD 2-Clause license](../app/src/main/assets/commonmark-LICENSE.txt), with its GFM tables extension for local previews.
The full upstream license is bundled in the APK; dependency versions are pinned in the Gradle catalog and lockfile.

## Filter subscription mirrors

Each built-in subscription tries its configured `mirrorUrl` first and falls back to its upstream
`url` when the mirror request has a network failure or its response body fails subscription
validation. Most preset mirrors use `https://cdn.jsdmirror.cn/gh`; EasyList Cookie instead uses
its `fanboy.co.nz` mirror. `cdn.jsdmirror.cn` is a mirror and delivery service, not an author,
copyright holder or licensor of the subscription data. The upstream sources and licenses below
continue to identify the respective authors and license terms.

## EasyList, EasyPrivacy and EasyList China

The preset subscription URLs point to data maintained by
[The EasyList authors](https://easylist.to/) and the
[EasyList China maintainers](https://github.com/easylist/easylistchina/).
The browser APK contains no filter-rule snapshots; it downloads selected subscriptions after filtering is enabled.
Fixed test fixtures derived from snapshots retrieved on 2026-09-09 are redistributed under
[Creative Commons Attribution-ShareAlike 3.0 Unported](../app/src/main/assets/filters/LICENSE.txt),
one of the alternatives in the [upstream license notice](https://easylist.to/pages/licence.html).
Source URLs, versions and original/fixture SHA-256 hashes remain in the
[source notice](../app/src/main/assets/filters/NOTICE.txt).

## Additional filter lists

The following preset subscriptions are also downloaded on demand. Their fixed test fixtures
were retrieved on 2026-11-14:

- [CJX Annoyance](https://github.com/cjx82630/cjxlist), copyright cjx82630,
  under [LGPL 3.0](../app/src/main/assets/filters/LICENSE-LGPL-3.0.txt).
- [AdGuard Mobile Ads and Mobile App Banners](https://github.com/AdguardTeam/AdGuardFilters),
  copyright AdGuard Software Ltd. and contributors, under
  [GPL 3.0](../app/src/main/assets/filters/LICENSE-GPL-3.0.txt). The official Chromium
  subscription builds are used so upstream platform conditions are already resolved.
- [EasyList Cookie](https://easylist.to/), copyright the EasyList authors,
  under [Creative Commons Attribution 3.0 Unported](../app/src/main/assets/filters/LICENSE-CC-BY-3.0.txt),
  as specified in the snapshot header.

All seven rule fixtures live in [validation fixtures](../validation/fixtures/filter-lists/).
They are included only in the separate instrumentation APK, not the browser APK.
Attribution headers are retained; license texts and the source notice remain in the browser assets.
On 2026-12-01, Pure Browser removed unsupported network-rule lines and upstream checksum and
incremental-patch headers from the five formerly bundled snapshots. These compacted files remain
as historical fixtures; supported network rules, cosmetic rules and exceptions were retained.
The two optional-list fixtures remain unmodified. Current online downloads retain upstream content;
only syntax supported by the filtering engine is applied.

## Public Suffix List and IDNA

The `site_identity` Rust crate builds a compact lookup trie from the rules distributed with
[psl](https://github.com/addr-rs/psl) 2.1.232, including the ICANN and PRIVATE sections.
The pinned `psl` implementation (MIT / Apache-2.0) remains a test oracle; it is not linked into the app.
The list data originate from the [Public Suffix List](https://publicsuffix.org/list/). The APK includes the [MPL-2.0 text](../app/src/main/assets/MPL-2.0-LICENSE.txt) in its assets.

`idna` and `idna_adapter` provide UTS #46 normalization using ICU4X.
[runtime-NOTICE.txt](../app/src/main/assets/runtime-NOTICE.txt) includes the MIT notices
for both crates and for `smallvec`, `stable_deref_trait` and `utf8_iter`. It also preserves
the attribution for Rust standard library code adapted by `utf8_iter`. The ICU4X crates
and their Unicode-licensed dependencies share the bundled Unicode License V3 text,
including the Unicode and ICU4C/ICU4J copyright notices.

## Rust JNI bindings

The `adblock` and `url_utils` crates use [`jni`](https://github.com/jni-rs/jni-rs) in
`libbrowser_native.so`. [runtime-NOTICE.txt](../app/src/main/assets/runtime-NOTICE.txt)
includes the MIT notices for `jni`, `bytes`, `cesu8`, `cfg-if`, `combine`, both versions of
`jni-sys`, `log`, `memchr` and `thiserror`. Pure Browser uses the MIT option wherever
these dependencies offer a choice, including `memchr` (Unlicense OR MIT).

The Rust notices cover the external runtime dependencies of `browser_native` for Android.
[`test_runtime_notices.py`](../scripts/test_runtime_notices.py) compares the package names and
versions in the notice with the union of the locked ARM64 and x86_64 Android runtime graphs.
The check covers version entries. License terms and attribution still require manual review.
The following command lists the locked graph, excluding build tools, procedural macros and
test dependencies. Link-time optimization may remove unused code.

```sh
cargo tree --locked --manifest-path rust/Cargo.toml -p browser_native --target aarch64-linux-android -e normal,no-proc-macro
```

## OpenJDK character tables

`rust/url_utils/src/source/character.rs` holds three generated BMP range tables —
`JAVA_DIGIT_RANGES`, `JAVA_LETTER_RANGES` and `JAVA_WHITESPACE_RANGES` — that reproduce Kotlin's
`Char.isDigit()`/`isLetter()`/`isWhitespace()` for source highlighting. They are produced by
`rust/tools/generate-java-char-tables.py`: the script compiles and runs an embedded
`CharacterTables` program on `java`, recording `Character.isDigit`, `Character.isLetter` and
`Character.isWhitespace || Character.isSpaceChar` for every code point `0x0000–0xFFFF`
(`--check` only compares, `--write` regenerates). The generator requires the reported
`java.version` to match `26.0.2` plus an optional suffix introduced by `.`, `+`, `_` or `-`
(`BASELINE = "26.0.2"`). It runs whichever `java` is selected and records neither the vendor nor
the build.

The methods are defined in
[`java.lang.Character`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/src/java.base/share/classes/java/lang/Character.java)
at tag [`jdk-26.0.2-ga`](https://github.com/openjdk/jdk26u/releases/tag/jdk-26.0.2-ga)
(commit `fa67dfdcec4b8211dc6c3d016903ca1c7b4f6cb9`):
[`isDigit(int)`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/src/java.base/share/classes/java/lang/Character.java#L10540)
and
[`isWhitespace(int)`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/src/java.base/share/classes/java/lang/Character.java#L11852)
read the generated `CharacterData` tables, while
[`isLetter(int)`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/src/java.base/share/classes/java/lang/Character.java#L10665)
and
[`isSpaceChar(int)`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/src/java.base/share/classes/java/lang/Character.java#L11783)
classify `getType(codePoint)`. The `char` overloads the generator calls delegate to these `int`
methods. At the same tag, [`GensrcCharacterData.gmk`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/make/modules/java.base/gensrc/GensrcCharacterData.gmk#L46-L63)
generates the `CharacterData*.java` classes from `CharacterData*.java.template` and the Unicode
Character Database files; the UCD
[`ReadMe.txt`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/src/java.base/share/data/unicodedata/ReadMe.txt#L18)
identifies Unicode 17.0.0,
[`Character.java`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/src/java.base/share/classes/java/lang/Character.java#L66)
states "Character information is based on the Unicode Standard, version 17.0", and the
[JDK 26 release notes](https://www.oracle.com/java/technologies/javase/26all-relnotes.html#JDK-8346944)
list "Support for Unicode 17.0". [Oracle's JDK 26.0.2 release notes](https://www.oracle.com/java/technologies/javase/26all-relnotes.html#R26_0_2)
give the full version string `26.0.2+10`.

The OpenJDK source headers and the repository
[`LICENSE`](https://github.com/openjdk/jdk26u/blob/jdk-26.0.2-ga/LICENSE) use the
[GNU General Public License version 2 only with the Classpath Exception](https://openjdk.org/legal/gplv2+ce.html).
Unicode's [Terms of Use](https://www.unicode.org/terms_of_use.html) place the Unicode data files
under the [Unicode License V3](https://www.unicode.org/license.txt).

No OpenJDK source files are part of the project sources or APK assets; the only material from
these upstream sources is the three range tables. They are reached through `mod character` in
`rust/url_utils/src/source.rs`, compiled into the `url_utils` crate and linked into
`libbrowser_native.so` (the `cdylib` target in `rust/browser_native/Cargo.toml`), which
`rust/build.sh` stages for the APK. `third_party/` holds only `apache-2.0-LICENSE.txt` and
`lucide-ISC.txt`. No OpenJDK license notice is asserted for the tables; the Unicode License V3
text and related copyright notices are bundled in `app/src/main/assets/runtime-NOTICE.txt`. The
tables pin Unicode data for highlighting only; they are not the runtime Android character tables.

**Unverified:** the committed tables do not record which JDK build or source revision generated
them; the generator's `java.version` check (which also accepts a later patch such as `26.0.2.1`)
does not establish one. Whether the generated range tables are a derivative of OpenJDK source or
of the Unicode data files — and therefore which upstream license obligations attach to
distributing them — has not been established here. No license is asserted for the tables
themselves.

## Optional translation services

The translation UI offers MyMemory and Google as built-in endpoints without account configuration.
MyMemory's [API terms](https://mymemory.translated.net/doc/spec.php) apply to its service.
Azure Translator, DeepL and LibreTranslate are optional and are called only after the user supplies
their own key or endpoint. No API key or page text is sent to the project's own servers.

## Encrypted DNS

[OkHttp](https://github.com/square/okhttp) and its DNS-over-HTTPS module, with
[Okio](https://github.com/square/okio), are used under Apache-2.0. Their notices are included
in the APK as `network-NOTICE.txt`; versions are maintained in the Gradle catalog and lockfile.

## Test-only dependencies

These artifacts are declared as `testImplementation` in
`app/build.gradle.kts` and are not packaged in the browser APK:

- [JUnit](https://junit.org/junit4/) 4.13.2, under the Eclipse Public License 1.0.
- [Robolectric](https://robolectric.org/) 4.16, under the MIT License.
- [ASM](https://asm.ow2.io/) 9.9 (`asm`, `asm-commons`, `asm-tree`, `asm-util`), under the BSD 3-Clause License.
- `kotlinx-coroutines-test` (catalog entry `coroutines-test`), under the [Apache License 2.0](../third_party/apache-2.0-LICENSE.txt).
