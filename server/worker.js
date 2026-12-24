// Máy chủ bản quyền Hải đồ VN (Cloudflare Worker + KV "LIC")
// - Khoá ký ECDSA P-256 được tạo tự động lần đầu và chỉ nằm trong KV (không ở đâu khác).
// - /trial: cấp mã dùng thử 7 ngày tính từ lần ĐẦU TIÊN máy đó liên hệ (cài lại app cũng không reset).
// - /redeem: đổi mã ngắn (HD-XXXX-XXXX-XX) lấy giấy phép ký số gắn với ID máy.
// - /admin: trang quản lý của chủ phần mềm (đặt mật khẩu ở lần mở đầu tiên).
// - Chủ phần mềm có thể bấm "End" để chấm dứt dùng thử của một máy từ xa (bấm "Mở lại" để hoàn tác).
// - Thanh toán QR tự động (SePay + VietinBank):
//     /pay            trang thanh toán cho khách (nhập ID máy hoặc mở bằng /pay?id=...&app=...)
//     /pay/prices     giá từng app (giá 0 = không bán qua QR)
//     /pay/order      tạo đơn: trả về mã QR VietQR có sẵn số tiền + nội dung "SEVQR HDVNxxxxxx"
//     /pay/status     app/trang hỏi đơn đã trả tiền chưa; đã trả thì trả về giấy phép
//     /payqr.js       module nút QR dùng chung (app tải về khi có mạng)
//     /sepay          SePay gọi vào khi tài khoản có tiền vào → tự cộng 365 ngày cho máy
// - Loa báo tiền CYD SmartHub (kiểu TingBox):
//     /cyd/pay?since=N   thiết bị hỏi giao dịch tiền vào mới (header X-Device-Key = biến bí mật CYD_KEY)
//     /cyd/test?amount=N thiết bị/chủ máy tạo 1 giao dịch thử để nghe loa đọc
//     /cyd/voice/*       thiết bị tự tải bộ giọng đọc về thẻ SD
//     Nên gắn D1 tên PAYDB để báo gần như tức thì; không gắn thì dùng KV (có thể trễ tới ~60 giây)
const TRIAL_DAYS = 7; const trialDays = p => /^draftsurvey/i.test(String(p || "")) ? 15 : /^sotay/i.test(String(p || "")) ? 14 : TRIAL_DAYS;   // Draft Survey Pro: 15 ngày
const EPOCH = Date.UTC(2025, 0, 1);
const B32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";
const CORS = { "Access-Control-Allow-Origin": "*", "Access-Control-Allow-Methods": "GET,POST,OPTIONS", "Access-Control-Allow-Headers": "Content-Type" };
// Ghi bản ghi k:/l:/t: kèm "metadata" (≤ 1 KB) để trang quản trị đọc danh sách bằng LIC.list mà không cần
// gọi LIC.get từng bản ghi (Cloudflare giới hạn 1.000 thao tác KV mỗi lượt gọi → trang quản trị không sập khi nhiều máy).
function wrapKV(kv) {
  return new Proxy(kv, { get(t, prop) {
    if (prop === "put") return (key, val, opts) => {
      if (/^[ktl]:/.test(key) && typeof val === "string" && val.length <= 1000 && !(opts && opts.metadata)) {
        try { opts = { ...(opts || {}), metadata: JSON.parse(val) }; } catch (e) {}
      }
      return t.put(key, val, opts);
    };
    const v = t[prop]; return typeof v === "function" ? v.bind(t) : v;
  } });
}
// Phiên đăng nhập quản trị: mã ký HMAC hết hạn sau 12 giờ, khoá ký = băm mật khẩu (đổi mật khẩu là mọi phiên cũ hết hiệu lực).
// Trình duyệt chỉ giữ mã phiên, không giữ mật khẩu.
async function hmacHex(keyStr, msg) {
  const k = await crypto.subtle.importKey("raw", new TextEncoder().encode(keyStr), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return [...new Uint8Array(await crypto.subtle.sign("HMAC", k, new TextEncoder().encode(msg)))].map(b => b.toString(16).padStart(2, "0")).join("");
}
async function mkTok(pw) { const exp = Date.now() + 12 * 3600000; return exp + "." + await hmacHex(pw.h, "adm|" + exp); }
async function okTok(pw, tok) {
  const m = /^(\d+)\.([0-9a-f]{64})$/.exec(String(tok || "")); if (!m || +m[1] < Date.now()) return false;
  const want = await hmacHex(pw.h, "adm|" + m[1]); let d = 0; for (let i = 0; i < 64; i++) d |= want.charCodeAt(i) ^ m[2].charCodeAt(i); return d === 0;
}
const json = (o, s = 200) => new Response(JSON.stringify(o), { status: s, headers: { "Content-Type": "application/json; charset=utf-8", "Cache-Control": "no-store", ...CORS } });
const enc = new TextEncoder();

function b32(bytes) {
  let bits = 0, val = 0, out = "";
  for (const b of bytes) { val = (val << 8) | b; bits += 8; while (bits >= 5) { out += B32[(val >>> (bits - 5)) & 31]; bits -= 5; } }
  if (bits > 0) out += B32[(val << (5 - bits)) & 31];
  return out;
}
function randKey() {
  const r = crypto.getRandomValues(new Uint8Array(7));
  const s = b32(r).slice(0, 10);
  return "HD-" + s.slice(0, 4) + "-" + s.slice(4, 8) + "-" + s.slice(8, 10);
}
const normKey = k => { const s = String(k || "").toUpperCase().replace(/[^0-9A-Z]/g, "").replace(/O/g, "0").replace(/[IL]/g, "1"); return s.length === 12 && s.startsWith("HD") ? "HD-" + s.slice(2, 6) + "-" + s.slice(6, 10) + "-" + s.slice(10, 12) : null; };
const validId = id => typeof id === "string" && /^[AW][0-9A-Z]{11}$/.test(id);

async function keys(env) {
  let priv = await env.LIC.get("key:priv", "json"), pub = await env.LIC.get("key:pub", "json");
  if (!priv || !pub) {
    const kp = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
    priv = await crypto.subtle.exportKey("jwk", kp.privateKey);
    pub = await crypto.subtle.exportKey("jwk", kp.publicKey);
    // không ghi đè nếu một yêu cầu song song đã tạo trước
    const again = await env.LIC.get("key:priv", "json");
    if (again) { priv = again; pub = await env.LIC.get("key:pub", "json"); }
    else { await env.LIC.put("key:priv", JSON.stringify(priv)); await env.LIC.put("key:pub", JSON.stringify(pub)); }
  }
  return { priv, pub: { kty: pub.kty, crv: pub.crv, x: pub.x, y: pub.y } };
}

// mã giấy phép = base32( ver(1) | loại(1: 1 dùng thử, 2 bản quyền) | hết hạn tính bằng phút từ 2025-01-01 (4) | chữ ký(64) )
async function issue(env, id, type, expMs) {
  const { priv } = await keys(env);
  const k = await crypto.subtle.importKey("jwk", priv, { name: "ECDSA", namedCurve: "P-256" }, false, ["sign"]);
  const mins = Math.max(0, Math.floor((expMs - EPOCH) / 60000));
  const p = new Uint8Array([1, type, (mins >>> 24) & 255, (mins >>> 16) & 255, (mins >>> 8) & 255, mins & 255]);
  const msg = new Uint8Array([...p, ...enc.encode("HDVN|" + id)]);
  const sig = new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, k, msg));
  return b32(new Uint8Array([...p, ...sig]));
}

async function hashPw(pw, salt) {
  const k = await crypto.subtle.importKey("raw", enc.encode(pw), "PBKDF2", false, ["deriveBits"]);
  const bits = await crypto.subtle.deriveBits({ name: "PBKDF2", hash: "SHA-256", salt: enc.encode(salt), iterations: 100000 }, k, 256);
  return b32(new Uint8Array(bits));
}

async function bestLicense(env, id, now) {
  const l = await env.LIC.get("l:" + id, "json");
  if (l && l.exp > now) return { code: await issue(env, id, 2, l.exp), type: "paid", exp: l.exp, days: l.pkg || l.days || 0, now };
  return null;
}

// ---- Chuyển bản quyền sang máy mới ----
// l:<id cũ> giữ lại để tra cứu, được đánh dấu movedTo + exp = lúc chuyển (hết hạn ngay). Máy cũ hỏi máy chủ sẽ nhận
// { type:"revoked", revoked:true } → app (bản có hỗ trợ) xoá giấy phép trong máy và khoá lại. Mua/cấp mã mới cho máy cũ
// sẽ ghi bản ghi mới (không còn movedTo) → máy cũ dùng lại bình thường.
const fmtIdS = s => s && s.length === 12 ? s.slice(0, 4) + "-" + s.slice(4, 8) + "-" + s.slice(8) : s;
async function movedInfo(env, id) {
  const l = await env.LIC.get("l:" + id, "json");
  if (!l || !l.movedTo || l.exp > Date.now()) return null;
  const msg = "Bản quyền của máy này đã được chuyển sang máy " + fmtIdS(l.movedTo) + " lúc " + new Date(l.movedAt || l.exp).toISOString().slice(0, 10) + ". Liên hệ Mr Công 0586 568 569 nếu cần hỗ trợ.";
  return { type: "revoked", revoked: true, movedTo: l.movedTo, error: msg };
}

// ---- Thông báo phiên bản mới ----
// cfg:upd = { haido|draftsurvey|sotay: { android:{ver,url}, windows:{ver,url}, note } }
const APPS = [{ key: "haido", name: "Hải đồ VN" }, { key: "draftsurvey", name: "Draft Survey Pro" }, { key: "sotay", name: "Sổ tay hàng hải" }, { key: "searoute", name: "SeaRoute Planner" }, { key: "opencpn", name: "OpenCPN tiếng Việt" }, { key: "navionics", name: "Cài đặt Navionics" }, { key: "haidov2", name: "Hải đồ V2" }, { key: "maritime", name: "Maritime English" }, { key: "gpsportable", name: "GPS Portable" }];
const appKey = p => /^gpsportable/i.test(String(p || "")) ? "gpsportable" : /^maritime/i.test(String(p || "")) ? "maritime" : /^haidov2/i.test(String(p || "")) ? "haidov2" : /^draftsurvey/i.test(String(p || "")) ? "draftsurvey" : /^sotay/i.test(String(p || "")) ? "sotay" : /^searoute/i.test(String(p || "")) ? "searoute" : /^opencpn/i.test(String(p || "")) ? "opencpn" : /^navionics/i.test(String(p || "")) ? "navionics" : "haido";
const devKey = (id, p) => id && id[0] === "W" ? "windows" : id && id[0] === "A" ? "android" : /win/i.test(String(p || "")) ? "windows" : "android";
const verCmp = (a, b) => { const x = String(a || "").replace(/^v/i, "").split(/[^0-9]+/).filter(Boolean).map(Number), y = String(b || "").replace(/^v/i, "").split(/[^0-9]+/).filter(Boolean).map(Number); for (let i = 0; i < Math.max(x.length, y.length); i++) { const d = (x[i] || 0) - (y[i] || 0); if (d) return d; } return 0; };
async function updCfg(env) {
  const c = await env.LIC.get("cfg:upd", "json") || {};
  for (const a of APPS) { c[a.key] = c[a.key] || {}; for (const d of ["android", "windows"]) c[a.key][d] = c[a.key][d] || { ver: "", url: "" }; c[a.key].note = c[a.key].note || ""; }
  return c;
}
// thông tin cập nhật cho một máy: null nếu đang dùng bản mới nhất
async function updFor(env, plat, ver, id) {
  const c = await updCfg(env), a = c[appKey(plat)], d = a[devKey(id, plat)];
  if (!d.ver || !ver || verCmp(d.ver, ver) <= 0) return null;
  return { ver: d.ver, url: d.url, note: a.note, msg: "Đã có phiên bản mới " + d.ver + " (máy đang dùng " + ver + ")" + (a.note ? ": " + a.note : "") };
}

// ---- Một điện thoại = một ID, dù cài lại app ----
// ID máy Android tính từ ANDROID_ID, mà mã này đổi khi app được ký bằng khoá khác (bản cũ / bản CH Play / bản APK).
// App từ 1.37 gửi thêm hw = băm của mã phần cứng (không đổi khi cài lại). h:<hw> = { id, ids } nhớ ID đang dùng của máy đó.
// ID nào còn bản quyền thì được giữ; không ID nào còn thì giữ ID đầu tiên (cài lại không được dùng thử lại từ đầu).
const HW_RE = /^[0-9A-HJKMNP-TV-Z]{26}$/, HW_MAX = 20;
async function sameDevice(env, id, hw, now) {
  if (id[0] !== "A" || !HW_RE.test(String(hw || ""))) return id;
  const m = await env.LIC.get("h:" + hw, "json");
  if (!m || !validId(m.id)) { await env.LIC.put("h:" + hw, JSON.stringify({ id, ids: [id], at: now })); return id; }
  if (m.id === id) return id;
  const ids = Array.isArray(m.ids) ? [...m.ids] : [m.id];
  if (!ids.includes(id)) { if (ids.length >= HW_MAX) return id; ids.push(id); }   // quá nhiều ID chung một mã phần cứng: máy nhái trùng mã, không gộp nữa
  const [a, b] = await Promise.all([env.LIC.get("l:" + m.id, "json"), env.LIC.get("l:" + id, "json")]);
  const left = l => l && !l.movedTo && l.exp > now ? l.exp : 0;
  const use = left(b) > left(a) || (!left(a) && a && a.movedTo === id) ? id : m.id;
  if (use !== m.id || ids.length !== (m.ids || []).length) await env.LIC.put("h:" + hw, JSON.stringify({ id: use, ids, at: now }));
  return use;
}

// hạn dùng thử của một máy (nếu đã bị End thì hết hạn ngay tại lúc End)
const trialExp = t => t.ended ? Math.min(t.ended, t.first + trialDays(t.plat) * 86400000) : t.first + trialDays(t.plat) * 86400000;

// ---- Thanh toán QR qua SePay ----
// cfg:pay = { acct, owner, price:{haido,draftsurvey,sotay}, key }   (key = API Key dán vào SePay)
// o:HDVNxxxxxx = đơn hàng;  oi:<id>:<app> = đơn đang chờ của máy (dùng lại trong 1 ngày)
// tx:<id SePay> = giao dịch đã nhận (thông tin nằm trong metadata để trang quản lý liệt kê nhanh)
const PAY_DAYS = 365;
const payDays = k => (k === "navionics" || k === "haidov2") ? 36500 : PAY_DAYS;   // Cài đặt Navionics: bản quyền vĩnh viễn (100 năm)
const BANK = { bin: "970415", name: "VietinBank" };
const ORDER_RE = /^HDVN[0-9A-Z]{6}$/;
const cleanId = s => String(s || "").toUpperCase().replace(/[^0-9A-Z]/g, "");
const appNameOf = k => (APPS.find(a => a.key === k) || APPS[0]).name;
async function payCfg(env) {
  const c = await env.LIC.get("cfg:pay", "json") || {};
  c.acct = c.acct || "100871731910"; c.owner = c.owner || ""; c.price = c.price || {};
  let seeded = false;
  if (c.price.navionics === undefined) { c.price.navionics = 1000000; seeded = true; }
  if (c.price.gpsportable === undefined) { c.price.gpsportable = 300000; seeded = true; }   // GPS Portable: 300.000 đ / 1 năm
  for (const a of APPS) c.price[a.key] = +c.price[a.key] || 0;
  if (seeded && c.key) await env.LIC.put("cfg:pay", JSON.stringify(c));
  if (!c.key) { c.key = b32(crypto.getRandomValues(new Uint8Array(20))); await env.LIC.put("cfg:pay", JSON.stringify(c)); }
  return c;
}
// Chuỗi VietQR (chuẩn EMVCo/NAPAS) – app có thể tự vẽ QR từ chuỗi này, không cần mạng ngoài
const tlv = (t, v) => t + String(v.length).padStart(2, "0") + v;
function crc16(s) {
  let c = 0xFFFF;
  for (const ch of enc.encode(s)) { c ^= ch << 8; for (let i = 0; i < 8; i++) c = (c & 0x8000) ? ((c << 1) ^ 0x1021) & 0xFFFF : (c << 1) & 0xFFFF; }
  return c.toString(16).toUpperCase().padStart(4, "0");
}
function vietqr(acct, amount, info) {
  const mai = tlv("00", "A000000727") + tlv("01", tlv("00", BANK.bin) + tlv("01", acct)) + tlv("02", "QRIBFTTA");
  const s = tlv("00", "01") + tlv("01", "12") + tlv("38", mai) + tlv("53", "704") + tlv("54", String(amount)) + tlv("58", "VN") + tlv("62", tlv("08", info)) + "6304";
  return s + crc16(s);
}
// VietinBank qua SePay: nội dung chuyển khoản BẮT BUỘC bắt đầu bằng "SEVQR" thì SePay mới nhận được giao dịch
const payNote = code => "SEVQR " + code;
function payInfo(c, code, o, origin) {
  return {
    status: "pending", code, id: o.id, app: o.app, appName: appNameOf(o.app), amount: o.amount, days: o.days,
    bank: BANK.name, acct: c.acct, owner: c.owner, content: payNote(code),
    qr: vietqr(c.acct, o.amount, payNote(code)),
    qrImg: "https://img.vietqr.io/image/" + BANK.bin + "-" + c.acct + "-qr_only.png?amount=" + o.amount + "&addInfo=" + encodeURIComponent(payNote(code)) + (c.owner ? "&accountName=" + encodeURIComponent(c.owner) : ""),
    page: origin + "/pay?o=" + code
  };
}
// cộng thêm ngày bản quyền cho một máy (nối tiếp nếu còn hạn)
async function addDays(env, id, days, key, note, now) {
  const l = await env.LIC.get("l:" + id, "json");
  const exp = Math.max(now, l && l.exp || 0) + days * 86400000;
  await env.LIC.put("l:" + id, JSON.stringify({ exp, days, key, note: (l && l.note) || note, at: now }));
  return exp;
}
async function putTx(env, rec) {
  if (rec.content && JSON.stringify(rec).length > 900) rec.content = rec.content.slice(0, 60);
  await env.LIC.put("tx:" + rec.tx, "1", { expirationTtl: 400 * 86400, metadata: rec });
}

// ===== Loa báo tiền CYD SmartHub =====
async function cydDb(env) {
  if (!env.PAYDB) return null;
  if (!cydDb.ready) {
    await env.PAYDB.prepare("CREATE TABLE IF NOT EXISTS cyd_pay (seq INTEGER PRIMARY KEY AUTOINCREMENT, tx TEXT UNIQUE, amount INTEGER, content TEXT, bank TEXT, at INTEGER)").run();
    cydDb.ready = true;
  }
  return env.PAYDB;
}
async function cydPush(env, item) {   // item: { tx, amount, content, bank, at(giây) }
  try {
    const db = await cydDb(env);
    if (db) {
      await db.prepare("INSERT OR IGNORE INTO cyd_pay (tx, amount, content, bank, at) VALUES (?, ?, ?, ?, ?)")
        .bind(item.tx, item.amount, item.content, item.bank, item.at).run();
      await db.prepare("DELETE FROM cyd_pay WHERE seq <= (SELECT MAX(seq) FROM cyd_pay) - 300").run();
    } else {
      const log = await env.LIC.get("cyd:log", "json") || { seq: 0, items: [] };
      if (log.items.some(x => x.tx === item.tx)) return;
      log.items.push({ seq: ++log.seq, ...item });
      log.items = log.items.slice(-30);
      await env.LIC.put("cyd:log", JSON.stringify(log));
    }
  } catch (e) { /* lỗi loa báo tiền không được làm hỏng luồng bản quyền */ }
}
// Bộ giọng đọc cho loa (lưu trong D1, chia ~200 KB/phần, mỗi phần chứa nguyên vẹn các file .wav)
//   GET  /cyd/voice/info        → { ver, parts, files, bytes }        (header X-Device-Key)
//   GET  /cyd/voice/part?i=N    → dữ liệu phần N, header X-Crc = CRC32 (header X-Device-Key)
//   POST /cyd/voice/put?i=N&crc=C | ?meta=1  nạp bộ giọng – chỉ khi bảng cyd_kv có 'upload_token' tạm
async function cydVoice(req, env, path) {
  const db = env.PAYDB;
  if (!db) return json({ error: "Chưa gắn D1 PAYDB" }, 500);
  if (!cydVoice.ready) {
    await db.prepare("CREATE TABLE IF NOT EXISTS cyd_voice (part INTEGER PRIMARY KEY, crc INTEGER, data BLOB)").run();
    await db.prepare("CREATE TABLE IF NOT EXISTS cyd_kv (k TEXT PRIMARY KEY, v TEXT)").run();
    cydVoice.ready = true;
  }
  const q = new URL(req.url).searchParams;
  if (path === "/cyd/voice/put" && req.method === "POST") {
    const tok = await db.prepare("SELECT v FROM cyd_kv WHERE k = 'upload_token'").first("v");
    if (!tok || tok.length < 24 || req.headers.get("X-Upload-Token") !== tok) return json({ error: "Không có quyền" }, 401);
    if (q.has("meta")) {
      const m = JSON.stringify(JSON.parse(await req.text()));
      await db.prepare("INSERT OR REPLACE INTO cyd_kv (k, v) VALUES ('voice', ?)").bind(m).run();
      return json({ ok: true });
    }
    const i = parseInt(q.get("i"), 10), crc = parseInt(q.get("crc"), 10);
    const buf = await req.arrayBuffer();
    if (!(i >= 0) || !(crc >= 0) || !buf.byteLength || buf.byteLength > 1000000) return json({ error: "Phần không hợp lệ" }, 400);
    await db.prepare("INSERT OR REPLACE INTO cyd_voice (part, crc, data) VALUES (?, ?, ?)").bind(i, crc, buf).run();
    return json({ ok: true, i, n: buf.byteLength });
  }
  const devKey = req.headers.get("X-Device-Key") || "";
  if (!env.CYD_KEY || devKey !== env.CYD_KEY) return json({ error: "Sai khóa thiết bị" }, 401);
  if (path === "/cyd/voice/info") {
    const m = await db.prepare("SELECT v FROM cyd_kv WHERE k = 'voice'").first("v");
    return m ? new Response(m, { headers: { "Content-Type": "application/json" } }) : json({ error: "Máy chủ chưa có bộ giọng" }, 404);
  }
  if (path === "/cyd/voice/part") {
    const row = await db.prepare("SELECT crc, data FROM cyd_voice WHERE part = ?").bind(parseInt(q.get("i"), 10) || 0).first();
    if (!row) return json({ error: "Không có phần này" }, 404);
    const b = new Uint8Array(row.data);
    return new Response(b, { headers: { "Content-Type": "application/octet-stream", "Content-Length": String(b.byteLength), "X-Crc": String(row.crc) } });
  }
  return json({ error: "Không có" }, 404);
}

async function cydPoll(env, since) {   // → { last, history, items }
  const db = await cydDb(env);
  let max = 0, items = [];
  if (db) {
    max = (await db.prepare("SELECT MAX(seq) AS m FROM cyd_pay").first("m")) || 0;
    if (since < 0 || since > max) {
      const r = await db.prepare("SELECT seq, amount, content, bank, at FROM cyd_pay ORDER BY seq DESC LIMIT 10").all();
      return { last: max, history: true, items: (r.results || []).reverse() };
    }
    const r = await db.prepare("SELECT seq, amount, content, bank, at FROM cyd_pay WHERE seq > ? ORDER BY seq LIMIT 10").bind(since).all();
    items = r.results || [];
  } else {
    const log = await env.LIC.get("cyd:log", "json") || { seq: 0, items: [] };
    max = log.seq;
    const strip = ({ tx, ...x }) => x;
    if (since < 0 || since > max) return { last: max, history: true, items: log.items.slice(-10).map(strip) };
    items = log.items.filter(x => x.seq > since).slice(0, 10).map(strip);
  }
  return { last: items.length ? items[items.length - 1].seq : since, history: false, items };
}

async function api(req, env, path) {
  const now = Date.now();
  let body = {};
  try { body = await req.json(); } catch (e) {}
  const ip = req.headers.get("CF-Connecting-IP") || "?";

  if (path === "/trial") {
    if (!validId(body.id)) return json({ error: "ID máy không hợp lệ" }, 400);
    const id = await sameDevice(env, body.id, body.hw, now);   // có thể khác body.id khi app vừa được cài lại → app nhận ID này
    const plat = String(body.plat || "").slice(0, 20), ver = String(body.ver || "").slice(0, 10);
    const upd = await updFor(env, plat, ver, id);
    const paid = await bestLicense(env, id, now);
    if (paid) return json({ ...paid, id, upd });
    const moved = await movedInfo(env, id);
    if (moved) return json({ ...moved, id, now, upd });
    let t = await env.LIC.get("t:" + id, "json");
    if (!t) { t = { first: now, plat, ver, ip }; await env.LIC.put("t:" + id, JSON.stringify(t)); }
    else if ((ver && ver !== t.ver) || (plat && !t.plat)) {   // chỉ ghi khi đổi phiên bản (tiết kiệm lượt ghi KV)
      if (ver) t.ver = ver; if (plat && !t.plat) t.plat = plat; t.seen = now;
      await env.LIC.put("t:" + id, JSON.stringify(t));
    }
    const exp = trialExp(t);
    const l = await env.LIC.get("l:" + id, "json");
    return json({ code: await issue(env, id, 1, exp), type: "trial", id, exp, now, first: t.first, ended: !!t.ended, expiredPaid: l ? l.exp : null, upd });
  }

  if (path === "/redeem") {
    const id = body.id, key = normKey(body.key);
    if (!validId(id)) return json({ error: "ID máy không hợp lệ" }, 400);
    const failK = "fail:" + ip, fails = +(await env.LIC.get(failK) || 0);
    if (fails >= 15) return json({ error: "Nhập sai quá nhiều lần, thử lại sau 30 phút" }, 429);
    const k = key && await env.LIC.get("k:" + key, "json");
    if (!k || k.revoked) { await env.LIC.put(failK, String(fails + 1), { expirationTtl: 1800 }); return json({ error: "Mã kích hoạt không đúng" }, 404); }
    if (k.id && k.id !== id) return json({ error: "Mã này đã kích hoạt cho máy khác" }, 409);
    if (k.id === id && k.exp) {
      const moved = await movedInfo(env, id);
      if (moved) return json(moved, 409);
      return json({ code: await issue(env, id, 2, k.exp), type: "paid", exp: k.exp, now });
    }
    if (k.forId && k.forId !== id) return json({ error: "Mã này được cấp cho máy khác" }, 409);
    if (k.reissueFrom) {   // mã cấp lại: máy nhập mã nhận đúng phần hạn còn lại của máy cũ; máy cũ bị chặn (trừ khi chính là máy cũ)
      const from = k.reissueFrom, lf = await env.LIC.get("l:" + from, "json");
      const left = (k.untilExp || 0) - now;
      if (!lf || lf.movedTo || left <= 0) return json({ error: "Mã cấp lại không còn hiệu lực (bản quyền gốc đã hết hạn hoặc đã chuyển)" }, 409);
      let exp;
      if (id === from) {
        exp = k.untilExp;
        const nl = { ...lf, exp }; delete nl.reissueKey;
        await env.LIC.put("l:" + id, JSON.stringify(nl));
      } else {
        const lt = await env.LIC.get("l:" + id, "json");
        exp = (lt && lt.exp > now && !lt.movedTo ? lt.exp : now) + left;
        await env.LIC.put("l:" + id, JSON.stringify({ exp, days: Math.ceil(left / 86400000), pkg: lf.pkg || lf.days || 0, key, note: k.note || lf.note || "", at: now, from }));
        const ol = { ...lf, exp: now, oldExp: lf.exp, movedTo: id, movedAt: now }; delete ol.reissueKey;
        await env.LIC.put("l:" + from, JSON.stringify(ol));
      }
      k.id = id; k.exp = exp; k.usedAt = now;
      await env.LIC.put("k:" + key, JSON.stringify(k));
      return json({ code: await issue(env, id, 2, exp), type: "paid", exp, days: lf.pkg || lf.days || 0, now });
    }
    const l = await env.LIC.get("l:" + id, "json");
    const exp = Math.max(now, l && l.exp || 0) + k.days * 86400000;   // gia hạn nối tiếp nếu còn hạn
    await env.LIC.put("l:" + id, JSON.stringify({ exp, days: k.days, key, note: k.note || (l && l.note) || "", at: now }));
    k.id = id; k.exp = exp; k.usedAt = now;
    await env.LIC.put("k:" + key, JSON.stringify(k));
    return json({ code: await issue(env, id, 2, exp), type: "paid", exp, days: k.days, now });
  }

  if (path === "/lic") {   // app trả phí (không dùng thử) hỏi: máy này đã có bản quyền chưa? Chỉ đọc, không tạo bản ghi.
    const id = body.id;
    if (!validId(id)) return json({ error: "ID máy không hợp lệ" }, 400);
    return json(await bestLicense(env, id, now) || { ...(await movedInfo(env, id) || { type: "none" }), now });
  }

  if (path === "/update") {   // app hỏi có bản mới không: { plat, ver, id? }
    return json({ upd: await updFor(env, String(body.plat || ""), String(body.ver || ""), body.id) });
  }

  if (path === "/pub") return json({ jwk: (await keys(env)).pub });

  // ---- Thanh toán QR ----
  if (path === "/pay/prices") {
    const c = await payCfg(env);
    return json({ apps: APPS.filter(a => c.price[a.key] > 0).map(a => ({ key: a.key, name: a.name, amount: c.price[a.key], days: payDays(a.key) })) });
  }

  if (path === "/pay/order") {   // { id, plat } → thông tin chuyển khoản + mã QR
    const id = cleanId(body.id);
    if (!validId(id)) return json({ error: "ID máy không hợp lệ (dạng AXXX-XXXX-XXXX hoặc WXXX-XXXX-XXXX)" }, 400);
    const app = appKey(body.plat), c = await payCfg(env), amount = c.price[app];
    if (!amount) return json({ error: "Ứng dụng này chưa mở bán qua QR, vui lòng liên hệ người bán" }, 400);
    let code = await env.LIC.get("oi:" + id + ":" + app), o = code && await env.LIC.get("o:" + code, "json");
    if (!o || o.status !== "pending" || o.amount !== amount) {
      do { code = "HDVN" + b32(crypto.getRandomValues(new Uint8Array(4))).slice(0, 6); } while (await env.LIC.get("o:" + code));
      o = { id, app, plat: String(body.plat || "").slice(0, 20), amount, days: payDays(app), created: now, status: "pending", ip };
      await env.LIC.put("o:" + code, JSON.stringify(o), { expirationTtl: 7 * 86400 });
      await env.LIC.put("oi:" + id + ":" + app, code, { expirationTtl: 86400 });
    }
    return json(payInfo(c, code, o, new URL(req.url).origin));
  }

  if (path === "/pay/status") {   // { code } → pending (kèm thông tin QR) | paid (kèm giấy phép)
    const code = cleanId(body.code);
    const o = ORDER_RE.test(code) && await env.LIC.get("o:" + code, "json");
    if (!o) return json({ error: "Không có đơn này hoặc đơn đã hết hạn (quá 7 ngày)" }, 404);
    if (o.status !== "paid") return json(payInfo(await payCfg(env), code, o, new URL(req.url).origin));
    const lic = await bestLicense(env, o.id, now);
    return json({ status: "paid", id: o.id, app: o.app, appName: appNameOf(o.app), ...(lic || { exp: o.exp }) });
  }

  if (path === "/cyd/pay" || path === "/cyd/test") {   // loa báo tiền CYD SmartHub
    const devKey = req.headers.get("X-Device-Key") || "";
    if (!env.CYD_KEY || devKey !== env.CYD_KEY) return json({ error: "Sai khóa thiết bị" }, 401);
    const q = new URL(req.url).searchParams;
    if (path === "/cyd/test") {
      const amount = Math.max(1000, Math.min(999999999, Math.round(+q.get("amount") || 123000)));
      await cydPush(env, { tx: "TEST" + now, amount, content: "THU NGHIEM LOA BAO TIEN", bank: "Thử nghiệm", at: Math.floor(now / 1000) });
      return json({ ok: true, amount });
    }
    const since = q.has("since") ? parseInt(q.get("since"), 10) : -1;
    return json(await cydPoll(env, Number.isFinite(since) ? since : -1));
  }

  if (path === "/sepay") {   // webhook SePay (kiểu chứng thực: API Key)
    const c = await payCfg(env);
    const auth = (req.headers.get("Authorization") || "").replace(/^apikey\s+/i, "");
    if (!auth || auth !== c.key) return json({ success: false, error: "Sai API Key" }, 401);
    const tx = String(body.id || "").replace(/[^0-9A-Za-z_-]/g, "").slice(0, 40);
    if (!tx) return json({ success: false, error: "Thiếu id giao dịch" }, 400);
    if (body.transferType && body.transferType !== "in") return json({ success: true, skip: "tiền ra" });
    if (await env.LIC.get("tx:" + tx)) return json({ success: true, dup: true });   // SePay gửi lại
    const amount = Math.round(+body.transferAmount || 0);
    const flat = (String(body.content || "") + " " + String(body.description || "") + " " + String(body.code || "")).toUpperCase().replace(/[^0-9A-Z]/g, "");
    let code = null, o = null, seen = false;
    for (const m of flat.matchAll(/HDVN([0-9A-Z]{6})/g)) {
      seen = true;
      const x = await env.LIC.get("o:HDVN" + m[1], "json");
      if (x) { code = "HDVN" + m[1]; o = x; break; }
    }
    const rec = { tx, amount, content: String(body.content || "").slice(0, 150), ref: String(body.referenceCode || "").slice(0, 30), date: String(body.transactionDate || "").slice(0, 20), at: now };
    if (o && o.status === "pending" && amount >= o.amount) {
      const exp = await addDays(env, o.id, o.days, "QR " + code, "QR tự động · " + appNameOf(o.app), now);
      o.status = "paid"; o.paidAt = now; o.tx = tx; o.paidAmount = amount; o.exp = exp;
      await env.LIC.put("o:" + code, JSON.stringify(o));   // không đặt hạn: giữ làm lịch sử
      Object.assign(rec, { code, id: o.id, app: o.app, exp, ok: true });
    } else {
      if (o) Object.assign(rec, { code, id: o.id, app: o.app });
      rec.why = o ? (o.status !== "pending" ? "Đơn này đã thanh toán trước đó" : "Chuyển thiếu, cần " + o.amount + "đ")
        : seen ? "Mã đơn sai hoặc đơn đã hết hạn" : "Không có mã HDVN trong nội dung";
      if (!seen) rec.other = true;   // có thể là tiền chuyển khoản khác, không phải mua bản quyền
    }
    await putTx(env, rec);
    if (amount > 0) await cydPush(env, { tx, amount, content: String(body.content || "").slice(0, 80), bank: String(body.gateway || "").slice(0, 20), at: Math.floor(now / 1000) });
    return json({ success: true, ok: !!rec.ok });
  }

  // Kho hải đồ trên Google Drive: 3 mục, mỗi mục gán một thư mục (đặt ở trang quản lý)
  if (path === "/charts") {
    const cfg = await driveCfg(env);
    return json({ cats: DRIVE_CATS.map(c => ({ key: c.key, name: cfg[c.key] && cfg[c.key].name || c.name, ready: !!(cfg[c.key] && cfg[c.key].folder) })) });
  }
  if (path === "/charts/list") {
    const cfg = await driveCfg(env), c = cfg[body.cat];
    if (!c || !c.folder) return json({ error: "Mục này chưa có hải đồ" }, 404);
    try { return json({ name: c.name, files: await addSizes(env, await listDrive(c.folder, 0)) }); }
    catch (e) { return json({ error: e.message }, 502); }
  }

  if (path === "/admin/api") {
    const a = body.action;
    const pw = await env.LIC.get("admin:pw", "json");
    if (a === "status") return json({ hasPw: !!pw });
    if (a === "setpw") {
      if (pw) return json({ error: "Đã có mật khẩu" }, 403);
      // đặt mật khẩu lần đầu phải kèm khoá bí mật ADMIN_INIT_KEY (biến bí mật của Worker) – người lạ không chiếm được trang quản trị
      if (!env.ADMIN_INIT_KEY || String(body.init || "") !== env.ADMIN_INIT_KEY) return json({ error: "Cần khoá khởi tạo (ADMIN_INIT_KEY) để đặt mật khẩu lần đầu" }, 403);
      if (!body.newpw || String(body.newpw).length < 6) return json({ error: "Mật khẩu tối thiểu 6 ký tự" }, 400);
      const salt = b32(crypto.getRandomValues(new Uint8Array(10)));
      await env.LIC.put("admin:pw", JSON.stringify({ salt, h: await hashPw(String(body.newpw), salt) }));
      return json({ ok: true });
    }
    const failK = "afail:" + ip, fails = +(await env.LIC.get(failK) || 0);
    if (fails >= 10) return json({ error: "Sai mật khẩu quá nhiều lần, thử lại sau 30 phút" }, 429);
    const tokOk = pw && body.tok && await okTok(pw, body.tok);
    if (!tokOk && (!pw || await hashPw(String(body.pw || ""), pw.salt) !== pw.h)) { await env.LIC.put(failK, String(fails + 1), { expirationTtl: 1800 }); return json({ error: body.tok && !body.pw ? "Phiên đăng nhập đã hết hạn" : "Sai mật khẩu" }, 401); }
    if (a === "login") return json({ ok: true, tok: await mkTok(pw) });
    if (a === "chpw") {
      if (!body.newpw || String(body.newpw).length < 6) return json({ error: "Mật khẩu tối thiểu 6 ký tự" }, 400);
      const salt = b32(crypto.getRandomValues(new Uint8Array(10)));
      const npw = { salt, h: await hashPw(String(body.newpw), salt) };
      await env.LIC.put("admin:pw", JSON.stringify(npw));
      return json({ ok: true, tok: await mkTok(npw) });
    }
    if (a === "newkey") {
      const days = Math.max(1, Math.min(36500, parseInt(body.days, 10) || 365));
      const forId = body.id ? String(body.id).toUpperCase().replace(/[^0-9A-Z]/g, "") : null;
      if (forId && !validId(forId)) return json({ error: "ID máy không hợp lệ (dạng AXXX-XXXX-XXXX)" }, 400);
      let key; do { key = randKey(); } while (await env.LIC.get("k:" + key));
      await env.LIC.put("k:" + key, JSON.stringify({ days, note: String(body.note || "").slice(0, 200), created: now, forId }));
      return json({ key, days });
    }
    if (a === "grant") {   // cấp thẳng giấy phép cho một ID máy (khách không có mạng): trả về mã dài
      const id = String(body.id || "").toUpperCase().replace(/[^0-9A-Z]/g, "");
      if (!validId(id)) return json({ error: "ID máy không hợp lệ (dạng AXXX-XXXX-XXXX)" }, 400);
      const days = Math.max(1, Math.min(36500, parseInt(body.days, 10) || 365));
      const l = await env.LIC.get("l:" + id, "json");
      const exp = Math.max(now, l && l.exp || 0) + days * 86400000;
      await env.LIC.put("l:" + id, JSON.stringify({ exp, days, key: "(cấp trực tiếp)", note: String(body.note || (l && l.note) || "").slice(0, 200), at: now }));
      return json({ code: await issue(env, id, 2, exp), exp });
    }
    if (a === "transfer") {   // chuyển phần hạn còn lại từ máy cũ sang máy mới, rồi chặn máy cũ
      const from = cleanId(body.from), to = cleanId(body.to);
      if (!validId(from) || !validId(to)) return json({ error: "ID máy không hợp lệ (dạng AXXX-XXXX-XXXX hoặc WXXX-XXXX-XXXX)" }, 400);
      if (from === to) return json({ error: "ID máy cũ và máy mới trùng nhau" }, 400);
      const lf = await env.LIC.get("l:" + from, "json");
      if (!lf) return json({ error: "Máy cũ " + fmtIdS(from) + " không có bản quyền" }, 404);
      if (lf.movedTo) return json({ error: "Máy cũ đã được chuyển sang " + fmtIdS(lf.movedTo) + " trước đó" }, 409);
      const left = lf.exp - now;
      if (left <= 0) return json({ error: "Bản quyền của máy cũ đã hết hạn – không còn ngày để chuyển" }, 409);
      const lt = await env.LIC.get("l:" + to, "json");
      const base = lt && lt.exp > now && !lt.movedTo ? lt.exp : now;
      const exp = base + left;
      const note = String(body.note || lf.note || (lt && lt.note) || "").slice(0, 200);
      await env.LIC.put("l:" + to, JSON.stringify({ exp, days: Math.ceil(left / 86400000), pkg: lf.pkg || lf.days || 0, key: "(chuyển từ " + fmtIdS(from) + ")", note, at: now, from }));
      await env.LIC.put("l:" + from, JSON.stringify({ ...lf, exp: now, oldExp: lf.exp, movedTo: to, movedAt: now }));
      return json({ ok: true, from, to, exp, days: Math.ceil(left / 86400000), code: await issue(env, to, 2, exp) });
    }
    if (a === "reissue") {   // cấp lại mã HD-… cho khách đã mua, đúng phần hạn còn lại (máy cũ bị chặn khi mã được nhập ở máy khác)
      const from = cleanId(body.id);
      if (!validId(from)) return json({ error: "ID máy không hợp lệ" }, 400);
      const lf = await env.LIC.get("l:" + from, "json");
      if (!lf) return json({ error: "Máy " + fmtIdS(from) + " không có bản quyền" }, 404);
      if (lf.movedTo) return json({ error: "Máy này đã chuyển bản quyền sang " + fmtIdS(lf.movedTo) + " trước đó" }, 409);
      if (lf.exp <= now) return json({ error: "Bản quyền của máy này đã hết hạn – không còn ngày để cấp lại" }, 409);
      if (lf.reissueKey) {   // mã cấp lại trước đó chưa dùng → thu hồi, chỉ để 1 mã có hiệu lực
        const ok = await env.LIC.get("k:" + lf.reissueKey, "json");
        if (ok && !ok.id) { ok.revoked = true; await env.LIC.put("k:" + lf.reissueKey, JSON.stringify(ok)); }
      }
      let key; do { key = randKey(); } while (await env.LIC.get("k:" + key));
      const days = Math.ceil((lf.exp - now) / 86400000);
      await env.LIC.put("k:" + key, JSON.stringify({ days, note: String(body.note || lf.note || "").slice(0, 200) || ("cấp lại cho " + fmtIdS(from)), created: now, reissueFrom: from, untilExp: lf.exp }));
      await env.LIC.put("l:" + from, JSON.stringify({ ...lf, reissueKey: key }));
      return json({ key, days, exp: lf.exp });
    }
    if (a === "endtrial") {   // chấm dứt dùng thử của một máy từ xa (undo: mở lại)
      const id = String(body.id || "").toUpperCase().replace(/[^0-9A-Z]/g, "");
      const t = validId(id) && await env.LIC.get("t:" + id, "json");
      if (!t) return json({ error: "Không có máy dùng thử này" }, 404);
      if (body.undo) delete t.ended; else t.ended = now;
      await env.LIC.put("t:" + id, JSON.stringify(t));
      return json({ ok: true, ended: t.ended || null });
    }
    if (a === "updcfg") {
      if (body.set) {
        const cfg = {};
        for (const ap of APPS) {
          const v = body.set[ap.key] || {};
          cfg[ap.key] = { note: String(v.note || "").slice(0, 300) };
          for (const d of ["android", "windows"]) { const x = v[d] || {}; cfg[ap.key][d] = { ver: String(x.ver || "").trim().replace(/^v/i, "").slice(0, 15), url: String(x.url || "").trim().slice(0, 500) }; }
        }
        await env.LIC.put("cfg:upd", JSON.stringify(cfg));
      }
      return json({ cfg: await updCfg(env) });
    }
    if (a === "paycfg") {   // giá bán, số tài khoản, tên chủ TK, API Key cho SePay
      const c = await payCfg(env);
      if (body.set) {
        const s = body.set;
        c.acct = String(s.acct || "").replace(/\D/g, "").slice(0, 20) || c.acct;
        c.owner = String(s.owner || "").toUpperCase().slice(0, 50);
        for (const ap of APPS) c.price[ap.key] = Math.max(0, Math.min(100000000, parseInt(s.price && s.price[ap.key], 10) || 0));
        if (s.newkey) c.key = b32(crypto.getRandomValues(new Uint8Array(20)));
        await env.LIC.put("cfg:pay", JSON.stringify(c));
      }
      return json({ cfg: c });
    }
    if (a === "paylist") {   // giao dịch SePay đã nhận (mới nhất trước)
      const out = []; let cursor;
      do {
        const r = await env.LIC.list({ prefix: "tx:", cursor, limit: 1000 });
        for (const k of r.keys) if (k.metadata) out.push(k.metadata);
        cursor = r.list_complete ? null : r.cursor;
      } while (cursor && out.length < 5000);
      out.sort((x, y) => y.at - x.at);
      return json({ tx: out.slice(0, 300) });
    }
    if (a === "payresolve") {   // giao dịch chưa khớp: kích hoạt tay cho một ID máy, hoặc bỏ qua
      const k = "tx:" + String(body.tx || "");
      const r = await env.LIC.getWithMetadata(k);
      if (!r.value) return json({ error: "Không có giao dịch này" }, 404);
      const rec = r.metadata || {};
      if (body.ignore) { rec.ignored = true; await putTx(env, rec); return json({ ok: true }); }
      const id = cleanId(body.id);
      if (!validId(id)) return json({ error: "ID máy không hợp lệ (dạng AXXX-XXXX-XXXX)" }, 400);
      const days = Math.max(1, Math.min(36500, parseInt(body.days, 10) || PAY_DAYS));
      const exp = await addDays(env, id, days, "QR (kích hoạt tay)", "QR · " + rec.amount + "đ", now);
      Object.assign(rec, { id, exp, ok: true, manual: true }); delete rec.ignored;
      await putTx(env, rec);
      return json({ ok: true, exp, code: await issue(env, id, 2, exp) });
    }
    if (a === "revoke") {
      const key = normKey(body.key); const k = key && await env.LIC.get("k:" + key, "json");
      if (!k) return json({ error: "Không có mã này" }, 404);
      if (k.id) return json({ error: "Mã đã kích hoạt, không thu hồi được" }, 409);
      k.revoked = true; await env.LIC.put("k:" + key, JSON.stringify(k)); return json({ ok: true });
    }
    if (a === "drivecfg") {
      if (body.set) {
        const cfg = {};
        for (const c of DRIVE_CATS) {
          const v = body.set[c.key] || {};
          const m = String(v.folder || "").match(/[-\w]{20,}/);
          cfg[c.key] = { name: String(v.name || c.name).slice(0, 60), folder: m ? m[0] : "" };
        }
        await env.LIC.put("cfg:drive", JSON.stringify(cfg));
      }
      const cfg = await driveCfg(env), out = {};
      for (const c of DRIVE_CATS) {
        out[c.key] = { ...cfg[c.key] };
        if (body.test && cfg[c.key].folder) { try { out[c.key].files = (await listDrive(cfg[c.key].folder, 0)).length; } catch (e) { out[c.key].err = e.message; } }
      }
      return json({ cfg: out });
    }
    if (a === "list") {
      const out = { keys: [], lic: [], trials: [] }; let budget = 600;
      for (const [pre, arr] of [["k:", out.keys], ["l:", out.lic], ["t:", out.trials]]) {
        let cursor;
        do {
          const r = await env.LIC.list({ prefix: pre, cursor, limit: 1000 });
          for (const k of r.keys) {
            let v = k.metadata;
            if (!v && budget > 0) {   // bản ghi cũ chưa có metadata: đọc 1 lần rồi ghi lại kèm metadata (tự chuyển dần)
              budget -= 2; v = await env.LIC.get(k.name, "json");
              if (v) { const raw = JSON.stringify(v); if (raw.length <= 1000) await env.LIC.put(k.name, raw); }
            }
            if (v) arr.push({ name: k.name.slice(2), ...v }); else if (!k.metadata) out.pending = (out.pending || 0) + 1;
          }
          cursor = r.list_complete ? null : r.cursor;
        } while (cursor && arr.length < 3000);
      }
      for (const t of out.trials) t.exp = trialExp(t); if (!body.all) { const paid = new Set(out.lic.map(l => l.name)); const keep = out.trials.filter(t => paid.has(t.name) || t.exp > now); out.hidden = out.trials.length - keep.length; out.trials = keep; }
      out.upd = await updCfg(env);
      return json(out);
    }
    return json({ error: "Không rõ thao tác" }, 400);
  }
  return json({ error: "Không có" }, 404);
}

const DRIVE_CATS = [{ key: "noidia", name: "Hải đồ nội địa" }, { key: "dna", name: "Hải đồ Đông Nam Á" }, { key: "chaua", name: "Hải đồ châu Á" }, { key: "auphi", name: "Hải đồ Âu + Phi" }];
async function driveCfg(env) {
  const c = await env.LIC.get("cfg:drive", "json") || {};
  for (const d of DRIVE_CATS) c[d.key] = c[d.key] || { name: d.name, folder: "" };
  return c;
}
const unesc = s => s.replace(/&amp;/g, "&").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;/g, '"').replace(/&#39;/g, "'").replace(/&#(\d+);/g, (m, n) => String.fromCharCode(+n));
// Đọc danh sách tệp của thư mục Drive công khai (kể cả thư mục con 1 cấp)
async function listDrive(folder, depth) {
  const r = await fetch("https://drive.google.com/embeddedfolderview?id=" + encodeURIComponent(folder) + "&hl=vi", { headers: { "User-Agent": "Mozilla/5.0 HaiDoVN" } });
  const h = await r.text();
  if (!r.ok || h.indexOf("flip-entries") < 0) throw new Error("Không đọc được thư mục Drive (cần chia sẻ: Bất kỳ ai có đường liên kết)");
  const out = [], re = /<div class="flip-entry" id="entry-([-\w]+)"[\s\S]*?<a href="([^"]+)"[\s\S]*?<div class="flip-entry-title">([^<]*)<\/div>[\s\S]*?<div class="flip-entry-last-modified"><div>([^<]*)<\/div>/g;
  let m;
  while ((m = re.exec(h))) {
    const id = m[1], href = m[2], name = unesc(m[3]).trim(), mod = unesc(m[4]).trim();
    if (/\/folders\//.test(href)) { if (depth < 1) for (const f of await listDrive(id, depth + 1)) out.push({ ...f, dir: name }); continue; }
    if (/\.(mbtiles|kap|sqlitedb)$/i.test(name)) out.push({ id, name, mod });
  }
  return out;
}

// Kích thước từng tệp: hỏi Drive 1 byte đầu (Content-Range cho biết tổng), lưu đệm 7 ngày
async function fileSize(id) {
  const r = await fetch("https://drive.usercontent.google.com/download?id=" + encodeURIComponent(id) + "&export=download&confirm=t",
    { headers: { "Range": "bytes=0-0", "User-Agent": "Mozilla/5.0 HaiDoVN" }, redirect: "follow" });
  const ct = r.headers.get("content-type") || "", cr = r.headers.get("content-range") || "";
  try { r.body && r.body.cancel(); } catch (e) {}
  if (ct.startsWith("text/html")) return -1;
  const m = cr.match(/\/(\d+)/);
  if (m) return +m[1];
  const l = +(r.headers.get("content-length") || 0);
  return r.status === 200 && l > 1 ? l : -1;
}
async function addSizes(env, files) {
  let asked = 0;
  await Promise.all(files.map(async f => {
    const c = await env.LIC.get("sz:" + f.id);
    if (c != null) { f.size = +c; return; }
    if (asked++ >= 40) return;                     // giới hạn số lần hỏi trong một lượt
    try { f.size = await fileSize(f.id); } catch (e) { f.size = -1; }
    if (f.size > 0) await env.LIC.put("sz:" + f.id, String(f.size), { expirationTtl: 7 * 86400 });
  }));
  return files;
}

export default {
  async fetch(req, env) {
    env = { ...env, LIC: env.LIC ? wrapKV(env.LIC) : env.LIC };
    const url = new URL(req.url);
    if (url.pathname === "/admin/api") {   // trang quản trị chỉ gọi cùng nguồn: không mở CORS cho trang web khác
      if (req.method === "OPTIONS") return new Response(null, { status: 403 });
      let r; try { r = await api(req, env, url.pathname); } catch (e) { r = json({ error: "Lỗi máy chủ: " + e.message }, 500); }
      r = new Response(r.body, r); r.headers.delete("Access-Control-Allow-Origin"); return r;
    }
    if (req.method === "OPTIONS") return new Response(null, { headers: CORS });
    if (url.pathname === "/" || url.pathname === "/admin") return new Response(ADMIN_HTML, { headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" } });
    if (url.pathname === "/payqr.js") return new Response(PAYQR_JS, { headers: { "Content-Type": "application/javascript; charset=utf-8", "Cache-Control": "max-age=600", ...CORS } });
    if (url.pathname === "/pay" && req.method === "GET") return new Response(PAY_HTML, { headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store" } });
    if (url.pathname.startsWith("/cyd/voice/")) {
      try { return await cydVoice(req, env, url.pathname); }
      catch (e) { return json({ error: "Lỗi máy chủ: " + e.message }, 500); }
    }
    try { return await api(req, env, url.pathname); }
    catch (e) { return json({ error: "Lỗi máy chủ: " + e.message }, 500); }
  }
};

// Module nút "Mua bằng mã QR" cho app tải về khi cần (SeaRoute dùng cách này)
const PAYQR_JS = String.raw`/* Mua bản quyền bằng mã QR ngân hàng – dùng chung cho các app của Mr Công (Draft Survey Pro, Sổ tay hàng hải…)
   Máy chủ haido-license: /pay/prices, /pay/order, /pay/status. Khách quét QR chuyển khoản, SePay báo về máy chủ,
   máy chủ tự cộng 365 ngày cho ID máy này; module nhận mã giấy phép ký số rồi gọi opts.onPaid(code).
   Dùng:  PayQR.mount(element, { url, plat, id: function(){ return machineId; }, onPaid: function(code){ return Promise<bool>; }, lang: 'vi'|'en' })
          PayQR.open(sameOpts) */
(function () {
  'use strict';
  var T = {
    vi: {
      buy: '💳 Mua bản quyền bằng mã QR', year: '/ năm', title: '💳 Thanh toán bản quyền 1 năm',
      scan: 'Mở app ngân hàng ▸ Quét mã QR (hoặc chuyển khoản theo thông tin dưới). Giữ nguyên số tiền và nội dung chuyển khoản.',
      app: 'Ứng dụng', id: 'ID máy', bank: 'Ngân hàng', acct: 'Số tài khoản', owner: 'Chủ tài khoản', amount: 'Số tiền', content: 'Nội dung',
      copy: 'Chép', copied: 'Đã chép', wait: '⏳ Đang chờ thanh toán… phần mềm tự kích hoạt khi nhận được tiền (thường dưới 1 phút).',
      paid: '✅ Đã nhận tiền – đang kích hoạt…', done: '✅ Đã kích hoạt bản quyền', close: 'Đóng', loading: 'Đang tạo mã QR…',
      noNet: 'Không kết nối được máy chủ. Kiểm tra mạng rồi thử lại.', retry: '↻ Thử lại',
      phone: 'Máy này không có mạng? Mở link sau trên điện thoại, quét QR trả tiền, rồi chép mã dài hiện ra dán vào ô "Nhập mã kích hoạt":',
      slow: 'Chưa thấy tiền về. Nếu đã chuyển khoản, bấm "Kiểm tra lại" hoặc liên hệ người bán kèm ID máy.', check: '↻ Kiểm tra lại',
      fail: 'Đã nhận tiền nhưng chưa kích hoạt được. Vui lòng liên hệ người bán kèm ID máy.'
    },
    en: {
      buy: '💳 Buy licence by bank QR', year: '/ year', title: '💳 Pay for a 1-year licence',
      scan: 'Open your banking app ▸ Scan the QR (or transfer using the details below). Keep the amount and transfer note unchanged.',
      app: 'App', id: 'Machine ID', bank: 'Bank', acct: 'Account no.', owner: 'Account name', amount: 'Amount', content: 'Transfer note',
      copy: 'Copy', copied: 'Copied', wait: '⏳ Waiting for payment… the software activates itself once the money arrives (usually under 1 minute).',
      paid: '✅ Payment received – activating…', done: '✅ Licence activated', close: 'Close', loading: 'Creating QR code…',
      noNet: 'Cannot reach the server. Check the connection and retry.', retry: '↻ Retry',
      phone: 'No internet on this machine? Open this link on a phone, pay by QR, then paste the long code shown into "Enter activation code":',
      slow: 'No payment seen yet. If you have paid, press "Check again" or contact the seller with your machine ID.', check: '↻ Check again',
      fail: 'Payment received but activation failed. Please contact the seller with your machine ID.'
    }
  };
  var tx = function (o, k) { return (T[o.lang] || T.vi)[k]; };
  var esc = function (s) { return String(s == null ? '' : s).replace(/[&<>"']/g, function (c) { return { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]; }); };
  var vnd = function (n) { return Number(n).toLocaleString('vi-VN') + 'đ'; };
  var appKey = function (p) { return /^gpsportable/i.test(p || '') ? 'gpsportable' : /^maritime/i.test(p || '') ? 'maritime' : /^haidov2/i.test(p || '') ? 'haidov2' : /^draftsurvey/i.test(p || '') ? 'draftsurvey' : /^sotay/i.test(p || '') ? 'sotay' : /^searoute/i.test(p || '') ? 'searoute' : /^opencpn/i.test(p || '') ? 'opencpn' : /^navionics/i.test(p || '') ? 'navionics' : 'haido'; };
  var getId = function (o) { return typeof o.id === 'function' ? o.id() : o.id; };
  var fmtId = function (s) { return s && s.length === 12 ? s.slice(0, 4) + '-' + s.slice(4, 8) + '-' + s.slice(8) : s; };
  function post(o, path, body) {
    return fetch(o.url + path, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {}) })
      .then(function (r) { return r.json(); });
  }
  function copyText(t, btn, o) {
    var ok = function () { if (btn) { var old = btn.textContent; btn.textContent = tx(o, 'copied'); setTimeout(function () { btn.textContent = old; }, 1500); } };
    var fb = function () { try { var ta = document.createElement('textarea'); ta.value = t; document.body.appendChild(ta); ta.select(); document.execCommand('copy'); ta.remove(); ok(); } catch (e) { } };
    try { navigator.clipboard.writeText(t).then(ok, fb); } catch (e) { fb(); }
  }

  /* giá bán của app (lưu đệm 10 phút); null = không bán qua QR; undefined = không biết (mất mạng) */
  var priceCache = null, priceT = 0;
  function price(o) {
    var k = appKey(o.plat);
    var pick = function (j) { var a = (j.apps || []).filter(function (x) { return x.key === k; })[0]; return a ? a.amount : null; };
    if (priceCache && Date.now() - priceT < 600000) return Promise.resolve(pick(priceCache));
    return post(o, '/pay/prices').then(function (j) { priceCache = j; priceT = Date.now(); return pick(j); }, function () { return undefined; });
  }

  var BTN = 'display:block;width:100%;margin:10px 0 4px;padding:12px;border:0;border-radius:10px;background:#00a651;color:#fff;font:700 16px/1.3 system-ui,sans-serif;cursor:pointer;box-shadow:0 2px 6px rgba(0,0,0,.25)';
  function mount(el, o) {
    if (!el) return;
    el.innerHTML = '';
    price(o).then(function (a) {
      if (a === null) return;   // người bán chưa bật QR cho app này
      el.innerHTML = '<button type="button" style="' + BTN + '">' + tx(o, 'buy') + (a ? ' – ' + vnd(a) + ' ' + tx(o, 'year') : '') + '</button>';
      el.firstChild.onclick = function () { open(o); };
    });
  }

  var cur = null;   // cửa sổ đang mở
  function close() { if (cur) { cur.stop = true; if (cur.el.parentNode) cur.el.parentNode.removeChild(cur.el); cur = null; } }
  function open(o) {
    close();
    var el = document.createElement('div');
    el.id = 'payqr';
    el.style.cssText = 'position:fixed;inset:0;z-index:100000;background:rgba(3,15,28,.82);display:flex;align-items:flex-start;justify-content:center;overflow:auto;padding:16px 10px;box-sizing:border-box;font:15px/1.45 system-ui,sans-serif';
    el.innerHTML = '<div style="background:#0e2233;color:#e8f1f7;border:1px solid #2f5672;border-radius:16px;width:min(440px,100%);padding:16px;box-sizing:border-box;box-shadow:0 10px 30px rgba(0,0,0,.5)">' +
      '<div style="display:flex;align-items:center;gap:8px"><b style="font-size:17px;flex:1">' + tx(o, 'title') + '</b><button data-x style="background:#2a4a62;color:#fff;border:0;border-radius:8px;padding:6px 12px;font-size:14px;cursor:pointer">✕</button></div>' +
      '<div data-body style="margin-top:10px">' + tx(o, 'loading') + '</div></div>';
    document.body.appendChild(el);
    var s = cur = { el: el, stop: false, code: null, t0: Date.now() };
    el.querySelector('[data-x]').onclick = close;
    var body = el.querySelector('[data-body]');
    var id = getId(o);
    var phoneLink = o.url + '/pay?id=' + encodeURIComponent(id || '') + '&app=' + encodeURIComponent(o.plat || '');
    var phoneHtml = function () {
      return '<p style="margin:14px 0 4px;color:#8fb3c9;font-size:13px">' + tx(o, 'phone') + '</p>' +
        '<div style="display:flex;gap:6px;align-items:center"><code style="flex:1;background:#132d42;border-radius:8px;padding:8px;word-break:break-all;font-size:12px">' + esc(phoneLink) + '</code>' +
        '<button data-cp="' + esc(phoneLink) + '" style="background:#2a4a62;color:#fff;border:0;border-radius:8px;padding:8px 10px;cursor:pointer">' + tx(o, 'copy') + '</button></div>';
    };
    var bindCopy = function () { [].forEach.call(body.querySelectorAll('[data-cp]'), function (b) { b.onclick = function () { copyText(b.getAttribute('data-cp'), b, o); }; }); };
    var row = function (k, v, c) {
      return '<div style="display:flex;align-items:center;gap:8px;border-bottom:1px solid #22405a;padding:7px 0"><span style="color:#8fb3c9;font-size:13px;min-width:92px">' + tx(o, k) + '</span>' +
        '<b style="flex:1;text-align:right;word-break:break-all">' + esc(v) + '</b>' +
        (c ? '<button data-cp="' + esc(c) + '" style="background:#2a4a62;color:#fff;border:0;border-radius:6px;padding:4px 9px;font-size:12px;cursor:pointer">' + tx(o, 'copy') + '</button>' : '') + '</div>';
    };
    var errState = function (msg) {
      body.innerHTML = '<p style="color:#ff8a80">' + esc(msg) + '</p><button data-retry style="' + BTN + ';background:#1976d2">' + tx(o, 'retry') + '</button>' + phoneHtml();
      body.querySelector('[data-retry]').onclick = function () { open(o); };
      bindCopy();
    };
    var setStatus = function (html) { var e = body.querySelector('[data-st]'); if (e) e.innerHTML = html; };

    function poll() {
      if (s.stop) return;
      post(o, '/pay/status', { code: s.code }).then(function (r) {
        if (s.stop) return;
        if (r.status === 'paid' && r.code) {
          setStatus('<span style="color:#7ee787">' + tx(o, 'paid') + '</span>');
          s.stop = true;
          return Promise.resolve(o.onPaid(r.code)).then(function (ok) {
            if (!ok) { setStatus('<span style="color:#ff8a80">' + tx(o, 'fail') + '</span>'); return; }
            body.innerHTML = '<p style="font-size:20px;color:#7ee787;text-align:center;margin:24px 0">' + tx(o, 'done') + '</p>' +
              '<p style="text-align:center">' + (r.appName ? esc(r.appName) + ' – ' : '') + new Date(r.exp).toLocaleDateString('vi-VN') + '</p>' +
              '<button data-ok style="' + BTN + ';background:#1976d2">' + tx(o, 'close') + '</button>';
            body.querySelector('[data-ok]').onclick = close;
            setTimeout(function () { if (cur === s) close(); }, 4000);
          });
        }
        if (r.error) { setStatus('<span style="color:#ff8a80">' + esc(r.error) + '</span>'); return; }
        next();
      }, next);
    }
    function next() {
      if (s.stop) return;
      if (Date.now() - s.t0 > 20 * 60000) {   // quá 20 phút: dừng hỏi, cho bấm kiểm tra lại
        setStatus(tx(o, 'slow') + '<button data-chk style="' + BTN + ';background:#1976d2">' + tx(o, 'check') + '</button>');
        var b = body.querySelector('[data-chk]'); if (b) b.onclick = function () { s.t0 = Date.now(); setStatus(tx(o, 'wait')); poll(); };
        return;
      }
      setTimeout(poll, 4000);
    }

    post(o, '/pay/order', { id: id, plat: o.plat }).then(function (d) {
      if (s.stop) return;
      if (d.error) return errState(d.error);
      s.code = d.code;
      body.innerHTML = '<div style="background:#fff;border-radius:12px;padding:10px;text-align:center" data-qrbox><img data-qr alt="QR" style="width:100%;max-width:280px;display:block;margin:auto"></div>' +
        '<p style="margin:10px 0 6px;color:#cfe3f0;font-size:13px">' + tx(o, 'scan') + '</p>' +
        row('app', d.appName) + row('id', fmtId(d.id)) + row('bank', d.bank) + row('acct', d.acct, d.acct) + (d.owner ? row('owner', d.owner) : '') +
        row('amount', vnd(d.amount), String(d.amount)) + row('content', d.content, d.content) +
        '<p data-st style="margin:12px 0 0;text-align:center;color:#ffd166">' + tx(o, 'wait') + '</p>' + phoneHtml().replace(esc(phoneLink), esc(d.page)).replace(esc(phoneLink), esc(d.page));
      var img = body.querySelector('[data-qr]');
      img.onerror = function () { var b = body.querySelector('[data-qrbox]'); if (b) b.style.display = 'none'; };
      img.src = d.qrImg;
      bindCopy();
      next();
    }, function () { if (!s.stop) errState(tx(o, 'noNet')); });
  }

  window.PayQR = { mount: mount, open: open, close: close, price: price };
})();
`;

const PAY_HTML = `<!doctype html><html lang="vi"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Thanh toán bản quyền</title>
<style>body{font-family:system-ui,sans-serif;margin:0;background:#0e2233;color:#e8f1f7}main{max-width:460px;margin:auto;padding:16px}
h1{font-size:20px;text-align:center}input,select,button{font-size:16px;padding:12px;border-radius:8px;border:1px solid #2f5672;background:#0a1a27;color:#fff;width:100%;box-sizing:border-box;margin:6px 0}
button{background:#1976d2;border:0;cursor:pointer}.card{background:#fff;border-radius:12px;padding:12px;text-align:center}.card img{width:100%;max-width:320px}
.kv{display:flex;justify-content:space-between;align-items:center;border-bottom:1px solid #22405a;padding:9px 0;gap:8px}.kv b{font-size:17px;text-align:right;flex:1}
.kv button{width:auto;padding:5px 10px;font-size:13px;margin:0;background:#2a4a62}.muted{color:#8fb3c9;font-size:14px}.ok{color:#7ee787}.bad{color:#ff8a80}.hide{display:none}
.code{background:#132d42;border-radius:8px;padding:12px;word-break:break-all;font-family:ui-monospace,monospace;font-size:13px}</style></head><body><main>
<h1>💳 Thanh toán bản quyền 1 năm</h1>
<div id="f" class="hide"><p class="muted">Nhập ID máy (xem trong app ▸ Bản quyền) và chọn ứng dụng.</p>
<input id="id" placeholder="ID máy, vd A1B2-C3D4-E5F6" autocapitalize="characters"><select id="app"></select>
<button onclick="order()">Tạo mã QR thanh toán</button><p id="fe" class="bad"></p></div>
<div id="q" class="hide"><div class="card"><img id="qi" alt="Mã QR chuyển khoản"></div>
<p class="muted" style="text-align:center">Mở app ngân hàng ▸ Quét QR (hoặc chọn ảnh QR đã lưu).<br><b>Giữ nguyên số tiền và nội dung chuyển khoản.</b></p>
<div id="kv"></div><p id="st" class="muted" style="text-align:center">⏳ Đang chờ thanh toán… trang tự cập nhật khi nhận được tiền.</p></div>
<div id="d" class="hide"><p class="ok" style="font-size:20px;text-align:center">✅ Đã nhận tiền – bản quyền đã kích hoạt</p><p id="dexp" style="text-align:center"></p>
<p class="muted">Máy có mạng: mở lại ứng dụng là xong.<br>Máy không có mạng: chép mã dưới đây, dán vào ứng dụng ▸ Bản quyền.</p>
<div id="dc" class="code"></div><button onclick="navigator.clipboard.writeText(document.getElementById('dc').textContent)">Chép mã</button></div>
<p id="err" class="bad"></p>
<script>
const $=id=>document.getElementById(id), P=new URLSearchParams(location.search);
const esc=s=>String(s==null?'':s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const fid=s=>s&&s.length===12?s.slice(0,4)+'-'+s.slice(4,8)+'-'+s.slice(8):s;
const vnd=n=>Number(n).toLocaleString('vi-VN')+'đ';
async function post(p,o){ const r=await fetch(p,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(o)}); return r.json(); }
let CODE=P.get('o'), T0=Date.now(), shown=false;
function showQ(o){ CODE=o.code; shown=true; history.replaceState(null,'','/pay?o='+o.code);
  $('f').classList.add('hide'); $('q').classList.remove('hide'); $('qi').src=o.qrImg;
  const row=(k,v,c)=>'<div class="kv"><span class="muted">'+k+'</span><b>'+esc(v)+'</b>'+(c?'<button data-c="'+esc(c)+'" onclick="navigator.clipboard.writeText(this.dataset.c)">Chép</button>':'')+'</div>';
  $('kv').innerHTML=row('Ứng dụng',o.appName)+row('ID máy',fid(o.id))+row('Ngân hàng',o.bank)+row('Số tài khoản',o.acct,o.acct)+(o.owner?row('Chủ tài khoản',o.owner):'')+row('Số tiền',vnd(o.amount),String(o.amount))+row('Nội dung',o.content,o.content); }
async function poll(){ if(!CODE) return; let r; try{ r=await post('/pay/status',{code:CODE}); }catch(e){ setTimeout(poll,8000); return; }
  if(r.error){ $('err').textContent=r.error; return; }
  if(r.status==='paid'){ $('q').classList.add('hide'); $('d').classList.remove('hide'); $('dexp').textContent=r.appName+' dùng đến: '+new Date(r.exp).toLocaleDateString('vi-VN'); $('dc').textContent=r.code||''; return; }
  if(!shown) showQ(r);
  if(Date.now()-T0>30*60000){ $('st').innerHTML='Đã chờ 30 phút. Nếu đã chuyển tiền, hãy <a href="" style="color:#8fd3ff">tải lại trang</a> để kiểm tra.'; return; }
  setTimeout(poll,4000); }
async function order(){ $('fe').textContent=''; const r=await post('/pay/order',{id:$('id').value,plat:$('app').value});
  if(r.error){ $('fe').textContent=r.error; return; } T0=Date.now(); showQ(r); setTimeout(poll,4000); }
(async()=>{ if(CODE) return poll();
  if(P.get('id')&&P.get('app')){ const r=await post('/pay/order',{id:P.get('id'),plat:P.get('app')}); if(!r.error){ showQ(r); setTimeout(poll,4000); return; } $('fe').textContent=r.error; }
  const a=(await fetch('/pay/prices').then(x=>x.json())).apps||[];
  if(!a.length){ $('err').textContent='Hiện chưa mở bán qua QR, vui lòng liên hệ người bán.'; return; }
  $('app').innerHTML=a.map(x=>'<option value="'+x.key+'">'+esc(x.name)+' – '+vnd(x.amount)+' / năm</option>').join('');
  if(P.get('id')) $('id').value=P.get('id');
  if(P.get('app')) $('app').value=/^gpsportable/i.test(P.get('app'))?'gpsportable':/^maritime/i.test(P.get('app'))?'maritime':/^haidov2/i.test(P.get('app'))?'haidov2':/^draftsurvey/i.test(P.get('app'))?'draftsurvey':/^sotay/i.test(P.get('app'))?'sotay':/^searoute/i.test(P.get('app'))?'searoute':/^opencpn/i.test(P.get('app'))?'opencpn':/^navionics/i.test(P.get('app'))?'navionics':'haido';
  $('f').classList.remove('hide'); })();
</script></main></body></html>`;

const ADMIN_HTML = `<!doctype html><html lang="vi"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Quản lý bản quyền – Hải đồ VN</title>
<style>body{font-family:system-ui,sans-serif;margin:0;background:#0e2233;color:#e8f1f7}main{max-width:760px;margin:auto;padding:16px}
h1{font-size:20px}h2{font-size:16px;margin-top:26px;border-bottom:1px solid #2a4a62;padding-bottom:6px}
input,select,button{font-size:16px;padding:10px;border-radius:8px;border:1px solid #2f5672;background:#0a1a27;color:#fff}
button{background:#1976d2;border:0;cursor:pointer}button.s{background:#2a4a62}.row{display:flex;gap:8px;flex-wrap:wrap;margin:8px 0}
.row>*{flex:1 1 160px}.out{background:#132d42;border-radius:8px;padding:12px;margin:10px 0;word-break:break-all;font-family:ui-monospace,monospace}
table{width:100%;border-collapse:collapse;font-size:13px}td,th{border-bottom:1px solid #22405a;padding:6px 4px;text-align:left;vertical-align:top}
.ok{color:#7ee787}.bad{color:#ff8a80}.muted{color:#8fb3c9;font-size:13px}.hide{display:none}
.app{font-weight:600}.end{background:#c62828;font-size:12px;padding:3px 10px;margin-left:6px;font-weight:700;letter-spacing:.5px}
.undo{background:#2a4a62;font-size:12px;padding:3px 10px;margin-left:6px}</style></head><body><main>
<h1>🔑 Quản lý bản quyền – Hải đồ VN</h1>
<div id="login" class="hide"><p id="lmsg" class="muted"></p><div class="row"><input id="pw" type="password" placeholder="Mật khẩu quản lý"><button onclick="login()">Vào</button></div></div>
<div id="app" class="hide">
<h2>Tạo mã kích hoạt cho khách</h2>
<div class="row"><select id="days"><option value="365">365 ngày (1 năm)</option><option value="730">730 ngày (2 năm)</option><option value="180">180 ngày</option><option value="90">90 ngày</option><option value="30">30 ngày</option></select>
<input id="note" placeholder="Ghi chú: tên khách, SĐT, tàu…"></div>
<div class="row"><input id="forid" placeholder="ID máy của khách (không bắt buộc)"><button onclick="newKey()">Tạo mã</button></div>
<p class="muted">Gửi mã ngắn HD-… cho khách qua Zalo. Khách mở app ▸ Bản quyền ▸ nhập mã (cần mạng 1 lần). Mã chỉ dùng được cho 1 máy; nhập mã mới khi còn hạn thì thời gian được cộng nối tiếp.</p>
<div id="kout"></div>
<h2>Cấp thẳng cho máy không có mạng</h2>
<div class="row"><input id="gid" placeholder="ID máy (AXXX-XXXX-XXXX)"><select id="gdays"><option value="365">365 ngày</option><option value="730">730 ngày</option><option value="180">180 ngày</option><option value="30">30 ngày</option></select><button onclick="grant()">Cấp mã dài</button></div>
<p class="muted">Tạo mã dài (dán vào app, không cần mạng).</p><div id="gout"></div>
<h2>🔁 Cấp lại / chuyển bản quyền cho khách đã mua</h2>
<p class="muted">Trong danh sách <b>Máy có bản quyền</b> bên dưới, mỗi máy còn hạn có 2 nút:<br>• <b>Cấp lại mã</b>: tạo mã HD-… mới đúng số ngày còn lại – gửi khách qua Zalo, khách nhập ở máy mới (không cần biết trước ID máy mới). Máy cũ bị chặn khi mã được nhập ở máy khác.<br>• <b>Chuyển</b>: khi đã có ID máy mới – chuyển thẳng, khách chỉ cần bấm ↻ Đồng bộ.</p><div id="rout"></div>
<div class="row"><input id="tfrom" placeholder="ID máy cũ (đang có bản quyền)"><input id="tto" placeholder="ID máy mới (khách gửi)"></div>
<div class="row"><input id="tnote" placeholder="Ghi chú (không bắt buộc): lý do, tên khách…"><button onclick="transferLic()">Chuyển bản quyền</button></div>
<p class="muted">Dùng khi khách đổi máy, cài lại Windows, khôi phục điện thoại… (ID máy bị đổi). Số ngày còn lại của máy cũ được cộng sang máy mới; máy cũ bị chặn ngay. Máy mới chỉ cần mở app có mạng và bấm ↻ Đồng bộ là có bản quyền, hoặc dán mã dài bên dưới nếu không có mạng.</p><div id="tout"></div>
<h2>💳 Thanh toán QR tự động (SePay · VietinBank)</h2>
<p class="muted">Khách quét QR và chuyển khoản đúng nội dung (SEVQR HDVN……) → máy chủ tự cộng 365 ngày cho máy đó, không cần anh làm gì. Giá 0 = không bán qua QR cho app đó.</p>
<div id="pay"></div><div class="row"><button onclick="savePay()">Lưu giá & tài khoản</button></div><p id="paymsg" class="ok"></p>
<h3>Giao dịch nhận qua SePay <button class="s" style="font-size:13px;padding:6px 10px" onclick="loadTx()">Tải lại</button> <label class="muted"><input type="checkbox" id="txall" onchange="loadTx()" style="width:auto;padding:0"> hiện cả tiền chuyển khoản khác</label></h3>
<div id="txl" class="muted">…</div>
<h2>📢 Thông báo phiên bản mới cho khách</h2>
<p class="muted">Ghi số phiên bản mới và link tải (Google Drive, Zalo…) cho từng app. Khi app của khách liên hệ máy chủ mà đang dùng bản cũ hơn, app sẽ tự hiện thông báo kèm nút tải. Để trống số phiên bản = không thông báo.</p>
<div id="upd"></div><div class="row"><button onclick="saveUpd()">Lưu thông báo</button></div><p id="updmsg" class="ok"></p>
<h2>Kho hải đồ trên Google Drive</h2>
<p class="muted">Dán đường liên kết thư mục Google Drive cho từng mục. Thư mục phải chia sẻ <b>"Bất kỳ ai có đường liên kết – Người xem"</b>. App sẽ tải tất cả tệp .mbtiles / .kap / .sqlitedb trong thư mục (kể cả thư mục con). Thêm/bớt tệp trong thư mục là app thấy ngay, không cần cập nhật app.</p>
<div id="drv"></div><div class="row"><button onclick="saveDrv()">Lưu</button><button class="s" onclick="loadDrv(true)">Kiểm tra thư mục</button></div>
<h2>Danh sách <button class="s" style="font-size:13px;padding:6px 10px" onclick="list()">Tải lại</button></h2>
<div id="lst" class="muted">…</div>
<h2>Đổi mật khẩu</h2><div class="row"><input id="npw" type="password" placeholder="Mật khẩu mới (≥ 6 ký tự)"><button class="s" onclick="chpw()">Đổi</button></div>
</div>
<script>
const $=id=>document.getElementById(id); let PW='', TOK=sessionStorage.getItem('tok')||''; sessionStorage.removeItem('pw');
const esc=s=>String(s==null?'':s).replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
async function call(action,o={}){ const b={action,...o}; if(TOK&&!b.pw) b.tok=TOK; else if(!TOK&&PW) b.pw=PW;
  const r=await fetch('/admin/api',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(b)}); const j=await r.json();
  if(j.tok){ TOK=j.tok; sessionStorage.setItem('tok',TOK); } if(r.status===401&&TOK&&action!=='login'){ TOK=''; sessionStorage.removeItem('tok'); location.reload(); } return j; }
const fmt=t=>t?new Date(t).toLocaleString('vi-VN',{hour12:false}):'';
const fid=s=>s&&s.length===12?s.slice(0,4)+'-'+s.slice(4,8)+'-'+s.slice(8):s;
// Tên ứng dụng theo mã "plat" app gửi lên; loại máy theo chữ đầu của ID (A = Android, W = Windows)
const appName=p=>{ p=String(p||''); if(/^draftsurvey/i.test(p)) return 'Draft Survey Pro'; if(/^sotay/i.test(p)) return 'Sổ tay hàng hải'; if(/^searoute/i.test(p)) return 'SeaRoute Planner'; if(/^opencpn/i.test(p)) return 'OpenCPN tiếng Việt'; if(/^navionics/i.test(p)) return 'Cài đặt Navionics'; if(/^maritime/i.test(p)) return 'Maritime English'; if(/^gpsportable/i.test(p)) return 'GPS Portable'; if(/^haidov2/i.test(p)) return 'Hải đồ V2'; if(/^(haido|android|windows|win|web|play)?$/i.test(p)) return /^play$/i.test(p)?'Hải đồ VN (CH Play)':'Hải đồ VN'; return p; };
const devName=id=>id&&id[0]==='W'?'💻 Windows':id&&id[0]==='A'?'📱 Android':'?';
const loai=t=>'<span class="app">'+esc(appName(t.plat))+'</span><br>'+devName(t.name)+(t.ver?' · v'+esc(String(t.ver).replace(/^v/i,'')):'')+(oldVer(t)?' <span class="bad">(bản cũ)</span>':'');
async function start(){ const s=await call('status'); $('login').classList.remove('hide');
  if(!s.hasPw){ $('lmsg').textContent='Lần đầu: đặt mật khẩu quản lý (ít nhất 6 ký tự). Cần khoá khởi tạo ADMIN_INIT_KEY.'; $('pw').placeholder='Đặt mật khẩu mới'; window.first=true; }
  else if(TOK){ const r=await call('login'); if(r.ok) return show(); } }
async function login(){ PW=$('pw').value; if(window.first){ const init=prompt('Nhập khoá khởi tạo (ADMIN_INIT_KEY):')||''; const r=await call('setpw',{newpw:PW,init}); if(r.error) return alert(r.error); window.first=false; }
  TOK=''; const r=await call('login',{pw:PW}); PW=''; $('pw').value=''; if(r.error){ $('lmsg').textContent=r.error; return; } show(); }
function show(){ $('login').classList.add('hide'); $('app').classList.remove('hide'); list(); loadDrv(); loadUpd(); loadPay(); }
const APPS=[['haido','Hải đồ VN'],['draftsurvey','Draft Survey Pro'],['sotay','Sổ tay hàng hải'],['searoute','SeaRoute Planner'],['opencpn','OpenCPN tiếng Việt'],['navionics','Cài đặt Navionics'],['haidov2','Hải đồ V2'],['maritime','Maritime English'],['gpsportable','GPS Portable']];
let PAYC={};
async function loadPay(){ const r=await call('paycfg'); if(r.error) return; PAYC=r.cfg; const c=r.cfg, o=location.origin;
  $('pay').innerHTML='<div class="row"><input id="pacct" value="'+esc(c.acct)+'" placeholder="Số tài khoản VietinBank"><input id="powner" value="'+esc(c.owner)+'" placeholder="Tên chủ tài khoản (viết HOA không dấu)"></div>'
   +APPS.map(([k,n])=>'<div class="row"><span style="flex:0 0 190px;align-self:center">'+n+' – giá '+(/^(navionics|haidov2)$/.test(k)?'không thời hạn':'1 năm')+'</span><input id="pp_'+k+'" type="number" min="0" step="1000" value="'+(c.price[k]||0)+'"><span style="flex:0 0 20px;align-self:center">đ</span></div>').join('')
   +'<p class="muted">Khai báo trong SePay ▸ Tích hợp Webhooks (một lần):</p><div class="out">URL nhận webhook: '+o+'/sepay<br>Kiểu chứng thực: API Key<br>API Key: '+esc(c.key)+'<br>Kiểu nội dung: application/json</div>'
   +'<div class="row"><button class="s" onclick="navigator.clipboard.writeText(location.origin+\\'/sepay\\')">Chép URL</button><button class="s" onclick="navigator.clipboard.writeText(PAYC.key)">Chép API Key</button><button class="s" onclick="savePay(1)">Đổi API Key</button></div>'
   +'<p class="muted">Trang thanh toán gửi cho khách (khách tự nhập ID máy): <a href="'+o+'/pay" target="_blank" style="color:#8fd3ff">'+o+'/pay</a></p>'; loadTx(); }
async function savePay(nk){ if(nk&&!confirm('Đổi API Key? Sau khi đổi phải dán key mới vào SePay, nếu không sẽ không nhận được giao dịch.')) return;
  const price={}; APPS.forEach(([k])=>price[k]=$('pp_'+k).value);
  const r=await call('paycfg',{set:{acct:$('pacct').value,owner:$('powner').value,price,newkey:!!nk}}); if(r.error) return alert(r.error);
  $('paymsg').textContent=nk?'Đã đổi API Key – nhớ cập nhật trong SePay.':'Đã lưu.'; loadPay(); }
async function loadTx(){ const r=await call('paylist'); if(r.error){ $('txl').textContent=r.error; return; }
  const all=$('txall')&&$('txall').checked, tx=r.tx.filter(t=>all||!t.other||t.ok);
  if(!tx.length){ $('txl').textContent='Chưa có giao dịch mua bản quyền nào.'; return; }
  let h='<table><tr><th>Thời gian</th><th>Số tiền</th><th>Nội dung</th><th>Kết quả</th></tr>';
  tx.forEach(t=>{ let st;
    if(t.ok) st='<span class="ok">✔ '+(t.manual?'kích hoạt tay':'tự động')+'</span><br>'+(t.app?esc(appName(t.app))+'<br>':'')+'máy '+fid(t.id)+(t.exp?'<br>đến '+fmt(t.exp):'');
    else if(t.ignored) st='<span class="muted">đã bỏ qua</span>';
    else st='<span class="bad">'+esc(t.why)+'</span><br><button class="undo" onclick="resolveTx(\\''+esc(t.tx)+'\\',\\''+esc(t.id||'')+'\\')">Kích hoạt tay</button><button class="undo" onclick="ignoreTx(\\''+esc(t.tx)+'\\')">Bỏ qua</button>';
    h+='<tr><td>'+fmt(t.at)+'</td><td>'+Number(t.amount).toLocaleString('vi-VN')+'đ</td><td>'+esc(t.content)+'</td><td>'+st+'</td></tr>'; });
  $('txl').innerHTML=h+'</table>'; }
async function resolveTx(tx,id){ const v=prompt('ID máy của khách (AXXX-XXXX-XXXX):',id?fid(id):''); if(!v) return; const d=prompt('Số ngày bản quyền:','365'); if(!d) return;
  const r=await call('payresolve',{tx,id:v,days:d}); if(r.error) return alert(r.error);
  prompt('Đã kích hoạt đến '+fmt(r.exp)+'. Máy có mạng chỉ cần mở lại app. Máy không mạng: chép mã dài này gửi khách:',r.code); loadTx(); list(); }
async function ignoreTx(tx){ if(!confirm('Bỏ qua giao dịch này?')) return; const r=await call('payresolve',{tx,ignore:true}); if(r.error) alert(r.error); loadTx(); }
let UPD={};
async function loadUpd(){ const r=await call('updcfg'); if(r.error) return; UPD=r.cfg;
  $('upd').innerHTML=APPS.map(([k,n])=>{ const c=r.cfg[k]; return '<h3 style="margin:14px 0 4px">'+n+'</h3>'+[['android','📱 Android'],['windows','💻 Windows']].map(([d,dn])=>'<div class="row"><span style="flex:0 0 100px;align-self:center">'+dn+'</span><input id="uv_'+k+'_'+d+'" placeholder="Phiên bản mới, vd 1.5" value="'+esc(c[d].ver)+'" style="flex:0 1 150px"><input id="uu_'+k+'_'+d+'" placeholder="Link tải bản mới" value="'+esc(c[d].url)+'"></div>').join('')+'<div class="row"><input id="un_'+k+'" placeholder="Nội dung thông báo (có gì mới)…" value="'+esc(c.note)+'"></div>'; }).join(''); }
async function saveUpd(){ const set={}; APPS.forEach(([k])=>{ set[k]={note:$('un_'+k).value}; ['android','windows'].forEach(d=>set[k][d]={ver:$('uv_'+k+'_'+d).value,url:$('uu_'+k+'_'+d).value}); });
  const r=await call('updcfg',{set}); if(r.error) return alert(r.error); $('updmsg').textContent='Đã lưu – app của khách sẽ nhận thông báo ở lần liên hệ máy chủ tiếp theo.'; await loadUpd(); list(); }
const verCmp=(a,b)=>{ const x=String(a||'').replace(/^v/i,'').split(/[^0-9]+/).filter(Boolean).map(Number),y=String(b||'').replace(/^v/i,'').split(/[^0-9]+/).filter(Boolean).map(Number); for(let i=0;i<Math.max(x.length,y.length);i++){ const d=(x[i]||0)-(y[i]||0); if(d) return d; } return 0; };
const appKey=p=>/^gpsportable/i.test(p||'')?'gpsportable':/^maritime/i.test(p||'')?'maritime':/^haidov2/i.test(p||'')?'haidov2':/^draftsurvey/i.test(p||'')?'draftsurvey':/^sotay/i.test(p||'')?'sotay':/^searoute/i.test(p||'')?'searoute':/^opencpn/i.test(p||'')?'opencpn':/^navionics/i.test(p||'')?'navionics':'haido';
const oldVer=t=>{ const c=UPD[appKey(t.plat)]; if(!c||!t.ver) return false; const d=c[t.name&&t.name[0]==='W'?'windows':'android']; return d&&d.ver&&verCmp(d.ver,t.ver)>0; };
const CATS=[['noidia','Hải đồ nội địa'],['dna','Hải đồ Đông Nam Á'],['chaua','Hải đồ châu Á'],['auphi','Hải đồ Âu + Phi']];
async function loadDrv(test){ const r=await call('drivecfg',{test:!!test}); if(r.error) return alert(r.error);
  $('drv').innerHTML=CATS.map(([k])=>{ const c=r.cfg[k]||{}; return '<div class="row"><input id="dn_'+k+'" value="'+esc(c.name)+'" style="flex:0 1 200px"><input id="df_'+k+'" placeholder="Link thư mục Google Drive" value="'+(c.folder?'https://drive.google.com/drive/folders/'+c.folder:'')+'"></div>'+(test&&c.folder?'<p class="'+(c.err?'bad':'ok')+'" style="margin:0 0 8px">'+(c.err?esc(c.err):'Thấy '+c.files+' tệp hải đồ')+'</p>':''); }).join(''); }
async function saveDrv(){ const set={}; CATS.forEach(([k])=>set[k]={name:$('dn_'+k).value,folder:$('df_'+k).value}); const r=await call('drivecfg',{set,test:true}); if(r.error) return alert(r.error); await loadDrv(true); }
async function newKey(){ const r=await call('newkey',{days:$('days').value,note:$('note').value,id:$('forid').value}); if(r.error) return alert(r.error);
  $('kout').innerHTML='<div class="out" style="font-size:22px">'+r.key+'</div><div class="row"><button class="s" onclick="navigator.clipboard.writeText(\\''+r.key+'\\')">Chép mã</button></div>'; $('note').value=''; $('forid').value=''; list(); }
async function grant(){ const r=await call('grant',{id:$('gid').value,days:$('gdays').value}); if(r.error) return alert(r.error);
  $('gout').innerHTML='<div class="out">'+r.code+'</div><p class="muted">Hết hạn: '+fmt(r.exp)+'</p><button class="s" onclick="navigator.clipboard.writeText(\\''+r.code+'\\')">Chép mã dài</button>'; list(); }
async function reissue(id){ if(!confirm('Cấp lại mã bản quyền cho máy '+fid(id)+' với đúng số ngày còn lại?\\n\\nKhách nhập mã mới trên máy mới (hoặc máy cũ cài lại) là có bản quyền; nếu nhập ở máy khác thì máy '+fid(id)+' bị chặn.')) return;
  const r=await call('reissue',{id}); if(r.error) return alert(r.error);
  $('rout').innerHTML='<p class="ok">Mã cấp lại cho máy '+fid(id)+': '+r.days+' ngày (đến '+fmt(r.exp)+')</p><div class="out" style="font-size:22px">'+r.key+'</div><button class="s" id="rcopy">Chép mã</button>';
  $('rcopy').onclick=()=>navigator.clipboard.writeText(r.key); $('rout').scrollIntoView({block:'center'}); list(); }
function prefillT(id){ $('tfrom').value=fid(id); $('tto').value=''; $('tto').focus(); $('tto').scrollIntoView({block:'center'}); }
async function transferLic(){ const f=$('tfrom').value.trim(), t=$('tto').value.trim(); if(!f||!t) return alert('Nhập đủ ID máy cũ và ID máy mới');
  if(!confirm('Chuyển bản quyền từ máy '+f+' sang máy '+t+'?\\n\\nMáy cũ sẽ bị chặn ngay, số ngày còn lại được cộng sang máy mới.')) return;
  const r=await call('transfer',{from:f,to:t,note:$('tnote').value}); if(r.error) return alert(r.error);
  $('tout').innerHTML='<p class="ok">Đã chuyển '+r.days+' ngày từ '+fid(r.from)+' sang '+fid(r.to)+' – hết hạn '+fmt(r.exp)+'. Máy cũ đã bị chặn.</p><p class="muted">Mã dài cho máy mới (chỉ cần khi máy không có mạng):</p><div class="out">'+r.code+'</div><button class="s" id="tcopy">Chép mã dài</button>';
  $('tcopy').onclick=()=>navigator.clipboard.writeText(r.code); $('tfrom').value=''; $('tto').value=''; $('tnote').value=''; list(); }
async function chpw(){ const r=await call('chpw',{newpw:$('npw').value}); if(r.error) return alert(r.error); $('npw').value=''; alert('Đã đổi mật khẩu'); }
async function revoke(k){ if(!confirm('Thu hồi mã '+k+'?')) return; const r=await call('revoke',{key:k}); if(r.error) alert(r.error); list(); }
async function endT(id,undo){ if(!confirm(undo?'Mở lại dùng thử cho máy '+fid(id)+'?':'END: chấm dứt dùng thử của máy '+fid(id)+' ngay bây giờ?')) return; const r=await call('endtrial',{id,undo:!!undo}); if(r.error) alert(r.error); list(); }
let SHOWALL=false; async function list(){ const r=await call('list',{all:SHOWALL}); if(r.error){ $('lst').textContent=r.error; return; } const now=Date.now(); if(r.upd) UPD=r.upd;
  const lic={}; r.lic.forEach(l=>lic[l.name]=l);
  let h='<h3>Mã kích hoạt ('+r.keys.length+')</h3><table><tr><th>Mã</th><th>Số ngày</th><th>Ghi chú</th><th>Trạng thái</th></tr>';
  r.keys.sort((a,b)=>b.created-a.created).forEach(k=>{ h+='<tr><td>'+k.name+'</td><td>'+k.days+'</td><td>'+esc(k.note)+'</td><td>'+(k.revoked?'<span class="bad">đã thu hồi</span>':k.id?'<span class="ok">đã dùng</span> máy '+fid(k.id)+'<br>hết hạn '+fmt(k.exp):'chưa dùng'+(k.forId?' (cho '+fid(k.forId)+')':'')+' <a href="#" onclick="revoke(\\''+k.name+'\\');return false">thu hồi</a>')+'</td></tr>'; });
  h+='</table><h3>Máy có bản quyền ('+r.lic.length+')</h3><table><tr><th>ID máy</th><th>Hết hạn</th><th>Còn</th><th>Ghi chú</th></tr>';
  r.lic.sort((a,b)=>a.exp-b.exp).forEach(l=>{ const d=Math.ceil((l.exp-now)/86400000);
    const st=l.movedTo?'<span class="bad">đã chuyển → '+fid(l.movedTo)+'</span>':'<span class="'+(d>0?'ok':'bad')+'">'+(d>0?d+' ngày':'hết hạn')+'</span>'+(d>0?' <button class="s" style="font-size:12px;padding:3px 8px" onclick="reissue(\\''+l.name+'\\')">Cấp lại mã</button> <button class="s" style="font-size:12px;padding:3px 8px" onclick="prefillT(\\''+l.name+'\\')">Chuyển</button>':'');
    h+='<tr><td>'+fid(l.name)+(l.from?'<br><span class="muted">từ '+fid(l.from)+'</span>':'')+'</td><td>'+fmt(l.movedTo?l.oldExp:l.exp)+'</td><td>'+st+'</td><td>'+esc(l.note)+'</td></tr>'; });
  h+='</table><h3>Máy dùng thử ('+r.trials.length+')'+(r.hidden?' <span class="muted">· đã ẩn '+r.hidden+' máy hết thử</span>':'')+' <label class="muted"><input type="checkbox" '+(SHOWALL?'checked ':'')+'onchange="SHOWALL=this.checked;list()" style="width:auto;padding:0"> hiện cả máy hết thử</label></h3><table><tr><th>ID máy</th><th>Bắt đầu</th><th>Loại</th><th>Trạng thái</th></tr>';
  r.trials.sort((a,b)=>b.first-a.first).forEach(t=>{ const e=t.exp; let st;
    if(lic[t.name]) st='<span class="ok">đã mua</span>';
    else if(t.ended) st='<span class="bad">đã End</span> '+fmt(t.ended)+'<button class="undo" onclick="endT(\\''+t.name+'\\',1)">Mở lại</button>';
    else if(e>now) st='còn '+Math.ceil((e-now)/86400000)+' ngày<button class="end" onclick="endT(\\''+t.name+'\\')">End</button>';
    else st='<span class="bad">hết thử</span>';
    h+='<tr><td>'+fid(t.name)+'</td><td>'+fmt(t.first)+'</td><td>'+loai(t)+'</td><td>'+st+'</td></tr>'; });
  $('lst').innerHTML=h+'</table>'; }
$('pw').addEventListener('keydown',e=>{ if(e.key==='Enter') login(); });
start();
</script></main></body></html>`;
