/**
 * Tana Kosam Cloudflare Worker relay.
 *
 * The Android app calls this Worker with a tiny JSON request (X-Api-Key header). The Worker
 * encrypts the user's Google Drive token with the repository public key, triggers the
 * GitHub Actions workflow `.github/workflows/cloud-download.yml` in
 * gattarakesh-star/tanakosamm, and reports the workflow run status back to the app.
 *
 * The actual download/merge/upload runs on GitHub's runner, so the phone only spends a few
 * kilobytes of mobile data. Secrets (GITHUB_TOKEN, WORKER_API_KEY) live in Worker bindings,
 * never in the APK.
 */

const GH_PUBLIC_KEY_PEM = `-----BEGIN PUBLIC KEY-----
MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAkDrxYGF8k2Zc9WmY1m1q
rQvhxqvBt4SC8gurhyn/z1EJOb8Nto2SOiSNsFxXM6R70c24ca74UjaOEnhRxoMC
OzLDkSKNXMOdurzFS26wkzlgSQjLbWHZKBo8maXGddT2P8XaRxsOuhSmPtiTeBQP
3Ru+OoMjyvqnJmLgCadEV+09RgZOsZ3Ir04CCFjwDWdZt9/048YQVU83G6RR0V9W
jMJ+ZO7eJonbh7NLIIw745WnPN7TAvyWS7jg/g9jb+rI5cHlvEf/H9V8q0Sl98PS
3GuWfZA1ob5uIg6IjlXgQ8XeODfRL1M+ahDz++fjB1esr6+jObhs04tjplwyMVHR
SQIDAQAB
-----END PUBLIC KEY-----`;

const MAX_CLOUD_BYTES = 10n * 1024n * 1024n * 1024n;
const DEFAULT_REPO = "gattarakesh-star/tanakosamm";
const DEFAULT_WORKFLOW = "cloud-download.yml";
const DEFAULT_REF = "main";
const REMOTE_DIR = "gdrive:TanaKosam";
const MAX_COOKIES_CHARS = 30000;

function jsonResponse(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

function textBytes(s) {
  return new TextEncoder().encode(s);
}

function concatBytes(...arrays) {
  let total = 0;
  for (const a of arrays) total += a.length;
  const out = new Uint8Array(total);
  let offset = 0;
  for (const a of arrays) {
    out.set(a, offset);
    offset += a.length;
  }
  return out;
}

function b64FromBytes(bytes) {
  let binary = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    binary += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(binary);
}

function bytesFromB64(b64) {
  const binary = atob(b64);
  const out = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) out[i] = binary.charCodeAt(i);
  return out;
}

function bytesToHex(bytes) {
  let out = "";
  for (let i = 0; i < bytes.length; i++) out += bytes[i].toString(16).padStart(2, "0");
  return out;
}

function clampCookies(raw) {
  const clean = String(raw || "").replace(/\r\n?/g, "\n").trim();
  if (!clean) return "";
  if (clean.length <= MAX_COOKIES_CHARS) return clean + "\n";
  let out = "";
  for (const line of clean.split("\n")) {
    if (out.length + line.length + 1 > MAX_COOKIES_CHARS) break;
    out += line + "\n";
  }
  return out;
}

async function progressKeyFor(env, jobId) {
  const mac = await hmacSha256(
    textBytes(String(env.WORKER_API_KEY || "")),
    textBytes(`progress:${jobId}`)
  );
  return bytesToHex(mac);
}

function progressStub(env, jobId) {
  if (!env.PROGRESS_DO) return null;
  try {
    const id = env.PROGRESS_DO.idFromName(`job:${jobId}`);
    return env.PROGRESS_DO.get(id);
  } catch (e) {
    return null;
  }
}

async function putProgress(env, jobId, entry) {
  const stub = progressStub(env, jobId);
  if (!stub) return;
  try {
    await stub.fetch("https://progress.internal/put", {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(entry),
    });
  } catch (e) {
    // Live progress is best-effort; the GitHub run status still drives completion.
  }
}

async function getProgress(env, jobId) {
  const stub = progressStub(env, jobId);
  if (!stub) return null;
  try {
    const res = await stub.fetch("https://progress.internal/get");
    if (!res.ok) return null;
    const obj = await res.json();
    return obj && typeof obj === "object" ? obj : null;
  } catch (e) {
    return null;
  }
}

async function sha256(bytes) {
  return new Uint8Array(await crypto.subtle.digest("SHA-256", bytes));
}

async function hmacSha256(keyBytes, dataBytes) {
  const key = await crypto.subtle.importKey(
    "raw",
    keyBytes,
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"]
  );
  return new Uint8Array(await crypto.subtle.sign("HMAC", key, dataBytes));
}

/**
 * Matches cloud/worker.py encrypt_for_workflow() and the workflow's decryption code:
 * SHA-256-CTR keystream + HMAC-SHA256 tag, with the random key/nonce RSA-OAEP-SHA256
 * encrypted using the repository public key.
 */
async function encryptForWorkflow(tokenJson) {
  const master = crypto.getRandomValues(new Uint8Array(32));
  const iv = crypto.getRandomValues(new Uint8Array(16));
  const encKey = await sha256(concatBytes(master, textBytes("enc")));
  const macKey = await sha256(concatBytes(master, textBytes("mac")));
  const data = textBytes(tokenJson);

  const blockCount = Math.ceil(data.length / 32);
  const counterBlocks = [];
  for (let i = 0; i < blockCount; i++) {
    const ctr = new Uint8Array(4);
    new DataView(ctr.buffer).setUint32(0, i, false);
    counterBlocks.push(sha256(concatBytes(encKey, iv, ctr)));
  }
  const blocks = await Promise.all(counterBlocks);
  const ct = new Uint8Array(data.length);
  for (let i = 0; i < data.length; i++) {
    ct[i] = data[i] ^ blocks[i >> 5][i & 31];
  }
  const tag = await hmacSha256(macKey, concatBytes(iv, ct));
  const encToken = b64FromBytes(concatBytes(iv, ct, tag));

  const keyBody = GH_PUBLIC_KEY_PEM
    .replace(/-----[^-]+-----/g, "")
    .replace(/\s+/g, "");
  const spki = bytesFromB64(keyBody);
  const rsaKey = await crypto.subtle.importKey(
    "spki",
    spki,
    { name: "RSA-OAEP", hash: "SHA-256" },
    false,
    ["encrypt"]
  );
  const keyMaterial = textBytes(`${bytesToHex(master)}:${bytesToHex(iv)}`);
  const rsaCipher = new Uint8Array(
    await crypto.subtle.encrypt({ name: "RSA-OAEP" }, rsaKey, keyMaterial)
  );
  return { encKey: b64FromBytes(rsaCipher), encToken };
}

function safeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

function routeConfig(env) {
  return {
    repo: env.GITHUB_REPO || DEFAULT_REPO,
    workflow: env.GH_WORKFLOW || DEFAULT_WORKFLOW,
    ref: env.GH_REF || DEFAULT_REF,
  };
}

async function githubApi(env, method, path, body) {
  const headers = {
    Authorization: `Bearer ${env.GITHUB_TOKEN}`,
    Accept: "application/vnd.github+json",
    "X-GitHub-Api-Version": "2022-11-28",
    "User-Agent": "TanaKosamCloudflareWorker",
  };
  if (body !== undefined) headers["Content-Type"] = "application/json";
  const res = await fetch(`https://api.github.com${path}`, {
    method,
    headers,
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let data = null;
  if (text) {
    try {
      data = JSON.parse(text);
    } catch {
      data = text;
    }
  }
  return { status: res.status, data };
}

function parseJobId(value) {
  const m = /^([a-z0-9]+)-([a-f0-9]{16})$/.exec(value || "");
  if (!m) return null;
  const created = parseInt(m[1], 36);
  if (!Number.isFinite(created) || created <= 0) return null;
  return { id: value, created };
}

async function handleSubmit(request, env) {
  let body;
  try {
    body = await request.json();
  } catch {
    return jsonResponse({ error: "invalid JSON" }, 400);
  }
  if (!body || typeof body !== "object") return jsonResponse({ error: "invalid body" }, 400);

  const isDirect = Boolean(body.is_direct);
  const isThumbnail = Boolean(body.is_thumbnail) ||
    (body.format_id === "thumbnail" && (!Array.isArray(body.format_args) || body.format_args.length === 0));
  const url = String(body.url || (isThumbnail ? body.thumbnail_url : "") || "").trim();
  if (!/^https?:\/\//i.test(url)) return jsonResponse({ error: "url is required" }, 400);

  let tokenObj = body.drive_token;
  if (typeof tokenObj === "string") {
    try {
      tokenObj = JSON.parse(tokenObj);
    } catch {
      tokenObj = null;
    }
  }
  if (!tokenObj || typeof tokenObj !== "object" ||
      (!tokenObj.access_token && !tokenObj.refresh_token)) {
    return jsonResponse({ error: "Google Drive account is not connected" }, 400);
  }
  const clientId = String(body.drive_client_id || "").slice(0, 300);
  const clientSecret = String(body.drive_client_secret || "").slice(0, 300);
  const tokenJson = JSON.stringify({
    token: tokenObj,
    client_id: clientId,
    client_secret: clientSecret,
  });

  let formatArgs = Array.isArray(body.format_args) ? body.format_args : [];
  if (formatArgs.length > 40) formatArgs = formatArgs.slice(0, 40);
  formatArgs = formatArgs.map((a) => String(a).slice(0, 500));
  const quality = /^\d{3,4}p$/.test(String(body.quality || "").trim().toLowerCase())
    ? String(body.quality).trim().toLowerCase()
    : "";
  const audioOnly = Boolean(body.audio_only) || formatArgs.includes("-x");
  const cookies = clampCookies(body.cookies || body.drive_cookies || "");

  let sizeHint = 0n;
  try {
    const n = BigInt(Math.trunc(Number(body.size_hint_bytes || 0)));
    if (n > 0n) sizeHint = n;
  } catch {
    sizeHint = 0n;
  }
  if (!isThumbnail && sizeHint > MAX_CLOUD_BYTES) {
    return jsonResponse(
      { error: "File is over 10 GB; GitHub cloud cannot handle it.", code: "too_large" },
      413
    );
  }

  if (!env.GITHUB_TOKEN) {
    return jsonResponse({ error: "Cloud worker is not configured (GitHub token missing)" }, 503);
  }

  const jobId = `${Date.now().toString(36)}-${bytesToHex(crypto.getRandomValues(new Uint8Array(8)))}`;
  const directExt = String(body.direct_ext || "").trim().toLowerCase().replace(/[^a-z0-9]/g, "").slice(0, 8);
  const origin = new URL(request.url).origin;
  const progressUrl = `${origin}/api/jobs/${jobId}/progress`;
  const progressKey = await progressKeyFor(env, jobId);
  const runnerPayload = JSON.stringify({
    token: tokenObj,
    client_id: clientId,
    client_secret: clientSecret,
    quality: quality,
    audio_only: audioOnly,
    cookies: cookies,
    progress_url: progressUrl,
    progress_key: progressKey,
  });
  let encrypted;
  try {
    encrypted = await encryptForWorkflow(runnerPayload);
  } catch (e) {
    return jsonResponse({ error: "Cloud encryption failed" }, 500);
  }
  await putProgress(env, jobId, {
    phase: "queued",
    progress: 5.0,
    message: "Sending job to GitHub cloud",
  });

  const inputs = {
    job_id: jobId,
    url: url,
    title: String(body.title || "").slice(0, 200),
    format_args_b64: b64FromBytes(textBytes(JSON.stringify(formatArgs))),
    is_thumbnail: isThumbnail ? "true" : "false",
    thumbnail_url: String(body.thumbnail_url || ""),
    enc_key: encrypted.encKey,
    enc_token: encrypted.encToken,
    is_direct: isDirect ? "true" : "false",
    direct_ext: directExt,
  };

  const { repo, workflow, ref } = routeConfig(env);
  const dispatch = await githubApi(
    env,
    "POST",
    `/repos/${repo}/actions/workflows/${workflow}/dispatches`,
    { ref, inputs }
  );
  if (![200, 201, 204].includes(dispatch.status)) {
    const detail = dispatch.data && typeof dispatch.data === "object"
      ? String(dispatch.data.message || "")
      : "";
    return jsonResponse(
      { error: `GitHub dispatch failed (${dispatch.status})${detail ? ": " + detail : ""}` },
      502
    );
  }
  return jsonResponse({ job_id: jobId, route: "github" });
}

async function findRun(env, jobId) {
  const { repo, workflow } = routeConfig(env);
  const res = await githubApi(
    env,
    "GET",
    `/repos/${repo}/actions/workflows/${workflow}/runs?event=workflow_dispatch&per_page=50`
  );
  if (res.status !== 200 || !res.data || !Array.isArray(res.data.workflow_runs)) return null;
  const wanted = `Cloud ${jobId}`;
  return res.data.workflow_runs.find((r) => r && r.display_title === wanted) || null;
}

async function failureDetail(env, runId, conclusion) {
  try {
    const res = await githubApi(env, "GET", `/repos/${routeConfig(env).repo}/actions/runs/${runId}/jobs`);
    if (res.status === 200 && res.data && Array.isArray(res.data.jobs)) {
      for (const job of res.data.jobs) {
        if (job && job.conclusion && job.conclusion !== "success") {
          const step = (job.steps || []).find((st) => st && st.conclusion && st.conclusion !== "success" && st.conclusion !== "skipped");
          if (step && step.name) return `Cloud runner failed at: ${step.name}`;
        }
      }
    }
  } catch (e) {
    // ignore lookup errors
  }
  return `GitHub cloud job failed (${conclusion || "unknown"})`;
}

async function handleStatus(jobId, env) {
  const parsed = parseJobId(jobId);
  if (!parsed) return jsonResponse({ error: "job not found" }, 404);
  if (!env.GITHUB_TOKEN) {
    return jsonResponse({ error: "Cloud worker is not configured (GitHub token missing)" }, 503);
  }

  const live = await getProgress(env, jobId);
  if (live) {
    const phase = String(live.phase || "");
    if (phase === "completed") {
      return jsonResponse({
        job_id: jobId,
        status: "completed",
        progress: 100.0,
        message: String(live.message || "Uploaded to Google Drive"),
        route: "github",
        remote_path: String(live.remote_path || REMOTE_DIR),
      });
    }
    if (phase === "failed") {
      return jsonResponse({
        job_id: jobId,
        status: "failed",
        progress: 0.0,
        message: String(live.message || "Cloud job failed"),
        route: "github",
        remote_path: "",
      });
    }
    if (["starting", "downloading", "merging", "uploading"].includes(phase)) {
      const liveAge = Date.now() - Number(live.updated || 0);
      if (liveAge >= 0 && liveAge < 90000) {
        const uploading = phase === "uploading";
        const rawProgress = Number(live.progress);
        const floor = uploading ? 74.0 : 15.0;
        const progress = Math.min(99.0, Math.max(floor, Number.isFinite(rawProgress) ? rawProgress : floor));
        return jsonResponse({
          job_id: jobId,
          status: uploading ? "uploading" : "downloading",
          progress: progress,
          message: String(live.message || (uploading ? "Uploading to Google Drive" : "Working on GitHub cloud")),
          route: "github",
          remote_path: "",
        });
      }
    }
  }

  let run = null;
  try {
    run = await findRun(env, jobId);
  } catch {
    run = null;
  }
  if (!run) {
    const age = Date.now() - parsed.created;
    if (age >= 0 && age < 15 * 60 * 1000) {
      return jsonResponse({
        job_id: jobId,
        status: "queued",
        progress: 10.0,
        message: "Waiting for GitHub runner",
        route: "github",
        remote_path: "",
      });
    }
    return jsonResponse({ error: "job not found" }, 404);
  }

  const status = String(run.status || "");
  const conclusion = run.conclusion ? String(run.conclusion) : "";
  if (status === "completed") {
    if (conclusion === "success") {
      return jsonResponse({
        job_id: jobId,
        status: "completed",
        progress: 100.0,
        message: "Uploaded to Google Drive",
        route: "github",
        remote_path: REMOTE_DIR,
      });
    }
    let message = "";
    if (live && String(live.phase || "") === "failed" && live.message) {
      message = String(live.message);
    } else {
      message = await failureDetail(env, run.id, conclusion);
    }
    return jsonResponse({
      job_id: jobId,
      status: "failed",
      progress: 0.0,
      message: message,
      route: "github",
      remote_path: "",
    });
  }
  if (status === "in_progress") {
    const phase = live ? String(live.phase || "") : "";
    if (live && ["starting", "downloading", "merging", "uploading"].includes(phase)) {
      const uploading = phase === "uploading";
      const rawProgress = Number(live.progress);
      const floor = uploading ? 74.0 : 15.0;
      const progress = Math.min(99.0, Math.max(floor, Number.isFinite(rawProgress) ? rawProgress : floor));
      return jsonResponse({
        job_id: jobId,
        status: uploading ? "uploading" : "downloading",
        progress: progress,
        message: String(live.message || (uploading ? "Uploading to Google Drive" : "Working on GitHub cloud")),
        route: "github",
        remote_path: "",
      });
    }
    return jsonResponse({
      job_id: jobId,
      status: "downloading",
      progress: 15.0,
      message: "Starting GitHub runner",
      route: "github",
      remote_path: "",
    });
  }
  return jsonResponse({
    job_id: jobId,
    status: "queued",
    progress: 10.0,
    message: "Waiting for GitHub runner",
    route: "github",
    remote_path: "",
  });
}

async function handleProgress(request, env, jobId) {
  const parsed = parseJobId(jobId);
  if (!parsed) return jsonResponse({ error: "job not found" }, 404);
  if (!env.PROGRESS_DO) return jsonResponse({ error: "progress store not configured" }, 503);
  let raw;
  try {
    raw = await request.text();
  } catch {
    return jsonResponse({ error: "invalid body" }, 400);
  }
  if (!raw || raw.length > 4096) return jsonResponse({ error: "invalid progress body" }, 400);
  let body;
  try {
    body = JSON.parse(raw);
  } catch {
    return jsonResponse({ error: "invalid JSON" }, 400);
  }
  const expected = await progressKeyFor(env, jobId);
  if (!safeEqual(String(body.key || ""), expected)) {
    return jsonResponse({ error: "unauthorized" }, 401);
  }
  const allowed = new Set(["starting", "downloading", "merging", "uploading", "completed", "failed", "queued"]);
  const phase = allowed.has(String(body.phase || "")) ? String(body.phase) : "downloading";
  let progress = Number(body.progress);
  if (!Number.isFinite(progress)) progress = 0;
  progress = Math.max(0, Math.min(100, progress));
  const entry = {
    phase: phase,
    progress: Math.round(progress * 10) / 10,
    message: String(body.message || "").slice(0, 400),
    remote_path: String(body.remote_path || "").slice(0, 300),
    updated: Date.now(),
  };
  await putProgress(env, jobId, entry);
  return jsonResponse({ ok: true });
}

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (request.method === "GET" && url.pathname === "/health") {
        return jsonResponse({
          ok: true,
          github: Boolean(env.GITHUB_TOKEN),
          service: "cloudflare",
          progress: Boolean(env.PROGRESS_DO),
          max_bytes: Number(MAX_CLOUD_BYTES),
        });
      }
      const progressMatch = /^\/api\/jobs\/([^/]+)\/progress$/.exec(url.pathname);
      if (request.method === "POST" && progressMatch) {
        return await handleProgress(request, env, decodeURIComponent(progressMatch[1]));
      }
      if (url.pathname === "/api/jobs" || url.pathname.startsWith("/api/jobs/")) {
        if (!env.WORKER_API_KEY || !safeEqual(request.headers.get("X-Api-Key") || "", env.WORKER_API_KEY)) {
          return jsonResponse({ error: "invalid invite key" }, 401);
        }
      }
      if (request.method === "POST" && url.pathname === "/api/jobs") {
        return await handleSubmit(request, env);
      }
      if (request.method === "GET" && url.pathname.startsWith("/api/jobs/")) {
        const jobId = decodeURIComponent(url.pathname.slice("/api/jobs/".length));
        return await handleStatus(jobId, env);
      }
      return jsonResponse({ error: "not found" }, 404);
    } catch (e) {
      return jsonResponse({ error: "cloud relay error" }, 500);
    }
  },
};

/**
 * One Durable Object instance per cloud job, keyed by job id. Strong consistency means the
 * app sees progress callbacks from the GitHub runner immediately (KV was eventually consistent
 * and cross-colo reads often missed fresh updates). State expires after 24 h of inactivity.
 */
export class ProgressStore {
  constructor(state, env) {
    this.state = state;
    this.env = env;
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (request.method === "POST" && url.pathname === "/put") {
      let entry;
      try {
        entry = await request.json();
      } catch (e) {
        return new Response("invalid JSON", { status: 400 });
      }
      if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
        return new Response("invalid progress", { status: 400 });
      }
      await this.state.storage.put("state", entry);
      try {
        await this.state.storage.setAlarm(Date.now() + 24 * 60 * 60 * 1000);
      } catch (e) {
        // Alarms are optional cleanup; the job still works without them.
      }
      return Response.json({ ok: true });
    }
    if (request.method === "GET" && url.pathname === "/get") {
      const value = await this.state.storage.get("state");
      if (!value) return new Response("null", { status: 404, headers: { "Content-Type": "application/json" } });
      return Response.json(value);
    }
    return new Response("not found", { status: 404 });
  }

  async alarm() {
    await this.state.storage.deleteAll();
  }
}
