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
import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request

PROGRESS_RE = re.compile(r"\[download\]\s+(\d+(?:\.\d+)?)%")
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
        return ("YouTube blocked the cloud runner (bot check). Add cookies in "
                "Settings -> Cookies and retry, or download locally.")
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
        self.last_phase = ""
        self.last_progress = -1.0
        self.fail_count = 0

    def update(self, phase, progress, message, force=False):
        progress = round(max(0.0, min(100.0, float(progress))), 1)
        message = str(message or "")[:300]
        write_progress(self.progress_file, phase, progress, message)
        if not self.progress_url or self.fail_count >= 3:
            return
        now = time.time()
        terminal = phase in ("completed", "failed")
        phase_changed = phase != self.last_phase
        if not force and not terminal and not phase_changed and now - self.last_post < 1.5:
            return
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
            self.last_phase = phase
            self.last_progress = progress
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


def run_ytdlp(job, tmp_dir, reporter):
    ytdlp = os.environ.get("YTDLP_BIN", "yt-dlp")
    args = list(job.get("format_args") or [])
    audio_only = bool(job.get("is_audio_only")) or ("-x" in args) or ("--audio-format" in args)
    title = sanitize_name(job.get("title"), "audio" if audio_only else "video")
    label_quality = sanitize_quality(job.get("quality"))
    stem = title if (audio_only or not label_quality) else "%s %s" % (title, label_quality)
    out_template = os.path.join(tmp_dir, stem + ".%(ext)s")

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
        "--print", "after_move:filepath",
        "--print", "after_move:__HEIGHT__%(height)s",
        "-o", out_template,
    ]
    if shutil.which("deno"):
        cmd += ["--js-runtimes", "deno"]
    # GitHub runner IPs are often flagged by YouTube. The workflow routes traffic through
    # Cloudflare WARP and starts a PO token provider; force clients that work with both.
    host = (urllib.parse.urlparse(str(job.get("url") or "")).hostname or "").lower()
    is_youtube = host == "youtu.be" or host.endswith(".youtube.com") or host.endswith(".youtube-nocookie.com")
    if is_youtube and not any(str(a).startswith("youtube:") for a in args):
        cmd += ["--extractor-args", "youtube:player_client=web,mweb,tv,web_safari"]
    cookies = os.environ.get("COOKIES_FILE") or (job.get("cookies_file") or "")
    if cookies and os.path.exists(cookies):
        cmd += ["--cookies", cookies]
    cmd.append(job["url"])
    log("running yt-dlp: %s" % " ".join(cmd[:-1] + ["<url>"]))

    # Estimate how many download streams yt-dlp will fetch so the bar moves smoothly through
    # both the video and audio streams (instead of resetting to 0 for the second stream).
    selector = ""
    for i, token in enumerate(args):
        if token == "-f" and i + 1 < len(args):
            selector = str(args[i + 1])
            break
    parts = 1 if (audio_only or "+" not in selector) else 2
    part = 0
    last_raw_pct = -1.0

    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    out_paths = []
    heights = []
    tail = []
    try:
        for raw in proc.stdout:
            line = raw.rstrip("\r\n")
            stripped = line.strip()
            if stripped:
                tail.append(stripped)
                if len(tail) > 40:
                    tail.pop(0)
            m = PROGRESS_RE.search(line)
            if m:
                try:
                    pct = max(0.0, min(100.0, float(m.group(1))))
                except ValueError:
                    pct = 0.0
                if last_raw_pct >= 20.0 and pct + 5.0 < last_raw_pct and part + 1 < parts:
                    part += 1
                    last_raw_pct = -1.0
                last_raw_pct = max(last_raw_pct, pct)
                overall = ((part + pct / 100.0) / parts) * 68.0
                reporter.update("downloading", overall, "Downloading on cloud (yt-dlp)")
                continue
            if line.startswith("[Merger]") or line.startswith("[ExtractAudio]") or line.startswith("[VideoConvertor]") or line.startswith("[Metadata]") or line.startswith("[EmbedThumbnail]"):
                reporter.update("merging", 72.0, "Merging video + audio on cloud")
                continue
            if stripped.startswith("__HEIGHT__"):
                value = stripped[len("__HEIGHT__"):].strip()
                if value.isdigit():
                    heights.append(int(value))
                continue
            if stripped and not stripped.startswith("[") and os.path.isfile(stripped):
                out_paths.append(stripped)
        rc = proc.wait()
    except BaseException:
        try:
            proc.kill()
        except Exception:
            pass
        raise
    if rc != 0:
        raise RuntimeError("yt-dlp failed (exit %s): %s" % (rc, " | ".join(tail[-6:])))
    best = out_paths[-1] if out_paths else None
    if not best:
        # Fallback: newest non-part file in tmp_dir
        for name in os.listdir(tmp_dir):
            if name.endswith(".part") or name.endswith(".ytdl") or name.endswith(".temp"):
                continue
            p = os.path.join(tmp_dir, name)
            if os.path.isfile(p) and (best is None or os.path.getsize(p) > os.path.getsize(best)):
                best = p
    if not best:
        raise RuntimeError("yt-dlp finished but no output file was found")

    # Video files: "<title> <actual/label height>p.<ext>" (no video id or codec text).
    # Audio files already come out as "<title>.<mp3|m4a|opus>".
    if not audio_only:
        actual = heights[-1] if heights else 0
        actual_q = ("%dp" % actual) if 144 <= actual <= 8640 else ""
        final_q = actual_q or label_quality
        final_stem = title if not final_q else "%s %s" % (title, final_q)
        if final_stem != stem:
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
    reporter.update("uploading", 74.0, "Uploading to Google Drive")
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
                total = int(stats.get("totalBytes") or stats.get("bytes") or 0)
                done = int(stats.get("bytes") or 0)
                if total > 0:
                    pct = max(0.0, min(100.0, done * 100.0 / total))
                    reporter.update("uploading", 74.0 + pct * 0.26, "Uploading to Google Drive")
            if entry.get("level") == "error" and msg:
                last_error = msg
            elif entry.get("level") == "notice" and msg.startswith("Transferred:"):
                reporter.update("uploading", 99.0, "Finishing upload to Google Drive")
        rc = proc.wait()
    except BaseException:
        try:
            proc.kill()
        except Exception:
            pass
        raise
    if rc != 0:
        detail = last_error or " | ".join(tail[-3:])
        raise RuntimeError("rclone upload failed (exit %s): %s" % (rc, detail[:300]))
    return dest


def download_direct(url, dst_path_fn, reporter, headers, progress_start=2.0, progress_end=68.0):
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


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--job-json", help="Path to job JSON (default: stdin)")
    ap.add_argument("--progress-file", default="")
    args = ap.parse_args()

    if args.job_json:
        with open(args.job_json, "r") as f:
            job = json.load(f)
    else:
        job = json.load(sys.stdin)

    reporter = Reporter(args.progress_file, job.get("progress_url"), job.get("progress_key"))
    remote_dir = job.get("remote_dir") or "gdrive:TanaKosam"
    tmp_root = os.environ.get("TMP_ROOT") or None
    tmp_dir = tempfile.mkdtemp(prefix="tanakosam_job_", dir=tmp_root)
    reporter.update("starting", 1.0, "Starting cloud job", force=True)
    try:
        if job.get("is_direct"):
            url = job.get("url")
            if not url:
                raise RuntimeError("No direct media URL")
            reporter.update("downloading", 2.0, "Downloading file on cloud", force=True)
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
            reporter.update("downloading", 2.0, "Downloading thumbnail on cloud", force=True)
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
