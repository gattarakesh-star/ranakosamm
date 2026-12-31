/**
 * Tana Kosam shared YouTube cookie relay (Cloudflare Worker).
 *
 * Serves server-managed burner-account YouTube cookies to the app when YouTube asks
 * for sign-in / bot verification. Cookie values live only in Worker secrets
 * (YT_COOKIES_0 ... YT_COOKIES_3); they are never committed to git or bundled in the APK.
 * Manual cookies saved by a user in Settings always take precedence on the device.
 *
 * Routes:
 *   GET /api/yt-cookie?slot=0   (header X-TanaKosam-Client: android)
 *      -> {"ok": true, "slot": 0, "total": 3, "available": [0,1,2], "next": 1,
 *          "cookies": "<Netscape cookie text>"}
 *   GET /api/yt-cookie/meta
 *      -> {"ok": true, "total": 3, "slots": [{"slot": 0, "bytes": 2742, "cookies": 19}, ...]}
 *   GET /health
 *
 * The cookie text is only ever stored in Cloudflare secrets and is returned over HTTPS
 * without being logged or cached. Secrets are managed with the Cloudflare API:
 *   PUT /accounts/{account_id}/workers/scripts/tanakosam-cookies/secrets
 *   (multipart form fields: name=YT_COOKIES_0, text=<file contents>, type=secret)
 */

const MAX_SLOTS = 4;
const CLIENT_HEADER = "x-tanakosam-client";

function jsonResponse(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Headers": "Content-Type, X-TanaKosam-Client",
      "Access-Control-Allow-Methods": "GET, OPTIONS",
    },
  });
}

function cookieAt(env, slot) {
  const value = env[`YT_COOKIES_${slot}`];
  return typeof value === "string" && value.trim() ? value : null;
}

function configuredSlots(env) {
  const slots = [];
  for (let i = 0; i < MAX_SLOTS; i++) {
    if (cookieAt(env, i)) slots.push(i);
  }
  return slots;
}

function cookieCount(text) {
  let count = 0;
  for (const line of text.split(/\r?\n/)) {
    if (!line || line.startsWith("#")) continue;
    if (line.split("\t").length >= 7) count += 1;
  }
  return count;
}

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (request.method === "OPTIONS") {
        return new Response(null, {
          status: 204,
          headers: {
            "Access-Control-Allow-Origin": "*",
            "Access-Control-Allow-Headers": "Content-Type, X-TanaKosam-Client",
            "Access-Control-Allow-Methods": "GET, OPTIONS",
          },
        });
      }

      if (request.method === "GET" && (url.pathname === "/health" || url.pathname === "/")) {
        return jsonResponse({
          ok: true,
          service: "tanakosam-cookies",
          total: configuredSlots(env).length,
        });
      }

      if (request.method === "GET" && url.pathname === "/api/yt-cookie/meta") {
        const slots = [];
        for (let i = 0; i < MAX_SLOTS; i++) {
          const text = cookieAt(env, i);
          if (!text) continue;
          slots.push({ slot: i, bytes: text.length, cookies: cookieCount(text) });
        }
        return jsonResponse({ ok: true, total: slots.length, slots });
      }

      if (request.method === "GET" && url.pathname === "/api/yt-cookie") {
        if ((request.headers.get(CLIENT_HEADER) || "").toLowerCase() !== "android") {
          return jsonResponse({ error: "client required" }, 403);
        }
        const slots = configuredSlots(env);
        if (slots.length === 0) {
          return jsonResponse({ error: "no shared cookies configured" }, 503);
        }
        const rawSlot = url.searchParams.get("slot");
        const parsed = rawSlot === null || rawSlot === "" ? 0 : Number.parseInt(rawSlot, 10);
        const slot = Number.isInteger(parsed) && parsed >= 0 && parsed < MAX_SLOTS ? parsed : -1;
        const cookies = slot >= 0 ? cookieAt(env, slot) : null;
        if (slot < 0 || !cookies) {
          return jsonResponse(
            { error: "slot not available", slot, total: slots.length, available: slots },
            404
          );
        }
        const idx = slots.indexOf(slot);
        const next = slots.length > 1 ? slots[(idx + 1) % slots.length] : slot;
        return jsonResponse({ ok: true, slot, total: slots.length, available: slots, next, cookies });
      }

      return jsonResponse({ error: "not found" }, 404);
    } catch {
      return jsonResponse({ error: "cookie relay error" }, 500);
    }
  },
};
