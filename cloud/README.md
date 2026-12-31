# Tana Kosam cloud upload worker

The app can hand a download to the cloud instead of downloading it on the phone:

1. The phone sends `POST /api/jobs` to the **worker** (one small JSON request):
   the video link, title, chosen yt-dlp format args, estimated size, and the user's
   rclone Google Drive token.
2. The worker picks the route automatically:
   - **GitHub** – thumbnails and files up to `GH_MAX_FILE_BYTES` (default 8 GiB):
     the worker encrypts the Drive token and triggers `.github/workflows/cloud-download.yml`
     via `workflow_dispatch`. Each job gets its own GitHub-hosted runner (many run in parallel).
   - **Oracle** – big files (for example a 20 GB movie) or unknown size: the job goes into
     the worker's local queue (`LOCAL_CONCURRENCY`, default 2) and runs on the VM.
3. The runner / VM downloads with yt-dlp, merges with ffmpeg, uploads to
   `gdrive:TanaKosam/<file>` with rclone, then cleans up its temporary files.
4. The phone polls `GET /api/jobs/<id>` every 3 seconds (a few hundred bytes) and shows
   progress. The video never passes through the phone.

Users only sign in with Google Drive in the app (Settings → Google Drive). They never type a
GitHub token or server address when the APK has the worker URL + invite key built in.

## Files

- `worker.py` – Oracle worker HTTP API (Python 3 standard library only).
- `cloud_job.py` – one job: yt-dlp download/merge + rclone upload. Shared by the worker and
  the GitHub Actions workflow.
- `tanakosam-worker.service` – systemd unit example for the Oracle VM.
- `../.github/workflows/cloud-download.yml` – GitHub Actions workflow.

## One-time setup

### 1. Encryption key pair for GitHub jobs

On the VM (or any computer):

```bash
mkdir -p /opt/tanakosam
openssl genrsa -out /opt/tanakosam/cloud_private.pem 2048
openssl rsa -in /opt/tanakosam/cloud_private.pem -pubout -out /opt/tanakosam/cloud_public.pem
chmod 600 /opt/tanakosam/cloud_private.pem
```

Add the **private** key as a GitHub repository secret named `CLOUD_PRIVATE_KEY`
(Settings → Secrets and variables → Actions → New repository secret). Paste the whole file,
including the `-----BEGIN/END PRIVATE KEY-----` lines. The public key stays on the VM
(`GH_ENCRYPT_PUBLIC_KEY=/opt/tanakosam/cloud_public.pem`).

The worker generates a random 256-bit key + 128-bit nonce per job (pure Python standard
library — `openssl` is not needed on the worker), encrypts and authenticates the Drive token
with a SHA-256 keystream + HMAC-SHA256, and encrypts `keyhex:noncehex` with RSA-OAEP-SHA256
using the public key. Only the GitHub runner (which has the repository secret) can decrypt
it. The token is passed in `workflow_dispatch` inputs and is visible only to people with
write access to the repo.

### 2. GitHub token for the worker

Create a fine-grained personal access token limited to the `ranakosamm` repository with
**Actions: read and write** (and metadata read). Put it in the worker environment as
`GITHUB_TOKEN`. Also set `GITHUB_REPO=gattarakesh-star/tanakosamm`.

> Note: free GitHub Actions on public repositories is unlimited. If the repository is ever
> made private, the free minutes/billing limits apply. Each job installs ffmpeg/rclone/yt-dlp,
> which takes about 30–60 seconds on top of the download/upload time.

### 3a. GitHub-only mode (no Oracle VM needed)

If you don't have an Oracle VM yet, the same `worker.py` can run on any machine that is
reachable by the app (for testing: Termux on the phone itself, or any free Python host).
Set `GH_ONLY=1` so that every job (including large files and unknown sizes) is sent to
GitHub Actions instead of the local Oracle queue:

```bash
export WORKER_API_KEY='change-me-to-a-long-random-string'
export HOST=127.0.0.1          # phone-only; use 0.0.0.0 on a server
export PORT=8080
export GH_ONLY=1
export GITHUB_TOKEN='github_pat_...'
export GITHUB_REPO='gattarakesh-star/tanakosamm'
export GH_ENCRYPT_PUBLIC_KEY="$HOME/tanakosam-cloud-keys/cloud_public.pem"
export WORKER_WORK_DIR="$PREFIX/tmp/tanakosam_worker"
python3 cloud/worker.py
```

Then in the app: **Settings → Cloud upload → Worker URL** = `http://127.0.0.1:8080`,
**Invite key** = the `WORKER_API_KEY` value.

Limits in GitHub-only mode: the standard GitHub-hosted runner has about 14 GB of free disk
and a 6 hour job limit (workflow timeout 350 minutes). Files that need more temporary space
than that (roughly >10–12 GB, especially merged video+audio) will fail with a disk error
until an Oracle VM (or another host with a large disk) is added for big files.

### 3. Oracle VM (Always Free ARM, Ubuntu 22.04/24.04)

Open port 8080 (or put Caddy/Nginx with HTTPS in front; if you use HTTPS, set the app's
Worker URL to `https://...`).

```bash
sudo apt-get update
sudo apt-get install -y python3 ffmpeg rclone openssl aria2
curl -fsSL -o /usr/local/bin/yt-dlp \
  https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux_aarch64
sudo chmod +x /usr/local/bin/yt-dlp

sudo mkdir -p /opt/tanakosam /var/tmp/tanakosam_worker
sudo cp cloud/worker.py cloud/cloud_job.py /opt/tanakosam/
sudo cp cloud/tanakosam-worker.service /etc/systemd/system/
sudo nano /etc/systemd/system/tanakosam-worker.service   # set WORKER_API_KEY, GITHUB_TOKEN, etc.
```

`/etc/systemd/system/tanakosam-worker.service` (edit the `Environment=` lines):

```ini
[Unit]
Description=Tana Kosam cloud worker
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=ubuntu
WorkingDirectory=/opt/tanakosam
Environment=WORKER_API_KEY=change-me-to-a-long-random-string
Environment=PORT=8080
Environment=GITHUB_TOKEN=github_pat_xxx
Environment=GITHUB_REPO=gattarakesh-star/tanakosamm
Environment=GH_WORKFLOW=cloud-download.yml
Environment=GH_REF=main
Environment=GH_ENCRYPT_PUBLIC_KEY=/opt/tanakosam/cloud_public.pem
Environment=GH_MAX_FILE_BYTES=8589934592
#Environment=GH_ONLY=1
Environment=LOCAL_CONCURRENCY=2
Environment=REMOTE_DIR=gdrive:TanaKosam
Environment=WORKER_WORK_DIR=/var/tmp/tanakosam_worker
Environment=YTDLP_BIN=/usr/local/bin/yt-dlp
Environment=RCLONE_BIN=/usr/bin/rclone
# Optional: cookies file for sign-in-restricted sites (Netscape format)
#Environment=COOKIES_FILE=/opt/tanakosam/cookies.txt
ExecStart=/usr/bin/python3 /opt/tanakosam/worker.py
Restart=always
RestartSec=3

[Install]
WantedBy=multi-user.target
```

```bash
sudo systemctl daemon-reload
sudo systemctl enable --now tanakosam-worker
curl http://127.0.0.1:8080/health
# {"ok": true, "github": true, "local_concurrency": 2}
```

Oracle Cloud security list / NSG must allow TCP 8080 inbound for the app to reach it.
HTTPS via a domain + Caddy is recommended if you have one; plain HTTP works because the
Drive token is only sent over the connection to your worker (use HTTPS on public networks).

### 4. Build the APK with the worker baked in

```bash
gradle :app:assembleRelease \
  -Ptanakosam.cloudWorkerUrl=https://your-worker-host:8080 \
  -Ptanakosam.cloudApiKey=change-me-to-a-long-random-string
```

Users then only install the APK, sign in with Google Drive (Settings → Google Drive), and tap
**Upload to Google Drive (Cloud)** on the video details screen. Settings → Cloud upload still
lets a user override the URL/key if needed.

## API

All `/api/jobs` calls need the header `X-Api-Key: <WORKER_API_KEY>`.

`POST /api/jobs`

```json
{
  "url": "https://www.youtube.com/watch?v=...",
  "title": "Video title",
  "thumbnail_url": "https://...",
  "format_id": "merge:137+140",
  "format_label": "1080p MP4",
  "is_thumbnail": false,
  "format_args": ["-f", "137+140/bestvideo*+bestaudio/best", "--merge-output-format", "mp4"],
  "drive_token": {"access_token": "...", "refresh_token": "...", "expiry": "..."},
  "size_hint_bytes": 52428800
}
```

Response: `{"job_id": "ab12...", "route": "github" | "oracle"}`.

`GET /api/jobs/<job_id>`

```json
{
  "job_id": "ab12...",
  "status": "queued | downloading | uploading | completed | failed",
  "progress": 42.0,
  "message": "Uploading to Google Drive",
  "route": "github",
  "remote_path": "gdrive:TanaKosam/Title.mp4"
}
```

`GET /health` (no auth) returns `{"ok": true, "github": <bool>, "local_concurrency": <int>}`.

## Routing and limits

- With `GH_ONLY=1` every job goes to GitHub Actions (requires GitHub configured; request
  fails with 503 otherwise).
- Otherwise: thumbnail jobs always go to GitHub when GitHub is configured.
- `0 < size_hint_bytes <= GH_MAX_FILE_BYTES` → GitHub. Unknown size (0) or bigger than the
  limit → Oracle queue.
- If GitHub env vars are not configured, everything runs on the Oracle queue.
- GitHub standard runners have ~14 GB free disk and a 6 hour job limit; the workflow timeout
  is 350 minutes. Very large files (>8 GiB by default) stay on the VM.
- The Oracle VM stores the temporary download + upload in `WORKER_WORK_DIR` and deletes it
  after the job. Size the disk / `LOCAL_CONCURRENCY` accordingly (a 20 GB movie needs about
  20 GB temp while downloading and another 20 GB only if a merge copy is made; plan ~40–60 GB
  free for one 20 GB job).
- Drive tokens stay in memory on the worker for local jobs and are wiped from the worker
  after the job. GitHub runner copies are deleted when the runner is destroyed.
- Job state is in memory on the worker; restarting the worker loses queued/running jobs
  (the app reports "Cloud job was lost (worker restarted?)" after repeated 404s).

## Security notes

- Use a long random `WORKER_API_KEY`. Anyone with the key can submit jobs using tokens they
  supply; they cannot read other users' tokens or files.
- Use HTTPS (Caddy/Nginx or an Oracle load balancer) in front of the worker so tokens are
  not sent in clear text over the internet.
- The worker never stores Drive tokens on disk beyond the per-job `0600` rclone config in a
  temporary directory that is deleted afterwards.


## Cloudflare Worker relay (current app default)

The app now uses `cloud/cloudflare-worker.js` on Cloudflare Workers instead of a self-hosted worker:

- Worker URL: `https://tanakosam-cloud.gattarakesh.workers.dev` (baked into the APK from gitignored `local.properties`).
- Worker secrets: `GITHUB_TOKEN` (fine-grained Actions:write PAT) and `WORKER_API_KEY` (invite key).
- Worker binding `PROGRESS_DO` (Durable Object `ProgressStore`, SQLite backend, one instance per job)
  stores live progress posted by the runner to `POST /api/jobs/<id>/progress` (HMAC auth) so the
  app sees updates immediately. Deploy metadata needs
  `"migrations": {"new_tag": "v1", "new_sqlite_classes": ["ProgressStore"]}` and a
  `durable_object_namespace` binding.
- Flow: app POSTs `/api/jobs` -> Worker encrypts Drive token + OAuth client fields + quality,
  audio flag and cookies -> triggers the GitHub Actions workflow -> app polls `/api/jobs/<id>` ->
  GitHub runner downloads (cached ffmpeg/rclone/yt-dlp/Deno/bgutil toolchain; Cloudflare WARP is
  installed on demand only when YouTube blocks the runner IP) and uploads to the user's Google Drive.
- Video files are named `"<original title> <height>p.<ext>"`; audio files are named
  `"<original title>.<mp3|m4a|opus|...>"` on both local and cloud downloads.
- Files over 10 GB are not sent to GitHub cloud; the app warns and downloads locally using the
  user's own internet.
- Direct media URLs (photos, direct audio/video links) are downloaded on the runner with a plain
  HTTP request (`is_direct` / `direct_ext` workflow inputs).
- Update popup release notes should be kept to 3-4 short bullet points.

## Anonymous install counter (`install-worker.js`)

Separate Worker: `https://tanakosam-installs.gattarakesh.workers.dev` (baked into the APK
as `BuildConfig.INSTALL_TRACKER_URL`; can be overridden with `-Ptanakosam.installTrackerUrl=...`).

- The app creates a random UUID on first launch (`InstallTracker.kt`) and sends it once to
  `POST /api/install` with the app version. No names, accounts, emails, phone numbers or
  hardware IDs are sent.
- Worker routes: `POST /api/install` (counts a new install ID, returns unique install count),
  `GET /api/stats`, `GET /health`.
- Storage: `InstallStore` Durable Object (`new_sqlite_classes`, one global instance) with
  `installs` counter and `id:<uuid>` keys; count survives Worker restarts.
- Settings → App updates shows "People using Tana Kosam" from `GET /api/stats`.
- Deploy with `wrangler` or the Cloudflare API using a `durable_object_namespace` binding
  named `INSTALLS` (class `InstallStore`) and migration `new_sqlite_classes`.
- Checking stats: `curl https://tanakosam-installs.gattarakesh.workers.dev/api/stats`.

## Shared YouTube cookies (`cookie-worker.js`)

Separate Worker: `https://tanakosam-cookies.gattarakesh.workers.dev` (baked into the APK
as `BuildConfig.SHARED_COOKIE_URL`; can be overridden with `-Ptanakosam.sharedCookieUrl=...`).

- Stores 3–4 burner-account YouTube cookie files (Netscape format) as Cloudflare Worker secrets
  `YT_COOKIES_0` … `YT_COOKIES_3`. Cookies are never committed to git or embedded in the APK.
- Routes: `GET /api/yt-cookie?slot=N` (requires header `X-TanaKosam-Client: android`) returns
  one slot's cookie text; `GET /api/yt-cookie/meta` returns only slot metadata; `GET /health`.
- App behavior (`SharedCookieStore.kt` + `YtDlpEngineImpl.kt`): normal videos keep the fast
  signed-out InnerTube path. If YouTube returns sign-in / age check / bot check for a video
  (analysis or download), the app fetches a shared cookie from the Worker, retries with the
  bundled yt-dlp + QuickJS runtime, and rotates to the next slot if a slot fails. Manual
  cookies saved in Settings still take precedence.
- Deploy script with the Cloudflare API (module Worker, no Durable Object binding needed):
  `PUT /accounts/{account_id}/workers/scripts/tanakosam-cookies` (multipart `metadata` +
  `cookie-worker.js`), then enable the workers.dev route and add each secret with
  `PUT /accounts/{account_id}/workers/scripts/tanakosam-cookies/secrets` JSON body
  `{"name":"YT_COOKIES_0","text":"<cookie file text>","type":"secret_text"}`.
- Rotating a cookie: upload a fresh export as the same secret name; no app release is needed.
- Checking status without exposing cookies: `curl https://tanakosam-cookies.gattarakesh.workers.dev/api/yt-cookie/meta`.
