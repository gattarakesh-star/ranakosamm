#!/usr/bin/env python3
"""Runs one cloud download job: download/merge with yt-dlp, upload to Google Drive with rclone.

Used both by the Oracle worker (cloud/worker.py) and the GitHub Actions workflow
(.github/workflows/cloud-download.yml). Needs: yt-dlp, ffmpeg, rclone, openssl.

Job JSON (passed with --job-json or stdin):
{
  "job_id": "...",
  "url": "https://...",
  "title": "Video title",
  "format_args": ["-f", "...", "--merge-output-format", "mp4"],
  "is_thumbnail": false,
  "thumbnail_url": "https://...",
  "is_direct": false,
  "direct_ext": "jpg",
  "remote_dir": "gdrive:TanaKosam"
}

Environment:
  RCLONE_CONFIG  path to the rclone config containing [gdrive] with the user's token
  YTDLP_BIN      yt-dlp executable (default: yt-dlp)
  RCLONE_BIN     rclone executable (default: rclone)
  COOKIES_FILE   optional Netscape cookies file passed to yt-dlp
  TMP_ROOT       optional directory for temporary files (default: system temp)
  JOB_TIMEOUT    optional overall timeout in seconds (default: 21000)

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
import urllib.request

PROGRESS_RE = re.compile(r"\[download\]\s+(\d+(?:\.\d+)?)%")
UA = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/126.0 Safari/537.36"
)


def log(msg):
    sys.stderr.write("[cloud] %s\n" % msg)
    sys.stderr.flush()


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


def sanitize_name(name, fallback="video"):
    name = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", (name or "").strip())
    name = re.sub(r"\s+", " ", name).strip(" .")
    return name[:120] or fallback


def run_ytdlp(job, tmp_dir, progress_file):
    ytdlp = os.environ.get("YTDLP_BIN", "yt-dlp")
    title = sanitize_name(job.get("title"), "video")
    out_template = os.path.join(tmp_dir, "%s_%%(id)s.%%(ext)s" % title)
    cmd = [ytdlp]
    cmd += list(job.get("format_args") or [])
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
        "-o", out_template,
    ]
    cookies = os.environ.get("COOKIES_FILE")
    if cookies and os.path.exists(cookies):
        cmd += ["--cookies", cookies]
    cmd.append(job["url"])
    log("running yt-dlp: %s" % " ".join(cmd[:-1] + ["<url>"]))
    proc = subprocess.Popen(
        cmd,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
        bufsize=1,
    )
    out_paths = []
    tail = []
    try:
        for raw in proc.stdout:
            line = raw.rstrip("\r\n")
            if line.strip():
                tail.append(line)
                if len(tail) > 40:
                    tail.pop(0)
            m = PROGRESS_RE.search(line)
            if m:
                try:
                    pct = float(m.group(1))
                except ValueError:
                    pct = 0.0
                # Download phase weighted to 0..70% of overall job progress.
                write_progress(progress_file, "downloading", min(70.0, pct * 0.7), "Downloading on cloud (yt-dlp)")
                continue
            if line.startswith("[Merger]") or line.startswith("[ExtractAudio]") or line.startswith("[VideoConvertor]"):
                write_progress(progress_file, "merging", 72.0, "Merging video + audio on cloud")
            if line and not line.startswith("[") and os.path.isfile(line.strip()):
                out_paths.append(line.strip())
        rc = proc.wait()
    except BaseException:
        try:
            proc.kill()
        except Exception:
            pass
        raise
    if rc != 0:
        raise RuntimeError("yt-dlp failed (exit %s): %s" % (rc, " | ".join(tail[-4:])))
    if out_paths:
        return out_paths[-1]
    # Fallback: newest non-part file in tmp_dir
    best = None
    for name in os.listdir(tmp_dir):
        if name.endswith(".part") or name.endswith(".ytdl") or name.endswith(".temp"):
            continue
        p = os.path.join(tmp_dir, name)
        if os.path.isfile(p) and (best is None or os.path.getsize(p) > os.path.getsize(best)):
            best = p
    if not best:
        raise RuntimeError("yt-dlp finished but no output file was found")
    return best


def upload_to_drive(local_path, remote_dir, progress_file):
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
                    write_progress(progress_file, "uploading", 70.0 + pct * 0.3, "Uploading to Google Drive")
            if entry.get("level") == "error" and msg:
                last_error = msg
            elif entry.get("level") == "notice" and msg.startswith("Transferred:"):
                write_progress(progress_file, "uploading", 99.0, "Finishing upload")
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

    remote_dir = job.get("remote_dir") or "gdrive:TanaKosam"
    tmp_root = os.environ.get("TMP_ROOT") or None
    tmp_dir = tempfile.mkdtemp(prefix="tanakosam_job_", dir=tmp_root)
    write_progress(args.progress_file, "starting", 1.0, "Starting cloud job")
    try:
        if job.get("is_direct"):
            url = job.get("url")
            if not url:
                raise RuntimeError("No direct media URL")
            write_progress(args.progress_file, "downloading", 15.0, "Downloading file on cloud")
            headers = {
                "User-Agent": UA,
                "Accept": "image/*,video/*,audio/*,*/*;q=0.8",
            }
            if "instagram" in url or "cdninstagram" in url or "fbcdn" in url:
                headers["Referer"] = "https://www.instagram.com/"
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=120) as resp:
                ctype = (resp.headers.get("Content-Type") or "").lower()
                disp = (resp.headers.get("Content-Disposition") or "").lower()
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
                dst = os.path.join(tmp_dir, "%s.%s" % (sanitize_name(job.get("title"), "download"), ext))
                total = resp.content_length or -1
                done = 0
                with open(dst, "wb") as f:
                    while True:
                        chunk = resp.read(128 * 1024)
                        if not chunk:
                            break
                        f.write(chunk)
                        done += len(chunk)
                        if total > 0:
                            pct = min(70.0, done * 70.0 / total)
                            write_progress(args.progress_file, "downloading", pct, "Downloading file on cloud")
            write_progress(args.progress_file, "uploading", 75.0, "Uploading to Google Drive")
            remote = upload_to_drive(dst, remote_dir, args.progress_file)
        elif job.get("is_thumbnail"):
            url = job.get("url") or job.get("thumbnail_url")
            if not url:
                raise RuntimeError("No thumbnail URL")
            write_progress(args.progress_file, "downloading", 20.0, "Downloading thumbnail on cloud")
            req = urllib.request.Request(url, headers={"User-Agent": UA, "Accept": "image/*,*/*;q=0.8"})
            low = url.split("?", 1)[0].split("#", 1)[0].lower()
            ext = "jpg"
            if low.endswith(".png"):
                ext = "png"
            elif low.endswith(".webp"):
                ext = "webp"
            dst = os.path.join(tmp_dir, "%s_thumbnail.%s" % (sanitize_name(job.get("title"), "thumbnail"), ext))
            with urllib.request.urlopen(req, timeout=60) as resp:
                ctype = (resp.headers.get("Content-Type") or "").lower()
                if "png" in ctype:
                    dst = os.path.splitext(dst)[0] + ".png"
                elif "webp" in ctype:
                    dst = os.path.splitext(dst)[0] + ".webp"
                with open(dst, "wb") as f:
                    shutil.copyfileobj(resp, f, 128 * 1024)
            write_progress(args.progress_file, "uploading", 75.0, "Uploading thumbnail to Google Drive")
            remote = upload_to_drive(dst, remote_dir, args.progress_file)
        else:
            local = run_ytdlp(job, tmp_dir, args.progress_file)
            write_progress(args.progress_file, "uploading", 70.0, "Uploading to Google Drive")
            remote = upload_to_drive(local, remote_dir, args.progress_file)
        write_progress(args.progress_file, "completed", 100.0, "Uploaded to Google Drive")
        print("REMOTE_PATH:%s" % remote, flush=True)
        return 0
    except Exception as e:
        log("job failed: %s" % e)
        write_progress(args.progress_file, "failed", 0.0, str(e)[:300])
        return 1
    finally:
        shutil.rmtree(tmp_dir, ignore_errors=True)


if __name__ == "__main__":
    sys.exit(main())
