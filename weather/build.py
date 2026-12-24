#!/usr/bin/env python3
"""Lấy dự báo gió, sóng, khí áp 7 ngày của NOAA (GFS và GFS-Wave, dữ liệu công cộng), cắt vùng Biển Đông, nén thành gói nhỏ cho app Hải đồ VN.

Chạy:  python3 build.py THU_MUC_RA
Tạo:   <vung>-<lượt>.bin   gói dự báo
       latest.json  {run, vùng: {file, size, sha256}} để app biết có bản mới hay không

Dạng tệp .bin (số nguyên little-endian):
  "HDW1" | uint32 độ dài phần đầu | phần đầu JSON | các khung giờ nối tiếp, mỗi khung nén deflate (raw) riêng
Phần đầu: run (giây UTC), src, w,s (góc tây nam), d (bước lưới, độ), nx, ny, t [giờ dự báo...], len [số byte mỗi khung], f [tên các lớp]
Mỗi khung giải nén ra len(f)*nx*ny byte. Lưới đi từ nam lên bắc, từ tây sang đông. Mỗi ô đã trừ ô bên trái (mod 256) để nén tốt hơn:
  u,v  : gió 10 m, 0,5 kn, có dấu       g : gió giật, 1 kn
  ph,pl: khí áp mặt biển, (hPa-850)*10 thành uint16 tách byte cao / thấp
  h    : độ cao sóng có nghĩa, 0,1 m    d : hướng sóng tới, 1,5 độ     p : chu kỳ sóng, 0,2 giây     (255 = không có, tức là đất)
Khung nén riêng để app xoá được từng giờ đã qua mà không phải tải lại.
"""
import concurrent.futures as cf, datetime as dt, hashlib, json, os, struct, sys, time, urllib.error, urllib.request, zlib
import eccodes as ec, numpy as np

S3 = "https://noaa-gfs-bdp-pds.s3.amazonaws.com/"
HOURS = list(range(0, 169, 3))
REGIONS = {"biendong": dict(w=99.0, s=-6.0, e=130.0, n=30.0, d=0.5)}
KN = 3600 / 1852
ATM = {"u": ("UGRD", "10 m above ground"), "v": ("VGRD", "10 m above ground"), "g": ("GUST", "surface"), "pr": ("PRMSL", "mean sea level")}
WAV = {"h": ("HTSGW", "surface"), "d": ("DIRPW", "surface"), "p": ("PERPW", "surface")}


def get(url, rng=None, tries=5):
    for i in range(tries):
        try:
            r = urllib.request.Request(url, headers={"User-Agent": "HaiDoVN-weather/1", **({"Range": "bytes=%s" % rng} if rng else {})})
            with urllib.request.urlopen(r, timeout=60) as f:
                b = f.read()
            if rng and not rng.endswith("-"):
                a, z = map(int, rng.split("-"))
                if len(b) != z - a + 1:
                    raise IOError("thieu du lieu %d/%d" % (len(b), z - a + 1))
            return b
        except urllib.error.HTTPError as e:
            if e.code in (403, 404):
                raise
            err = e
        except Exception as e:
            err = e
        time.sleep(2 * (i + 1))
    raise err


def paths(run, h):
    d, c = run.strftime("%Y%m%d"), run.strftime("%H")
    return (S3 + "gfs.%s/%s/atmos/gfs.t%sz.pgrb2.0p25.f%03d" % (d, c, c, h),
            S3 + "gfs.%s/%s/wave/gridded/gfswave.t%sz.global.0p25.f%03d.grib2" % (d, c, c, h))


def newest_run(now):
    """Lượt chạy mới nhất đã có đủ cả khung cuối của gió và sóng."""
    t = now.replace(minute=0, second=0, microsecond=0)
    t -= dt.timedelta(hours=t.hour % 6)
    for _ in range(8):
        try:
            for u in paths(t, HOURS[-1]):
                get(u + ".idx", tries=2)
            return t
        except Exception:
            t -= dt.timedelta(hours=6)
    raise SystemExit("Khong tim thay luot du bao nao")


def fields(url, want):
    """Chỉ tải đúng các trường cần dùng (đọc theo khoảng byte trong tệp .idx)."""
    rows = [l.split(":") for l in get(url + ".idx").decode().splitlines() if l]
    out = {}
    for i, r in enumerate(rows):
        for k, (var, lev) in want.items():
            if r[3] == var and r[4] == lev and k not in out:
                end = next((int(q[1]) - 1 for q in rows[i + 1:] if int(q[1]) > int(r[1])), "")
                out[k] = decode(get(url, "%s-%s" % (r[1], end)))
    miss = set(want) - set(out)
    if miss:
        raise IOError("%s thieu %s" % (url, miss))
    return out


def decode(b):
    m = ec.codes_new_from_message(b)
    try:
        g = lambda k: ec.codes_get(m, k)
        nx, ny = g("Ni"), g("Nj")
        if (nx, ny) != (1440, 721) or g("latitudeOfFirstGridPointInDegrees") != 90 or g("longitudeOfFirstGridPointInDegrees") != 0 or g("jScansPositively"):
            raise IOError("luoi la")
        ec.codes_set(m, "missingValue", 1e20)
        a = ec.codes_get_values(m).reshape(ny, nx)
        return np.where(a > 1e19, np.nan, a)
    finally:
        ec.codes_release(m)


def crop(a, R):
    k = int(round(R["d"] / 0.25))
    rows = np.arange(int(round((90 - R["s"]) * 4)), int(round((90 - R["n"]) * 4)) - 1, -k)
    cols = np.arange(int(round(R["w"] * 4)), int(round(R["e"] * 4)) + 1, k) % 1440
    return a[np.ix_(rows, cols)]


def u8(a, lo, hi, miss=None):
    q = np.clip(np.rint(np.where(np.isnan(a), 0, a)), lo, hi).astype(np.int64)
    if miss is not None:
        q = np.where(np.isnan(a), miss, q)
    elif np.isnan(a).any():
        raise IOError("lop khi quyen co o trong")
    return (q & 255).astype(np.uint8)


def frame(f, R):
    c = {k: crop(v, R) for k, v in f.items()}
    pr = np.rint((c["pr"] / 100 - 850) * 10).astype(np.int64)
    if pr.min() < 0 or pr.max() > 65535:
        raise IOError("khi ap sai")
    L = [u8(c["u"] * KN * 2, -127, 127), u8(c["v"] * KN * 2, -127, 127), u8(c["g"] * KN, 0, 255), (pr >> 8).astype(np.uint8), (pr & 255).astype(np.uint8),
         u8(c["h"] * 10, 0, 254, 255), u8(np.where(np.isnan(c["h"]), np.nan, c["d"] % 360) / 1.5 % 240, 0, 239, 255), u8(np.where(np.isnan(c["h"]), np.nan, c["p"]) * 5, 0, 254, 255)]
    raw = b""
    for a in L:
        x = a.reshape(-1).astype(np.int16)
        raw += ((np.diff(x, prepend=0)) & 255).astype(np.uint8).tobytes()
    z = zlib.compressobj(9, zlib.DEFLATED, -15, 9)
    return z.compress(raw) + z.flush(), c


def main(out):
    os.makedirs(out, exist_ok=True)
    now = dt.datetime.now(dt.timezone.utc)
    run = newest_run(now)
    print("Luot du bao:", run)
    try:
        if json.load(open(os.path.join(out, "latest.json")))["run"] >= run.timestamp():
            print("Da co ban nay, khong lam gi"); return
    except (OSError, ValueError, KeyError):
        pass
    def one(h):
        a, w = paths(run, h)
        f = {**fields(a, ATM), **fields(w, WAV)}
        return {n: frame(f, R)[0] for n, R in REGIONS.items()}
    with cf.ThreadPoolExecutor(8) as ex:
        res = list(ex.map(one, HOURS))
    man = {"run": int(run.timestamp()), "made": int(now.timestamp()), "regions": {}}
    for n, R in REGIONS.items():
        fr = [r[n] for r in res]
        nx, ny = int(round((R["e"] - R["w"]) / R["d"])) + 1, int(round((R["n"] - R["s"]) / R["d"])) + 1
        for b in fr:
            if len(zlib.decompress(b, -15)) != 8 * nx * ny:
                raise SystemExit("khung sai kich thuoc")
        head = json.dumps({"run": int(run.timestamp()), "src": "NOAA GFS, GFS-Wave", "w": R["w"], "s": R["s"], "d": R["d"], "nx": nx, "ny": ny, "t": HOURS,
                           "len": [len(b) for b in fr], "f": ["u", "v", "g", "ph", "pl", "h", "d", "p"]}, separators=(",", ":")).encode()
        body = b"HDW1" + struct.pack("<I", len(head)) + head + b"".join(fr)
        name = "%s-%s.bin" % (n, run.strftime("%Y%m%d%H"))
        with open(os.path.join(out, name), "wb") as f:
            f.write(body)
        for old in sorted(x for x in os.listdir(out) if x.startswith(n + "-"))[:-3]:      # giữ 3 bản: máy còn đọc latest.json cũ trong bộ đệm vẫn tải được
            os.remove(os.path.join(out, old))
        man["regions"][n] = {"file": name, "size": len(body), "sha256": hashlib.sha256(body).hexdigest(), "box": [R["w"], R["s"], R["e"], R["n"]]}
        print(n, nx, "x", ny, len(fr), "khung", len(body), "byte")
    with open(os.path.join(out, "latest.json"), "w") as f:
        json.dump(man, f)
    open(os.path.join(out, ".new"), "w").close()


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "out")
