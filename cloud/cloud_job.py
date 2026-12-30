#!/usr/bin/env python3
"""Runs one cloud download job: download/merge with yt-dlp, upload to Google Drive with rclone.

Used both by the Oracle worker (cloud/worker.py) and the GitHub Actions workflow
(.github/workflows/cloud-download.yml). Needs: yt-dlp, ffmpeg, rclone, openssl (plus Deno for
YouTube JS challenges).

Job JSON (passed with --job-json or stdin):
{
  "job_id": "...",
  "url": "https://...",
  "title": "Video title",
  "quality": "1080p",             # optional video quality label
  "is_audio_only": false,         # audio files are named "<title>.<mp3|m4a|opus>"
  "format_args": ["-f", "...", "--merge-output-format", "mp4"],
  "is_thumbnail": false,
  "thumbnail_url": "https://...",
  "is_direct": false,
  "direct_ext": "jpg",
  "cookies_file": "/abs/path/cookies.txt",  # optional Netscape cookies file
  "progress_url": "https://.../api/jobs/<id>/progress",  # optional live progress callback
  "progress_key": "...",          # callback auth key
  "remote_dir": "gdrive:TanaKosam"
}

Environment:
  RCLONE_CONFIG  path to the rclone config containing [gdrive] with the user's token
  YTDLP_BIN      yt-dlp executable (default: yt-dlp)
  RCLONE_BIN     rclone executable (default: rclone)
  COOKIES_FILE   optional Netscape cookies file passed to yt-dlp (overrides job field)
  TMP_ROOT       optional directory for temporary files (default: system temp)

Exit code 0 on success. The uploaded rclone destination is printed as the last line prefixed
with "REMOTE_PATH:".
"""
import argparse
import json
import math
import os
import re
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.parse
import urllib.request

PROGRESS_RE = re.compile(r"\[download\]\s+(\d+(?:\.\d+)?)%")
DEST_RE = re.compile(r"\[download\]\s+Destination:\s*(.+)$")
FORMATS_RE = re.compile(r"Downloading\s+(\d+)\s+format\(s\)")
FILE_RE = re.compile(r"^FILE:(.+)$")
QUALITY_RE = re.compile(r"^(\d{3,4})p$")
UA = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0 Safari/537.36"
)


def log(msg):
    sys.stderr.write("[cloud] %s\n" % msg)
    sys.stderr.flush()


def friendly_error(text):
    raw = str(text or "")
    low = raw.lower()
    if "not a bot" in low or "sign in to confirm" in low or "cookies for the authentication" in low:
        return ("YouTube blocked the cloud runner (bot check). Retry the upload, "
                "add cookies in Settings -> Cookies, or download locally.")
    if "http error 403" in low or "unable to download video data" in low:
        return ("YouTube refused the cloud download. Retry the upload or download locally.")
    if "no supported javascript runtime" in low:
        return "Cloud runner could not run YouTube's JavaScript check. Try again or download locally."
    if "requested format is not available" in low:
        return "The chosen quality is not available for this cloud download. Try another quality."
    if "video unavailable" in low:
        return "This video is unavailable on the cloud runner."
    if "private video" in low or "members-only" in low:
        return "This video is private. Add cookies in Settings -> Cookies and retry."
    if ("invalid_grant" in low or "401" in low or "token" in low and "expired" in low) and "rclone" in low:
        return "Google Drive sign-in expired. Reconnect Google Drive in Settings and retry."
    if "no space left" in low:
        return "Cloud runner ran out of temporary disk space. Try a lower quality."
    return raw[:300] or "Cloud job failed"


def write_progress(path, phase, progress, message):
    if not path:
        return
    try:
        tmp = path + ".tmp"
        with open(tmp, "w") as f:
            json.dump(
                {"phase": phase, "progress": round(max(0.0, min(100.0, progress)), 1), "message": message},
                f,
            )
        os.replace(tmp, path)
    except Exception:
        pass


class Reporter:
    """Writes the legacy progress file and posts throttled live updates to the Worker."""

    def __init__(self, progress_file="", progress_url="", progress_key=""):
        self.progress_file = progress_file or ""
        self.progress_url = (progress_url or "").strip()
        self.progress_key = progress_key or ""
        self.last_post = 0.0
        self.last_attempt = 0.0
        self.last_phase = ""
        self.last_progress = -1.0
        self.last_message = ""
        self.fail_count = 0
        self.lock = threading.Lock()
        self.stop_event = threading.Event()
        if self.progress_url:
            threading.Thread(target=self._heartbeat, daemon=True).start()

    def _heartbeat(self):
        # The Cloudflare relay ignores live progress older than 90s and falls back to the
        # generic GitHub run status ("Starting GitHub runner" at 15%). Keep refreshing the
        # last known phase/progress during long quiet periods (merging, slow chunks) so the
        # app bar never jumps back or freezes.
        while not self.stop_event.wait(20.0):
            phase = self.last_phase
            progress = self.last_progress
            if not phase or progress < 0 or phase in ("completed", "failed"):
                continue
            try:
                self.update(phase, progress, self.last_message, force=True)
            except Exception:
                pass

    def update(self, phase, progress, message, force=False):
        progress = round(max(0.0, min(100.0, float(progress))), 1)
        message = str(message or "")[:300]
        terminal = phase in ("completed", "failed")
        if not terminal and self.last_phase not in ("", "completed", "failed") and self.last_progress >= 0:
            progress = max(progress, self.last_progress)
        with self.lock:
            write_progress(self.progress_file, phase, progress, message)
            old_phase = self.last_phase
            self.last_phase = phase
            self.last_progress = progress
            self.last_message = message
            if terminal:
                self.stop_event.set()
            if not self.progress_url:
                return
            now = time.time()
            phase_changed = phase != old_phase
            if not force and not terminal and not phase_changed and now - self.last_post < 1.2:
                return
            # Transient network errors must not permanently silence progress: after a few
            # failures retry less often instead of giving up forever.
            if not force and not terminal and self.fail_count >= 3 and now - self.last_attempt < 8.0:
                return
            self.last_attempt = now
            payload = json.dumps({
                "key": self.progress_key,
                "phase": phase,
                "progress": progress,
                "message": message,
            }).encode("utf-8")
            req = urllib.request.Request(
                self.progress_url,
                data=payload,
                method="POST",
                headers={
                    "Content-Type": "application/json",
                    "User-Agent": UA,
                },
            )
            try:
                with urllib.request.urlopen(req, timeout=4) as resp:
                    resp.read()
                self.fail_count = 0
                self.last_post = now
            except Exception:
                self.fail_count += 1


def sanitize_name(name, fallback="video"):
    name = re.sub(r'[\\/:*?"<>|\x00-\x1f]+', "_", (name or "").strip())
    name = re.sub(r"\s+", " ", name).strip(" .")
    return name[:100].strip(" .") or fallback


def sanitize_quality(value):
    m = QUALITY_RE.match(str(value or "").strip().lower())
    return m.group(0) if m else ""


def unique_path(path):
    if not os.path.exists(path):
        return path
    base, ext = os.path.splitext(path)
    i = 1
    while True:
        candidate = "%s(%d)%s" % (base, i, ext)
        if not os.path.exists(candidate):
            return candidate
        i += 1


def is_bot_check(text):
    low = str(text or "").lower()
    return (
        "not a bot" in low
        or "sign in to confirm" in low
        or "cookies for the authentication" in low
        or "http error 429" in low
        or "too many requests" in low
        or "http error 403" in low
        or "unable to download video data" in low
        or "login_required" in low
        or "requested format is not available" in low
    )


def warp_cli_path():
    path = shutil.which("warp-cli")
    if path:
        return path
    for candidate in ("/usr/bin/warp-cli", "/usr/local/bin/warp-cli"):
        if os.path.exists(candidate):
            return candidate
    return ""


WARP_INSTALL_SCRIPT = r"""
set -e
curl -fsSL https://pkg.cloudflareclient.com/pubkey.gpg | gpg --yes --dearmor --output /usr/share/keyrings/cloudflare-warp-archive-keyring.gpg
CODENAME=$(. /etc/os-release && echo "${VERSION_CODENAME:-noble}")
echo "deb [signed-by=/usr/share/keyrings/cloudflare-warp-archive-keyring.gpg] https://pkg.cloudflareclient.com/ $CODENAME main" > /etc/apt/sources.list.d/cloudflare-client.list
apt-get update -qq
DEBIAN_FRONTEND=noninteractive apt-get install -y -qq cloudflare-warp
"""


def install_warp():
    """Installs Cloudflare WARP only when YouTube actually blocks the runner IP."""
    if warp_cli_path():
        return True
    log("installing Cloudflare WARP on demand")
    try:
        res = subprocess.run(
            ["sudo", "-n", "bash", "-c", WARP_INSTALL_SCRIPT],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
            text=True,
            timeout=240,
        )
    except Exception as e:
        log("WARP install failed: %s" % e)
        return False
    if res.returncode != 0:
        log("WARP install failed (exit %s): %s" % (
            res.returncode, (res.stderr or "").strip()[-300:]))
        return False
    return bool(warp_cli_path())


def rotate_warp(fresh=False, install_if_missing=False):
    """Reconnects Cloudflare WARP to get a fresh egress IP (GitHub runner has passwordless sudo)."""
    warp = warp_cli_path()
    if not warp and install_if_missing:
        if install_warp():
            warp = warp_cli_path()
            fresh = True
    if not warp:
        return False
    log("rotating Cloudflare WARP egress IP%s" % (" (fresh registration)" if fresh else ""))
    actions = [["disconnect"]]
    if fresh:
        actions += [["registration", "delete"], ["registration", "new"]]
    actions += [["connect"]]
    for action in actions:
        try:
            res = subprocess.run(
                ["sudo", "-n", warp, "--accept-tos"] + action,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.PIPE,
                text=True,
                timeout=30,
            )
            if res.returncode != 0 and action != ["disconnect"]:
                log("warp-cli %s failed: %s" % (" ".join(action), (res.stderr or "").strip()[:200]))
                if action != ["registration", "delete"]:
                    return False
        except Exception as e:
            log("warp-cli %s error: %s" % (" ".join(action), e))
            return False
        time.sleep(1.5)
    deadline = time.time() + 30
    while time.time() < deadline:
        time.sleep(2)
        try:
            with urllib.request.urlopen(
                "https://www.cloudflare.com/cdn-cgi/trace", timeout=8
            ) as resp:
                if b"warp=on" in resp.read(4096):
                    return True
        except Exception:
            pass
    return False


def clear_dir(path):
    try:
        for name in os.listdir(path):
            p = os.path.join(path, name)
            if os.path.isfile(p) or os.path.islink(p):
                try:
                    os.remove(p)
                except OSError:
                    pass
    except OSError:
        pass


def run_ytdlp(job, tmp_dir, reporter):
    ytdlp = os.environ.get("YTDLP_BIN", "yt-dlp")
    args = list(job.get("format_args") or [])
    audio_only = bool(job.get("is_audio_only")) or ("-x" in args) or ("--audio-format" in args)
    title = sanitize_name(job.get("title"), "audio" if audio_only else "video")
    label_quality = sanitize_quality(job.get("quality"))
    initial_stem = title if (audio_only or not label_quality) else "%s %s" % (title, label_quality)
    out_template = os.path.join(tmp_dir, initial_stem + ".%(ext)s")

    host = (urllib.parse.urlparse(str(job.get("url") or "")).hostname or "").lower()
    is_youtube = (
        host == "youtu.be"
        or host.endswith(".youtube.com")
        or host.endswith(".youtube-nocookie.com")
    )

    cmd = [ytdlp]
    cmd += args
    cmd += [
        "--no-playlist",
        "--no-mtime",
        "--embed-thumbnail",
        "--embed-metadata",
        "--newline",
        "--progress",
        "--no-colors",
        "--retries", "10",
        "--fragment-retries", "10",
        "--socket-timeout", "30",
        "--print", "after_move:filepath",
        "--print", "after_move:__HEIGHT__%(height)s",
        "--print", "before_dl:FILE:%(filename)s",
        "--verbose",
        "-o", out_template,
    ]
    if shutil.which("deno"):
        cmd += ["--js-runtimes", "deno"]
    # GitHub runner IPs are often flagged by YouTube. The workflow routes traffic through
    # Cloudflare WARP and installs the bgutil PO token provider. The default HD clients
    # (tv_samsung + visionos) work over WARP IPv4; mweb is a reliable fallback.
    if is_youtube:
        if "-6" not in args and "--force-ipv6" not in args and "-4" not in args:
            cmd += ["-4"]
        if not any("youtube:" in str(a) for a in args):
            cmd += ["--extractor-args", "youtube:player_client=default,mweb"]
    cookies = os.environ.get("COOKIES_FILE") or (job.get("cookies_file") or "")
    if cookies and os.path.exists(cookies):
        cmd += ["--cookies", cookies]
    cmd.append(job["url"])

    # Initial guess for how many streams yt-dlp fetches (video + audio or a single merged
    # file). The real count arrives in yt-dlp's "Downloading N format(s)" line and is only
    # applied before the first progress line so the scale never changes mid-download.
    selector = ""
    for i, token in enumerate(args):
        if token == "-f" and i + 1 < len(args):
            selector = str(args[i + 1])
            break
    base_parts = 1 if (audio_only or "+" not in selector) else 2

    # The first attempt uses the runner IP directly (works with cookies and avoids setup
    # time). If YouTube blocks it, WARP is installed lazily and rotated for fresh IPs.
    max_attempts = 8 if is_youtube else 1
    best = None
    heights = []
    # Monotonic download range: 15%..70%. Across retries the bar never jumps backwards;
    # each new attempt maps its own percentage into the remaining room above the floor so
    # progress keeps moving forward smoothly instead of resetting to 15%.
    progress_floor = 15.0
    reporter.update("starting", 15.0, "Starting cloud download", force=True)
    for attempt in range(1, max_attempts + 1):
        if attempt > 1:
            # A small real step for completing a retry attempt keeps the bar moving during
            # IP rotation while the fresh attempt reconnects.
            progress_floor = min(68.0, max(progress_floor, min(24.0, 15.0 + (attempt - 1) * 0.8)))
            reporter.update(
                "downloading",
                progress_floor,
                "Switching cloud connection (attempt %d/%d)" % (attempt, max_attempts),
                force=True,
            )
            if not rotate_warp(
                fresh=attempt in (3, 5, 7), install_if_missing=(attempt == 2)
            ):
                log("WARP rotation failed; continuing on current connection")
                # Without a fresh IP further retries would repeat the same block; fail fast.
                max_attempts = min(max_attempts, attempt)
        log("running yt-dlp (attempt %d/%d): %s" % (
            attempt, max_attempts, " ".join(cmd[:-1] + ["<url>"])))
        attempt_floor = progress_floor
        parts = base_parts
        part = 0
        last_raw_pct = -1.0
        last_dest = ""
        seen_progress = False
        attempt_frac = 0.0
        attempt_reported = attempt_floor
        out_paths = []
        heights = []
        tail = []
        proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
        )
        try:
            for raw in proc.stdout:
                line = raw.rstrip("\r\n")
                stripped = line.strip()
                if stripped:
                    tail.append(stripped)
                    if len(tail) > 60:
                        tail.pop(0)
                fm = FORMATS_RE.search(line)
                if fm:
                    # yt-dlp reports exactly how many streams it will fetch, which is more
                    # accurate than guessing from the selector (fallback selectors contain
                    # "+" even when a single combined stream is chosen). Only trust it before
                    # progress starts so the bar's scale never changes mid-download.
                    if not seen_progress:
                        try:
                            parts = max(1, min(4, int(fm.group(1))))
                        except ValueError:
                            pass
                file_marker = FILE_RE.match(stripped)
                dest = ""
                if file_marker:
                    dest = file_marker.group(1).strip()
                else:
                    dm = DEST_RE.search(line)
                    if dm:
                        dest = dm.group(1).strip()
                if dest:
                    if dest != "NA" and dest != last_dest:
                        if last_dest and part + 1 < parts:
                            part += 1
                            last_raw_pct = -1.0
                        last_dest = dest
                    continue
                m = PROGRESS_RE.search(line)
                if m:
                    seen_progress = True
                    try:
                        pct = max(0.0, min(100.0, float(m.group(1))))
                    except ValueError:
                        pct = 0.0
                    if last_raw_pct >= 80.0 and pct < 5.0 and part + 1 < parts:
                        # Second stream started without a file marker (generic fallback).
                        part += 1
                        last_raw_pct = -1.0
                    if pct >= last_raw_pct:
                        last_raw_pct = pct
                    frac = min(1.0, (part + pct / 100.0) / max(1, parts))
                    if frac > attempt_frac:
                        attempt_frac = frac
                    else:
                        frac = attempt_frac
                    overall = attempt_floor + (70.0 - attempt_floor) * frac
                    if overall > attempt_reported:
                        attempt_reported = overall
                    reporter.update("downloading", attempt_reported, "Downloading on cloud (yt-dlp)")
                    continue
                if line.startswith("[Merger]") or line.startswith("[ExtractAudio]") or line.startswith("[VideoConvertor]") or line.startswith("[Metadata]") or line.startswith("[EmbedThumbnail]"):
                    reporter.update("merging", 72.0, "Merging video + audio on cloud")
                    continue
                if stripped.startswith("__HEIGHT__"):
                    value = stripped[len("__HEIGHT__"):].strip()
                    if value.isdigit():
                        heights.append(int(value))
                    continue
                if stripped and not stripped.startswith("[") and not stripped.startswith("{") and os.path.isfile(stripped):
                    out_paths.append(stripped)
            rc = proc.wait()
        except BaseException:
            try:
                proc.kill()
            except Exception:
                pass
            raise

        if rc == 0:
            best = out_paths[-1] if out_paths else None
            if not best:
                # Fallback: newest non-part file in tmp_dir
                for name in os.listdir(tmp_dir):
                    if name.endswith(".part") or name.endswith(".ytdl") or name.endswith(".temp"):
                        continue
                    p = os.path.join(tmp_dir, name)
                    if os.path.isfile(p) and (best is None or os.path.getsize(p) > os.path.getsize(best)):
                        best = p
            if best:
                break
            raise RuntimeError("yt-dlp finished but no output file was found")

        detail = " | ".join(tail[-8:])
        log("yt-dlp attempt %d failed (exit %s): %s" % (attempt, rc, detail[:1200]))
        progress_floor = max(progress_floor, attempt_reported)
        if attempt < max_attempts and is_bot_check(detail):
            clear_dir(tmp_dir)
            continue
        raise RuntimeError("yt-dlp failed (exit %s): %s" % (rc, " | ".join(tail[-6:])))

    if not best:
        raise RuntimeError("yt-dlp finished but no output file was found")

    # Video files: "<title> <actual/label height>p.<ext>" (no video id or codec text).
    # Audio files already come out as "<title>.<mp3|m4a|opus>".
    if not audio_only:
        actual = heights[-1] if heights else 0
        actual_q = ("%dp" % actual) if 144 <= actual <= 8640 else ""
        final_q = actual_q or label_quality
        final_stem = title if not final_q else "%s %s" % (title, final_q)
        if final_stem != initial_stem:
            ext = os.path.splitext(best)[1]
            target = unique_path(os.path.join(tmp_dir, final_stem + ext))
            try:
                os.replace(best, target)
                best = target
            except Exception:
                pass
    return best


def upload_to_drive(local_path, remote_dir, reporter):
    rclone = os.environ.get("RCLONE_BIN", "rclone")
    name = os.path.basename(local_path)
    dest = "%s/%s" % (remote_dir.rstrip("/"), name)
    cmd = [
        rclone,
        "copyto",
        "--use-json-log",
        "-v",
        "--stats=1s",
        "--stats-log-level=NOTICE",
        local_path,
        dest,
    ]
    log("uploading %s -> %s" % (name, dest))
    reporter.update("uploading", 74.0, "Uploading to Google Drive", force=True)

    # rclone's stats only arrive every second and some upload backends (Google Drive
    # resumable chunks) buffer large pieces before accounting reports them. A gentle
    # time-based estimate keeps the bar moving between real stats and never goes backwards;
    # real rclone byte stats always take priority once they are higher.
    state = {"progress": 74.0, "stop": threading.Event()}

    def report(pct, message="Uploading to Google Drive", force=False):
        pct = max(74.0, min(99.0, float(pct)))
        if not force and pct <= state["progress"] + 0.05:
            return
        if pct > state["progress"]:
            state["progress"] = pct
        reporter.update("uploading", state["progress"], message, force=force)

    def ticker():
        started = time.time()
        while not state["stop"].wait(1.2):
            elapsed = max(0.0, time.time() - started)
            estimate = 74.0 + 24.5 * (1.0 - math.exp(-elapsed / 70.0))
            report(estimate)

    thread = threading.Thread(target=ticker, daemon=True)
    thread.start()
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    tail = []
    last_error = ""
    try:
        for raw in proc.stdout:
            line = raw.rstrip("\r\n")
            if line.strip():
                tail.append(line)
                if len(tail) > 40:
                    tail.pop(0)
            if not line.startswith("{"):
                continue
            try:
                entry = json.loads(line)
            except Exception:
                continue
            msg = str(entry.get("msg") or "")
            stats = entry.get("stats")
            if isinstance(stats, dict):
                total = int(stats.get("totalBytes") or 0)
                done = int(stats.get("bytes") or 0)
                if total > 0 and done > 0:
                    pct = max(0.0, min(100.0, done * 100.0 / total))
                    report(74.0 + pct * 0.25)
            if entry.get("level") == "error" and msg:
                last_error = msg
            elif entry.get("level") == "notice" and msg.strip().startswith("Transferred:"):
                report(99.0, "Finishing upload to Google Drive")
        rc = proc.wait()
    except BaseException:
        try:
            proc.kill()
        except Exception:
            pass
        raise
    finally:
        state["stop"].set()
        thread.join(timeout=2)
    if rc != 0:
        detail = last_error or " | ".join(tail[-3:])
        raise RuntimeError("rclone upload failed (exit %s): %s" % (rc, detail[:300]))
    reporter.update("uploading", 99.0, "Finishing upload to Google Drive", force=True)
    return dest


def download_direct(url, dst_path_fn, reporter, headers, progress_start=15.0, progress_end=70.0):
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=120) as resp:
        ctype = (resp.headers.get("Content-Type") or "").lower()
        disp = (resp.headers.get("Content-Disposition") or "").lower()
        dst = dst_path_fn(resp, ctype, disp)
        total = resp.content_length or int(resp.headers.get("Content-Length") or 0) or -1
        done = 0
        with open(dst, "wb") as f:
            while True:
                chunk = resp.read(128 * 1024)
                if not chunk:
                    break
                f.write(chunk)
                done += len(chunk)
                if total > 0:
                    pct = min(100.0, done * 100.0 / total)
                    reporter.update(
                        "downloading",
                        progress_start + (progress_end - progress_start) * pct / 100.0,
                        "Downloading on cloud",
                    )
    return dst


def setup_heartbeat(job_json_path, message):
    """Keeps live progress fresh while the workflow installs tools (before the real job)."""
    try:
        with open(job_json_path, "r") as f:
            job = json.load(f)
    except Exception:
        return 0
    url = str(job.get("progress_url") or "").strip()
    key = str(job.get("progress_key") or "")
    if not url:
        return 0
    stop_file = os.path.join(
        os.path.dirname(os.path.abspath(job_json_path)), "heartbeat.stop")
    payload = json.dumps({
        "key": key,
        "phase": "starting",
        "progress": 15.0,
        "message": str(message or "Preparing cloud runner")[:300],
    }).encode("utf-8")
    while not os.path.exists(stop_file):
        req = urllib.request.Request(
            url,
            data=payload,
            method="POST",
            headers={"Content-Type": "application/json", "User-Agent": UA},
        )
        try:
            with urllib.request.urlopen(req, timeout=4) as resp:
                resp.read()
        except Exception:
            pass
        for _ in range(20):
            if os.path.exists(stop_file):
                return 0
            time.sleep(1.0)
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--job-json", help="Path to job JSON (default: stdin)")
    ap.add_argument("--progress-file", default="")
    ap.add_argument("--setup-heartbeat", metavar="JOB_JSON", default="")
    ap.add_argument("--setup-message", default="Preparing cloud runner")
    args = ap.parse_args()

    if args.setup_heartbeat:
        return setup_heartbeat(args.setup_heartbeat, args.setup_message)

    if args.job_json:
        with open(args.job_json, "r") as f:
            job = json.load(f)
    else:
        job = json.load(sys.stdin)

    reporter = Reporter(args.progress_file, job.get("progress_url"), job.get("progress_key"))
    remote_dir = job.get("remote_dir") or "gdrive:TanaKosam"
    tmp_root = os.environ.get("TMP_ROOT") or None
    tmp_dir = tempfile.mkdtemp(prefix="tanakosam_job_", dir=tmp_root)
    reporter.update("starting", 15.0, "Starting cloud job", force=True)
    try:
        if job.get("is_direct"):
            url = job.get("url")
            if not url:
                raise RuntimeError("No direct media URL")
            reporter.update("downloading", 15.0, "Downloading file on cloud", force=True)
            headers = {
                "User-Agent": UA,
                "Accept": "image/*,video/*,audio/*,*/*;q=0.8",
            }
            if "instagram" in url or "cdninstagram" in url or "fbcdn" in url:
                headers["Referer"] = "https://www.instagram.com/"

            def dst_for_direct(resp, ctype, disp):
                ext = re.sub(r"[^a-z0-9]", "", (job.get("direct_ext") or "").lower())[:8]
                if not ext:
                    path = url.split("?", 1)[0].split("#", 1)[0].lower()
                    m = re.search(r"\.([a-z0-9]{2,5})$", path)
                    if m:
                        ext = m.group(1)
                if not ext:
                    if "png" in ctype:
                        ext = "png"
                    elif "webp" in ctype:
                        ext = "webp"
                    elif "gif" in ctype:
                        ext = "gif"
                    elif "jpeg" in ctype or "jpg" in ctype:
                        ext = "jpg"
                    elif "mp4" in ctype or "video/" in ctype:
                        ext = "mp4"
                    elif "audio/" in ctype or "mpeg" in ctype:
                        ext = "mp3"
                    elif ".png" in disp:
                        ext = "png"
                    elif ".webp" in disp:
                        ext = "webp"
                    else:
                        ext = "jpg"
                return os.path.join(tmp_dir, "%s.%s" % (sanitize_name(job.get("title"), "download"), ext))

            dst = download_direct(url, dst_for_direct, reporter, headers)
            remote = upload_to_drive(dst, remote_dir, reporter)
        elif job.get("is_thumbnail"):
            url = job.get("url") or job.get("thumbnail_url")
            if not url:
                raise RuntimeError("No thumbnail URL")
            reporter.update("downloading", 15.0, "Downloading thumbnail on cloud", force=True)
            headers = {"User-Agent": UA, "Accept": "image/*,*/*;q=0.8"}

            def dst_for_thumb(resp, ctype, disp):
                low = url.split("?", 1)[0].split("#", 1)[0].lower()
                ext = "jpg"
                if low.endswith(".png") or "png" in ctype:
                    ext = "png"
                elif low.endswith(".webp") or "webp" in ctype:
                    ext = "webp"
                return os.path.join(tmp_dir, "%s_thumbnail.%s" % (sanitize_name(job.get("title"), "thumbnail"), ext))

            dst = download_direct(url, dst_for_thumb, reporter, headers)
            remote = upload_to_drive(dst, remote_dir, reporter)
        else:
            local = run_ytdlp(job, tmp_dir, reporter)
            reporter.update("uploading", 74.0, "Uploading to Google Drive", force=True)
            remote = upload_to_drive(local, remote_dir, reporter)
        reporter.update("completed", 100.0, "Uploaded to Google Drive", force=True)
        print("REMOTE_PATH:%s" % remote, flush=True)
        return 0
    except Exception as e:
        msg = friendly_error(e)
        log("job failed: %s" % e)
        reporter.update("failed", 0.0, msg, force=True)
        return 1
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
