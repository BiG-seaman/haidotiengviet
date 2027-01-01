"""Đóng gói bộ S-57 của kho thành một tệp s57vn.hdp: mục lục để ngỏ, nội dung từng ô mã hoá bằng chìa khoá của máy chủ (cùng chìa với hải đồ vector).
Chạy trong GitHub Actions (vec.yml). Kho mã công khai nên bộ gốc không nằm trong kho: máy chạy quy trình tạo một cặp khoá dùng một lần,
đăng khoá công khai lên nhánh s57-in; người nạp đẩy gói đã khoá bằng khoá đó lên cùng nhánh; khoá riêng chỉ nằm trong bộ nhớ của lần chạy này.

s57vn.hdp: "HDS57" 1 0 0, độ dài mục lục (4 byte), mục lục JSON {"v", "cells":[{n, b, sc, ed, up, d, bb, cv, o, z}]}, rồi các ô.
Mỗi ô: "HDV" 1, số chìa khoá, iv 12 byte, AES-256-GCM của gzip([số tệp][dài][tệp]).
"""
import base64, gzip, io, json, os, re, struct, subprocess, sys, tempfile, zipfile
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

HERE = os.path.dirname(os.path.abspath(__file__))


def pack(src_zip, key, ver, out):
    aes = AESGCM(key)
    with tempfile.TemporaryDirectory() as t:
        with zipfile.ZipFile(io.BytesIO(src_zip)) as z:
            for i in z.infolist():
                f = os.path.basename(i.filename).upper()
                if re.match(r"^[A-Z0-9_]{1,16}\.000$", f):
                    with open(os.path.join(t, f), "wb") as w:
                        w.write(z.read(i))
        idx = os.path.join(t, "index.json")
        subprocess.run(["node", os.path.join(HERE, "s57_index.js"), t, idx], check=True)
        cells, blobs, at = json.load(open(idx)), [], 0
        for c in cells:
            d = open(os.path.join(t, c["n"] + ".000"), "rb").read()
            plain = gzip.compress(struct.pack("<II", 1, len(d)) + d, 9, mtime=0)
            iv = os.urandom(12)
            b = b"HDV\x01" + bytes([ver]) + iv + aes.encrypt(iv, plain, None)
            if gzip.decompress(aes.decrypt(b[5:17], b[17:], None))[8:] != d:
                raise RuntimeError("ô mã hoá sai: " + c["n"])
            c["o"], c["z"] = at, len(b)
            at += len(b)
            blobs.append(b)
    head = json.dumps({"v": 1, "cells": cells}, separators=(",", ":")).encode()
    with open(out, "wb") as w:
        w.write(b"HDS57\x01\0\0" + struct.pack("<I", len(head)) + head)
        for b in blobs:
            w.write(b)
    print("%s: %d ô, %.1f MB, mục lục %d KB" % (out, len(cells), os.path.getsize(out) / 1e6, len(head) >> 10))


if __name__ == "__main__":
    pack(open(sys.argv[1], "rb").read(), base64.b64decode(open(sys.argv[2]).read()), 1, sys.argv[3])
