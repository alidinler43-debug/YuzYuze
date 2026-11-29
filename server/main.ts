// Yüz Yüze sinyal + mesaj kutusu sunucusu (Deno Deploy)
// - Telefon numarasıyla bağlanan istemciler arasında sinyal ve mesaj aktarır
// - Karşı taraf çevrimdışıysa mesajı saklar (30 gün), bağlanınca teslim eder
// - Çok kopyalı çalışmada (birden çok isolate) BroadcastChannel ile haberleşir
// İstemci protokolü (JSON):
//   → {type:"HEARTBEAT"}
//   → {type:"SEND", dst, payload, store?:true}
//   → {type:"QACK", qid}                 (saklanan mesaj teslim alındı)
//   ← {type:"OPEN"}
//   ← {type:"RELAY", src, payload, qid?}
//   ← {type:"EXPIRE", id}                (hedef bağlı değil, saklanmadı)

const MAX_PAYLOAD = 24 * 1024;
const INBOX_TTL_MS = 30 * 24 * 3600 * 1000;
const INBOX_LIMIT = 300;

type Client = { ws: WebSocket; token: string; connectedAt: number };
const local = new Map<string, Client>();

let kv: Deno.Kv | null = null;
try { kv = await Deno.openKv(); } catch (_e) { kv = null; }
const memInbox = new Map<string, { qid: string; src: string; payload: unknown; t: number }[]>();

type Bus = { postMessage: (m: unknown) => void; onmessage: ((e: MessageEvent) => void) | null };
let bus: Bus | null = null;
try { if (typeof BroadcastChannel !== "undefined") bus = new BroadcastChannel("yuzyuze-bus") as unknown as Bus; } catch (_e) { bus = null; }

const waits = new Map<string, (ok: boolean) => void>();
if (bus) {
  bus.onmessage = (e: MessageEvent) => {
    const m = e.data as Record<string, unknown>;
    if (!m || typeof m !== "object") return;
    if (m.op === "deliver") {
      const c = local.get(String(m.dst));
      if (c && c.ws.readyState === WebSocket.OPEN) {
        try { c.ws.send(JSON.stringify({ type: "RELAY", src: m.src, payload: m.payload })); bus!.postMessage({ op: "delivered", nonce: m.nonce }); } catch (_x) { /* ignore */ }
      }
    } else if (m.op === "delivered") {
      const w = waits.get(String(m.nonce)); if (w) w(true);
    } else if (m.op === "kick") {
      const c = local.get(String(m.id));
      if (c && c.token !== m.token) { try { c.ws.close(4001, "replaced"); } catch (_x) { /* ignore */ } local.delete(String(m.id)); }
    }
  };
}

const isId = (s: unknown): s is string => typeof s === "string" && /^\d{7,15}$/.test(s);
const qidNow = () => Date.now().toString(36).padStart(9, "0") + "-" + crypto.randomUUID().slice(0, 8);

async function deliverLive(src: string, dst: string, payload: unknown): Promise<boolean> {
  const c = local.get(dst);
  if (c && c.ws.readyState === WebSocket.OPEN) {
    try { c.ws.send(JSON.stringify({ type: "RELAY", src, payload })); return true; } catch (_e) { /* fallthrough */ }
  }
  if (!bus) return false;
  const nonce = crypto.randomUUID();
  bus.postMessage({ op: "deliver", src, dst, payload, nonce });
  return await new Promise<boolean>((resolve) => {
    const t = setTimeout(() => { waits.delete(nonce); resolve(false); }, 1200);
    waits.set(nonce, (ok) => { clearTimeout(t); waits.delete(nonce); resolve(ok); });
  });
}

async function storeInbox(dst: string, src: string, payload: unknown) {
  const qid = qidNow();
  const item = { qid, src, payload, t: Date.now() };
  if (kv) {
    try { await kv.set(["inbox", dst, qid], item, { expireIn: INBOX_TTL_MS }); return; } catch (_e) { /* fall back to memory */ }
  }
  const arr = memInbox.get(dst) ?? [];
  arr.push(item); if (arr.length > INBOX_LIMIT) arr.splice(0, arr.length - INBOX_LIMIT);
  memInbox.set(dst, arr);
}

async function flushInbox(id: string, ws: WebSocket) {
  const items: { qid: string; src: string; payload: unknown; t: number }[] = [];
  if (kv) {
    try {
      for await (const e of kv.list<{ qid: string; src: string; payload: unknown; t: number }>({ prefix: ["inbox", id] }, { limit: INBOX_LIMIT })) items.push(e.value);
    } catch (_e) { /* ignore */ }
  }
  const mem = memInbox.get(id); if (mem) items.push(...mem);
  for (const it of items) {
    if (ws.readyState !== WebSocket.OPEN) return;
    try { ws.send(JSON.stringify({ type: "RELAY", src: it.src, payload: it.payload, qid: it.qid, t: it.t })); } catch (_e) { return; }
  }
}

async function ackInbox(id: string, qid: string) {
  if (typeof qid !== "string" || qid.length > 64) return;
  if (kv) { try { await kv.delete(["inbox", id, qid]); } catch (_e) { /* ignore */ } }
  const mem = memInbox.get(id); if (mem) { const i = mem.findIndex((x) => x.qid === qid); if (i >= 0) mem.splice(i, 1); }
}

function handleSocket(id: string, token: string, ws: WebSocket) {
  ws.onopen = async () => {
    const old = local.get(id);
    if (old && old.ws !== ws) { try { old.ws.close(4001, "replaced"); } catch (_e) { /* ignore */ } }
    local.set(id, { ws, token, connectedAt: Date.now() });
    if (bus) bus.postMessage({ op: "kick", id, token });
    try { ws.send(JSON.stringify({ type: "OPEN", id, t: Date.now() })); } catch (_e) { return; }
    await flushInbox(id, ws);
  };
  ws.onmessage = async (ev) => {
    if (typeof ev.data !== "string" || ev.data.length > MAX_PAYLOAD) return;
    let m: Record<string, unknown>;
    try { m = JSON.parse(ev.data); } catch (_e) { return; }
    if (!m || typeof m !== "object") return;
    switch (m.type) {
      case "HEARTBEAT": {
        try { ws.send('{"type":"PONG"}'); } catch (_e) { /* ignore */ }
        return;
      }
      case "SEND": {
        if (!isId(m.dst) || m.dst === id || m.payload === undefined) return;
        const ok = await deliverLive(id, m.dst, m.payload);
        if (ok) return;
        if (m.store === true) { await storeInbox(m.dst, id, m.payload); return; }
        try { ws.send(JSON.stringify({ type: "EXPIRE", id: m.dst })); } catch (_e) { /* ignore */ }
        return;
      }
      case "QACK": {
        await ackInbox(id, String(m.qid ?? ""));
        return;
      }
    }
  };
  const gone = () => { const c = local.get(id); if (c && c.ws === ws) local.delete(id); };
  ws.onclose = gone;
  ws.onerror = gone;
}

Deno.serve((req: Request) => {
  const url = new URL(req.url);
  if (url.pathname === "/ws") {
    if (req.headers.get("upgrade")?.toLowerCase() !== "websocket") return new Response("websocket gerekli", { status: 426 });
    const id = url.searchParams.get("id") ?? "";
    const token = url.searchParams.get("token") ?? "";
    if (!isId(id)) return new Response("geçersiz id", { status: 400 });
    const { socket, response } = Deno.upgradeWebSocket(req, { idleTimeout: 120 });
    handleSocket(id, token, socket);
    return response;
  }
  if (url.pathname === "/durum") {
    return new Response(JSON.stringify({ ok: true, bagli: local.size, kv: !!kv, bus: !!bus, t: Date.now() }), { headers: { "content-type": "application/json; charset=utf-8", "access-control-allow-origin": "*" } });
  }
  return new Response("Yüz Yüze sunucusu çalışıyor ✓", { headers: { "content-type": "text/plain; charset=utf-8" } });
});
