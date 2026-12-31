"""Mã hoá kho hải đồ vector rồi nạp vào máy chủ. Chạy trong GitHub Actions (vec.yml): máy chủ chỉ nhận thẻ do GitHub ký cho đúng quy trình này.

Từng ô bản đồ trong tệp .mbtiles đổi thành: "HDV\\x01" + số chìa khoá (1 byte) + iv (12 byte) + AES-256-GCM(ô gốc). Bảng metadata giữ nguyên
để app biết tệp là vùng nào. Chìa khoá do máy chủ giữ, không ghi ra nhật ký hay tệp nào ở đây.
"""
import base64, json, os, sqlite3, sys, tempfile, threading, time, urllib.parse, urllib.request
from concurrent.futures import ThreadPoolExecutor
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

API = os.environ.get("VEC_API", "https://haido-license.cong0586568569.workers.dev/vec/up")
DRIVE = os.environ.get("VEC_DRIVE", "https://drive.usercontent.google.com/download?export=download&confirm=t&id=")
MAGIC, PART = b"HDV\x01", 40 << 20


def ask(url, data=None, headers=None, timeout=300):
    for n in range(5):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, data=data, headers={"User-Agent": "Mozilla/5.0 HaiDoVN", **(headers or {})}), timeout=timeout) as r:
                return r.headers, r.read()
        except Exception as e:
            code = getattr(e, "code", 0)
            if n == 4 or code in (400, 403, 404):
                raise RuntimeError("lỗi %s khi gọi máy chủ" % (code or type(e).__name__)) from None      # không in địa chỉ
            time.sleep(5 * (n + 1))


_tok = [0, ""]
_lock = threading.Lock()


def token():
    if os.environ.get("VEC_TOKEN"):
        return os.environ["VEC_TOKEN"]
    with _lock:
        if time.time() - _tok[0] > 120:
            _, b = ask(os.environ["ACTIONS_ID_TOKEN_REQUEST_URL"] + "&audience=haido-vec", headers={"Authorization": "Bearer " + os.environ["ACTIONS_ID_TOKEN_REQUEST_TOKEN"]})
            _tok[:] = [time.time(), json.loads(b)["value"]]
        return _tok[1]


def up(a, data=b"", **q):
    _, b = ask(API + "?" + urllib.parse.urlencode({"a": a, **q}), data=data, headers={"Authorization": "Bearer " + token(), "Content-Type": "application/octet-stream"})
    return json.loads(b)


def lock(src, dst, key, ver):
    """Chép src sang dst với mọi ô đã mã hoá. Trả về số ô."""
    aes, head = AESGCM(key), MAGIC + bytes([ver])
    a = sqlite3.connect("file:%s?mode=ro" % urllib.parse.quote(src), uri=True)
    if a.execute("PRAGMA quick_check").fetchone()[0] != "ok":
        raise RuntimeError("tệp gốc hỏng")
    b = sqlite3.connect(dst)
    b.executescript("PRAGMA page_size=4096; PRAGMA journal_mode=OFF; PRAGMA synchronous=OFF; CREATE TABLE metadata (name text, value text);"
                    "CREATE TABLE tiles (zoom_level integer, tile_column integer, tile_row integer, tile_data blob);")
    b.executemany("INSERT INTO metadata VALUES (?,?)", a.execute("SELECT name, value FROM metadata").fetchall())
    n = 0
    for z, x, y, d in a.execute("SELECT zoom_level, tile_column, tile_row, tile_data FROM tiles ORDER BY 1,2,3"):
        d = bytes(d)
        if d[:4] == MAGIC:
            raise RuntimeError("tệp đã mã hoá rồi")
        iv = os.urandom(12)
        b.execute("INSERT INTO tiles VALUES (?,?,?,?)", (z, x, y, head + iv + aes.encrypt(iv, d, None)))
        n += 1
    b.execute("CREATE UNIQUE INDEX tile_index ON tiles (zoom_level, tile_column, tile_row)")
    b.commit()
    # đọc lại: đủ ô, và mọi ô mở ra đúng như gốc
    if b.execute("SELECT count(*) FROM tiles").fetchone()[0] != a.execute("SELECT count(*) FROM tiles").fetchone()[0]:
        raise RuntimeError("thiếu ô")
    for z, x, y, d in b.execute("SELECT * FROM tiles"):
        o = a.execute("SELECT tile_data FROM tiles WHERE zoom_level=? AND tile_column=? AND tile_row=?", (z, x, y)).fetchone()[0]
        if aes.decrypt(d[5:17], d[17:], None) != bytes(o):
            raise RuntimeError("ô mã hoá sai")
    a.close(); b.close()
    return n


def send(path, name):
    size = os.path.getsize(path)
    with open(path, "rb") as f:
        if size <= 60 << 20:
            r = up("put", f.read(), name=name)
        else:
            u, parts = up("start", name=name)["up"], []
            while True:
                d = f.read(PART)
                if not d:
                    break
                parts.append(up("part", d, name=name, up=u, n=len(parts) + 1))
            r = up("done", json.dumps({"parts": parts}).encode(), name=name, up=u)
    if r.get("size") != size:
        raise RuntimeError("cỡ trên kho khác cỡ gửi")
    return size


def main():
    j = up("jobs")
    ver, k64 = j["key"]["v"], j["key"]["k"]
    print("::add-mask::" + k64)
    key, src, have = base64.b64decode(k64), j["src"], j["have"]
    files = {f["name"]: f for l in src.values() if isinstance(l, list) for f in l}
    todo = [f for n, f in files.items() if n not in have]
    print("Tổng %d tệp, đã có trong kho %d, còn phải làm %d" % (len(files), len(files) - len(todo), len(todo)), flush=True)
    done, bad, sizes = [0], [], {n: s for n, s in have.items() if n in files}

    def one(f):
        name = f["name"]
        for n in range(3):
            try:
                with tempfile.TemporaryDirectory() as t:
                    h, d = ask(DRIVE + f["id"])
                    if (h.get("Content-Type") or "").startswith("text/html") or len(d) != f["size"]:
                        raise RuntimeError("Drive không cho tải hoặc sai cỡ")
                    p, q = os.path.join(t, "a"), os.path.join(t, "b")
                    open(p, "wb").write(d); del d
                    lock(p, q, key, ver)
                    sizes[name] = send(q, name)
                break
            except Exception as e:
                if n == 2:
                    bad.append(name); print("LỖI %s: %s" % (name, e), flush=True)
                time.sleep(10)
        done[0] += 1
        if done[0] % 50 == 0:
            print("%d/%d" % (done[0], len(todo)), flush=True)

    with ThreadPoolExecutor(int(os.environ.get("VEC_JOBS", "6"))) as ex:
        list(ex.map(one, todo))
    if bad:
        print("Còn %d tệp lỗi, chạy lại để làm nốt. Chưa cập nhật danh sách." % len(bad)); sys.exit(1)
    out = {c: [{"id": "v1/" + f["name"], "name": f["name"], "size": sizes[f["name"]], "dir": f.get("dir", "")} for f in l] for c, l in src.items() if isinstance(l, list)}
    out["date"] = src.get("date", "17/11/2026")
    up("list", json.dumps(out, ensure_ascii=False).encode())
    print("Xong: %d tệp, %.2f GB" % (len(sizes), sum(sizes.values()) / 1e9))


if __name__ == "__main__":
    main()
