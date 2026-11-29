// Yüz Yüze sinyal + mesaj kutusu sunucusu — Cloudflare Workers + Durable Object (ücretsiz plan)
// Tek bir "Hub" nesnesi tüm bağlantıları tutar; mesajlar hedef çevrimdışıysa SQLite'ta 30 gün bekler.
// İstemci protokolü (JSON):
//   → {type:"HEARTBEAT"}                        ← {type:"PONG"}
//   → {type:"SEND", dst, payload, store?:true}  ← {type:"RELAY", src, payload, qid?}
//   → {type:"QACK", qid}                        ← {type:"EXPIRE", id}   (hedef bağlı değil, saklanmadı)
//   ← {type:"OPEN", id, t}

const MAX_PAYLOAD = 24 * 1024;
const INBOX_TTL_MS = 30 * 24 * 3600 * 1000;
const INBOX_LIMIT = 300;
const isId = (s) => typeof s === "string" && /^\d{7,15}$/.test(s);

export class Hub {
  constructor(state, env) {
    this.state = state;
    this.sql = state.storage.sql;
    this.sql.exec(`CREATE TABLE IF NOT EXISTS inbox (qid TEXT PRIMARY KEY, dst TEXT NOT NULL, src TEXT NOT NULL, payload TEXT NOT NULL, t INTEGER NOT NULL)`);
    this.sql.exec(`CREATE INDEX IF NOT EXISTS inbox_dst ON inbox (dst, qid)`);
    this.seq = 0;
    // Kalp atışına nesneyi uyandırmadan cevap ver (ücretsiz kotayı korur)
    try { state.setWebSocketAutoResponse(new WebSocketRequestResponsePair('{"type":"HEARTBEAT"}', '{"type":"PONG"}')); } catch (_e) { /* eski runtime */ }
  }

  qid() { this.seq = (this.seq + 1) % 1000; return Date.now().toString(36).padStart(9, "0") + "-" + String(this.seq).padStart(3, "0") + "-" + Math.random().toString(36).slice(2, 6); }

  async fetch(req) {
    const url = new URL(req.url);
    if (url.pathname === "/durum") {
      let bekleyen = 0; try { bekleyen = this.sql.exec("SELECT COUNT(*) AS n FROM inbox").one().n; } catch (_e) { /* ignore */ }
      return json({ ok: true, bagli: this.state.getWebSockets().length, bekleyen, t: Date.now() });
    }
    if (req.headers.get("Upgrade")?.toLowerCase() !== "websocket") return new Response("websocket gerekli", { status: 426 });
    const id = url.searchParams.get("id") || "";
    const token = url.searchParams.get("token") || "";
    if (!isId(id)) return new Response("geçersiz id", { status: 400 });

    // Aynı numara başka bir bağlantıda açıksa eskisini kapat (yeni cihaz devralır)
    for (const old of this.state.getWebSockets(id)) { try { old.close(4001, "replaced"); } catch (_e) { /* ignore */ } }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    this.state.acceptWebSocket(server, [id]);
    server.serializeAttachment({ id, token, at: Date.now() });
    try { server.send(JSON.stringify({ type: "OPEN", id, t: Date.now() })); } catch (_e) { /* ignore */ }
    this.flushInbox(id, server);
    this.sweepExpired();
    return new Response(null, { status: 101, webSocket: client });
  }

  flushInbox(id, ws) {
    let rows = [];
    try { rows = this.sql.exec("SELECT qid, src, payload, t FROM inbox WHERE dst = ? ORDER BY qid LIMIT ?", id, INBOX_LIMIT).toArray(); } catch (_e) { return; }
    for (const r of rows) {
      let payload; try { payload = JSON.parse(r.payload); } catch (_e) { continue; }
      try { ws.send(JSON.stringify({ type: "RELAY", src: r.src, payload, qid: r.qid, t: r.t })); } catch (_e) { return; }
    }
  }

  sweepExpired() {
    try { this.sql.exec("DELETE FROM inbox WHERE t < ?", Date.now() - INBOX_TTL_MS); } catch (_e) { /* ignore */ }
  }

  deliverLive(src, dst, payload) {
    let ok = false;
    for (const ws of this.state.getWebSockets(dst)) {
      try { ws.send(JSON.stringify({ type: "RELAY", src, payload })); ok = true; } catch (_e) { /* ignore */ }
    }
    return ok;
  }

  webSocketMessage(ws, data) {
    if (typeof data !== "string" || data.length > MAX_PAYLOAD) return;
    let me; try { me = ws.deserializeAttachment(); } catch (_e) { return; }
    if (!me || !isId(me.id)) return;
    let m; try { m = JSON.parse(data); } catch (_e) { return; }
    if (!m || typeof m !== "object") return;
    switch (m.type) {
      case "HEARTBEAT": { try { ws.send('{"type":"PONG"}'); } catch (_e) { /* ignore */ } return; }
      case "SEND": {
        if (!isId(m.dst) || m.dst === me.id || m.payload === undefined) return;
        if (this.deliverLive(me.id, m.dst, m.payload)) return;
        if (m.store === true) {
          let text; try { text = JSON.stringify(m.payload); } catch (_e) { return; }
          if (text.length > MAX_PAYLOAD) return;
          try {
            this.sql.exec("INSERT INTO inbox (qid, dst, src, payload, t) VALUES (?, ?, ?, ?, ?)", this.qid(), m.dst, me.id, text, Date.now());
            // Kişi başına kutu sınırı: en eskileri sil
            this.sql.exec("DELETE FROM inbox WHERE dst = ? AND qid NOT IN (SELECT qid FROM inbox WHERE dst = ? ORDER BY qid DESC LIMIT ?)", m.dst, m.dst, INBOX_LIMIT);
          } catch (_e) { /* ignore */ }
          return;
        }
        try { ws.send(JSON.stringify({ type: "EXPIRE", id: m.dst })); } catch (_e) { /* ignore */ }
        return;
      }
      case "QACK": {
        const qid = String(m.qid || ""); if (!qid || qid.length > 64) return;
        try { this.sql.exec("DELETE FROM inbox WHERE qid = ? AND dst = ?", qid, me.id); } catch (_e) { /* ignore */ }
        return;
      }
    }
  }

  webSocketClose(ws) { try { ws.close(); } catch (_e) { /* ignore */ } }
  webSocketError(ws) { try { ws.close(); } catch (_e) { /* ignore */ } }
}

function json(obj) {
  return new Response(JSON.stringify(obj), { headers: { "content-type": "application/json; charset=utf-8", "access-control-allow-origin": "*", "cache-control": "no-store" } });
}

// Cloudflare TURN (isteğe bağlı): Worker ayarlarında TURN_KEY_ID ve TURN_API_TOKEN tanımlıysa
// kısa ömürlü aktarma sunucusu kimlikleri üretir; farklı şebekelerdeki telefonlar arasında arama kurulmasını sağlar.
let turnCache = { at: 0, servers: [] };
async function turnServers(env) {
  if (!env.TURN_KEY_ID || !env.TURN_API_TOKEN) return [];
  if (Date.now() - turnCache.at < 20 * 60 * 1000 && turnCache.servers.length) return turnCache.servers;
  try {
    const r = await fetch(`https://rtc.live.cloudflare.com/v1/turn/keys/${env.TURN_KEY_ID}/credentials/generate-ice-servers`, {
      method: "POST",
      headers: { "Authorization": `Bearer ${env.TURN_API_TOKEN}`, "Content-Type": "application/json" },
      body: JSON.stringify({ ttl: 7200 }),
    });
    if (!r.ok) return turnCache.servers;
    const j = await r.json();
    const arr = Array.isArray(j.iceServers) ? j.iceServers : (j.iceServers ? [j.iceServers] : []);
    turnCache = { at: Date.now(), servers: arr };
    return arr;
  } catch (_e) { return turnCache.servers; }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    if (url.pathname === "/ws" || url.pathname === "/durum") {
      const hub = env.HUB.get(env.HUB.idFromName("hub"));
      return hub.fetch(req);
    }
    if (url.pathname === "/turn") {
      return json({ iceServers: await turnServers(env), turn: !!(env.TURN_KEY_ID && env.TURN_API_TOKEN) });
    }
    return new Response("Yüz Yüze sunucusu çalışıyor ✓", { headers: { "content-type": "text/plain; charset=utf-8" } });
  },
};
