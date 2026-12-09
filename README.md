# MAXX CloudStream 3 Repository

Open-source collection of **9 Kotlin extensions** for **CloudStream 3**, engineered around shared multi-module libraries (`shared/tmdb`, `shared/debrid`, `shared/extractors`, `shared/common`), an **on-device poster compositor**, a **unified TMDB metadata cache**, and **concurrent extraction pipelines**.

> [!IMPORTANT]
> **Legal & Compliance Notice**: This repository contains strictly open-source software code (HTML/JSON parsers and UI helpers). **No video streams, audio tracks, torrents, copyrighted media files, or third-party credentials are hosted, stored, relayed, or distributed anywhere in this repository or its compiled `.cs3` artifacts.** Read the full [Legal Compliance, DMCA & Disclaimer](#-legal-compliance-dmca--disclaimer) section before using or contributing.

---

## 📦 Providers Included

| Provider | Package | Supported Types | TMDB + On-Device Posters | Debrid Support | Highlights |
| :--- | :--- | :--- | :---: | :---: | :--- |
| **SpecialityStream** | `com.specialitystream` | Movies, TV Series, Anime | ✅ | — | TMDB discovery catalog, concurrent multi-season TV fetches, `VidLink.pro`, `VidStuck.cc` & multi-embed extractors |
| **1TamilMV** | `com.tamilmv` | Movies, TV Series, Torrents | ✅ | ✅ TorBox & Seedr | Multi-language forum indexer (`Tamil`, `Telugu`, `Hindi`, `Malayalam`, `Kannada`, `English`), direct links, magnet/torrent episode indexing |
| **MovieRulz** | `com.movierulz` | Movies, TV Series, Torrents | ✅ | ✅ TorBox & Seedr | Dynamic domain tracking, online extractors (`vcdnlare`, `UperBox`, `EasySyncr`, etc.), magnet & debrid resolution |
| **HDHub4u** | `com.hdhub4u` | Movies, TV Series | ✅ | — | Typesense API + WordPress fallback search, IMDb ID matching, shared hub extractors (`HDPlay4u`, `HubCDN`, `HubCloud`, `HubDrive`) |
| **4KHDHub** | `com.fourkhdhub` | Movies, TV Series | ✅ | — | 4K UHD / HDR / DV / HEVC / AV1 catalog, episode & season pack parsing, shared hub extractors (`HubExtractors`) |
| **Einthusan** | `com.einthusan` | Movies | ✅ | — | South Asian cinema (`8` regional languages), parallel `cdn2`/`cdn1` probes + AJAX player extraction |
| **TamilDhool** | `com.tamildhool` | TV Series, Movies | — | — | Tamil serials & shows via slim WordPress REST (`_fields`), 5-min TTL response cache, concurrent link resolution |
| **ZDK Serials** | `com.zdkserials` | TV Series, Movies | — | — | Multilingual Indian serials via slim WP REST, parallel 4-page `zdk_load_more` episode batching, concurrent `UpBolt`/`WexioStream` extractors |
| **TamilUltra** | `com.tamilultra` | Live TV, Movies | *Initialized only* | — | Live TV & sports channels via slim WP REST, 10-min TTL response cache, parallel `dooplayer` resolution (HLS & DASH DRM) |

---

## 🚀 Key Architecture & New Features

### 1. Ultra-Fast On-Device Poster Compositor (`shared/tmdb`)
Replaces external poster-worker servers with **native Android `Bitmap`/`Canvas` (Skia) composition** running locally inside the app:
- **Loopback HTTP Service (`OnDevicePosterServer`)**: Binds lazily to an ephemeral localhost address (`127.0.0.1:<port>/poster?...`), isolates parallel rendering on a dedicated 6-thread pool, coalesces duplicate concurrent requests via `CompletableFuture`, and persists rendered WebP assets in `<cacheDir>/maxx_poster_cache` (`7`-day TTL).
- **Palette & Contrast Engine (`PosterRenderer`)**: Performs 16×24 HSV/luminance palette sampling on fetched posters, applies a smooth 15-stop quintic bottom fade, selects textless posters + PNG title logos with contrast-aware white/ink tinting or soft halo (`BlurMaskFilter`), renders bottom `Genre • ★ Rating` captions cleanly, places formatted audio languages in the glossy top pill badge (full name for single language e.g. `English`, or `TAM + ENG` style for multi-language releases), and falls back gracefully to legacy badged images or dark slate title cards.
- **Lazy On-Demand Composition**: Card lists in `getMainPage` and `search` return immediately without waiting for per-card artwork downloads; images render concurrently only when requested by the UI image loader.
- Active on **1TamilMV**, **MovieRulz**, **HDHub4u**, **4KHDHub**, **Einthusan**, and **SpecialityStream** (left disabled on **TamilDhool** and **ZDK Serials** so landscape episode thumbnails stay untouched).

### 2. Shared High-Speed TMDB Mapping (`SharedTmdbClient`)
- **Cross-Plugin Two-Tier Cache**: Combines an in-memory `ConcurrentHashMap` layer with atomic disk JSON caching (`<cacheDir>/maxx_tmdb_cache`) shared across sessions so metadata resolved in one extension loads nearly instantaneously in another.
- **Zero-Wasted Payload Profiles**: Uses slim `append_to_response=images` (~`10 KB`) during grid poster composition and full `append_to_response=images,credits,videos,recommendations,external_ids` on detail pages, attaching `tmdb` & `imdb` CloudStream sync IDs, trailers, cast photos, and recommendations.

### 3. Shared Debrid Support — Seedr & TorBox (`shared/debrid`)
Available on torrent-enabled extensions (**1TamilMV** and **MovieRulz**) via an integrated, XML-free programmatic Android dialog (`DebridSettingsDialog`):
- **TorBox (`torbox.app`)**: Bring-your-own API key authentication, optional **cached-only** fast filtering, live **Verify TorBox Key** validation button, and prioritized multi-quality debrid playback.
- **Seedr (`seedr.cc`)**: Supports both **Email/Password** OAuth login and **Device Pair Code** flow with token refresh, live **Test Login** check, and target-episode file selection inside season packs.
- **Local-Only Credential Storage**: Credentials reside strictly in local Android `SharedPreferences` (`DebridConfigStore`) on the user's device and are transmitted only to the official third-party debrid APIs chosen by the user.

### 4. Shared Hub Extractors & Domain Tracker (`shared/extractors`, `shared/common`)
- **`HubExtractors`**: Shared async extractor pipeline for **HDHub4u** and **4KHDHub**, handling redirectors, archive pages, `HubDrive` packs, `HubCloud`/`Gamerxyt`, `HubCDN` R2 links, `HDPlay4u` encrypted manifests, and packed embeds concurrently.
- **`DomainTracker`**: Resolves active mirror domains dynamically from remote tracker configuration (`domains.json`) while preserving safe built-in defaults.

### 5. Performance Optimizations Across Legacy Providers
- **WordPress REST `_fields` Pruning**: Cuts JSON responses dramatically on **TamilDhool** (`per_page=24` / `50` with `wp:featuredmedia,wp:term`), **ZDK Serials**, and **TamilUltra** (`wp:featuredmedia`).
- **Parallel Batching (`amap`)**: Replaced slow sequential loops in **SpecialityStream** multi-season `loadTv()`, **ZDK Serials** `zdk_load_more` AJAX pagination (4-page concurrent batches) + search + extractors, **Einthusan** `cdn2`/`cdn1` probes, **1TamilMV** `.torrent` & stream links, **TamilUltra** `dooplayer` servers, and **TamilDhool** candidate extractors.
- **TTL Response Caching**: Added short in-memory caches in **TamilDhool**, **TamilUltra**, **ZDK Serials**, and **Einthusan** recommendations to eliminate redundant round trips during browsing.

---

## 📲 Installation in CloudStream 3

1. Open **CloudStream 3** on your Android phone, tablet, or Android TV.
2. Go to **Settings** → **Extensions** → **Add Repository**.
3. Enter:
   - **Repository Name**: `MAXX`
   - **Repository URL** *(Upstream main repository)*:
     ```
     https://raw.githubusercontent.com/dwaraa/MAXX-CS3/builds/repo.json
     ```
   - *(Or for this PR staging repository builds branch)*:
     ```
     https://raw.githubusercontent.com/dwaraa/PR-MAXX-CS3/builds/repo.json
     ```
4. Install any extension individually from the list.

### Configuring Seedr / TorBox Debrid (Optional)
1. In **CloudStream 3** → **Settings** → **Extensions** → **MAXX**, locate **TamilMV** or **MovieRulz**.
2. Tap the **Settings** (`⚙️`) icon next to the plugin to open the built-in Debrid dialog.
3. Enter your **TorBox API Key** (tap **Verify TorBox Key**) and/or **Seedr** credentials / Device Code (tap **Test Login**), check **Enable**, and tap **Save**.

---

## 🛠️ Local Development & Building

Requirements: **JDK 17** and **Android SDK (API 35)** (`local.properties` or `ANDROID_HOME` configured).

```powershell
# Build all 9 plugin archives (.cs3) cleanly
.\gradlew.bat clean make --no-daemon

# Generate build/plugins.json manifest
.\gradlew.bat makePluginsJson --no-daemon

# Push builds to a connected Android device via ADB
.\gradlew.bat deployWithAdb
```

### Shared Module Structure

```text
shared/
├── common/      # DomainTracker (mirror domain resolution)
├── debrid/      # TorBoxClient, SeedrClient, DebridManager, DebridConfigStore, DebridSettingsDialog
├── extractors/  # HubExtractors (shared across HDHub4u & FourKHDHub)
└── tmdb/        # SharedTmdbClient, PosterRenderer, OnDevicePosterServer, TmdbSharedModels
```

---

## 🌐 Connectivity & Troubleshooting Notes

- **ISP / DNS Blocks**: In CloudStream, go to **Settings** → **Network** → enable **DNS-over-HTTPS (DoH)** (Cloudflare or Google) if your ISP blocks any third-party domain.
- **Cloudflare ASN / Bot Protection**: Some third-party link shorteners or search APIs (such as `greenmotors.club` or `pingora`) enforce strict ASN/bot rules against datacenter/VPN IPs (`403` / `Error 1005`); extensions automatically use built-in fallback search where supported and operate best from standard residential/mobile ISP connections.

---

## ⚖️ Legal Compliance, DMCA & Disclaimer

> **PLEASE READ CAREFULLY BEFORE USING OR FORKING THIS REPOSITORY.**

### 1. Source-Code-Only Software / No Media Hosting or Distribution
- This project is strictly a collection of **open-source Kotlin software extensions** designed for educational, technical research, interoperability, and personal software experimentation.
- The maintainers **do not host, store, upload, cache, stream, transcode, proxy, or distribute** any movies, television shows, live broadcasts, audio files, subtitles, `.torrent` files, or copyrighted material on GitHub, on any author-controlled server, or inside any `.cs3` build artifact.
- All poster rendering (`OnDevicePosterServer`) operates strictly on `127.0.0.1` inside the user's own local device runtime and never provides a public proxy or CDN service.

### 2. Neutral Client-Side Browser / Parser Model
- Each extension operates solely on the **end user's local device** inside their chosen host application (`CloudStream 3`), functioning like a specialized web browser or URL/HTML parser.
- Any network requests triggered at runtime are initiated directly from the user's device to publicly reachable third-party web endpoints that the maintainers do **not own, operate, control, verify, or affiliate with**.

### 3. Bring-Your-Own-Key (BYOK) & Torrent / Debrid Disclaimer
- Extensions that recognize magnet URIs or optional third-party caching services (`TorBox`, `Seedr`) **do not contain any bundled accounts, tokens, trackers, or copyrighted downloads**.
- Any third-party API keys or OAuth sessions entered into the local settings UI are supplied voluntarily by the user under their own account, stored solely on their device, and governed strictly by the terms and applicable laws binding the user and that third-party service.

### 4. Third-Party Trademarks & TMDB Attribution
- All website names, broadcaster logos, titles, artwork, and trademarks referenced by third-party endpoints remain the exclusive property of their respective owners; reference herein is strictly nominative and does not imply endorsement, sponsorship, or affiliation.
- **"This product uses the TMDB API but is not endorsed or certified by TMDB."** Metadata and artwork paths fetched at runtime originate directly from public TMDB endpoints in accordance with TMDB's public API usage terms.

### 5. End-User Legal Responsibility
- **Users are solely responsible** for how they install, configure, and use this software, and for verifying that accessing any third-party domain, public broadcast, licensed content, public-domain work, or personal media backup complies with all applicable copyright, broadcasting, and privacy laws in their jurisdiction.

### 6. DMCA & Rights-Holder Takedown / Compliance Policy
- Because this repository neither stores nor transmits any copyrighted media files, rights holders seeking removal of infringing content hosted on third-party websites should direct notices directly to the operators or hosting providers of those respective third-party websites.
- **Repository Compliance**: Maintainers respect intellectual property rights globally. If any copyright owner, trademark holder, or authorized legal representative believes that any specific source file, URL reference, icon asset, or code snippet inside **this repository** warrants modification or removal under applicable law (including 17 U.S.C. § 512 / DMCA), please open a **GitHub Issue** on this repository clearly identifying:
  1. The exact repository file path(s) or URL(s) in question, and
  2. The nature of the claim and contact details for verification.
  Maintainers will promptly review valid requests and remove or modify affected code/references in good faith.

### 7. Disclaimer of Warranties & Limitation of Liability
THIS SOFTWARE IS PROVIDED **"AS IS"**, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE, AVAILABILITY, ACCURACY, AND NON-INFRINGEMENT. IN NO EVENT SHALL THE AUTHORS, CONTRIBUTORS, OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DIRECT OR INDIRECT DAMAGES, LEGAL LIABILITY, OR OTHER CONSEQUENCES ARISING FROM THE USE, MISUSE, OR INABILITY TO USE THIS SOFTWARE OR ANY THIRD-PARTY WEBSITES ACCESSED THROUGH IT.
