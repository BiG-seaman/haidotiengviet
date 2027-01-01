# -*- coding: utf-8 -*-
"""Kho hải đồ S-57 trong máy. Mỗi ô một thư mục <tên ô>, trong đó 000 là tệp gốc, 001, 002… là tệp cập nhật.
Việc đọc nội dung và vẽ nằm ở giao diện (s57Core trong index.html); ở đây chỉ nhận tệp, xếp đúng chỗ và trả tệp ra."""
import json, os, re, shutil, struct, threading, zipfile

NAME = re.compile(r"(?i)^([A-Z0-9_]{1,16})\.(\d{3})$")
OK = re.compile(r"^[A-Z0-9_]{1,16}$")
MAX = 64 << 20
EMPTY = b'{"cells":[]}'


def head(b):
    """(lần xuất bản, số cập nhật, ngày) của tệp S-57. None nếu không phải S-57 (kể cả S-63 đã mã hoá)."""
    try:
        p = 0
        for _ in range(4):
            lead = b[p:p + 24]
            size, base, sl, sp, st = int(lead[:5]), int(lead[12:17]), int(lead[20:21]), int(lead[21:22]), int(lead[23:24])
            if st != 4 or base < 25:
                return None
            for i in range(p + 24, p + base - 1, st + sl + sp):
                if b[i:i + 4] == b"DSID" and p:
                    a = p + base + int(b[i + 4 + sl:i + 4 + sl + sp])
                    f = b[a:a + int(b[i + 4:i + 4 + sl])][7:].split(b"\x1f")
                    return int(f[1] or 0), int(f[2] or 0), f[3][8:16].decode("latin1")
            p += size
    except (ValueError, IndexError):
        pass
    return None


class Store:
    def __init__(self, root, pack):
        self.root, self.pack, self.lock = root, pack, threading.Lock()
        self.index, self.cells = self.read_pack(pack) or (EMPTY, {})

    @staticmethod
    def read_pack(path):
        """Mục lục bộ S-57 của kho: "HDS57" 1 0 0, độ dài mục lục, mục lục JSON, rồi các ô đã mã hoá. None nếu hỏng hoặc thiếu."""
        try:
            with open(path, "rb") as f:
                h = f.read(12)
                if h[:8] != b"HDS57\x01\0\0":
                    return None
                n = struct.unpack("<I", h[8:])[0]
                idx = f.read(n)
            cells = {c["n"]: (12 + n + c["o"], c["z"]) for c in json.loads(idx)["cells"]}
            return (idx, cells) if cells and max(a + z for a, z in cells.values()) == os.path.getsize(path) else None
        except (OSError, ValueError, KeyError, struct.error):
            return None

    def use_pack(self, part):
        """Thay bộ đang dùng bằng tệp vừa tải."""
        r = self.read_pack(part)
        if not r:
            return False
        with self.lock:
            os.replace(part, self.pack)
            self.index, self.cells = r
        return True

    def packed(self, name):
        with self.lock:
            c = self.cells.get(name)
            if not c:
                return None
            with open(self.pack, "rb") as f:
                f.seek(c[0])
                return f.read(c[1])

    def own(self, name, ext):
        if not OK.match(name) or not re.match(r"^\d{3}$", ext):
            return None
        try:
            with open(os.path.join(self.root, name, ext), "rb") as f:
                return f.read()
        except OSError:
            return None

    def list(self):
        out = []
        for n in sorted(os.listdir(self.root)) if os.path.isdir(self.root) else []:
            d = os.path.join(self.root, n)
            if not OK.match(n) or not os.path.isfile(os.path.join(d, "000")):
                continue
            fs = sorted(x for x in os.listdir(d) if re.match(r"^\d{3}$", x))
            st = [os.stat(os.path.join(d, x)) for x in fs]
            out.append({"n": n, "f": fs, "z": sum(s.st_size for s in st), "t": int(max(s.st_mtime for s in st) * 1000)})
        return out

    def delete(self, name):
        """ "*": mọi ô người dùng thêm; "pack": bộ tải từ kho; còn lại là tên một ô."""
        if name == "pack":
            with self.lock:
                self.index, self.cells = EMPTY, {}
                if os.path.exists(self.pack):
                    os.remove(self.pack)
            return
        for n in [c["n"] for c in self.list()] if name == "*" else [name]:
            if OK.match(n):
                shutil.rmtree(os.path.join(self.root, n), ignore_errors=True)

    def add(self, fname, data, r):
        """Cất một tệp. r đếm: n ô mới, up tệp cập nhật, skip đã có, old cũ hơn bản đang có, lock S-63, bad hỏng."""
        m = NAME.match(fname)
        if not m:
            return
        name, ext, h = m.group(1).upper(), m.group(2), head(data)
        base = ext == "000"
        if h is None:
            if base:
                r["lock" if len(name) == 8 and not data[:5].isdigit() else "bad"] += 1
            return
        d = os.path.join(self.root, name)
        path = os.path.join(d, ext)
        with self.lock:
            cur = self.own(name, ext)
            if cur == data:
                r["skip"] += base
                return
            o = head(cur) if cur else None
            if o and h[:2] < o[:2]:
                r["old"] += base
                return
            os.makedirs(d, exist_ok=True)
            with open(path + ".tmp", "wb") as f:
                f.write(data)
            os.replace(path + ".tmp", path)
            r["n" if base else "up"] += 1
            if base:                                  # cập nhật của lần xuất bản trước không còn dùng
                for x in os.listdir(d):
                    if x != "000" and re.match(r"^\d{3}$", x):
                        q = head(self.own(name, x) or b"")
                        if not q or q[0] < h[0]:
                            os.remove(os.path.join(d, x))

    def add_path(self, path, r):
        if os.path.getsize(path) <= MAX:
            with open(path, "rb") as f:
                self.add(os.path.basename(path), f.read(), r)

    def add_zip(self, path, r, stop=lambda: False):
        """Nhận mọi tệp S-57 trong zip. Trả về số tệp S-57 thấy được (0: zip không phải hải đồ S-57)."""
        n = 0
        try:
            with zipfile.ZipFile(path) as z:
                for i in z.infolist():
                    f = os.path.basename(i.filename)
                    if stop():
                        break
                    if i.is_dir() or not NAME.match(f) or i.file_size > MAX:
                        continue
                    n += 1
                    try:
                        self.add(f, z.read(i), r)
                    except (RuntimeError, zipfile.BadZipFile, NotImplementedError, OSError):
                        r["bad"] += 1
        except (zipfile.BadZipFile, OSError):
            pass
        return n


def tally():
    return {"n": 0, "up": 0, "skip": 0, "old": 0, "lock": 0, "bad": 0}
