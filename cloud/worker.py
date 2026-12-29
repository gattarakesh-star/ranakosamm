#!/usr/bin/env python3
"""Tana Kosam cloud worker (runs on the Oracle VM, Python 3 standard library only).

The app talks only to this worker:
  POST /api/jobs        {"url", "title", "format_args", "is_thumbnail", "thumbnail_url",
                         "drive_token", "size_hint_bytes"}
  GET  /api/jobs/<id>   -> {"status", "progress", "message", "route", "remote_path"}

Route decision:
  - small files (size_hint_bytes <= GH_MAX_FILE_BYTES) and thumbnails -> GitHub Actions
    (parallel runner on GitHub's servers; the user's Drive token is RSA+AES encrypted into the
    workflow_dispatch inputs and decrypted inside the runner with the repository secret).
  - big files or unknown size -> local Oracle queue (1-2 concurrent, limited by disk).

Environment:
  WORKER_API_KEY          required: shared secret the app sends as X-Api-Key
  HOST                    listen address, default 0.0.0.0 (use 127.0.0.1 on a phone)
  PORT                    default 8080
  GITHUB_TOKEN            fine-grained PAT with Actions:write on GITHUB_REPO (optional)
  GITHUB_REPO             e.g. gattarakesh-star/ranakosamm
  GH_WORKFLOW             default cloud-download.yml
  GH_REF                  default main
  GH_ENCRYPT_PUBLIC_KEY   path to the RSA public key PEM (private key lives in repo secret)
  GH_MAX_FILE_BYTES       default 8 GiB
  GH_ONLY                 set to 1 to send every job to GitHub Actions (no Oracle queue, no VM needed)
  LOCAL_CONCURRENCY       default 2
  REMOTE_DIR              default gdrive:TanaKosam
  CLOUD_JOB_PY            default cloud/cloud_job.py next to this file
  WORKER_WORK_DIR         default /var/tmp/tanakosam_worker
  YTDLP_BIN, RCLONE_BIN, COOKIES_FILE   passed through to cloud_job.py
"""
import base64
import hashlib
import hmac
import json
import os
import queue
import secrets
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))


def env(name, default=""):
    return os.environ.get(name, default).strip()


API_KEY = env("WORKER_API_KEY")
HOST = env("HOST", "0.0.0.0")
PORT = int(env("PORT", "8080"))
GITHUB_TOKEN = env("GITHUB_TOKEN")
GITHUB_REPO = env("GITHUB_REPO")
GH_WORKFLOW = env("GH_WORKFLOW", "cloud-download.yml")
GH_REF = env("GH_REF", "main")
GH_PUBLIC_KEY = env("GH_ENCRYPT_PUBLIC_KEY", "/opt/tanakosam/cloud_public.pem")
GH_MAX_FILE_BYTES = int(env("GH_MAX_FILE_BYTES", str(8 * 1024 ** 3)))
GH_ONLY = env("GH_ONLY", "").lower() in ("1", "true", "yes", "on")
LOCAL_CONCURRENCY = max(1, int(env("LOCAL_CONCURRENCY", "2")))
REMOTE_DIR = env("REMOTE_DIR", "gdrive:TanaKosam")
CLOUD_JOB_PY = env("CLOUD_JOB_PY", os.path.join(HERE, "cloud_job.py"))
WORK_DIR = env("WORKER_WORK_DIR", "/var/tmp/tanakosam_worker")
GH_ENABLED = bool(GITHUB_TOKEN and GITHUB_REPO and os.path.isfile(GH_PUBLIC_KEY))

LOCK = threading.Lock()
JOBS = {}
TOKENS = {}
LOCAL_QUEUE = queue.Queue()
LAST_PRUNE = 0.0


def log(msg):
    sys.stderr.write("[worker %s] %s\n" % (time.strftime("%H:%M:%S"), msg))
    sys.stderr.flush()


def public_job(job):
    return {
        "job_id": job["id"],
        "status": job["status"],
        "progress": job.get("progress", 0.0),
        "message": job.get("message", ""),
        "route": job.get("route", ""),
        "remote_path": job.get("remote_path", ""),
    }


def update_job(job_id, **fields):
    with LOCK:
        job = JOBS.get(job_id)
        if not job:
            return
        job.update(fields)


def prune_jobs():
    global LAST_PRUNE
    now = time.time()
    if now - LAST_PRUNE < 600:
        return
    LAST_PRUNE = now
    with LOCK:
        dead = [
            jid for jid, j in JOBS.items()
            if j["status"] in ("completed", "failed") and now - j.get("created", now) > 24 * 3600
        ]
        for jid in dead:
            JOBS.pop(jid, None)
            TOKENS.pop(jid, None)


# --------------------------------------------------------------------------- local (Oracle) jobs

def run_local_job(job_id):
    with LOCK:
        job = JOBS.get(job_id)
        token = TOKENS.get(job_id)
    if not job or not token:
        return
    os.makedirs(WORK_DIR, exist_ok=True)
    workdir = tempfile.mkdtemp(prefix="job_", dir=WORK_DIR)
    conf = os.path.join(workdir, "rclone.conf")
    jobjson = os.path.join(workdir, "job.json")
    progfile = os.path.join(workdir, "progress.json")
    try:
        with open(conf, "w") as f:
            f.write("[gdrive]\ntype = drive\nscope = drive\ntoken = %s\n" % token)
        os.chmod(conf, 0o600)
        payload = {
            "job_id": job_id,
            "url": job["url"] if not job.get("is_thumbnail") else (job.get("thumbnail_url") or job.get("url")),
            "title": job.get("title") or "",
            "quality": job.get("quality") or "",
            "is_audio_only": bool(job.get("audio_only")),
            "format_args": job.get("format_args") or [],
            "is_thumbnail": bool(job.get("is_thumbnail")),
            "thumbnail_url": job.get("thumbnail_url") or "",
            "remote_dir": REMOTE_DIR,
        }
        cookies = job.get("cookies") or ""
        if cookies:
            cpath = os.path.join(workdir, "cookies.txt")
            with open(cpath, "w") as f:
                f.write(cookies if cookies.endswith("\n") else cookies + "\n")
            os.chmod(cpath, 0o600)
            payload["cookies_file"] = cpath
        with open(jobjson, "w") as f:
            json.dump(payload, f)
        os.chmod(jobjson, 0o600)

        update_job(job_id, status="downloading", progress=2.0, message="Starting on Oracle cloud")
        e = dict(os.environ)
        e["RCLONE_CONFIG"] = conf
        e["PYTHONUNBUFFERED"] = "1"
        proc = subprocess.Popen(
            [sys.executable, CLOUD_JOB_PY, "--job-json", jobjson, "--progress-file", progfile],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            bufsize=1,
            env=e,
        )
        out_lines = []

        def reader():
            try:
                for raw in proc.stdout:
                    line = raw.rstrip("\r\n")
                    if line.strip():
                        out_lines.append(line)
                        if len(out_lines) > 60:
                            out_lines.pop(0)
            except Exception:
                pass

        rt = threading.Thread(target=reader, daemon=True)
        rt.start()
        last_prog_mtime = 0.0
        while proc.poll() is None:
            try:
                mt = os.path.getmtime(progfile)
                if mt != last_prog_mtime:
                    last_prog_mtime = mt
                    with open(progfile, "r") as f:
                        p = json.load(f)
                    phase = p.get("phase") or ""
                    status = "downloading"
                    if phase in ("uploading",):
                        status = "uploading"
                    elif phase in ("merging",):
                        status = "downloading"
                    update_job(
                        job_id,
                        status=status,
                        progress=float(p.get("progress") or 0.0),
                        message=str(p.get("message") or ""),
                    )
            except Exception:
                pass
            time.sleep(1.0)
        rc = proc.wait()
        rt.join(timeout=2)
        if rc == 0:
            remote = ""
            for line in out_lines:
                if line.startswith("REMOTE_PATH:"):
                    remote = line[len("REMOTE_PATH:"):].strip()
            update_job(
                job_id,
                status="completed",
                progress=100.0,
                message="Uploaded to Google Drive",
                remote_path=remote or REMOTE_DIR,
            )
        else:
            detail = ""
            try:
                with open(progfile, "r") as f:
                    p = json.load(f)
                    if p.get("phase") == "failed":
                        detail = str(p.get("message") or "")
            except Exception:
                pass
            if not detail:
                interesting = [l for l in out_lines if "ERROR" in l or "error" in l.lower()]
                detail = (interesting[-1] if interesting else (out_lines[-1] if out_lines else "Cloud job failed"))
            update_job(job_id, status="failed", progress=0.0, message=detail[:300])
    except Exception as ex:
        update_job(job_id, status="failed", progress=0.0, message=("Worker error: %s" % ex)[:300])
    finally:
        shutil.rmtree(workdir, ignore_errors=True)
        with LOCK:
            TOKENS.pop(job_id, None)


def local_worker_loop():
    while True:
        job_id = LOCAL_QUEUE.get()
        try:
            run_local_job(job_id)
        except Exception as ex:
            log("local job crash: %s" % ex)


# --------------------------------------------------------------------------- GitHub Actions jobs

def github_api(method, path, body=None, timeout=40):
    url = "https://api.github.com" + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Authorization", "Bearer " + GITHUB_TOKEN)
    req.add_header("Accept", "application/vnd.github+json")
    req.add_header("X-GitHub-Api-Version", "2022-11-28")
    req.add_header("User-Agent", "TanaKosamWorker")
    if data is not None:
        req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read()
            return resp.status, (json.loads(raw.decode("utf-8")) if raw else None)
    except urllib.error.HTTPError as err:
        raw = err.read()
        try:
            parsed = json.loads(raw.decode("utf-8")) if raw else None
        except Exception:
            parsed = None
        return err.code, parsed


def _der_tlv(data, pos):
    """Read one DER TLV; returns (tag, value_bytes, next_pos). Minimal parser for RSA public keys."""
    tag = data[pos]
    pos += 1
    ln = data[pos]
    pos += 1
    if ln & 0x80:
        nbytes = ln & 0x7F
        ln = int.from_bytes(data[pos:pos + nbytes], "big")
        pos += nbytes
    return tag, data[pos:pos + ln], pos + ln


def parse_rsa_public_key(pem_text):
    """Extract (modulus, exponent) from a PEM SubjectPublicKeyInfo (BEGIN PUBLIC KEY)."""
    body = "".join(
        line.strip() for line in pem_text.splitlines()
        if line.strip() and not line.strip().startswith("-----")
    )
    der = base64.b64decode(body)
    tag, seq, _ = _der_tlv(der, 0)
    if tag != 0x30:
        raise ValueError("not an RSA public key (outer sequence)")
    tag, _alg, pos = _der_tlv(seq, 0)
    tag, bitstr, _ = _der_tlv(seq, pos)
    if tag != 0x03 or not bitstr or bitstr[0] != 0:
        raise ValueError("not an RSA public key (bit string)")
    tag, rseq, _ = _der_tlv(bitstr[1:], 0)
    if tag != 0x30:
        raise ValueError("not an RSA public key (inner sequence)")
    tag, nbytes, pos = _der_tlv(rseq, 0)
    if tag != 0x02:
        raise ValueError("not an RSA public key (modulus)")
    tag, ebytes, _ = _der_tlv(rseq, pos)
    if tag != 0x02:
        raise ValueError("not an RSA public key (exponent)")
    return int.from_bytes(nbytes, "big"), int.from_bytes(ebytes, "big")


def _mgf1_sha256(seed, length):
    out = bytearray()
    counter = 0
    while len(out) < length:
        out += hashlib.sha256(seed + counter.to_bytes(4, "big")).digest()
        counter += 1
    return bytes(out[:length])


def rsa_oaep_sha256_encrypt(pub_pem, message):
    """Pure-stdlib RSAES-OAEP encryption with SHA-256/MGF1-SHA256 (matches openssl pkeyutl)."""
    n, e = parse_rsa_public_key(pub_pem)
    k = (n.bit_length() + 7) // 8
    hlen = 32
    if len(message) > k - 2 * hlen - 2:
        raise ValueError("message too long for RSA key")
    lhash = hashlib.sha256(b"").digest()
    ps = b"\x00" * (k - len(message) - 2 * hlen - 2)
    db = lhash + ps + b"\x01" + message
    seed = secrets.token_bytes(hlen)
    db_mask = _mgf1_sha256(seed, k - hlen - 1)
    masked_db = bytes(a ^ b for a, b in zip(db, db_mask))
    seed_mask = _mgf1_sha256(masked_db, hlen)
    masked_seed = bytes(a ^ b for a, b in zip(seed, seed_mask))
    em = b"\x00" + masked_seed + masked_db
    c = pow(int.from_bytes(em, "big"), e, n)
    return c.to_bytes(k, "big")


def encrypt_for_workflow(token_json):
    """Hybrid encryption (pure stdlib, no openssl needed on the worker).

    - random 32-byte key + 16-byte nonce per job;
    - token encrypted with SHA-256-CTR keystream, authenticated with HMAC-SHA256;
    - "keyhex:noncehex" encrypted with RSA-OAEP-SHA256 using the repo public key.
    The GitHub workflow decrypts the key with the private key secret and verifies the HMAC.
    """
    with open(GH_PUBLIC_KEY, "r") as f:
        pub_pem = f.read()
    key_hex = secrets.token_hex(32)
    iv_hex = secrets.token_hex(16)
    master = bytes.fromhex(key_hex)
    iv = bytes.fromhex(iv_hex)
    enc_key = hashlib.sha256(master + b"enc").digest()
    mac_key = hashlib.sha256(master + b"mac").digest()
    data = token_json.encode("utf-8")
    stream = bytearray()
    counter = 0
    while len(stream) < len(data):
        stream += hashlib.sha256(enc_key + iv + counter.to_bytes(4, "big")).digest()
        counter += 1
    ct = bytes(a ^ b for a, b in zip(data, stream))
    tag = hmac.new(mac_key, iv + ct, hashlib.sha256).digest()
    key_material = ("%s:%s" % (key_hex, iv_hex)).encode("ascii")
    rsa_ct = rsa_oaep_sha256_encrypt(pub_pem, key_material)
    return base64.b64encode(rsa_ct).decode("ascii"), base64.b64encode(iv + ct + tag).decode("ascii")


def run_github_job(job_id, body, token_json):
    try:
        update_job(job_id, status="queued", progress=5.0, message="Sending job to GitHub cloud")
        token_obj = json.loads(token_json)
        format_args = body.get("format_args") or []
        payload_json = json.dumps({
            "token": token_obj,
            "client_id": str(body.get("drive_client_id") or ""),
            "client_secret": str(body.get("drive_client_secret") or ""),
            "quality": str(body.get("quality") or ""),
            "audio_only": bool(body.get("audio_only")) or ("-x" in format_args),
            "cookies": str(body.get("cookies") or ""),
            "progress_url": "",
            "progress_key": "",
        })
        enc_key, enc_token = encrypt_for_workflow(payload_json)
        inputs = {
            "job_id": job_id,
            "url": str(body.get("url") or body.get("thumbnail_url") or ""),
            "title": str(body.get("title") or "")[:200],
            "format_args_b64": base64.b64encode(json.dumps(format_args).encode("utf-8")).decode("ascii"),
            "is_thumbnail": "true" if body.get("is_thumbnail") else "false",
            "thumbnail_url": str(body.get("thumbnail_url") or ""),
            "enc_key": enc_key,
            "enc_token": enc_token,
        }
        status, resp = github_api(
            "POST",
            "/repos/%s/actions/workflows/%s/dispatches" % (GITHUB_REPO, GH_WORKFLOW),
            {"ref": GH_REF, "inputs": inputs},
        )
        if status not in (200, 201, 204):
            msg = ""
            if isinstance(resp, dict):
                msg = str(resp.get("message") or "")
            update_job(job_id, status="failed", progress=0.0, message="GitHub dispatch failed (%s) %s" % (status, msg))
            return
        update_job(job_id, status="queued", progress=10.0, message="Waiting for GitHub runner")
        wanted = "Cloud " + job_id
        deadline = time.time() + 6 * 3600
        while time.time() < deadline:
            time.sleep(6)
            st, runs = github_api(
                "GET",
                "/repos/%s/actions/workflows/%s/runs?event=workflow_dispatch&per_page=50"
                % (GITHUB_REPO, GH_WORKFLOW),
            )
            if st != 200 or not isinstance(runs, dict):
                continue
            run = None
            for r in runs.get("workflow_runs") or []:
                if r.get("display_title") == wanted:
                    run = r
                    break
            if run is None:
                continue
            rstatus = run.get("status")
            conclusion = run.get("conclusion")
            if rstatus in ("queued", "waiting", "pending", "requested"):
                update_job(job_id, status="queued", progress=15.0, message="Waiting for GitHub runner")
            elif rstatus == "in_progress":
                update_job(
                    job_id,
                    status="downloading",
                    progress=45.0,
                    message="Downloading & uploading on GitHub cloud",
                )
            elif rstatus == "completed":
                if conclusion == "success":
                    update_job(
                        job_id,
                        status="completed",
                        progress=100.0,
                        message="Uploaded to Google Drive",
                        remote_path="Google Drive: TanaKosam",
                    )
                else:
                    update_job(
                        job_id,
                        status="failed",
                        progress=0.0,
                        message="GitHub cloud job failed (%s)" % (conclusion or "unknown"),
                    )
                return
        update_job(job_id, status="failed", progress=0.0, message="GitHub cloud job timed out")
    except Exception as ex:
        update_job(job_id, status="failed", progress=0.0, message=("GitHub relay error: %s" % ex)[:300])
    finally:
        with LOCK:
            TOKENS.pop(job_id, None)


# --------------------------------------------------------------------------- HTTP API

class Handler(BaseHTTPRequestHandler):
    server_version = "TanaKosamWorker/1.0"

    def log_message(self, fmt, *args):
        sys.stderr.write("[http] %s\n" % (fmt % args))

    def _send(self, code, obj):
        raw = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _authorized(self):
        if not API_KEY:
            self._send(503, {"error": "worker not configured (WORKER_API_KEY missing)"})
            return False
        if self.headers.get("X-Api-Key", "") != API_KEY:
            self._send(401, {"error": "invalid invite key"})
            return False
        return True

    def do_GET(self):
        if self.path == "/health":
            self._send(200, {
                "ok": True,
                "github": GH_ENABLED,
                "gh_only": GH_ONLY,
                "local_concurrency": LOCAL_CONCURRENCY,
            })
            return
        if self.path.startswith("/api/jobs/"):
            if not self._authorized():
                return
            job_id = self.path.split("/api/jobs/", 1)[1].split("?", 1)[0]
            with LOCK:
                job = JOBS.get(job_id)
                if not job:
                    self._send(404, {"error": "job not found"})
                    return
                self._send(200, public_job(job))
            return
        self._send(404, {"error": "not found"})

    def do_POST(self):
        if self.path != "/api/jobs":
            self._send(404, {"error": "not found"})
            return
        if not self._authorized():
            return
        try:
            length = int(self.headers.get("Content-Length", "0"))
            if length <= 0 or length > 512 * 1024:
                self._send(400, {"error": "invalid body size"})
                return
            body = json.loads(self.rfile.read(length).decode("utf-8"))
        except Exception:
            self._send(400, {"error": "invalid JSON"})
            return

        url = str(body.get("url") or body.get("thumbnail_url") or "").strip()
        if not url.startswith(("http://", "https://")):
            self._send(400, {"error": "url is required"})
            return
        raw_token = body.get("drive_token")
        if isinstance(raw_token, dict):
            token_obj = raw_token
        else:
            try:
                token_obj = json.loads(str(raw_token or ""))
            except Exception:
                token_obj = None
        if not isinstance(token_obj, dict) or not (token_obj.get("access_token") or token_obj.get("refresh_token")):
            self._send(400, {"error": "drive_token (rclone token JSON) is required"})
            return
        token_json = json.dumps(token_obj)
        format_args = body.get("format_args") or []
        if not isinstance(format_args, list) or len(format_args) > 40:
            self._send(400, {"error": "invalid format_args"})
            return
        format_args = [str(a)[:500] for a in format_args]
        is_thumbnail = bool(body.get("is_thumbnail")) or bool(body.get("format_id") == "thumbnail" and not format_args)
        try:
            size_hint = int(body.get("size_hint_bytes") or 0)
        except Exception:
            size_hint = 0

        if GH_ONLY and not GH_ENABLED:
            self._send(503, {"error": "GitHub cloud is not configured on this worker"})
            return

        prune_jobs()
        job_id = secrets.token_hex(8)
        use_github = GH_ENABLED and (
            GH_ONLY or is_thumbnail or (0 < size_hint <= GH_MAX_FILE_BYTES)
        )
        route = "github" if use_github else "oracle"
        with LOCK:
            JOBS[job_id] = {
                "id": job_id,
                "url": url,
                "title": str(body.get("title") or "")[:200],
                "thumbnail_url": str(body.get("thumbnail_url") or ""),
                "format_args": format_args,
                "is_thumbnail": is_thumbnail,
                "quality": str(body.get("quality") or ""),
                "audio_only": bool(body.get("audio_only")) or ("-x" in format_args),
                "cookies": str(body.get("cookies") or ""),
                "status": "queued",
                "progress": 0.0,
                "message": "Queued",
                "route": route,
                "remote_path": "",
                "created": time.time(),
            }
            TOKENS[job_id] = token_json
        log("new job %s route=%s size_hint=%s thumbnail=%s" % (job_id, route, size_hint, is_thumbnail))
        if use_github:
            t = threading.Thread(target=run_github_job, args=(job_id, body, token_json), daemon=True)
            t.start()
        else:
            update_job(job_id, message="Queued on Oracle cloud")
            LOCAL_QUEUE.put(job_id)
        self._send(200, {"job_id": job_id, "route": route})


def main():
    if not API_KEY:
        log("WARNING: WORKER_API_KEY is not set; all API calls will be refused")
    os.makedirs(WORK_DIR, exist_ok=True)
    for _ in range(LOCAL_CONCURRENCY):
        threading.Thread(target=local_worker_loop, daemon=True).start()
    log("listening on %s:%d github=%s gh_only=%s local_concurrency=%d max_gh_bytes=%d" % (
        HOST, PORT, GH_ENABLED, GH_ONLY, LOCAL_CONCURRENCY, GH_MAX_FILE_BYTES))
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    server.daemon_threads = True
    server.serve_forever()


if __name__ == "__main__":
    main()
