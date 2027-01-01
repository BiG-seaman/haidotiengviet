# -*- coding: utf-8 -*-
"""
Hải đồ VN – bản Windows.

Dùng chung giao diện (web/index.html) với app Android. Phần này thay cho MainActivity.java:
- máy chủ nội bộ 127.0.0.1 phục vụ giao diện, ô bản đồ MBTiles và ô bản đồ trực tuyến (có lưu đệm),
- đọc NMEA (GPS tàu, AIS, la bàn, độ sâu) qua Wi-Fi (TCP/UDP) hoặc cổng COM (GPS/AIS cắm USB),
- lưu dữ liệu (điểm, tuyến, vết, cài đặt) vào %APPDATA%\\HaiDoVN,
- hộp thoại chọn/lưu tệp của Windows.
Cửa sổ dùng Microsoft Edge WebView2 (qua pywebview). Nếu không có, mở bằng Edge/trình duyệt.
"""
import gzip
import base64, hashlib, math, http.server, io, json, os, queue, re, socket, socketserver, sqlite3, sys, threading, time
import s57
import pathlib, secrets, shutil, tempfile, urllib.error, urllib.parse, urllib.request, webbrowser

APP_NAME = "Hải đồ VN"
UA = "HaiDoVN-PC/1.0 (Windows; ung dung hai do ca nhan)"
BASE = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
WEB = os.path.join(BASE, "web")


def data_root():
    root = os.environ.get("HAIDOVN_HOME") or os.path.join(os.environ.get("APPDATA") or os.path.expanduser("~"), "HaiDoVN")
    os.makedirs(root, exist_ok=True)
    return root


ROOT = data_root()
DATA = os.path.join(ROOT, "data"); os.makedirs(DATA, exist_ok=True)
CACHE = os.path.join(ROOT, "tilecache")
ZOOMS = os.path.join(ROOT, "zooms"); os.makedirs(ZOOMS, exist_ok=True)
CHARTS_FILE = os.path.join(ROOT, "charts.json")
LOG = os.path.join(ROOT, "haidovn.log")


def say(*a):
    """In ra màn hình nếu có (bản .exe dạng cửa sổ không có màn hình dòng lệnh)."""
    try:
        if sys.stdout:
            print(*a, flush=True)
    except Exception:
        pass


def log(*a):
    try:
        # giới hạn nhật ký ~2 MB: quá thì đổi tên sang .1 (giữ 1 bản cũ), không phình vô hạn
        try:
            if os.path.getsize(LOG) > 2 * 1024 * 1024:
                os.replace(LOG, LOG + ".1")
        except OSError:
            pass
        with open(LOG, "a", encoding="utf-8") as f:
            f.write(time.strftime("%Y-%m-%d %H:%M:%S ") + " ".join(str(x) for x in a) + "\n")
    except Exception:
        pass


# ---------------- Sự kiện đẩy sang giao diện (Server-Sent Events) ----------------
class Events:
    def __init__(self):
        self.clients = []
        self.pending = []        # sự kiện chờ giao diện kết nối (vd lúc mới mở)
        self.lock = threading.Lock()

    def add(self):
        q = queue.Queue(maxsize=2000)
        with self.lock:
            self.clients.append(q)
            for m in self.pending:
                q.put_nowait(m)
            self.pending = []
        return q

    def remove(self, q):
        with self.lock:
            if q in self.clients:
                self.clients.remove(q)

    def pend(self, fn, *args):
        """Gửi ngay nếu giao diện đã mở, nếu chưa thì giữ lại tới khi giao diện kết nối."""
        msg = json.dumps({"fn": fn, "args": list(args)}, ensure_ascii=False)
        with self.lock:
            if not self.clients:
                self.pending.append(msg)
                return
        self.send(fn, *args)

    def send(self, fn, *args):
        msg = json.dumps({"fn": fn, "args": list(args)}, ensure_ascii=False)
        with self.lock:
            for q in list(self.clients):
                try:
                    q.put_nowait(msg)
                except queue.Full:
                    pass


EV = Events()


def toast(m):
    EV.send("onToast", m)


# ---------------- Lưu dữ liệu ----------------
def key_file(k):
    return os.path.join(DATA, re.sub(r"[^a-zA-Z0-9_]", "_", k) + ".json")


def atomic_write(path, data: bytes):
    tmp = path + ".tmp%d" % threading.get_ident()
    with open(tmp, "wb") as f:
        f.write(data)
    os.replace(tmp, path)


# ---------------- Hải đồ MBTiles (dùng tại chỗ, không chép) ----------------
def chart_kind(path):
    """Nhận dạng tệp hải đồ theo nội dung: mbtiles / sqlitedb / kap (None nếu không đọc được)."""
    try:
        with open(path, "rb") as f:
            head = f.read(16)
    except Exception:
        return None
    if head.startswith(b"SQLite format 3"):
        try:
            c = sqlite3.connect(path)
            cols = {r[1].lower() for r in c.execute("PRAGMA table_info(tiles)")}
            c.close()
        except Exception:
            return None
        if "tile_data" in cols:
            return "mbtiles"
        if "image" in cols and "z" in cols:
            return "sqlitedb"
        return None
    try:
        import kap
        if kap.is_kap(path):
            return "kap"
    except Exception as e:
        log("kap module", e)
    return None


# Việc nặng cho từng tệp (đếm ô, giải mã KAP) xếp hàng trên 2 luồng nền: thêm cả thư mục vài trăm tệp cũng không nghẽn ổ đĩa
WORK = queue.Queue()


def work_loop():
    while True:
        f, a = WORK.get()
        try:
            f(*a)
        except Exception as e:
            log("work", e)


for _ in range(2):
    threading.Thread(target=work_loop, daemon=True).start()


class Charts:
    def __init__(self):
        self.lock = threading.Lock()
        self.wait = []       # tệp đã lưu nhưng chưa mở xong lúc khởi động
        self.items = {}      # id -> {"path":..., "info":{...}}
        self.pools = {}      # id -> queue of sqlite connections
        try:
            saved = json.load(open(CHARTS_FILE, encoding="utf-8"))
        except Exception:
            saved = []
        # mở ngay vài tệp để có hải đồ khi vào app, phần còn lại (có thể vài trăm tệp) mở dần ở luồng nền
        saved = [e for e in saved if os.path.exists(e.get("path", ""))]
        saved.sort(key=lambda e: e.get("id") != "Hải đồ nền")
        for e in saved[:12]:
            self.open(e["path"], e.get("id"), save=False)
        self.wait = saved[12:]
        self.save()
        if self.wait:
            threading.Thread(target=self.load_rest, daemon=True).start()

    def load_rest(self):
        n = 0
        while self.wait:
            e = self.wait[0]
            self.open(e["path"], e.get("id"), save=False)
            with self.lock:
                self.wait.pop(0)
            n += 1
            if n % 40 == 0:
                EV.pend("onChartsChanged")
        self.save()
        EV.pend("onChartsChanged")

    def save(self):
        with self.lock:
            lst = [{"id": k, "path": v["path"]} for k, v in self.items.items()]
            have = {e["id"] for e in lst}
            lst += [e for e in self.wait if e.get("id") not in have]
        atomic_write(CHARTS_FILE, json.dumps(lst, ensure_ascii=False, indent=1).encode("utf-8"))

    def connect(self, path):
        c = sqlite3.connect(path, check_same_thread=False)
        try:
            c.execute("PRAGMA query_only=1")
            c.execute("PRAGMA mmap_size=268435456")
        except Exception:
            pass
        return c

    def conn(self, cid):
        p = self.pools.get(cid)
        if p is None:
            return None, None
        try:
            return p, p.get_nowait()
        except queue.Empty:
            it = self.items.get(cid)
            return (p, self.connect(it["path"])) if it else (None, None)

    def release(self, p, c):
        try:
            p.put_nowait(c)
        except queue.Full:
            c.close()

    def open(self, path, cid=None, save=True):
        path = os.path.abspath(path)
        with self.lock:
            for k, v in self.items.items():
                if os.path.normcase(v["path"]) == os.path.normcase(path):
                    return k
        kind = chart_kind(path)
        if kind == "kap":
            return self.open_kap(path, cid, save)
        if kind is None:
            return None
        try:
            db = self.connect(path)
            if kind == "sqlitedb":
                return self.open_sqlitedb(path, db, cid, save)
            meta = {}
            try:
                for n, v in db.execute("SELECT name, value FROM metadata"):
                    if n is not None:
                        meta[n] = v
            except Exception:
                pass
            try:
                minz, maxz = int(str(meta["minzoom"]).strip()), int(str(meta["maxzoom"]).strip())
            except Exception:
                minz, maxz = db.execute("SELECT min(zoom_level), max(zoom_level) FROM tiles").fetchone()
            row = db.execute("SELECT tile_data FROM tiles LIMIT 1").fetchone()
            fmt, d4 = "png", b""
            if row and row[0]:
                d = d4 = bytes(row[0][:4])
                fmt = "jpg" if d[:2] == b"\xff\xd8" else "webp" if d[:2] == b"RI" else "png" if d[:2] == b"\x89P" else "pbf"
            cid = self.new_id(path, cid)
            name = (meta.get("name") or "").strip()
            if not name or name.lower() in ("unnamed map", "untitled", "map"):
                name = cid                     # SAS Planet hay ghi "Unnamed map": dùng tên tệp cho dễ nhận
            if cid == "Hải đồ nền":
                name = "Hải đồ nền"
            info = {"id": cid, "name": name, "minzoom": int(minz), "maxzoom": int(maxz), "format": fmt,
                    "size": os.path.getsize(path), "path": path}
            if d4 == b"HDV\x01":
                info["lock"] = True              # ô đã mã hoá, trang web mở bằng chìa khoá của máy
            if fmt == "pbf" and '"depth_area"' in str(meta.get("json") or ""):
                info["enc"] = True               # hải đồ vector kiểu S-57: app vẽ được
            try:
                b = [float(x) for x in str(meta.get("bounds", "")).split(",")]
                if len(b) == 4:
                    info["bounds"] = b
            except Exception:
                pass
            # Vùng phủ tính từ dữ liệu thật (nhiều công cụ như SAS Planet ghi sai vùng phủ trong metadata):
            # dùng mức zoom lớn nhất có dữ liệu trong khoảng <= 10 để đủ chính xác mà vẫn nhanh
            try:
                for z in range(min(int(maxz), 10), int(minz) - 1, -1):
                    r = db.execute(f"SELECT MIN(tile_column), MAX(tile_column), MIN(tile_row), MAX(tile_row) FROM tiles WHERE zoom_level={z}").fetchone()
                    if r and r[0] is not None:
                        n = 1 << z
                        x0, x1, r0, r1 = r
                        y0, y1 = n - 1 - r1, n - 1 - r0
                        lon = lambda x: x / n * 360 - 180
                        lat = lambda y: math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y / n))))
                        info["bounds"] = [lon(x0), lat(y1 + 1), lon(x1 + 1), lat(y0)]
                        break
            except Exception as e:
                log("bounds", e)
        except Exception as e:
            log("open chart failed", path, e)
            return None
        with self.lock:
            self.items[cid] = {"path": path, "info": info}
            q = queue.Queue(maxsize=max(2, min(8, (os.cpu_count() or 4) * 3 // 4)))
            q.put(db)
            self.pools[cid] = q
        if save:
            self.save()
        WORK.put((self.zooms, (cid, path)))
        return cid

    def new_id(self, path, cid=None):
        if cid:
            return cid
        base = re.sub(r"(?i)\.(mbtiles|kap|sqlitedb)$", "", os.path.basename(path))
        cid, n = base, 2
        while cid in self.items:
            cid = f"{base} ({n})"; n += 1
        return cid

    def _store(self, cid, item, save):
        with self.lock:
            self.items[cid] = item
        if save:
            self.save()
        return cid

    def open_kap(self, path, cid, save):
        """Hải đồ raster BSB/KAP: cắt ô theo yêu cầu (xem kap.py)."""
        try:
            import kap
            k = kap.KapChart(path, os.path.join(CACHE, "kap"))
        except Exception as e:
            log("open kap failed", path, e)
            return None
        cid = self.new_id(path, cid)
        info = {"id": cid, "name": k.name or cid, "minzoom": k.minzoom, "maxzoom": k.maxzoom, "format": "png",
                "size": os.path.getsize(path), "path": path, "bounds": k.bounds, "type": "kap"}
        if sum("kap" in v for v in list(self.items.values())) < 12:    # nhiều tệp thì tới lúc xem mới giải mã
            WORK.put((self._warm_kap, (cid, k)))
        return self._store(cid, {"path": path, "info": info, "kap": k}, save)

    def _warm_kap(self, cid, k):
        try:
            k._image()                   # giải mã ảnh một lần, lưu đệm ra đĩa
            EV.send("onChartsChanged")
        except Exception as e:
            log("kap decode", e)

    def open_sqlitedb(self, path, db, cid, save):
        """Định dạng SQLiteDB (RMaps / OsmAnd / Locus): bảng tiles(x, y, z, s, image)."""
        try:
            cols = {r[1].lower() for r in db.execute("PRAGMA table_info(info)")}
            inv_z, inv_y = True, False
            if cols:
                r = db.execute("SELECT * FROM info LIMIT 1").fetchone()
                names = [d[0].lower() for d in db.execute("SELECT * FROM info LIMIT 1").description]
                row = dict(zip(names, r)) if r else {}
                if "tilenumbering" in row:
                    inv_z = str(row.get("tilenumbering") or "").lower() == "bigplanet"
                if "inverted_y" in row:
                    inv_y = str(row.get("inverted_y") or "0") not in ("0", "", "None")
            zs = {}
            for zr, a, b, c, d in db.execute("SELECT z, MIN(x), MAX(x), MIN(y), MAX(y) FROM tiles GROUP BY z"):
                if zr is None:
                    continue
                z = 17 - zr if inv_z else zr
                if not 0 <= z <= 24:
                    continue
                if inv_y:
                    n = (1 << z) - 1
                    c, d = n - d, n - c
                zs[str(z)] = [a, b, c, d]
            if not zs:
                raise ValueError("không có ô")
            r = db.execute("SELECT image FROM tiles LIMIT 1").fetchone()
            d = bytes(r[0][:4]) if r and r[0] else b""
            fmt = "jpg" if d[:2] == b"\xff\xd8" else "webp" if d[:2] == b"RI" else "png"
            cid = self.new_id(path, cid)
            zi = sorted(int(z) for z in zs)
            bz = max([z for z in zi if z <= 10] or [zi[0]])
            x0, x1, y0, y1 = zs[str(bz)]
            n = 1 << bz
            lon = lambda x: x / n * 360 - 180
            lat = lambda y: math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y / n))))
            info = {"id": cid, "name": cid, "minzoom": zi[0], "maxzoom": zi[-1], "format": fmt, "type": "sqlitedb",
                    "size": os.path.getsize(path), "path": path, "zooms": zs,
                    "bounds": [lon(x0), lat(y1 + 1), lon(x1 + 1), lat(y0)]}
        except Exception as e:
            log("open sqlitedb failed", path, e)
            db.close()
            return None
        q = queue.Queue(maxsize=max(2, min(8, (os.cpu_count() or 4) * 3 // 4)))
        q.put(db)
        with self.lock:
            self.pools[cid] = q
        return self._store(cid, {"path": path, "info": info, "sq": (inv_z, inv_y)}, save)

    def zooms(self, cid, path):
        """Đọc phạm vi ô của từng mức zoom (lưu lại để lần sau mở nhanh)."""
        try:
            st = os.stat(path)
            sig = f"{st.st_size}:{int(st.st_mtime)}"
            cf = os.path.join(ZOOMS, hashlib.sha1(os.path.normcase(path).encode("utf-8")).hexdigest() + ".json")
            zs = None
            try:
                c = json.load(open(cf, encoding="utf-8"))
                if c.get("sig") == sig:
                    zs = c["zooms"]
            except Exception:
                pass
            if zs is None:
                db = self.connect(path)
                zs = {}
                for z, a, b, c, d in db.execute("SELECT zoom_level, MIN(tile_column), MAX(tile_column), MIN(tile_row), MAX(tile_row) FROM tiles GROUP BY zoom_level"):
                    if z is None or z < 0 or z > 24:
                        continue
                    n = (1 << z) - 1
                    zs[str(z)] = [a, b, n - d, n - c]
                db.close()
                atomic_write(cf, json.dumps({"sig": sig, "zooms": zs}).encode("utf-8"))
            with self.lock:
                it = self.items.get(cid)
                if it and it["path"] == path and zs:
                    it["info"]["zooms"] = zs
            EV.send("onChartsChanged")
        except Exception as e:
            log("zooms failed", path, e)

    def remove(self, cid, user=True):
        if user and cid == "Hải đồ nền":     # người dùng tự xoá hải đồ nền: không tự thêm lại
            try:
                open(os.path.join(ROOT, "default_chart_removed"), "w").close()
            except Exception:
                pass
        with self.lock:
            self.items.pop(cid, None)
            p = self.pools.pop(cid, None)
        if p:
            while True:
                try:
                    p.get_nowait().close()
                except Exception:
                    break
        self.save()

    def list(self):
        with self.lock:
            return [dict(v["info"]) for v in self.items.values()]

    def tile(self, cid, z, x, y):
        it = self.items.get(cid)
        if it and "kap" in it:
            try:
                return it["kap"].tile(z, x, y)
            except Exception as e:
                log("kap tile", e)
                return None
        p, c = self.conn(cid)
        if c is None:
            return None
        try:
            if it and "sq" in it:
                iz, iy = it["sq"]
                r = c.execute(f"SELECT image FROM tiles WHERE x={x} AND y={((1 << z) - 1 - y) if iy else y} AND z={17 - z if iz else z} LIMIT 1").fetchone()
            else:
                r = c.execute(f"SELECT tile_data FROM tiles WHERE zoom_level={z} AND tile_column={x} AND tile_row={(1 << z) - 1 - y} LIMIT 1").fetchone()
            return bytes(r[0]) if r and r[0] else None
        except Exception:
            return None
        finally:
            self.release(p, c)


CHARTS = None
S57 = s57.Store(os.path.join(ROOT, "s57"), os.path.join(ROOT, "charts", "s57vn.hdp"))

ONLINE = {"osm": "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
          "sea": "https://tiles.openseamap.org/seamark/{z}/{x}/{y}.png"}


def online_tile(src, z, x, y):
    if src not in ONLINE:
        return None
    f = os.path.join(CACHE, src, str(z), str(x), f"{y}.png")
    have = os.path.exists(f) and os.path.getsize(f) > 0
    if have and time.time() - os.path.getmtime(f) < 30 * 86400:
        return open(f, "rb").read()
    d = None
    try:
        req = urllib.request.Request(ONLINE[src].format(z=z, x=x, y=y), headers={"User-Agent": UA})
        with urllib.request.urlopen(req, timeout=10) as r:
            if r.status == 200:
                d = r.read()
    except Exception:
        pass
    if d:
        try:
            os.makedirs(os.path.dirname(f), exist_ok=True)
            atomic_write(f, d)
        except Exception:
            pass
        return d
    return open(f, "rb").read() if have else None


# ---------------- NMEA: Wi-Fi (TCP/UDP) hoặc cổng COM ----------------
BAUDS = [4800, 38400, 9600, 115200, 19200, 57600]
NO_DATA_S = 15          # không có dữ liệu quá lâu = coi như mất kết nối


def nmea_valid(s):
    a = max(s.find("$"), s.find("!"))
    st = s.find("*", a)
    if a < 0 or st < 0 or st + 3 > len(s):
        return False
    c = 0
    for ch in s[a + 1:st]:
        c ^= ord(ch)
    try:
        return int(s[st + 1:st + 3], 16) == c
    except ValueError:
        return False


class Nmea:
    """Nhiều kết nối NMEA 0183 cùng lúc (giống trang Kết nối của OpenCPN): cổng COM (có tự dò baud), TCP, UDP."""

    def __init__(self):
        self.conns = {}          # id -> {"stop": Event, "write": fn|None}
        self.buf = []
        self.blk = threading.Lock()
        self.wait = 0.2          # gom dữ liệu mỗi 0,2 giây; lúc cập cầu 0,03 giây
        threading.Thread(target=self.flusher, daemon=True).start()

    def status(self, cid, s):
        EV.send("onConnStatus", cid, s)

    def flusher(self):
        while True:
            time.sleep(self.wait)
            with self.blk:
                if not self.buf:
                    continue
                txt = "\n".join(self.buf); self.buf = []
            EV.send("onNmeaBatch", txt)

    def line(self, cid, ln):
        ln = ln.strip()
        if 6 <= len(ln) <= 300 and ("!" in ln or "$" in ln):
            with self.blk:
                if len(self.buf) < 5000:
                    self.buf.append(cid + "\t" + ln)

    # tương thích bản cũ (một kết nối)
    def connect(self, host, port, proto):
        self.open({"id": "c0", "type": proto, "host": host, "port": port, "baud": port})

    def disconnect(self):
        for cid in list(self.conns):
            self.close(cid)

    def open(self, cfg):
        cid = str(cfg.get("id") or "c0")
        self.close(cid)
        c = {"stop": threading.Event(), "write": None}
        self.conns[cid] = c
        threading.Thread(target=self.run, args=(cid, cfg, c), daemon=True).start()

    def close(self, cid):
        c = self.conns.pop(cid, None)
        if c:
            c["stop"].set()

    def send(self, cid, text):
        c = self.conns.get(cid)
        if c and c["write"]:
            try:
                c["write"](text.encode("ascii", "ignore"))
            except Exception as e:
                log("nmea send", e)

    def run(self, cid, cfg, c):
        stop = c["stop"]
        typ = cfg.get("type", "tcp")
        host = str(cfg.get("host", ""))
        port = int(cfg.get("port") or 10110)
        while not stop.is_set():
            try:
                self.status(cid, "Đang kết nối…")
                if typ == "serial":
                    self.run_serial(cid, host, int(cfg.get("baud") or 0), c)
                elif typ == "udp":
                    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
                    s.bind(("", port)); s.settimeout(1)
                    self.status(cid, f"Đang nghe UDP cổng {port}")
                    with s:
                        last = time.time()
                        while not stop.is_set():
                            try:
                                d, _ = s.recvfrom(8192)
                            except socket.timeout:
                                if time.time() - last > NO_DATA_S * 2:
                                    raise IOError("không nhận dữ liệu UDP")
                                continue
                            last = time.time()
                            for l in d.decode("ascii", "ignore").splitlines():
                                self.line(cid, l)
                else:
                    with socket.create_connection((host, port), timeout=8) as s:
                        s.settimeout(1)
                        try:
                            s.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
                            if hasattr(socket, "SIO_KEEPALIVE_VALS"):
                                s.ioctl(socket.SIO_KEEPALIVE_VALS, (1, 5000, 2000))
                        except Exception:
                            pass
                        c["write"] = s.sendall
                        self.status(cid, f"Đã kết nối {host}:{port}")
                        pending, last, warned = b"", time.time(), False
                        while not stop.is_set():
                            try:
                                d = s.recv(8192)
                            except socket.timeout:
                                idle = time.time() - last
                                # thiết bị tắt nguồn / khởi động lại thường không báo ngắt → tự phát hiện và kết nối lại
                                if idle > NO_DATA_S:
                                    raise IOError("không nhận dữ liệu %d giây" % idle)
                                if idle > 8 and not warned:
                                    warned = True
                                    self.status(cid, "Đã kết nối nhưng chưa có dữ liệu…")
                                continue
                            if not d:
                                raise IOError("thiết bị đóng kết nối")
                            last = time.time()
                            if warned:
                                warned = False
                                self.status(cid, f"Đã kết nối {host}:{port}")
                            pending += d
                            *lines, pending = pending.split(b"\n")
                            for l in lines:
                                self.line(cid, l.decode("ascii", "ignore"))
            except Exception as e:
                log("nmea", cid, e)
                if not stop.is_set():
                    self.status(cid, "Mất kết nối: %s – tự kết nối lại" % e)
            c["write"] = None
            if stop.is_set():
                break
            stop.wait(3)
        self.status(cid, "Đã ngắt")

    def run_serial(self, cid, port, baud, c):
        import serial
        stop = c["stop"]
        for b in ([baud] if baud else BAUDS):
            if stop.is_set():
                return
            with serial.Serial(port, b, timeout=0.5) as sp:
                c["write"] = sp.write
                probing = not baud
                self.status(cid, f"Đang dò tốc độ {b} baud…" if probing else f"Đã mở cổng {port} ({b} baud)")
                t0, ok, pending = time.time(), not probing, b""
                while not stop.is_set():
                    pending += sp.read(4096)
                    *lines, pending = pending.split(b"\n")
                    for l in lines:
                        t = l.decode("ascii", "ignore").strip()
                        if not ok and nmea_valid(t):
                            ok = True
                            self.status(cid, f"Đã mở cổng {port} (tự dò: {b} baud)")
                        if ok:
                            self.line(cid, t)
                    if len(pending) > 8192:
                        pending = b""
                    if not ok and time.time() - t0 > 3:
                        break
                c["write"] = None
                if ok:
                    raise IOError("mất kết nối cổng " + port)
        raise IOError("không nhận ra dữ liệu NMEA ở các tốc độ baud")


NMEA = Nmea()


def serial_ports():
    try:
        from serial.tools import list_ports
        return [{"port": p.device, "desc": p.description} for p in list_ports.comports()]
    except Exception:
        return []


# ---------------- Hộp thoại tệp ----------------
WINDOW = None


def dialog(kind, multiple=False, types=None, name=""):
    """kind: 'open' | 'save' | 'folder'. Trả về list đường dẫn (open) hoặc một đường dẫn (save, folder) hoặc None."""
    if WINDOW is not None:
        try:
            import webview
            FD = getattr(webview, "FileDialog", None)
            dt = getattr(FD, kind.upper()) if FD else getattr(webview, kind.upper() + "_DIALOG")
            r = WINDOW.create_file_dialog(dt, allow_multiple=multiple, file_types=tuple(types or ()), save_filename=name)
            if not r:
                return None
            if kind != "open":
                return r if isinstance(r, str) else r[0]
            return list(r)
        except Exception as e:
            log("webview dialog failed", e)
    try:
        import tkinter as tk
        from tkinter import filedialog
        root = tk.Tk(); root.withdraw(); root.attributes("-topmost", True)
        ft = []
        for t in types or ():
            m = re.match(r"(.*)\((.*)\)", t)
            if m:
                ft.append((m.group(1).strip(), m.group(2).replace(";", " ")))
        if kind == "folder":
            r = filedialog.askdirectory()
        elif kind == "open":
            r = filedialog.askopenfilenames(filetypes=ft or [("Tất cả", "*.*")]) if multiple else filedialog.askopenfilename(filetypes=ft or [("Tất cả", "*.*")])
            r = list(r) if multiple else ([r] if r else [])
        else:
            r = filedialog.asksaveasfilename(initialfile=name, defaultextension=".gpx", filetypes=ft or [("Tất cả", "*.*")])
        root.destroy()
        return r or None
    except Exception as e:
        log("tk dialog failed", e)
        return None


DIALOG_LOCK = threading.Lock()


# ---------------- Máy chủ nội bộ ----------------
INJECT = None
# Mã phiên ngẫu nhiên mỗi lần chạy: chỉ trang do chính app phục vụ mới biết, nên trang web lạ mở trong Chrome/Edge
# không gọi được /api/* (đọc bản quyền, xoá hải đồ, mở liên kết…) dù biết cổng 127.0.0.1.
TOKEN = secrets.token_urlsafe(24)


def page():
    global INJECT
    html = open(os.path.join(WEB, "index.html"), encoding="utf-8").read()
    head = ('<script>window.HD_PC=true;window.HD_TOKEN=' + json.dumps(TOKEN) + ';window.HD_SHARDS=' + json.dumps(SHARDS) + ';</script>'
            '<script src="/pc.js"></script>')
    return html.replace("<head>", "<head>\n" + head, 1).encode("utf-8")


class Handler(http.server.BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "HaiDoVN"

    def log_message(self, *a):
        pass

    def send(self, code, body=b"", ctype="text/plain; charset=utf-8", extra=None):
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        if re.match(r"^/(m|t)/", self.path or ""):
            # ô hải đồ được tải từ nhiều cổng song song (SHARDS) → cần CORS; chỉ là ảnh, không có dữ liệu riêng tư
            self.send_header("Access-Control-Allow-Origin", "*")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if body and self.command != "HEAD":
            self.wfile.write(body)

    def body(self):
        n = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(n).decode("utf-8") if n else ""

    def do_OPTIONS(self):
        # không cho trang web khác gọi chéo (CORS) vào máy chủ nội bộ
        self.send(403)

    def guard(self, p, q):
        """Chặn DNS-rebinding (Host phải là máy này) và yêu cầu mã phiên cho mọi /api/*."""
        host = (self.headers.get("Host") or "").split(":")[0].strip("[]").lower()
        if host not in ("127.0.0.1", "localhost", "::1"):
            self.send(403)
            return False
        if p.startswith("/api/"):
            tok = self.headers.get("X-HD-Token") or q.get("t", "")
            if not secrets.compare_digest(str(tok), TOKEN):
                self.send(403)
                return False
            org = self.headers.get("Origin")
            if org and not re.match(r"^https?://(127\.0\.0\.1|localhost|\[::1\])(:\d+)?$", org):
                self.send(403)
                return False
        return True

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
        p = u.path
        if not self.guard(p, q):
            return
        try:
            if p in ("/", "/index.html"):
                return self.send(200, page(), "text/html; charset=utf-8", {"Cache-Control": "no-store"})
            if p == "/pc.js":
                return self.send(200, open(os.path.join(WEB, "pc.js"), "rb").read(), "application/javascript; charset=utf-8", {"Cache-Control": "no-store"})
            m = re.match(r"^/(m|t)/([^/]+)/(\d+)/(-?\d+)/(-?\d+)$", p)
            if m:
                kind, ident, z, x, y = m.group(1), urllib.parse.unquote(m.group(2)), int(m.group(3)), int(m.group(4)), int(m.group(5))
                d = CHARTS.tile(ident, z, x, y) if kind == "m" else online_tile(ident, z, x, y)
                if not d:
                    return self.send(404)
                if d[:2] == b"\x1f\x8b":            # ô vector nén gzip
                    return self.send(200, gzip.decompress(d), "application/x-protobuf", {"Cache-Control": "max-age=86400"})
                ct = "image/jpeg" if d[:2] == b"\xff\xd8" else "image/webp" if d[:2] == b"RI" else "image/png"
                return self.send(200, d, ct, {"Cache-Control": "max-age=86400"})
            m = re.match(r"^/s57/(?:pack|b/(\w+)|u/(\w+)/(\d{3}))$", p)
            if m:                                       # hải đồ S-57: bộ đi kèm (đã mã hoá) và ô người dùng thêm
                d = S57.index if p == "/s57/pack" else S57.packed(m.group(1)) if m.group(1) else S57.own(m.group(2), m.group(3))
                return self.send(200, d, "application/octet-stream", {"Cache-Control": "no-store"}) if d else self.send(404)
            if p == "/api/s57list":
                return self.send(200, json.dumps(S57.list()).encode("utf-8"), "application/json")
            if p == "/api/load":
                f = key_file(q.get("k", ""))
                return self.send(200, open(f, "rb").read()) if os.path.exists(f) else self.send(204)
            if p == "/api/freespace":
                os.makedirs(DRIVE_DIR, exist_ok=True)
                return self.send(200, str(shutil.disk_usage(DRIVE_DIR).free).encode(), "text/plain")
            if p == "/api/drive_state":
                return self.send(200, json.dumps(drive_meta(), ensure_ascii=False).encode("utf-8"), "application/json")
            if p == "/api/deviceid":
                return self.send(200, device_id().encode("utf-8"), "text/plain; charset=utf-8")
            if p == "/api/charts":
                return self.send(200, json.dumps(CHARTS.list(), ensure_ascii=False).encode("utf-8"), "application/json; charset=utf-8")
            if p == "/api/serial_ports":
                return self.send(200, json.dumps(serial_ports(), ensure_ascii=False).encode("utf-8"), "application/json; charset=utf-8")
            if p == "/api/events":
                return self.events()
            return self.send(404)
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass
        except Exception as e:
            log("GET", p, e)
            try:
                self.send(500)
            except Exception:
                pass

    def events(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream; charset=utf-8")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "keep-alive")
        self.end_headers()
        qq = EV.add()
        try:
            self.wfile.write(b": ok\n\n"); self.wfile.flush()
            while True:
                try:
                    msg = qq.get(timeout=15)
                    self.wfile.write(("data: " + msg + "\n\n").encode("utf-8"))
                except queue.Empty:
                    self.wfile.write(b": ping\n\n")
                self.wfile.flush()
        except Exception:
            pass
        finally:
            EV.remove(qq)
            self.close_connection = True

    def do_POST(self):
        u = urllib.parse.urlparse(self.path)
        q = dict(urllib.parse.parse_qsl(u.query))
        p = u.path
        if not self.guard(p, q):
            return
        try:
            b = self.body()
            if p == "/api/save":
                atomic_write(key_file(q.get("k", "")), b.encode("utf-8"))
                return self.send(204)
            if p == "/api/pick_mbtiles":
                self.send(204)
                threading.Thread(target=pick_mbtiles, daemon=True).start()
                return
            if p == "/api/dock_mode":
                NMEA.wait = 0.03 if q.get("on") == "1" else 0.2
                return self.send(204)
            if p == "/api/pick_folder":
                self.send(204)
                threading.Thread(target=pick_folder, daemon=True).start()
                return
            if p == "/api/folder_cancel":
                FOLDER["cancel"] = True
                return self.send(204)
            if p == "/api/delete_chart":
                CHARTS.remove(q.get("id", ""))
                return self.send(204)
            if p == "/api/s57delete":
                S57.delete(q.get("n", ""))
                return self.send(204)
            if p == "/api/import_gpx":
                with DIALOG_LOCK:
                    r = dialog("open", False, ["GPX hoặc sao lưu (*.gpx;*.json)", "Tất cả (*.*)"])
                if not r:
                    return self.send(200, b"")
                return self.send(200, open(r[0], "rb").read())
            if p == "/api/export_gpx":
                with DIALOG_LOCK:
                    path = dialog("save", False, ["GPX (*.gpx)"], q.get("name", "haido.gpx"))
                if not path:
                    return self.send(200, b"")
                if not path.lower().endswith(".gpx"):
                    path += ".gpx"
                with open(path, "w", encoding="utf-8") as f:
                    f.write(b)
                return self.send(200, ("Đã xuất tệp GPX: " + path).encode("utf-8"))
            if p == "/api/export_file":      # báo cáo Excel (nội dung base64)
                name = q.get("name", "bao-cao.xlsx")
                ext = os.path.splitext(name)[1] or ".xlsx"
                with DIALOG_LOCK:
                    path = dialog("save", False, ["%s (*%s)" % ("Excel" if ext == ".xlsx" else "Sao lưu", ext)], name)
                if not path:
                    return self.send(200, b"")
                if not path.lower().endswith(ext):
                    path += ext
                with open(path, "wb") as f:
                    f.write(base64.b64decode(b))
                return self.send(200, ("Đã lưu tệp: " + path).encode("utf-8"))
            if p == "/api/print_html":       # mở báo cáo trong trình duyệt để in / lưu PDF
                safe = re.sub(r"[^\w-]+", "_", q.get("name", "bao-cao")) or "bao-cao"
                path = os.path.join(tempfile.gettempdir(), safe + ".html")
                with open(path, "w", encoding="utf-8") as f:
                    f.write(b.replace("</body>", "<script>window.onload=function(){window.print()}</script></body>"))
                webbrowser.open(pathlib.Path(path).as_uri())
                return self.send(204)
            if p == "/api/open_url":
                if b.startswith(("http://", "https://")):
                    webbrowser.open(b)
                elif b.startswith("tel:"):
                    toast("Gọi số " + b[4:] + " bằng điện thoại")
                return self.send(204)
            if p == "/api/conn_open":
                NMEA.open(json.loads(b or "{}"))
                return self.send(204)
            if p == "/api/conn_close":
                NMEA.close(q.get("id", ""))
                return self.send(204)
            if p == "/api/conn_send":
                NMEA.send(q.get("id", ""), b)
                return self.send(204)
            if p == "/api/ais_connect":
                NMEA.connect(q.get("host", ""), q.get("port", "10110"), q.get("proto", "tcp"))
                return self.send(204)
            if p == "/api/ais_disconnect":
                NMEA.disconnect()
                return self.send(204)
            if p == "/api/drive_download":
                if DRIVE["busy"]:
                    toast("Đang tải hải đồ, vui lòng đợi…")
                    return self.send(204)
                DRIVE["busy"] = True
                DRIVE["cancel"] = False
                threading.Thread(target=drive_run, args=(b,), daemon=True).start()
                return self.send(204)
            if p == "/api/split":
                if SPLIT["busy"]:
                    toast("Đang chia tệp, vui lòng đợi…")
                    return self.send(204)
                SPLIT["busy"] = True
                SPLIT["cancel"] = False
                threading.Thread(target=split_pick, args=(int(q.get("mb", "500") or 500),), daemon=True).start()
                return self.send(204)
            if p == "/api/split_cancel":
                SPLIT["cancel"] = True
                return self.send(204)
            if p == "/api/drive_cancel":
                DRIVE["cancel"] = True
                return self.send(204)
            if p == "/api/update":
                if not UPDATE["busy"]:
                    UPDATE["busy"] = True
                    UPDATE["cancel"] = False
                    threading.Thread(target=update_run, args=(b,), daemon=True).start()
                return self.send(204)
            if p == "/api/update_cancel":
                UPDATE["cancel"] = True
                return self.send(204)
            return self.send(404)
        except Exception as e:
            log("POST", p, e)
            try:
                self.send(500, str(e).encode("utf-8"))
            except Exception:
                pass


# ---------------- Tải hải đồ từ kho Google Drive ----------------
DRIVE = {"busy": False, "cancel": False}
DRIVE_DIR = os.path.join(ROOT, "charts")


def drive_meta():
    try:
        return json.load(open(os.path.join(DRIVE_DIR, ".drive.json"), encoding="utf-8"))
    except Exception:
        return {}


def drive_part(out, url):
    """Phần tải dở của kho mã hoá để riêng, không nối nhầm vào tệp cũ tải dở từ Drive."""
    return out + (".v1.part" if str(url or "").startswith("https://haido-license.") else ".part")


def drive_one(fid, name, out, idx, total, url="", hid=None):
    part = drive_part(out, url)
    if not str(url).startswith("https://haido-license."):      # không thì là kho mã hoá của máy chủ, chỉ cho máy có bản quyền
        url, hid = "https://drive.usercontent.google.com/download?id=" + urllib.parse.quote(fid) + "&export=download&confirm=t", None
    for attempt in range(4):
        if DRIVE["cancel"]:
            return "Đã dừng"
        try:
            have = os.path.getsize(part) if os.path.exists(part) else 0
            req = urllib.request.Request(url, headers={"User-Agent": UA, **({"X-HD-Id": str(hid)} if hid else {}), **({"Range": "bytes=%d-" % have} if have else {})})
            with urllib.request.urlopen(req, timeout=30) as r:
                if (r.headers.get("Content-Type") or "").startswith("text/html"):
                    return "Google Drive không cho tải (tệp chưa chia sẻ công khai hoặc đã quá lượt tải trong ngày)"
                if r.status == 200:
                    have = 0
                ln = int(r.headers.get("Content-Length") or -1)
                size = have + ln if ln > 0 else -1
                done, last = have, 0
                with open(part, "ab" if have else "wb") as o:
                    while True:
                        if DRIVE["cancel"]:
                            return "Đã dừng"
                        d = r.read(1 << 18)
                        if not d:
                            break
                        o.write(d)
                        done += len(d)
                        if time.time() - last > 0.5:
                            last = time.time()
                            EV.send("onDriveProgress", idx, total, name, done, size)
            if size > 0 and os.path.getsize(part) < size:
                raise IOError("mất kết nối")
            if name == "s57vn.hdp":            # bộ hải đồ S-57 của kho
                if not S57.use_pack(part):
                    os.remove(part)
                    return "tệp không phải hải đồ hợp lệ"
                m = drive_meta(); m[name] = fid
                atomic_write(os.path.join(DRIVE_DIR, ".drive.json"), json.dumps(m, ensure_ascii=False).encode("utf-8"))
                EV.send("onS57Pack")
                return None
            cid = re.sub(r"(?i)\.(mbtiles|kap|sqlitedb)$", "", name)
            for k, v in list(CHARTS.items.items()):
                if os.path.normcase(v["path"]) == os.path.normcase(out):
                    CHARTS.remove(k, user=False)
            os.replace(part, out)
            if not CHARTS.open(out):
                os.remove(out)
                return "tệp không phải hải đồ hợp lệ"
            m = drive_meta(); m[name] = fid
            atomic_write(os.path.join(DRIVE_DIR, ".drive.json"), json.dumps(m, ensure_ascii=False).encode("utf-8"))
            EV.send("onChartsChanged")
            return None
        except Exception as e:
            code = getattr(e, "code", 0)
            if hid and code == 403:
                return "máy chưa có bản quyền hoặc bản quyền đã hết hạn"
            if code == 416 and os.path.exists(part):
                os.remove(part)               # phần tải dở dài hơn tệp trên kho: tải lại từ đầu
            if attempt == 3:
                return "lỗi mạng (%s), bấm tải lại để tải tiếp" % e
            time.sleep(3 * (attempt + 1))
    return "Đã dừng"


def drive_run(body):
    ok = skip = fail = 0
    err = ""
    try:
        os.makedirs(DRIVE_DIR, exist_ok=True)
        items = json.loads(body or "[]")
        for i, f in enumerate(items):
            if DRIVE["cancel"]:
                break
            name = re.sub(r'[\\/:*?"<>|]', "_", str(f.get("name", ""))).strip()
            if not re.search(r"(?i)\.(mbtiles|kap|sqlitedb)$", name) and name != "s57vn.hdp":
                continue
            out = os.path.join(DRIVE_DIR, name)
            if not f.get("force") and os.path.exists(out) and drive_meta().get(name) == f.get("id"):
                skip += 1
                continue
            need = int(f.get("size") or -1)
            if need > 0:
                part = drive_part(out, f.get("url"))
                left = need - (os.path.getsize(part) if os.path.exists(part) else 0)
                free = shutil.disk_usage(DRIVE_DIR).free
                if free < left + (50 << 20):
                    fail += 1
                    err = "Không đủ bộ nhớ để tải %s: cần %d MB, ổ đĩa còn trống %d MB. Hãy dọn bớt ổ đĩa rồi tải lại." % (name, left >> 20, free >> 20)
                    break
            e = drive_one(str(f.get("id")), name, out, i + 1, len(items), f.get("url") or "", f.get("hid"))
            if e is None:
                ok += 1
            else:
                fail += 1
                err = err or (name + ": " + e)
    except Exception as e:
        err = str(e)
    finally:
        DRIVE["busy"] = False
    EV.send("onDriveDone", ok, skip, fail, "Đã dừng tải" if DRIVE["cancel"] else err)
    EV.send("onChartsChanged")


# ---------------- Tự cập nhật: tải bộ cài từ máy chủ, kiểm tra SHA-256, cài ngầm rồi mở lại ----------------
UPDATE = {"busy": False, "cancel": False}
UPDATE_DIR = os.path.join(ROOT, "update")
UPDATE_BASE = "https://haido-license.cong0586568569.workers.dev/dl/"


class UpdateStop(Exception):
    """Dừng cập nhật, kèm câu báo cho khách."""


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *a, **k):
        return None


def update_fetch(url, part, size, sleep=time.sleep):
    """Tải tiếp được khi rớt mạng (Range). Xong thì tệp part dài đúng size."""
    opener = urllib.request.build_opener(NoRedirect)
    for attempt in range(5):
        try:
            have = os.path.getsize(part) if os.path.exists(part) else 0
            if have > size:
                os.remove(part)
                have = 0
            if have == size:
                return
            req = urllib.request.Request(url, headers={"User-Agent": UA, **({"Range": "bytes=%d-" % have} if have else {})})
            with opener.open(req, timeout=30) as r:
                if r.status == 200:
                    have = 0
                last = 0
                with open(part, "ab" if have else "wb") as o:
                    while True:
                        if UPDATE["cancel"]:
                            raise UpdateStop("Đã dừng tải. Lần sau sẽ tải tiếp phần còn lại.")
                        d = r.read(1 << 18)
                        if not d:
                            break
                        o.write(d)
                        have += len(d)
                        if have > size:
                            raise UpdateStop("Tệp trên máy chủ không khớp. Liên hệ Mr Công 0586 568 569.")
                        if time.time() - last > 0.3:
                            last = time.time()
                            EV.send("onUpd", {"st": "dl", "done": have, "size": size})
            if have == size:
                return
            raise IOError("mất kết nối")
        except urllib.error.HTTPError as e:
            if e.code == 404:
                raise UpdateStop("Máy chủ chưa có tệp cập nhật này. Liên hệ Mr Công 0586 568 569.")
            log("update http", e.code)
        except OSError as e:
            log("update", e)
        if attempt < 4:
            sleep(2 * (attempt + 1))
    raise UpdateStop("Mạng yếu hoặc mất mạng. Bấm Cập nhật ngay để tải tiếp phần còn lại.")


def update_get(info):
    """Tải + kiểm tra, trả về đường dẫn bộ cài đã đúng SHA-256."""
    url, sha, size = str(info.get("url", "")), str(info.get("sha256", "")).lower(), int(info.get("size") or 0)
    if not url.startswith(UPDATE_BASE) or not re.fullmatch(r"[0-9a-f]{64}", sha) or size <= 0:
        raise UpdateStop("Thông tin bản cập nhật không hợp lệ.")
    os.makedirs(UPDATE_DIR, exist_ok=True)
    out, part = os.path.join(UPDATE_DIR, "HaiDoVN-Setup-%s.exe" % sha[:16]), os.path.join(UPDATE_DIR, sha[:16] + ".part")
    for f in os.listdir(UPDATE_DIR):             # bỏ các bản tải dở của phiên bản khác
        if sha[:16] not in f:
            try:
                os.remove(os.path.join(UPDATE_DIR, f))
            except OSError:
                pass
    if os.path.exists(out):
        if os.path.getsize(out) == size and file_sha256(out) == sha:
            return out
        os.remove(out)
    have = os.path.getsize(part) if os.path.exists(part) else 0
    need = size - have + size * 3 + (100 << 20)      # phần còn tải + chỗ giải nén khi cài
    if shutil.disk_usage(UPDATE_DIR).free < need:
        raise UpdateStop("Không đủ ổ đĩa: cần trống khoảng %d MB." % (need >> 20))
    update_fetch(url, part, size)
    EV.send("onUpd", {"st": "verify"})
    if file_sha256(part) != sha:
        os.remove(part)
        raise UpdateStop("Tệp tải về bị lỗi. Hãy bấm Cập nhật ngay để tải lại.")
    os.replace(part, out)
    return out


def file_sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for d in iter(lambda: f.read(1 << 20), b""):
            h.update(d)
    return h.hexdigest()


def update_run(body):
    try:
        exe = update_get(json.loads(body or "{}"))
        if sys.platform != "win32":
            raise UpdateStop("Chỉ cài được trên Windows.")
        EV.send("onUpd", {"st": "install"})
        time.sleep(1.5)                               # kịp hiện chữ "đang cài" và lưu dữ liệu
        update_install(exe)
    except UpdateStop as e:
        EV.send("onUpd", {"st": "err", "msg": str(e)})
    except Exception as e:
        log("update", repr(e))
        EV.send("onUpd", {"st": "err", "msg": "Không cập nhật được: %s" % e})
    finally:
        UPDATE["busy"] = False


def update_install(exe):
    """Chạy bộ cài ngầm rồi thoát hẳn app để bộ cài thay tệp."""
    import ctypes, subprocess
    # PyInstaller để lại biến môi trường và thư mục DLL của bản đang chạy; bộ cài (rồi app mới do nó mở) không được thừa hưởng
    env = {k: v for k, v in os.environ.items() if not k.upper().startswith(("_PYI", "_MEI"))}
    ctypes.windll.kernel32.SetDllDirectoryW(None)
    # /SILENT: chỉ hiện thanh tiến độ; /UPDATE=1: cài xong tự mở lại app (xem [Run] trong HaiDoVN.iss)
    subprocess.Popen([exe, "/SILENT", "/SUPPRESSMSGBOXES", "/NORESTART", "/UPDATE=1"], close_fds=True, env=env,
                     creationflags=0x00000008 | 0x00000200, cwd=os.path.dirname(exe))     # DETACHED_PROCESS | NEW_PROCESS_GROUP
    log("update: chay bo cai", exe)
    time.sleep(0.5)
    os._exit(0)                                   # nhả tệp trong thư mục cài để bộ cài thay


def device_id():
    """ID máy Windows cho bản quyền: MachineGuid (giữ nguyên khi cài lại phần mềm)."""
    try:
        import winreg
        k = winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, r"SOFTWARE\Microsoft\Cryptography", 0,
                           winreg.KEY_READ | getattr(winreg, "KEY_WOW64_64KEY", 0))
        v, _ = winreg.QueryValueEx(k, "MachineGuid")
        if v:
            return "win|" + str(v)
    except Exception:
        pass
    f = os.path.join(ROOT, "machine.id")
    try:
        return "file|" + open(f, encoding="utf-8").read().strip()
    except Exception:
        import uuid
        v = uuid.uuid4().hex
        try:
            atomic_write(f, v.encode("utf-8"))
        except Exception:
            pass
        return "file|" + v


SPLIT = {"busy": False, "cancel": False}


def split_pick(mb):
    """Chọn tệp MBTiles lớn rồi chia thành các tệp nhỏ ≤ mb MB, để cạnh tệp gốc trong thư mục *_chia_nho."""
    try:
        import splitter
        with DIALOG_LOCK:
            paths = dialog("open", True, ["MBTiles (*.mbtiles)", "Tất cả (*.*)"])
        if not paths:
            return
        done, last_dir = [], None
        for k, src in enumerate(paths, 1):
            out_dir = os.path.join(os.path.dirname(src), os.path.splitext(os.path.basename(src))[0] + "_chia_nho")
            pre = ("(%d/%d) " % (k, len(paths))) if len(paths) > 1 else ""
            EV.send("onSplitProgress", 0, 1, pre + "Đang đo dung lượng " + os.path.basename(src) + "…")
            outs = splitter.split_mbtiles(src, out_dir, mb << 20,
                                          progress=lambda a, b, t: EV.send("onSplitProgress", a, b, pre + t),
                                          cancel=lambda: SPLIT["cancel"])
            done += outs
            last_dir = out_dir
        tot = sum(sz for _, sz in done)
        EV.send("onSplitDone", "Đã chia thành %d tệp (%.1f GB) trong thư mục: %s" % (len(done), tot / 1073741824, last_dir))
        try:
            os.startfile(last_dir)      # mở thư mục kết quả (Windows)
        except Exception:
            pass
    except InterruptedError:
        EV.send("onSplitDone", "Đã dừng chia tệp")
    except Exception as e:
        log("split failed", e)
        EV.send("onSplitDone", "Lỗi khi chia tệp: %s" % e)
    finally:
        SPLIT["busy"] = False


def pick_mbtiles():
    with DIALOG_LOCK:
        paths = dialog("open", True, ["Hải đồ (*.mbtiles;*.kap;*.sqlitedb;*.000;*.0??;*.zip)", "S-57 ENC (*.000;*.0??;*.zip)", "MBTiles (*.mbtiles)", "BSB KAP (*.kap)", "SQLiteDB (*.sqlitedb)", "Tất cả (*.*)"])
    if not paths:
        return
    enc = [p for p in paths if s57.NAME.match(os.path.basename(p)) or p.lower().endswith(".zip")]
    if enc:
        r = s57.tally()
        for p in enc:
            try:
                if p.lower().endswith(".zip"):
                    if not S57.add_zip(p, r):
                        toast("Trong tệp zip này không có hải đồ S-57: " + os.path.basename(p))
                else:
                    S57.add_path(p, r)
            except OSError as e:
                log("s57", p, e); r["bad"] += 1
        if any(r.values()):
            EV.send("onS57Done", r)
        paths = [p for p in paths if p not in enc]
        if not paths:
            return
    last, ok = None, 0
    for i, pth in enumerate(paths):
        cid = CHARTS.open(pth)
        if cid:
            ok += 1; last = cid
            if i < len(paths) - 1:
                EV.send("onChartsChanged")
        else:
            toast("Không đọc được hải đồ: " + os.path.basename(pth))
    if last:
        toast(f"Đã chèn {ok}/{len(paths)} hải đồ")
        EV.send("onChartsChanged", last)


# ---------------- Thêm cả thư mục hải đồ (quét cả thư mục con) ----------------
FOLDER = {"busy": False, "cancel": False}
CHART_EXT = (".mbtiles", ".kap", ".sqlitedb")


def file_sig(path):
    """Dấu nhận dạng: 5 đoạn 64 KB rải đều trong tệp, đủ để biết hai tệp cùng dung lượng có phải là một."""
    n, k = os.path.getsize(path), 65536
    h = hashlib.sha1()
    with open(path, "rb") as f:
        for i in range(5):
            f.seek(max(0, n - k) // 4 * i if i < 4 else max(0, n - k))
            h.update(f.read(k))
    return h.digest()


def pick_folder():
    if FOLDER["busy"]:
        return toast("Đang thêm hải đồ, vui lòng đợi…")
    FOLDER.update(busy=True, cancel=False)
    try:
        with DIALOG_LOCK:
            d = dialog("folder")
        if not d:
            return
        try:
            r = import_folder(d)
        except Exception as e:
            log("import folder", d, e)
            r = {"ids": [], "err": "Không đọc được thư mục này"}
        EV.send("onFolderDone", r)
    finally:
        FOLDER["busy"] = False


def import_folder(root):
    """Tìm mọi tệp hải đồ trong thư mục và thư mục con rồi mở tại chỗ (không chép)."""
    found, packed, dirs, last, locked, enc, zips = [], 0, 0, 0.0, [], [], []
    for d, subs, files in os.walk(root, onerror=locked.append):
        if FOLDER["cancel"]:
            break
        subs[:] = [s for s in subs if s[0] not in ".$" and s.lower() != "system volume information"]
        dirs += 1
        for f in files:
            e = os.path.splitext(f)[1].lower()
            if e in CHART_EXT and not f.startswith("."):
                found.append(os.path.join(d, f))
            elif s57.NAME.match(f):
                enc.append(os.path.join(d, f))
            elif e == ".zip":
                zips.append(os.path.join(d, f))
            elif e in (".rar", ".7z"):
                packed += 1
        if time.time() - last > 0.25:
            last = time.time()
            EV.send("onFolderScan", dirs, len(found) + len(enc))
    found.sort(key=lambda p: (p.count(os.sep), p.lower()))      # thư mục ngoài trước, thư mục con sau
    with CHARTS.lock:
        have = [v["path"] for v in CHARTS.items.values()] + [e["path"] for e in CHARTS.wait]
    known = {os.path.normcase(p) for p in have}
    sizes = {}                                    # dung lượng -> các tệp đã có; chỉ tính dấu khi trùng dung lượng
    for p in have:
        try:
            sizes.setdefault(os.path.getsize(p), []).append(p)
        except OSError:
            pass
    ids, fail, fail_n, skip = [], [], 0, 0
    for i, p in enumerate(found):
        if FOLDER["cancel"]:
            break
        if time.time() - last > 0.25:
            last = time.time()
            EV.send("onFolderProgress", i + 1, len(found), os.path.basename(p), i, len(found))
        cid = None
        try:
            p = os.path.abspath(p)
            n = os.path.getsize(p)
            if os.path.normcase(p) in known or (n in sizes and file_sig(p) in [file_sig(x) for x in sizes[n]]):
                skip += 1
                continue
            base, parent = os.path.splitext(os.path.basename(p))[0], os.path.basename(os.path.dirname(p))
            with CHARTS.lock:
                used = set(CHARTS.items) | {e.get("id") for e in CHARTS.wait}
            name, k = base, 2                     # trùng tên với tệp ở thư mục khác: thêm tên thư mục cho dễ phân biệt
            if name in used:
                name = f"{base} - {parent}"
            while name in used:
                name = f"{base} - {parent} {k}"; k += 1
            cid = CHARTS.open(p, name, save=False)
        except Exception as e:
            log("folder item", p, e)
        if cid:
            ids.append(cid)
            sizes.setdefault(n, []).append(p)
            if len(ids) % 25 == 0:
                CHARTS.save()
                EV.send("onChartsChanged")
        else:
            fail_n += 1
            if len(fail) < 6:
                fail.append(os.path.basename(p))
    if ids:
        CHARTS.save()
    tal, seen = s57.tally(), 0
    for i, p in enumerate(enc + zips):
        if FOLDER["cancel"]:
            break
        if time.time() - last > 0.25:
            last = time.time()
            EV.send("onFolderProgress", i + 1, len(enc) + len(zips), os.path.basename(p), i, len(enc) + len(zips))
        try:
            if i < len(enc):
                S57.add_path(p, tal)
            else:
                k = S57.add_zip(p, tal, lambda: FOLDER["cancel"])
                seen += k
                packed += not k
        except OSError as e:
            log("s57", p, e)
            tal["bad"] += 1
    return {"ids": ids, "s57": tal if any(tal.values()) else None, "found": len(found) + len(enc) + seen, "skip": skip, "fail": fail, "failN": fail_n, "packed": packed, "locked": len(locked), "cancel": FOLDER["cancel"]}


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = False


SHARDS = []


def start_servers():
    """Một cổng chính + 4 cổng phụ để trình duyệt tải ô song song (giới hạn 6 kết nối/địa chỉ)."""
    for attempt in range(50):
        base = 18700 + attempt * 10
        servers = []
        try:
            for k in range(5):
                servers.append(Server(("127.0.0.1", base + k), Handler))
        except OSError:
            for s in servers:
                s.server_close()
            continue
        for s in servers:
            threading.Thread(target=s.serve_forever, daemon=True).start()
        SHARDS[:] = [f"http://127.0.0.1:{base + k}" for k in range(1, 5)]
        return f"http://127.0.0.1:{base}/"
    raise SystemExit("Không mở được cổng nội bộ")


# ---------------- Tự kiểm tra (dùng khi build) ----------------
def selftest(url):
    import tempfile
    out = []
    try:
        tmp = tempfile.mkdtemp()
        mb = os.path.join(tmp, "ThuNghiem.mbtiles")
        png = b"\x89PNG\r\n\x1a\n" + b"0" * 64
        db = sqlite3.connect(mb)
        db.executescript("CREATE TABLE metadata(name,value); CREATE TABLE tiles(zoom_level INTEGER,tile_column INTEGER,tile_row INTEGER,tile_data BLOB);")
        db.executemany("INSERT INTO metadata VALUES(?,?)", [("name", "Thử"), ("minzoom", "5"), ("maxzoom", "5"), ("bounds", "100,5,110,15")])
        db.execute("INSERT INTO tiles VALUES(5,25,(1<<5)-1-14,?)", (png,))
        db.commit(); db.close()
        cid = CHARTS.open(mb)
        get = lambda pth: urllib.request.urlopen(urllib.request.Request(url.rstrip("/") + pth, headers={"X-HD-Token": TOKEN}), timeout=10)
        assert b"HD_PC" in get("/").read(), "index"
        assert b"Android" in get("/pc.js").read(), "pc.js"
        lst = json.loads(get("/api/charts").read())
        assert any(c["id"] == cid for c in lst), "charts"
        assert get(f"/m/{urllib.parse.quote(cid)}/5/25/14").read() == png, "tile"
        req = urllib.request.Request(url.rstrip("/") + "/api/save?k=tt", data=b'{"a":1}', method="POST", headers={"X-HD-Token": TOKEN})
        urllib.request.urlopen(req, timeout=10)
        assert get("/api/load?k=tt").read() == b'{"a":1}', "save/load"
        CHARTS.remove(cid)
        # KAP
        import kap
        kp = os.path.join(tmp, "Thu.kap")
        kap.write_test_kap(kp)
        kid = CHARTS.open(kp)
        assert kid, "kap open"
        t = get(f"/m/{urllib.parse.quote(kid)}/7/{int((106.5 + 180) / 360 * 128)}/{int((1 - math.asinh(math.tan(math.radians(10.5))) / math.pi) / 2 * 128)}").read()
        assert t[:4] == b"\x89PNG", "kap tile"
        CHARTS.remove(kid)
        # SQLiteDB
        sq = os.path.join(tmp, "Thu.sqlitedb")
        db = sqlite3.connect(sq)
        db.executescript("CREATE TABLE tiles(x int,y int,z int,s int,image blob); CREATE TABLE info(maxzoom int,minzoom int);")
        db.execute("INSERT INTO tiles VALUES(25,14,12,0,?)", (png,))
        db.commit(); db.close()
        sid = CHARTS.open(sq)
        assert sid, "sqlitedb open"
        assert get(f"/m/{urllib.parse.quote(sid)}/5/25/14").read() == png, "sqlitedb tile"
        CHARTS.remove(sid)
        # Thêm cả thư mục, có thư mục con, tệp trùng tên và tệp hỏng
        import shutil
        sub = os.path.join(tmp, "Miền Bắc", "Z 12"); os.makedirs(sub)
        shutil.copy(mb, os.path.join(sub, "Bản sao.MBTILES"))
        kap.write_test_kap(os.path.join(sub, "Thu.kap"), 108.0, 109.0)
        open(os.path.join(sub, "hong.mbtiles"), "wb").write(b"x" * 99)
        r = import_folder(tmp)
        assert len(r["ids"]) == 4 and r["skip"] == 1 and r["failN"] == 1, "folder %r" % (r,)
        assert not import_folder(tmp)["ids"], "folder lan 2"
        for c in r["ids"]:
            CHARTS.remove(c)
        # S-57: nhận tệp gốc, cập nhật, zip; bỏ tệp mã hoá và bản cũ hơn
        import zipfile
        def cell(ed, up):
            v = b"\x0a\x01\0\0\0\x01\x05AA4TEST1.000\x1f%d\x1f%d\x1f2026010220260102\x1e" % (ed, up)
            rec = lambda t, v: b"%05d D     %05d   5504" % (24 + 15 + len(v), 39) + t + b"%05d%05d" % (len(v), 0) + b"\x1e" + v
            return rec(b"0000", b"x\x1e") + rec(b"DSID", v)
        zp = os.path.join(tmp, "enc.zip")
        with zipfile.ZipFile(zp, "w") as z:
            z.writestr("ENC_ROOT/AA4TEST1.000", cell(2, 0)); z.writestr("ENC_ROOT/AA4TEST1.001", cell(2, 1)); z.writestr("ENC_ROOT/AA4LOCKD.000", bytes(range(200, 250)) * 9); z.writestr("README.TXT", "x")
        st, t = s57.Store(os.path.join(tmp, "s57"), "khong co"), s57.tally()
        assert st.add_zip(zp, t) == 3 and (t["n"], t["up"], t["lock"]) == (1, 1, 1), "s57 zip %r" % (t,)
        st.add("AA4TEST1.000", cell(1, 0), t); st.add("aa4test1.000", cell(2, 0), t)
        assert (t["old"], t["skip"]) == (1, 1) and st.list()[0]["f"] == ["000", "001"], "s57 cu %r" % (t,)
        st.add("AA4TEST1.000", cell(3, 0), t)
        assert st.list()[0]["f"] == ["000"] and st.own("AA4TEST1", "000") == cell(3, 0), "s57 moi"
        st.delete("*")
        assert not st.list(), "s57 xoa"
        import struct                            # bộ S-57 của kho: nhận, trả đúng từng ô, xoá; tệp hỏng thì giữ bản cũ
        idx = json.dumps({"cells": [{"n": "AA4A", "o": 0, "z": 3}, {"n": "AA4B", "o": 3, "z": 4}]}).encode()
        pk = os.path.join(tmp, "s57vn.hdp")
        open(pk + ".part", "wb").write(b"HDS57\x01\0\0" + struct.pack("<I", len(idx)) + idx + b"abcdefg")
        st = s57.Store(os.path.join(tmp, "s57"), pk)
        assert not st.cells and st.use_pack(pk + ".part") and st.packed("AA4B") == b"defg" and st.packed("X") is None, "s57 pack"
        open(pk + ".part", "wb").write(b"HDS57\x01\0\0" + struct.pack("<I", len(idx)) + idx + b"abc")
        assert not st.use_pack(pk + ".part") and st.packed("AA4A") == b"abc", "s57 pack thieu"
        st.delete("pack")
        assert not st.cells and not os.path.exists(pk), "s57 pack xoa"
        import serial  # noqa: F401  (kiểm tra đã đóng gói pyserial)
        out.append("SELFTEST OK")
        code = 0
    except Exception as e:
        out.append("SELFTEST FAIL: %r" % (e,))
        code = 1
    with open(os.path.join(ROOT, "selftest.txt"), "w", encoding="utf-8") as f:
        f.write("\n".join(out))
    say("\n".join(out))
    return code


def install_default_chart():
    """Hải đồ nền mặc định đóng gói sẵn (basemap/default.mbtiles), dùng tại chỗ.
    Luôn trỏ tới tệp trong thư mục cài đang chạy; chỉ bỏ qua nếu người dùng đã tự xoá nó khỏi danh sách."""
    src = os.path.join(BASE, "basemap", "default.mbtiles")
    removed = os.path.join(ROOT, "default_chart_removed")
    shown = os.path.join(ROOT, "default_chart_shown2")
    if os.path.exists(removed):
        return
    if not os.path.exists(src):
        log("khong co hai do nen trong goi cai", src)
        return
    cid = "Hải đồ nền"
    it = CHARTS.items.get(cid)
    if it and os.path.normcase(it["path"]) != os.path.normcase(os.path.abspath(src)):
        CHARTS.remove(cid, user=False)          # bản cài cũ ở thư mục khác
        it = None
    if not it:
        cid = CHARTS.open(src, cid)
        log("cai hai do nen", src, "->", cid)
    if cid and not os.path.exists(shown):
        open(shown, "w").close()
        EV.pend("onChartsChanged", cid)       # giao diện mở lên sẽ tự di chuyển tới vùng hải đồ nền
        EV.pend("onToast", "Đã cài hải đồ nền mặc định")


def main():
    global CHARTS, WINDOW
    CHARTS = Charts()
    install_default_chart()
    url = start_servers()
    log("start", url)
    if "--selftest" in sys.argv:
        sys.exit(selftest(url))
    if "--update-with" in sys.argv:    # thử bước cài khi build: HaiDoVN.exe --update-with <bộ cài>
        update_install(os.path.abspath(sys.argv[sys.argv.index("--update-with") + 1]))
    if "--serve" in sys.argv:          # chỉ chạy máy chủ (để thử nghiệm)
        say(url)
        while True:
            time.sleep(3600)
    try:
        import webview
        WINDOW = webview.create_window(APP_NAME, url, width=1280, height=820, min_size=(760, 560), text_select=False)
        webview.start(private_mode=False, storage_path=os.path.join(ROOT, "webview"))
    except Exception as e:
        log("webview failed", e)
        WINDOW = None
        edge = None
        for pth in (r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe", r"C:\Program Files\Microsoft\Edge\Application\msedge.exe"):
            if os.path.exists(pth):
                edge = pth
        if edge:
            import subprocess
            subprocess.Popen([edge, "--app=" + url, "--user-data-dir=" + os.path.join(ROOT, "edge")])
        else:
            webbrowser.open(url)
        while True:
            time.sleep(3600)


if __name__ == "__main__":
    main()
