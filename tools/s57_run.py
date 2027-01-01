"""Nhận bộ S-57 gốc qua nhánh s57-in (đã khoá bằng khoá dùng một lần), mã hoá bằng chìa khoá của máy chủ, đăng s57.hdp lên Releases (basemap). Xem s57_pack.py."""
import base64, os, subprocess, sys, time
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import padding, rsa
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
import s57_pack, vec_lock

RUN, REPO = os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_REPOSITORY"]
OAEP = padding.OAEP(padding.MGF1(hashes.SHA256()), hashes.SHA256(), None)


def git(*a, **k):
    return subprocess.run(["git", "-C", "in", *a], check=True, **k)


def main():
    j = vec_lock.up("jobs")
    ver, k64 = j["key"]["v"], j["key"]["k"]
    print("::add-mask::" + k64)
    prv = rsa.generate_private_key(65537, 3072)
    url = "https://x-access-token:%s@github.com/%s.git" % (os.environ["GH_TOKEN"], REPO)
    os.makedirs("in")
    git("init", "-q", "-b", "s57-in")
    git("config", "user.name", "github-actions[bot]")
    git("config", "user.email", "41898282+github-actions[bot]@users.noreply.github.com")
    with open("in/%s.pem" % RUN, "wb") as f:
        f.write(prv.public_key().public_bytes(serialization.Encoding.PEM, serialization.PublicFormat.SubjectPublicKeyInfo))
    git("add", "-A"); git("commit", "-qm", "khoa nhan %s" % RUN); git("push", "-qf", url, "s57-in")
    print("Chờ gói dữ liệu…", flush=True)
    d = None
    for _ in range(90):
        time.sleep(20)
        git("fetch", "-q", url, "s57-in")
        r = subprocess.run(["git", "-C", "in", "show", "FETCH_HEAD:%s.bin" % RUN], capture_output=True)
        if r.returncode == 0:
            d = r.stdout
            break
    try:
        if d is None:
            sys.exit("Không nhận được gói dữ liệu")
        n = prv.key_size // 8
        src = AESGCM(prv.decrypt(d[:n], OAEP)).decrypt(d[n:n + 12], d[n + 12:], RUN.encode())
        s57_pack.pack(src, base64.b64decode(k64), ver, "s57.hdp")
        subprocess.run(["gh", "release", "upload", "basemap", "s57.hdp", "--clobber", "--repo", REPO], check=True)
    finally:
        subprocess.run(["git", "-C", "in", "push", "-q", url, ":s57-in"])


if __name__ == "__main__":
    main()
