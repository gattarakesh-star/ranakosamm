/**
 * Tana Kosam anonymous install counter (Cloudflare Worker + Durable Object).
 *
 * Routes:
 *   POST /api/install  {"id": "<random UUID>", "version": "1.18.0"}
 *      -> {"ok": true, "installs": <unique install count>}
 *   GET  /api/stats
 *      -> {"ok": true, "installs": <unique install count>}
 *   GET  /health
 *      -> {"ok": true, "service": "tanakosam-installs"}
 *
 * Only the random install ID (generated on the device), the app version and a timestamp
 * are stored. No names, emails, accounts, phone numbers or device identifiers are collected.
 * The Durable Object is a single global instance so the count is strongly consistent.
 */

function jsonResponse(obj, status = 200) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "Access-Control-Allow-Origin": "*",
      "Access-Control-Allow-Headers": "Content-Type",
      "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
    },
  });
}

function installStore(env) {
  if (!env.INSTALLS) return null;
  const id = env.INSTALLS.idFromName("global");
  return env.INSTALLS.get(id);
}

const INSTALL_ID_RE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export default {
  async fetch(request, env) {
    try {
      const url = new URL(request.url);
      if (request.method === "OPTIONS") {
        return new Response(null, {
          status: 204,
          headers: {
            "Access-Control-Allow-Origin": "*",
            "Access-Control-Allow-Headers": "Content-Type",
            "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
          },
        });
      }
      if (request.method === "GET" && (url.pathname === "/health" || url.pathname === "/")) {
        return jsonResponse({
          ok: true,
          service: "tanakosam-installs",
          storage: Boolean(env.INSTALLS),
        });
      }

      const stub = installStore(env);
      if (!stub) return jsonResponse({ error: "install store not configured" }, 503);

      if (request.method === "GET" && url.pathname === "/api/stats") {
        const res = await stub.fetch("https://installs.internal/stats");
        return new Response(await res.text(), {
          status: res.status,
          headers: {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": "no-store",
            "Access-Control-Allow-Origin": "*",
          },
        });
      }

      if (request.method === "POST" && url.pathname === "/api/install") {
        const raw = await request.text();
        if (!raw || raw.length > 2048) {
          return jsonResponse({ error: "invalid body" }, 400);
        }
        let body;
        try {
          body = JSON.parse(raw);
        } catch {
          return jsonResponse({ error: "invalid JSON" }, 400);
        }
        const id = String(body && body.id || "").trim();
        if (!INSTALL_ID_RE.test(id)) {
          return jsonResponse({ error: "invalid install id" }, 400);
        }
        const version = String(body && body.version || "")
          .trim()
          .replace(/[^0-9A-Za-z._-]/g, "")
          .slice(0, 32);
        const res = await stub.fetch("https://installs.internal/install", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ id, version }),
        });
        return new Response(await res.text(), {
          status: res.status,
          headers: {
            "Content-Type": "application/json; charset=utf-8",
            "Cache-Control": "no-store",
            "Access-Control-Allow-Origin": "*",
          },
        });
      }

      return jsonResponse({ error: "not found" }, 404);
    } catch (e) {
      return jsonResponse({ error: "install counter error" }, 500);
    }
  },
};

export class InstallStore {
  constructor(state, env) {
    this.state = state;
    this.env = env;
  }

  async fetch(request) {
    const url = new URL(request.url);

    if (request.method === "POST" && url.pathname === "/install") {
      let body;
      try {
        body = await request.json();
      } catch {
        return jsonResponse({ error: "invalid JSON" }, 400);
      }
      const id = String(body && body.id || "");
      if (!INSTALL_ID_RE.test(id)) {
        return jsonResponse({ error: "invalid install id" }, 400);
      }
      const version = String(body && body.version || "").slice(0, 32);
      const now = Date.now();
      const key = `id:${id}`;
      const existing = await this.state.storage.get(key);
      let installs = Number(await this.state.storage.get("installs") || 0);
      if (existing === undefined) {
        installs += 1;
        await this.state.storage.put(key, { firstSeen: now, version });
        await this.state.storage.put("installs", installs);
        await this.state.storage.put("updatedAt", now);
      } else if (version && existing.version !== version) {
        await this.state.storage.put(key, {
          firstSeen: existing.firstSeen || now,
          version,
        });
        await this.state.storage.put("updatedAt", now);
      }
      return jsonResponse({ ok: true, installs });
    }

    if (request.method === "GET" && url.pathname === "/stats") {
      const installs = Number(await this.state.storage.get("installs") || 0);
      const updatedAt = Number(await this.state.storage.get("updatedAt") || 0);
      return jsonResponse({ ok: true, installs, updatedAt });
    }

    return jsonResponse({ error: "not found" }, 404);
  }
}
