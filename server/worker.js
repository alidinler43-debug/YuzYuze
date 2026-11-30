// Connect (eski adı Yüz Yüze) sinyal + mesaj kutusu sunucusu — Cloudflare Workers + Durable Object (ücretsiz plan)
// Tek bir "Hub" nesnesi tüm bağlantıları tutar; mesajlar hedef çevrimdışıysa SQLite'ta 30 gün bekler.
// İstemci protokolü (JSON):
//   → {type:"HEARTBEAT"}                        ← {type:"PONG"}
//   → {type:"SEND", dst, payload, store?:true}  ← {type:"RELAY", src, payload, qid?}
//   → {type:"QACK", qid}                        ← {type:"EXPIRE", id}   (hedef bağlı değil, saklanmadı)
//   ← {type:"OPEN", id, t}
//   ← {type:"KA"}  → {type:"KAR"}              (uyuyan telefonu dakikada bir dürtme / "buradayım" cevabı)
//   ← {type:"ASLEEP", id}                       (hedef bağlı ama telefon uykuda: sinyal yine de gönderildi, uyanması bekleniyor)
//
// Uyku modu: telefon ekranı kapanınca uygulama kalp atışı gönderemez (Android Doze). Eskiden 45 sn sonra
// soket "ölü" sayılıp kapatılıyordu; artık soket açık tutulur, sunucu dakikada bir KA gönderip telefonu
// uyandırır. Mesajlar ve aramalar uyuyan telefona da gider; 5 dk hiç cevap gelmezse soket gerçekten ölü sayılır.

const MAX_PAYLOAD = 96 * 1024;
const INBOX_TTL_MS = 30 * 24 * 3600 * 1000;
const INBOX_LIMIT = 300;
const STALE_MS = 45 * 1000;     // bu süre kalp atışı yoksa "çevrimiçi" sayılmaz (telefon uykuda olabilir)
const KA_EVERY_MS = 60 * 1000;  // uyuyan soketlere dürtme aralığı
const KA_AFTER_MS = 50 * 1000;  // bu kadar sessiz kalan sokete KA gider
const DEAD_MS = 5 * 60 * 1000;  // bu süre hiç ses yoksa (kalp atışı da KAR da) soket gerçekten ölü
const isId = (s) => typeof s === "string" && /^\d{7,15}$/.test(s);

export class Hub {
  constructor(state, env) {
    this.state = state;
    this.sql = state.storage.sql;
    this.sql.exec(`CREATE TABLE IF NOT EXISTS inbox (qid TEXT PRIMARY KEY, dst TEXT NOT NULL, src TEXT NOT NULL, payload TEXT NOT NULL, t INTEGER NOT NULL)`);
    this.sql.exec(`CREATE INDEX IF NOT EXISTS inbox_dst ON inbox (dst, qid)`);
    // Uçtan uca şifreleme anahtar dizini: her numaranın imzalı açık anahtar paketi (sunucu özel anahtar görmez)
    this.sql.exec(`CREATE TABLE IF NOT EXISTS keys (id TEXT PRIMARY KEY, bundle TEXT NOT NULL, t INTEGER NOT NULL)`);
    this.seq = 0;
    this.last = new Map(); // soket → son mesaj zamanı (bellek; uyanınca otomatik cevap zaman damgasıyla tamamlanır)
    this.watch = new Map(); // soket → ilgilendiği numaralar (varlık değişimini anında bildirmek için)
    // Kalp atışına nesneyi uyandırmadan cevap ver (ücretsiz kotayı korur)
    try { state.setWebSocketAutoResponse(new WebSocketRequestResponsePair('{"type":"HEARTBEAT"}', '{"type":"PONG"}')); } catch (_e) { /* eski runtime */ }
  }

  att(ws) { try { return ws.deserializeAttachment() || {}; } catch (_e) { return {}; } }
  /** Son "etkin" an: kalp atışı (otomatik cevap), son mesaj ya da bağlanma */
  activeAt(ws) {
    let t = this.last.get(ws) || 0;
    try { const a = this.state.getWebSocketAutoResponseTimestamp(ws); if (a) t = Math.max(t, a.getTime()); } catch (_e) { /* eski runtime */ }
    return Math.max(t, this.att(ws).at || 0);
  }
  /** Son duyulma: etkin an ya da uykudaki telefonun KA'ya verdiği KAR cevabı */
  seenAt(ws) { return Math.max(this.activeAt(ws), this.att(ws).ka || 0); }
  /** Çevrimiçi mi (uygulama uyanık ve kalp atıyor)? */
  alive(ws) { return Date.now() - this.activeAt(ws) < STALE_MS; }
  /** Ulaşılabilir mi (uykuda olsa da soket yaşıyor)? */
  reachable(ws) { return Date.now() - this.seenAt(ws) < DEAD_MS; }
  liveSockets(id) { return this.state.getWebSockets(id).filter((ws) => this.alive(ws)); }
  /** Ulaşılabilir soketler; gerçekten ölmüş olanlar burada kapatılır */
  openSockets(id) {
    const out = [];
    for (const ws of this.state.getWebSockets(id)) { if (this.reachable(ws)) out.push(ws); else { try { ws.close(4002, "dead"); } catch (_e) { /* ignore */ } this.forget(ws, id); } }
    return out;
  }
  async armAlarm(force) {
    try { const cur = await this.state.storage.getAlarm(); if (force || cur == null) await this.state.storage.setAlarm(Date.now() + KA_EVERY_MS); } catch (_e) { /* ignore */ }
  }
  /** Dakikada bir: uyuyan telefonları dürt, ölüleri kapat, uykuya geçenleri "çevrimdışı" bildir */
  async alarm() {
    const now = Date.now(); let any = false;
    for (const ws of this.state.getWebSockets()) {
      const a = this.att(ws); if (!a.id) continue;
      if (!this.reachable(ws)) { try { ws.close(4002, "dead"); } catch (_e) { /* ignore */ } this.forget(ws, a.id); continue; }
      any = true;
      if (a.pon && !this.alive(ws)) {
        a.pon = false; try { ws.serializeAttachment(a); } catch (_e) { /* ignore */ }
        if (!this.state.getWebSockets(a.id).some((w) => w !== ws && this.alive(w))) this.notifyPresence(a.id, false);
      }
      if (now - this.seenAt(ws) > KA_AFTER_MS) { try { ws.send('{"type":"KA"}'); } catch (_e) { /* ignore */ } }
    }
    if (any) await this.armAlarm(true);
  }
  /** Soket gitti: kayıtları sil, numarası tamamen çevrimdışı kaldıysa ilgilenenlere haber ver */
  forget(ws, id) {
    this.last.delete(ws); this.watch.delete(ws);
    try { if (!id) id = (ws.deserializeAttachment() || {}).id; } catch (_e) { /* ignore */ }
    if (!id) return;
    const still = this.state.getWebSockets(id).some((w) => w !== ws && this.alive(w));
    if (!still) this.notifyPresence(id, false);
  }
  /** id bağlandı/koptu → bunu soran soketlere anında bildir */
  notifyPresence(id, on) {
    const msg = JSON.stringify(on ? { type: "PRESENCE", on: [id], add: true, t: Date.now() } : { type: "PRESENCE", off: [id], t: Date.now() });
    for (const [w, ids] of this.watch) { if (ids.includes(id)) { try { w.send(msg); } catch (_e) { /* ignore */ } } }
  }

  qid() { this.seq = (this.seq + 1) % 1000; return Date.now().toString(36).padStart(9, "0") + "-" + String(this.seq).padStart(3, "0") + "-" + Math.random().toString(36).slice(2, 6); }

  async fetch(req) {
    const url = new URL(req.url);
    if (url.pathname === "/durum") {
      let bekleyen = 0, anahtar = 0; try { bekleyen = this.sql.exec("SELECT COUNT(*) AS n FROM inbox").one().n; anahtar = this.sql.exec("SELECT COUNT(*) AS n FROM keys").one().n; } catch (_e) { /* ignore */ }
      return json({ ok: true, bagli: this.state.getWebSockets().length, bekleyen, anahtar, dosya: true, e2e: true, uyku: true, t: Date.now() });
    }
    if (url.pathname.startsWith("/key/")) return this.keyRoute(req, url.pathname.slice(5));
    if (req.headers.get("Upgrade")?.toLowerCase() !== "websocket") return new Response("websocket gerekli", { status: 426 });
    const id = url.searchParams.get("id") || "";
    const token = url.searchParams.get("token") || "";
    if (!isId(id)) return new Response("geçersiz id", { status: 400 });

    // Aynı numara başka bir bağlantıda açıksa eskisini kapat (yeni cihaz devralır)
    for (const old of this.state.getWebSockets(id)) { try { old.close(4001, "replaced"); } catch (_e) { /* ignore */ } }

    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);
    this.state.acceptWebSocket(server, [id]);
    server.serializeAttachment({ id, token, at: Date.now(), pon: true });
    try { server.send(JSON.stringify({ type: "OPEN", id, t: Date.now() })); } catch (_e) { /* ignore */ }
    this.last.set(server, Date.now());
    this.notifyPresence(id, true);
    this.flushInbox(id, server);
    this.sweepExpired();
    await this.armAlarm(false);
    return new Response(null, { status: 101, webSocket: client });
  }

  async keyRoute(req, id) {
    if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
    if (!isId(id)) return new Response("geçersiz id", { status: 400, headers: CORS });
    if (req.method === "GET") {
      let row = null; try { row = this.sql.exec("SELECT bundle FROM keys WHERE id = ?", id).toArray()[0]; } catch (_e) { /* ignore */ }
      if (!row) return new Response("yok", { status: 404, headers: CORS });
      return new Response(row.bundle, { headers: { ...CORS, "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });
    }
    if (req.method !== "POST") return new Response("yöntem", { status: 405, headers: CORS });
    let kb; try { const txt = await req.text(); if (txt.length > 4096) throw new Error("büyük"); kb = JSON.parse(txt); } catch (_e) { return new Response("geçersiz", { status: 400, headers: CORS }); }
    if (!await verifyBundle(kb, id)) return new Response("imza geçersiz", { status: 400, headers: CORS });
    const clean = JSON.stringify({ code: kb.code, pub: { x: kb.pub.x, y: kb.pub.y }, ek: { x: kb.ek.x, y: kb.ek.y }, t: Number(kb.t) || 0, sig: kb.sig });
    try { this.sql.exec("INSERT INTO keys (id, bundle, t) VALUES (?, ?, ?) ON CONFLICT(id) DO UPDATE SET bundle = excluded.bundle, t = excluded.t", id, clean, Date.now()); } catch (_e) { return new Response("kayıt hatası", { status: 500, headers: CORS }); }
    return json({ ok: true });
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

  /** "live": uyanık sokete gitti · "asleep": uyuyan telefona gönderildi · "stored": kutuya kondu · "none": ulaşılamadı */
  deliver(src, dst, payload, store) {
    const socks = this.openSockets(dst);
    const awake = socks.filter((w) => this.alive(w));
    let ok = false;
    for (const ws of awake) { try { ws.send(JSON.stringify({ type: "RELAY", src, payload })); ok = true; } catch (_e) { /* ignore */ } }
    if (ok) return "live";
    const sleeping = socks.filter((w) => !this.alive(w));
    if (store) {
      let text; try { text = JSON.stringify(payload); } catch (_e) { return "none"; }
      if (text.length > MAX_PAYLOAD) return "none";
      const qid = this.qid(), t = Date.now();
      try {
        this.sql.exec("INSERT INTO inbox (qid, dst, src, payload, t) VALUES (?, ?, ?, ?, ?)", qid, dst, src, text, t);
        // Kişi başına kutu sınırı: en eskileri sil
        this.sql.exec("DELETE FROM inbox WHERE dst = ? AND qid NOT IN (SELECT qid FROM inbox WHERE dst = ? ORDER BY qid DESC LIMIT ?)", dst, dst, INBOX_LIMIT);
      } catch (_e) { /* ignore */ }
      // Uyuyan telefona hemen it: QACK gelince kutudan silinir, gelmezse bağlanınca yeniden gider
      let pushed = false;
      for (const ws of sleeping) { try { ws.send(JSON.stringify({ type: "RELAY", src, payload, qid, t })); pushed = true; } catch (_e) { /* ignore */ } }
      return pushed ? "asleep" : "stored";
    }
    for (const ws of sleeping) { try { ws.send(JSON.stringify({ type: "RELAY", src, payload })); ok = true; } catch (_e) { /* ignore */ } }
    return ok ? "asleep" : "none";
  }

  webSocketMessage(ws, data) {
    if (typeof data !== "string" || data.length > MAX_PAYLOAD) return;
    let me; try { me = ws.deserializeAttachment(); } catch (_e) { return; }
    if (!me || !isId(me.id)) return;
    let m; try { m = JSON.parse(data); } catch (_e) { return; }
    if (!m || typeof m !== "object") return;
    if (m.type === "KAR") { me.ka = Date.now(); try { ws.serializeAttachment(me); } catch (_e) { /* ignore */ } return; } // uykudaki telefon: ulaşılabilir ama çevrimiçi sayılmaz
    this.last.set(ws, Date.now());
    switch (m.type) {
      case "HEARTBEAT": { try { ws.send('{"type":"PONG"}'); } catch (_e) { /* ignore */ } return; }
      case "PRESENCE": { // "şu numaralardan hangileri şu an bağlı?"
        const ids = Array.isArray(m.ids) ? m.ids.filter(isId).slice(0, 200) : [];
        this.watch.set(ws, ids);
        // Bu telefon uykudan döndüyse ilgilenenlere "çevrimiçi" de
        if (!me.pon) { me.pon = true; try { ws.serializeAttachment(me); } catch (_e) { /* ignore */ } this.notifyPresence(me.id, true); }
        const on = [], bg = [];
        for (const id of ids) { if (id === me.id) continue; const s = this.openSockets(id); if (s.some((w) => this.alive(w))) on.push(id); else if (s.length) bg.push(id); }
        try { ws.send(JSON.stringify({ type: "PRESENCE", on, bg, t: Date.now() })); } catch (_e) { /* ignore */ }
        return;
      }
      case "SEND": {
        if (!isId(m.dst) || m.dst === me.id || m.payload === undefined) return;
        const r = this.deliver(me.id, m.dst, m.payload, m.store === true);
        if (r === "asleep" && m.store !== true) { try { ws.send(JSON.stringify({ type: "ASLEEP", id: m.dst })); } catch (_e) { /* ignore */ } }
        else if (r === "none") { try { ws.send(JSON.stringify({ type: "EXPIRE", id: m.dst })); } catch (_e) { /* ignore */ } }
        return;
      }
      case "QACK": {
        const qid = String(m.qid || ""); if (!qid || qid.length > 64) return;
        try { this.sql.exec("DELETE FROM inbox WHERE qid = ? AND dst = ?", qid, me.id); } catch (_e) { /* ignore */ }
        return;
      }
    }
  }

  webSocketClose(ws) { try { ws.close(); } catch (_e) { /* ignore */ } this.forget(ws); }
  webSocketError(ws) { try { ws.close(); } catch (_e) { /* ignore */ } this.forget(ws); }
}

// Anahtar paketi: kimlik anahtarıyla (ECDSA P-256) kendi kendine imzalı olmalı
async function verifyBundle(kb, id) {
  try {
    if (!kb || typeof kb !== "object" || kb.code !== id || !kb.pub || !kb.ek) return false;
    for (const v of [kb.pub.x, kb.pub.y, kb.ek.x, kb.ek.y, kb.sig]) if (typeof v !== "string" || v.length > 128) return false;
    const key = await crypto.subtle.importKey("jwk", { kty: "EC", crv: "P-256", x: kb.pub.x, y: kb.pub.y }, { name: "ECDSA", namedCurve: "P-256" }, false, ["verify"]);
    const msg = new TextEncoder().encode(`kb|${kb.code}|${kb.pub.x}|${kb.pub.y}|${kb.ek.x}|${kb.ek.y}|${kb.t}`);
    const sig = Uint8Array.from(atob(kb.sig), (c) => c.charCodeAt(0));
    return await crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, key, sig, msg);
  } catch (_e) { return false; }
}

function json(obj, status = 200) {
  return new Response(JSON.stringify(obj), { status, headers: { ...CORS, "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });
}

const CORS = {
  "access-control-allow-origin": "*",
  "access-control-allow-methods": "GET, POST, OPTIONS",
  "access-control-allow-headers": "content-type, x-total, x-size",
  "access-control-max-age": "86400",
};

// ---- Dosya kutusu: her dosya için bir Durable Object; şifreli parçalar 14 gün saklanır ----
// POST /f/{fid}/{idx}  (gövde: şifreli parça, başlıklar: x-total, x-size)
// GET  /f/{fid}/{idx}  → parça   |  GET /f/{fid}/meta → {total, size, have}
const FILE_TTL_MS = 14 * 24 * 3600 * 1000;
const CHUNK_MAX = 1048576 + 64;      // 1 MB + AES-GCM etiketi
const CHUNKS_MAX = 300;              // 300 MB
const isFid = (s) => typeof s === "string" && /^[0-9a-f]{32}$/.test(s);

export class FileBox {
  constructor(state) { this.state = state; this.storage = state.storage; }

  async fetch(req) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean); // ["f", fid, idx|meta]
    const what = parts[2] || "";
    if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
    const meta = (await this.storage.get("meta")) || null;
    if (meta && Date.now() - meta.t > FILE_TTL_MS) { await this.storage.deleteAll(); return new Response("süresi doldu", { status: 404, headers: CORS }); }

    if (what === "meta") {
      if (!meta) return new Response("yok", { status: 404, headers: CORS });
      return json({ total: meta.total, size: meta.size, have: meta.have, t: meta.t });
    }
    const idx = Number(what);
    if (!Number.isInteger(idx) || idx < 0 || idx >= CHUNKS_MAX) return new Response("geçersiz parça", { status: 400, headers: CORS });

    if (req.method === "POST") {
      const total = Number(req.headers.get("x-total") || 0), size = Number(req.headers.get("x-size") || 0);
      if (!(total >= 1 && total <= CHUNKS_MAX) || idx >= total) return new Response("geçersiz", { status: 400, headers: CORS });
      const buf = await req.arrayBuffer();
      if (buf.byteLength < 16 || buf.byteLength > CHUNK_MAX) return new Response("parça boyutu", { status: 413, headers: CORS });
      const m = meta || { total, size, have: 0, t: Date.now() };
      if (m.total !== total) return new Response("parça sayısı uyuşmuyor", { status: 409, headers: CORS });
      const existed = await this.storage.get("c" + idx);
      await this.storage.put("c" + idx, buf);
      if (!existed) m.have = (m.have || 0) + 1;
      await this.storage.put("meta", m);
      if (!meta) { try { await this.storage.setAlarm(Date.now() + FILE_TTL_MS + 60000); } catch (_e) { /* ignore */ } }
      return json({ ok: true, have: m.have, total: m.total });
    }
    if (req.method === "GET") {
      const c = await this.storage.get("c" + idx);
      if (!c) return new Response("yok", { status: 404, headers: CORS });
      return new Response(c, { headers: { ...CORS, "content-type": "application/octet-stream", "cache-control": "private, max-age=3600" } });
    }
    return new Response("yöntem", { status: 405, headers: CORS });
  }

  async alarm() { try { await this.storage.deleteAll(); } catch (_e) { /* ignore */ } }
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
    if (url.pathname === "/ws" || url.pathname === "/durum" || url.pathname.startsWith("/key/")) {
      if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
      const hub = env.HUB.get(env.HUB.idFromName("hub"));
      return hub.fetch(req);
    }
    if (url.pathname.startsWith("/f/")) {
      const fid = url.pathname.split("/")[2] || "";
      if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
      if (!isFid(fid) || !env.FILES) return new Response("geçersiz dosya", { status: 400, headers: CORS });
      const box = env.FILES.get(env.FILES.idFromName(fid));
      return box.fetch(req);
    }
    if (url.pathname === "/turn") {
      return json({ iceServers: await turnServers(env), turn: !!(env.TURN_KEY_ID && env.TURN_API_TOKEN) });
    }
    return new Response("Yüz Yüze sunucusu çalışıyor ✓", { headers: { "content-type": "text/plain; charset=utf-8" } });
  },
};
