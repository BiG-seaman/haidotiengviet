package vn.haido.mo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Kho hải đồ S-57 trong máy: mỗi ô một thư mục, trong đó 000 là tệp gốc, 001, 002… là tệp cập nhật. Cùng quy tắc với pc/s57.py.
 * Đọc nội dung và vẽ nằm ở giao diện (s57Core trong index.html). Không phụ thuộc Android để kiểm thử được bằng Java thường.
 */
final class S57Store {
    static final Pattern NAME = Pattern.compile("(?i)^([A-Z0-9_]{1,16})\\.(\\d{3})$");
    static final int MAX = 64 << 20;

    /** Kết quả nhận tệp: ô mới, tệp cập nhật, đã có, cũ hơn bản đang có, S-63 mã hoá, hỏng. */
    static final class Tally {
        int n, up, skip, old, lock, bad;
        boolean any() { return n + up + skip + old + lock + bad > 0; }
        String json() { return "{\"n\":" + n + ",\"up\":" + up + ",\"skip\":" + skip + ",\"old\":" + old + ",\"lock\":" + lock + ",\"bad\":" + bad + "}"; }
    }

    final File root, pack;
    private Object[] idx;      // {mục lục JSON, tên ô -> {vị trí, dài}}

    /** root: các ô người dùng thêm. pack: bộ tải từ kho, một tệp gồm "HDS57" 1 0 0, độ dài mục lục, mục lục JSON, rồi các ô đã mã hoá. */
    S57Store(File root, File pack) { this.root = root; this.pack = pack; }

    /** Mục lục của một bộ; null nếu hỏng hoặc thiếu. */
    static Object[] readPack(File f) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            byte[] h = new byte[12];
            r.readFully(h);
            if (!new String(h, 0, 5, StandardCharsets.US_ASCII).equals("HDS57") || h[5] != 1) return null;
            int n = (h[8] & 255) | (h[9] & 255) << 8 | (h[10] & 255) << 16 | (h[11] & 255) << 24;
            if (n <= 0 || n > r.length()) return null;
            byte[] d = new byte[n];
            r.readFully(d);
            Map<String, long[]> at = new HashMap<>();
            long end = 0;
            Matcher m = CELL.matcher(new String(d, StandardCharsets.UTF_8));
            while (m.find()) {
                long o = 12L + n + Long.parseLong(m.group(2)), z = Long.parseLong(m.group(3));
                at.put(m.group(1), new long[]{o, z});
                end = Math.max(end, o + z);
            }
            return at.isEmpty() || end != r.length() ? null : new Object[]{d, at};
        } catch (Exception e) { return null; }
    }
    // mục lục do tools/s57_pack.py ghi: "n" đứng đầu, "o" và "z" đứng cuối mỗi ô
    static final Pattern CELL = Pattern.compile("\\{\"n\":\"([A-Z0-9_]{1,16})\"[^{}]*?\"o\":(\\d+),\"z\":(\\d+)\\}");

    private Object[] idx() { if (idx == null && pack.isFile()) idx = readPack(pack); return idx; }

    synchronized byte[] index() { Object[] x = idx(); return x == null ? "{\"cells\":[]}".getBytes(StandardCharsets.UTF_8) : (byte[]) x[0]; }

    @SuppressWarnings("unchecked")
    synchronized byte[] packed(String name) {
        Object[] x = idx();
        long[] a = x == null ? null : ((Map<String, long[]>) x[1]).get(name);
        if (a == null) return null;
        try (RandomAccessFile r = new RandomAccessFile(pack, "r")) {
            byte[] d = new byte[(int) a[1]];
            r.seek(a[0]);
            r.readFully(d);
            return d;
        } catch (Exception e) { return null; }
    }

    /** Thay bộ đang dùng bằng tệp vừa tải. */
    synchronized boolean usePack(File part) {
        Object[] x = readPack(part);
        if (x == null) return false;
        pack.delete();
        if (!part.renameTo(pack)) return false;
        idx = x;
        return true;
    }

    static boolean isCell(String name) { return name != null && NAME.matcher(name).matches(); }

    static int num(byte[] b, int i, int n) {
        int v = 0;
        for (int k = 0; k < n; k++) {
            int c = b[i + k] - '0';
            if (c < 0 || c > 9) throw new IllegalArgumentException();
            v = v * 10 + c;
        }
        return v;
    }

    /** {lần xuất bản, số cập nhật}; null nếu không phải S-57 (kể cả S-63 đã mã hoá). */
    static int[] head(byte[] b) {
        try {
            int p = 0;
            for (int r = 0; r < 4; r++) {
                int size = num(b, p, 5), base = num(b, p + 12, 5), sl = num(b, p + 20, 1), sp = num(b, p + 21, 1), st = num(b, p + 23, 1);
                if (st != 4 || base < 25) return null;
                for (int i = p + 24; i < p + base - 1 && p > 0; i += st + sl + sp) {
                    if (b[i] != 'D' || b[i + 1] != 'S' || b[i + 2] != 'I' || b[i + 3] != 'D') continue;
                    int a = p + base + num(b, i + 4 + sl, sp), e = a + num(b, i + 4, sl);
                    String[] f = new String(b, a + 7, e - a - 7, StandardCharsets.ISO_8859_1).split("\u001f", -1);
                    return new int[]{f[1].isEmpty() ? 0 : Integer.parseInt(f[1].trim()), f[2].isEmpty() ? 0 : Integer.parseInt(f[2].trim())};
                }
                p += size;
            }
        } catch (RuntimeException ignored) {}
        return null;
    }

    static byte[] read(InputStream in, int max) throws java.io.IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
            if (o.size() + n > max) return null;
            o.write(buf, 0, n);
        }
        return o.toByteArray();
    }

    byte[] own(String name, String ext) {
        if (!name.matches("[A-Z0-9_]{1,16}") || !ext.matches("\\d{3}")) return null;
        File f = new File(new File(root, name), ext);
        if (!f.isFile()) return null;
        try (FileInputStream in = new FileInputStream(f)) { return read(in, MAX); } catch (Exception e) { return null; }
    }

    synchronized void add(String fname, byte[] data, Tally r) {
        Matcher m = NAME.matcher(fname);
        if (!m.matches() || data == null) return;
        String name = m.group(1).toUpperCase(java.util.Locale.ROOT), ext = m.group(2);
        boolean base = ext.equals("000");
        int[] h = head(data);
        if (h == null) {
            boolean iso = data.length > 5;
            for (int i = 0; i < 5 && iso; i++) iso = data[i] >= '0' && data[i] <= '9';
            if (base) { if (name.length() == 8 && !iso) r.lock++; else r.bad++; }
            return;
        }
        byte[] cur = own(name, ext);
        if (Arrays.equals(cur, data)) { if (base) r.skip++; return; }
        int[] o = cur == null ? null : head(cur);
        if (o != null && (h[0] < o[0] || (h[0] == o[0] && h[1] < o[1]))) { if (base) r.old++; return; }
        File d = new File(root, name), tmp = new File(d, ext + ".tmp"), out = new File(d, ext);
        d.mkdirs();
        try {
            try (FileOutputStream w = new FileOutputStream(tmp)) { w.write(data); }
            if (!tmp.renameTo(out)) { out.delete(); if (!tmp.renameTo(out)) throw new Exception("rename"); }
        } catch (Exception e) { tmp.delete(); r.bad++; return; }
        if (base) r.n++; else r.up++;
        String[] fs = base ? d.list() : null;      // cập nhật của lần xuất bản trước không còn dùng
        if (fs != null) for (String x : fs) if (!x.equals("000") && x.matches("\\d{3}")) {
            byte[] u = own(name, x);
            int[] q = u == null ? null : head(u);
            if (q == null || q[0] < h[0]) new File(d, x).delete();
        }
    }

    /** Nhận mọi tệp S-57 trong luồng zip. Xem 40 tệp đầu không thấy S-57 nào thì thôi, khỏi đọc hết tệp zip lớn. Trả về số tệp S-57. */
    int addZip(InputStream in, Tally r, java.util.function.BooleanSupplier stop) {
        int n = 0, seen = 0;
        try (ZipInputStream z = new ZipInputStream(in)) {
            ZipEntry e;
            while (!stop.getAsBoolean() && (e = z.getNextEntry()) != null) {
                String f = e.getName();
                f = f.substring(Math.max(f.lastIndexOf('/'), f.lastIndexOf('\\')) + 1);
                if (e.isDirectory()) continue;
                if (!isCell(f)) { if (++seen > 40 && n == 0) break; continue; }
                n++;
                byte[] d = read(z, MAX);
                if (d == null) r.bad++; else add(f, d, r);
            }
        } catch (Exception e) { if (n > 0) r.bad++; }
        return n;
    }

    String list() {
        StringBuilder s = new StringBuilder("[");
        File[] ds = root.listFiles();
        if (ds != null) {
            Arrays.sort(ds);
            for (File d : ds) {
                if (!d.getName().matches("[A-Z0-9_]{1,16}") || !new File(d, "000").isFile()) continue;
                File[] fs = d.listFiles((x, n) -> n.matches("\\d{3}"));
                if (fs == null) continue;
                Arrays.sort(fs);
                long z = 0, t = 0;
                StringBuilder l = new StringBuilder();
                for (File f : fs) { z += f.length(); t = Math.max(t, f.lastModified()); l.append(l.length() > 0 ? ",\"" : "\"").append(f.getName()).append('"'); }
                s.append(s.length() > 1 ? "," : "").append("{\"n\":\"").append(d.getName()).append("\",\"f\":[").append(l).append("],\"z\":").append(z).append(",\"t\":").append(t).append('}');
            }
        }
        return s.append(']').toString();
    }

    /** "*": mọi ô người dùng thêm; "pack": bộ tải từ kho; còn lại là tên một ô. */
    synchronized void delete(String name) {
        if (name.equals("pack")) { idx = null; pack.delete(); return; }
        File[] ds = root.listFiles();
        if (ds != null) for (File d : ds) if (name.equals("*") || d.getName().equals(name)) {
            File[] fs = d.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            d.delete();
        }
    }
}
