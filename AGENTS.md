# Tana Kosam — Agent / Maintainer Guide

This file is for any future OpenCode session working on Tana Kosam. Read it before making
changes or publishing a release. It covers the **release/update process** and the **anonymous
install/download count** shown in the app.

## Project at a glance

- Repo: `/data/data/com.termux/files/home/ranakosamm`
- Package: `com.tanakosam.downloader`
- Build: compileSdk 33, minSdk 26, targetSdk 33, buildTools 37.0.0, Kotlin/Compose
- Current baseline (as of 2027-01-02): **v1.17.16**, `versionCode = 44`
- GitHub: `gattarakesh-star/tanakosamm` (branch `main`)
- Build command:
  ```bash
  cd ~/ranakosamm
  JAVA_HOME=/data/data/com.termux/files/usr/lib/jvm/java-17-openjdk \
    gradle :app:assembleRelease --console=plain
  ```
  Incremental Kotlin compile is ~40s; full release assembly ~3–6 min. Use a generous timeout
  (600000 ms+) or let long uploads run in the background.
- Device/testing limits: normally no ADB/device UI testing from Termux. Verify compile,
  APK badging/signature/strings, and preserve existing behavior carefully.

## Hard product rules (do not break)

- Preserve Home strings exactly:
  - `It is not like ur ex.`
  - `It will respond quickly.`
  - `Quick notes`
  - `always try women who are older than u...it will be a respect even if they dumped u🫠`
  - footer: `Made by ece06 Rakesh`
- Preserve completion popup: `Download complete` + `Done` +
  `"<title>" is saved on your device.`; keep `Upload to Google Drive` on download cards.
- Release notes: 3–4 short bullets; always include the Play Protect sideload hint:
  **More details → Install anyway**.
- Cookies: **never** embed cookies in the APK, commit them to git, or print their contents.
  Shared burner YouTube cookies stay server-side in Cloudflare Worker secrets/KV and are
  fetched at runtime. Manual cookies are local only.
- Scheduled live recorder must work with screen off/locked and internet on, even when
  backgrounded/idle, with an ongoing notification; exact start and accurate fixed stop
  duration/end time are required. Keep boot/update/alarm-permission restore working.
- Do not implement optional speed upgrades (parallel video+audio, lower split size, aria2c
  direct links, full HLS parallelization, 32+ connections) without explicit user approval.
- Live TV channels: only public, legal, unencrypted HLS streams. No DRM/encrypted DASH
  (`cenc.mpd` / `/enc/`), no token/cookie-protected streams, no third-party pirate IPTV
  sources. iptv-org playlist is public; News and Religious categories are intentionally
  excluded in the Home “Record live channels” dropdown.
- Delta updates: every published release must include **full APK + `.patch` from the previous
  version + `update-manifest.json`**. Old clients automatically fall back to the full APK.

## Release / update workflow (the exact process used)

Current release artifacts live in `~/release-vX.Y.Z/` (for v1.17.16:
`~/release-v1.17.16/`). Versioned APK may also be copied to
`~/storage/downloads/TanaKosam-vX.Y.Z.apk`. Android Downloads cleanup can remove older APKs;
GitHub releases remain the source of truth. If an old APK is needed for a delta patch and is
missing locally, download it from its GitHub release and verify its SHA-256 against that
release's `update-manifest.json`.

### 1. Bump version

Edit `app/build.gradle.kts`:
```kotlin
versionCode = 44        // increment by 1
versionName = "1.17.16" // next release: 1.17.17
```
Next expected release: `versionCode = 45`, `versionName = "1.17.17"`.

### 2. Build release APK

```bash
cd ~/ranakosamm
JAVA_HOME=/data/data/com.termux/files/usr/lib/jvm/java-17-openjdk \
  gradle :app:assembleRelease --console=plain
```
Output: `app/build/outputs/apk/release/app-release.apk`.

### 3. Verify APK before shipping

```bash
APK=~/ranakosamm/app/build/outputs/apk/release/app-release.apk

# Package version / code
aapt2 dump badging "$APK" | grep '^package:'

# Signing cert — must stay unchanged for updates to install over old versions
~/.buildozer/android/platform/android-sdk/build-tools/37.0.0/apksigner \
  verify --print-certs "$APK" | grep 'SHA-256'
# Expected certificate SHA-256:
# d21691fefe3c5059b4612a3e0277fe3e692f2c2afc6d99500be13726702dbc53

# Preserved visible strings (Compose literals live in classes.dex)
unzip -p "$APK" classes.dex | strings | grep -E \
  'It is not like ur ex\.|It will respond quickly\.|Quick notes|Made by ece06 Rakesh|always try women who are older|Upload to Google Drive|Download complete' | sort -u

# No cookie-like literals embedded
unzip -p "$APK" classes.dex | strings | grep -Ei 'SAPISID|__Secure-3PAPISID|LOGIN_INFO' | head -5
# must print nothing
```
Use Termux `aapt2` on PATH (the SDK's `aapt2` binary is not directly executable on Android).
`apksigner` from the build-tools path works.

### 4. Stage APK + create delta patch and manifest

```bash
V=1.17.17
CODE=45
PREV=1.17.16
PREV_CODE=44
mkdir -p ~/release-v$V
cp app/build/outputs/apk/release/app-release.apk ~/release-v$V/TanaKosam-v$V.apk
cp ~/release-v$V/TanaKosam-v$V.apk ~/storage/downloads/TanaKosam-v$V.apk

# Previous base APK (use release-v$PREV copy if present; otherwise restore from GitHub)
PREV_APK=~/release-v$PREV/TanaKosam-v$PREV.apk
python3 ~/ranakosamm/scripts/make_update_patch.py \
  --new-version "$V" \
  --new-version-code "$CODE" \
  --new-apk ~/release-v$V/TanaKosam-v$V.apk \
  --old "$PREV:$PREV_CODE:$PREV_APK" \
  --out-dir ~/release-v$V \
  --verify
```
Outputs in `~/release-v$V/`:
- `TanaKosam-v$V.apk`
- `TanaKosam-v$PREV-to-v$V.patch`
- `update-manifest.json`

`--verify` rebuilds the APK from the old APK + patch and checks its SHA-256. Keep at least
the previous few releases' artifacts around so a skipped-release patch can be generated.

### 5. Write release notes

Create `~/release-notes-v$V.md` with 3–4 short bullets. Include the Play Protect hint:
`If Play Protect blocks sideloading on a new install: tap **More details → Install anyway**.`

### 6. Commit and push source changes

```bash
cd ~/ranakosamm
git add <changed files>
git commit -m "Release $V: <short summary>"
git push origin main
```
Do not commit `local.properties`, keystores, tokens, cookies, APKs, or release artifacts.

### 7. Publish GitHub release

GitHub token is at `~/tanakosam-cloud-keys/github_token.txt`. Use it via environment only —
**never print/echo the token**:

```bash
GH_TOKEN=$(cat ~/tanakosam-cloud-keys/github_token.txt) \
  gh release create v$V --repo gattarakesh-star/tanakosamm \
  --draft --target main --title "Tana Kosam v$V" \
  --notes-file ~/release-notes-v$V.md

GH_TOKEN=$(cat ~/tanakosam-cloud-keys/github_token.txt) \
  gh release upload v$V --repo gattarakesh-star/tanakosamm \
  ~/release-v$V/TanaKosam-v$V.apk \
  ~/release-v$V/TanaKosam-v$PREV-to-v$V.patch \
  ~/release-v$V/update-manifest.json

GH_TOKEN=$(cat ~/tanakosam-cloud-keys/github_token.txt) \
  gh release edit v$V --repo gattarakesh-star/tanakosamm --draft=false
```
Notes:
- Upload the 57 MB APK can hit HTTP 408 or run long; retry with `--clobber` if needed.
  The harness may move a long upload to the background — do not poll; wait for the completion
  notification. Do not publish the draft until all three assets are uploaded.
- Never mark the release published before assets are present.

### 8. Verify the published release

```bash
GH_TOKEN=$(cat ~/tanakosam-cloud-keys/github_token.txt) \
  gh release view v$V --repo gattarakesh-star/tanakosamm \
  --json isDraft,url,assets --jq '{isDraft,url,assets:[.assets[]|{name,size,digest}]}'

# Download remote assets and compare SHA-256 with local files
rm -rf /data/data/com.termux/files/usr/tmp/opencode/verify-$V
mkdir -p /data/data/com.termux/files/usr/tmp/opencode/verify-$V
GH_TOKEN=$(cat ~/tanakosam-cloud-keys/github_token.txt) \
  gh release download v$V --repo gattarakesh-star/tanakosamm \
  --dir /data/data/com.termux/files/usr/tmp/opencode/verify-$V
sha256sum /data/data/com.termux/files/usr/tmp/opencode/verify-$V/*

GH_TOKEN=$(cat ~/tanakosam-cloud-keys/github_token.txt) \
  gh api repos/gattarakesh-star/tanakosamm/releases/latest \
  --jq '{tag_name,draft,prerelease,assets:[.assets[].name]}'
```
Expect `isDraft:false`, latest tag = `v$V`, and exactly the three assets with matching
SHA-256 digests/sizes. Asset order in the release may be patch, APK, manifest.

## How in-app updates work

Relevant files: `app/src/main/java/com/tanakosam/downloader/data/update/AppUpdateManager.kt`,
`ui/update/AppUpdateDialog.kt`, `MainActivity.kt`, `SettingsScreen.kt`; patch generator:
`scripts/make_update_patch.py`; helper doc `scripts/README.md`.

- The app checks `https://api.github.com/repos/gattarakesh-star/tanakosamm/releases/latest`.
- Release must be **published** (not draft), tag like `v1.17.17`, and include an `.apk` asset.
- If `update-manifest.json` is present, the app matches `from_version` to the installed
  version and downloads only that `.patch`. It rebuilds the APK on-device using BSDIFF40
  (`ApkPatch`), verifies the new APK SHA-256 and signing certificate, then opens Android's
  installer.
- If no matching patch exists or anything fails, the app automatically downloads the full APK.
- Keep `update-manifest.json` schema intact:
  `{version, version_code, apk:{name,sha256,size}, patches:[{from_version,from_version_code,
  from_apk_sha256,name,size,sha256}]}`.
- The app ignores non-newer releases and only updates to a higher `versionName`/`versionCode`.

## Install / download count (“no of downloads in the app”)

There are two different numbers; do not confuse them:

### A. In-app count = anonymous unique installs (not video downloads)

- UI: **Settings → App updates → “People using Tana Kosam”**.
- Backend: separate Cloudflare Worker + Durable Object:
  `https://tanakosam-installs.gattarakesh.workers.dev`
  (`BuildConfig.INSTALL_TRACKER_URL`, configured in `app/build.gradle.kts`; can be overridden
  with `-Ptanakosam.installTrackerUrl=...`). Worker source: `cloud/install-worker.js`;
  docs: `cloud/README.md` section “Anonymous install counter”.
- App code: `app/src/main/java/com/tanakosam/downloader/data/stats/InstallTracker.kt`.
  On first launch (`TanaKosamApp`), it creates a random UUID, stores it in SharedPreferences
  (`tanakosam_install_stats`), and sends once:
  `POST /api/install` with JSON `{"id":"<random-uuid>","version":"<versionName>"}`.
  Offline/failed attempts retry on later launches with a 10-minute cooldown. Only the random
  ID, app version and timestamp are stored — no names, emails, accounts, phone numbers or
  hardware IDs.
- Worker routes:
  - `POST /api/install` → `{"ok":true,"installs":<unique count>}`
  - `GET /api/stats` → `{"ok":true,"installs":<unique count>,"updatedAt":<ms>}`
  - `GET /health` → service/storage status
- Durable Object `InstallStore` (binding `INSTALLS`, one global instance) keeps the unique
  install counter at key `installs` and per-ID keys `id:<uuid>`. Count survives Worker
  restarts; resetting/replacing the Durable Object namespace would lose it — don’t do that
  casually.
- Check current count without any secret:
  ```bash
  curl -sS --max-time 20 https://tanakosam-installs.gattarakesh.workers.dev/api/stats
  ```
  The app caches the last count in SharedPreferences and refreshes on Settings load / pull.

### B. GitHub release asset download counts (per-asset, not unique people)

```bash
GH_TOKEN=$(cat ~/tanakosam-cloud-keys/github_token.txt) \
  gh api 'repos/gattarakesh-star/tanakosamm/releases?per_page=10' --jq '
    .[] | "\(.tag_name) draft=\(.draft) total=\([.assets[].download_count] | add // 0) assets=\([.assets[] | "\(.name):\(.download_count)"] | join(", "))"
  '
```
Patch + manifest downloads count too, so “total” is not installs. The unique install count
is the Worker `/api/stats` `installs` field.

### Last known snapshot (2027-01-02, for sanity-checking only — query fresh)

- Latest release: **v1.17.16** (`versionCode 44`), published, 3 assets.
- Worker stats: `{"ok":true,"installs":20,"updatedAt":1798786731392}`.
- GitHub release downloads then: v1.17.16 total 12 (APK 6, patch 3, manifest 3);
  v1.17.15 total 9; v1.17.12 APK 88.

## Where to look in the code

- Version/build: `app/build.gradle.kts`
- Home UI (strings/footer + live section): `ui/home/HomeScreen.kt`,
  `ui/live/LiveTvHomeSection.kt`
- IPTV playlist parser/fetch/cache: `data/live/IptvPlaylist.kt`
  - URL: `https://iptv-org.github.io/iptv/languages/tel.m3u`
  - Excludes News/Religious; category order: Entertainment, Sports, Movies, General, Music,
    Lifestyle, Comedy, Kids, Documentary, Other.
  - Parses `#EXTVLCOPT:http-user-agent=...` and `http-user-agent="..."`; handles occasional
    duplicated-prefix malformed UA lines.
  - Home section resolves the selected channel with `FastLinkAnalyzer` and opens
    `ScheduleLiveRecordingDialog` with `allowImmediate = true` (Record now / Schedule).
- Live recording: `data/live/LiveRecording.kt`, `LiveRecordingStore.kt`,
  `LiveRecordingScheduler.kt`, `LiveRecordingReceivers.kt`, `LiveRecordingPermissions.kt`,
  `LiveRecordingStorage.kt`, `data/live/service/LiveRecordingService.kt`,
  `ui/live/ScheduleLiveRecordingDialog.kt`, `ui/live/ScheduledRecordingsSection.kt`
- Live TV permissions/service entries: `app/src/main/AndroidManifest.xml`,
  `TanaKosamApp.kt`
- Updater: `data/update/AppUpdateManager.kt`, `ui/update/AppUpdateDialog.kt`
- Install count: `data/stats/InstallTracker.kt`, `cloud/install-worker.js`, `cloud/README.md`
- Wiki/worker/cloud: `cloud/README.md`, `cloud/cloudflare-worker.js`, `cloud/worker.py`,
  `cloud/cloud_job.py`, `cloud/cookie-worker.js`
- Release helper: `scripts/make_update_patch.py`, `scripts/README.md`
- Secrets paths (never print/commit): `~/tanakosam-cloud-keys/` (GitHub token file
  `github_token.txt`, Worker keys, etc.), `~/ranakosamm/local.properties`, keystore
  `~/ranakosamm/upload-keystore.jks`.
