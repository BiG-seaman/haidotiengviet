package vn.haido.mo;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Quy tắc khi thêm cả một thư mục hải đồ: tệp nào đáng chép, tệp nào đã có, đặt tên gì khi hai thư mục con có tệp trùng tên.
 * Không phụ thuộc Android để kiểm thử được bằng Java thường.
 */
final class ChartFolder {
    static final String[] EXT = {".mbtiles", ".kap", ".sqlitedb"};
    static final int HEAD = 65536;

    static boolean isChart(String name) { return name != null && !name.startsWith(".") && name.matches("(?is).*\\.(mbtiles|kap|sqlitedb)$"); }
    static boolean isPacked(String name) { return name != null && name.matches("(?is).*\\.(zip|rar|7z)$"); }

    /** Xem phần đầu tệp để loại sớm tệp chắc chắn không phải hải đồ (khỏi chép hàng GB rồi mới báo lỗi). */
    static boolean looksLikeChart(byte[] h, int n) {
        if (n < 16) return false;
        String s = new String(h, 0, n, StandardCharsets.ISO_8859_1);
        if (!s.startsWith("SQLite format 3")) return s.contains("RA=") && (s.contains("BSB/") || s.contains("NOS/"));
        int page = ((h[16] & 0xff) << 8) | (h[17] & 0xff);
        if (page == 1) page = 65536;
        // trang đầu là trang lá (0x0d) thì toàn bộ danh sách bảng nằm ở đó
        if (n < 101 || n < page || h[100] != 0x0d) return true;
        String t = s.toLowerCase(java.util.Locale.ROOT);
        return t.contains("tile_data") || t.contains("image");
    }

    /** Dấu nhận dạng: 5 đoạn 64 KB rải đều trong tệp. Ném lỗi nếu nguồn không cho đọc nhảy đoạn. */
    static byte[] sig(FileChannel ch, long size) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        ByteBuffer b = ByteBuffer.allocate(HEAD);
        for (int i = 0; i < 5; i++) {
            long pos = Math.max(0, size - HEAD) / 4 * i;
            if (i == 4) pos = Math.max(0, size - HEAD);
            b.clear();
            while (b.hasRemaining()) { int r = ch.read(b, pos + b.position()); if (r <= 0) break; }
            md.update(b.array(), 0, b.position());
        }
        return md.digest();
    }

    static byte[] sig(File f) throws Exception {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) { return sig(r.getChannel(), r.length()); }
    }

    /** Tệp y hệt (cùng dung lượng, cùng dấu nhận dạng) đã có trong thư mục hải đồ của app, dù khác tên. */
    static File same(File dir, long size, byte[] sig) {
        File[] fs = dir.listFiles();
        if (fs != null && sig != null) for (File f : fs)
            if (isChart(f.getName()) && f.length() == size) try { if (Arrays.equals(sig(f), sig)) return f; } catch (Exception ignored) {}
        return null;
    }

    static boolean taken(File dir, String base) {
        for (String e : EXT) if (new File(dir, base + e).exists()) return true;
        return false;
    }

    /** Tên lưu trong app (không đuôi). Trùng tên với tệp khác thì thêm tên thư mục chứa nó, rồi mới thêm số. */
    static String freeName(File dir, String name, String parent) {
        String base = clean(name.replaceAll("(?i)\\.(mbtiles|kap|sqlitedb)$", ""));
        if (base.isEmpty()) base = "hai do";
        if (!taken(dir, base)) return base;
        String p = parent == null ? "" : clean(parent);
        String b2 = p.isEmpty() ? base : base + " - " + p;
        if (!taken(dir, b2)) return b2;
        for (int i = 2; ; i++) if (!taken(dir, b2 + " " + i)) return b2 + " " + i;
    }

    static String clean(String s) {
        s = s.replaceAll("[^\\p{L}\\p{N}._ &(),+-]", "_").trim();
        // tên tệp tối đa 255 byte: chữ có dấu chiếm 2-3 byte
        while (s.getBytes(StandardCharsets.UTF_8).length > 110) s = s.substring(0, s.offsetByCodePoints(s.length(), -1));
        return s.trim();
    }
}
