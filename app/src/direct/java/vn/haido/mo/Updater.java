package vn.haido.mo;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.webkit.JavascriptInterface;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Arrays;

/**
 * Cập nhật app: tải APK từ máy chủ của Mr Công, kiểm tra SHA-256 + chữ ký, rồi giao cho Android cài đè.
 * Chỉ nằm trong bản APK phát trực tiếp (src/direct); bản CH Play dùng lớp rỗng ở src/playstore.
 * Báo tiến độ cho giao diện qua window.onUpd({st:…}).
 */
final class Updater {
    static final String BASE = "https://haido-license.cong0586568569.workers.dev/dl/";
    private static volatile Updater live;

    private final MainActivity a;
    private volatile boolean busy, cancel;
    private volatile File waiting;          // APK đã kiểm tra xong, đang chờ khách cho phép "cài ứng dụng không rõ nguồn gốc"
    private Intent confirm;                 // hộp xác nhận của Android, chờ app quay lại màn hình mới mở được

    Updater(MainActivity act) { a = act; }

    void attach() {
        a.web.addJavascriptInterface(new Api(), "Updater");
        live = this;
    }

    void destroy() {
        cancel = true;
        if (live == this) live = null;
    }

    /** Khách vừa quay lại từ trang Cài đặt của Android, hoặc app vừa hiện lại. */
    void onResume() {
        if (confirm != null) { Intent i = confirm; confirm = null; openConfirm(i); return; }
        final File f = waiting;
        if (f == null) return;
        waiting = null;
        if (!allowed()) { err("Chưa cho phép cài đặt. Bấm Cập nhật ngay rồi bật \"Cho phép từ nguồn này\"."); return; }
        run(() -> install(f));
    }

    final class Api {
        /** json = {ver,url,size,sha256} do máy chủ trả về */
        @JavascriptInterface public void start(final String json) { run(() -> download(new JSONObject(json))); }
        @JavascriptInterface public void cancel() { cancel = true; }
    }

    interface Job { void go() throws Exception; }

    private synchronized void run(final Job j) {
        if (busy) return;
        busy = true; cancel = false;
        new Thread(() -> {
            try { j.go(); }
            catch (Stop e) { err(e.getMessage()); }
            catch (Exception e) { err("Không cập nhật được: " + e.getMessage()); }
            finally { busy = false; }
        }, "updater").start();
    }

    static final class Stop extends Exception { Stop(String m) { super(m); } }

    static File dir(Context c) { return new File(c.getCacheDir(), "update"); }

    static void clean(Context c, String keep) {
        File[] l = dir(c).listFiles();
        if (l != null) for (File f : l) if (keep == null || !f.getName().startsWith(keep)) f.delete();
    }

    private void download(JSONObject o) throws Exception {
        String url = o.optString("url"), sha = o.optString("sha256").toLowerCase(java.util.Locale.ROOT);
        long size = o.optLong("size");
        if (!url.startsWith(BASE) || !sha.matches("[0-9a-f]{64}") || size <= 0) throw new Stop("Thông tin bản cập nhật không hợp lệ.");
        File d = dir(a);
        d.mkdirs();
        clean(a, sha);                      // bỏ các bản tải dở của phiên bản khác
        File out = new File(d, sha + ".apk"), part = new File(d, sha + ".part");
        if (!out.exists()) {
            // cần chỗ cho phần còn phải tải + bản Android chép ra để cài
            long need = 2 * size - part.length() + (50L << 20);
            if (d.getUsableSpace() < need) throw new Stop("Không đủ bộ nhớ: cần trống khoảng " + (need >> 20) + " MB. Hãy dọn bớt máy rồi thử lại.");
            fetch(url, part, size);
            st("verify");
            if (!sha.equals(hash(part))) { part.delete(); throw new Stop("Tệp tải về bị lỗi. Hãy bấm Cập nhật ngay để tải lại."); }
            if (!part.renameTo(out)) throw new Stop("Không ghi được tệp cập nhật.");
        }
        check(out);
        if (!allowed()) {
            waiting = out;
            st("perm");
            a.ui.post(() -> {
                try { a.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.getPackageName()))); }
                catch (Exception e) { waiting = null; err("Máy này không mở được trang cho phép cài đặt. Vào Cài đặt ▸ Ứng dụng ▸ Hải đồ VN ▸ Cài ứng dụng không xác định."); }
            });
            return;
        }
        install(out);
    }

    private boolean allowed() { return Build.VERSION.SDK_INT < 26 || a.getPackageManager().canRequestPackageInstalls(); }

    private void fetch(String url, File part, long size) throws Exception {
        for (int attempt = 0; ; attempt++) {
            HttpURLConnection c = null;
            try {
                long have = part.length();
                if (have > size) { part.delete(); have = 0; }
                if (have == size) return;
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(20000); c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(false);
                c.setRequestProperty("User-Agent", MainActivity.UA);
                if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                int code = c.getResponseCode();
                if (code == 404) throw new Stop("Máy chủ chưa có tệp cập nhật này. Liên hệ Mr Công 0586 568 569.");
                if (code != 200 && code != 206) throw new java.io.IOException("máy chủ báo lỗi " + code);
                if (code == 200) have = 0;
                long last = 0;
                try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(part, have > 0)) {
                    byte[] b = new byte[1 << 16];
                    int n;
                    while ((n = in.read(b)) > 0) {
                        if (cancel) throw new Stop("Đã dừng tải. Lần sau sẽ tải tiếp phần còn lại.");
                        o.write(b, 0, n);
                        have += n;
                        if (have > size) throw new Stop("Tệp trên máy chủ không khớp. Liên hệ Mr Công 0586 568 569.");
                        long now = System.currentTimeMillis();
                        if (now - last > 300) { last = now; a.js("window.onUpd&&onUpd({st:'dl',done:" + have + ",size:" + size + "})"); }
                    }
                }
                if (have == size) return;
                throw new java.io.IOException("mất kết nối");
            } catch (java.io.IOException e) {
                if (cancel) throw new Stop("Đã dừng tải. Lần sau sẽ tải tiếp phần còn lại.");
                if (attempt >= 4) throw new Stop("Mạng yếu hoặc mất mạng. Bấm Cập nhật ngay để tải tiếp phần còn lại.");
                Thread.sleep(2000L * (attempt + 1));
            } finally { if (c != null) c.disconnect(); }
        }
    }

    static String hash(File f) throws Exception {
        MessageDigest m = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(f)) {
            byte[] b = new byte[1 << 16];
            int n;
            while ((n = in.read(b)) > 0) m.update(b, 0, n);
        }
        StringBuilder s = new StringBuilder();
        for (byte x : m.digest()) s.append(String.format("%02x", x));
        return s.toString();
    }

    /** Đúng app, mới hơn, cùng khoá ký: nếu không thì báo rõ thay vì để Android hiện lỗi khó hiểu. */
    @SuppressWarnings("deprecation")
    private void check(File f) throws Exception {
        PackageManager pm = a.getPackageManager();
        PackageInfo n = pm.getPackageArchiveInfo(f.getPath(), PackageManager.GET_SIGNATURES);
        if (n == null || !a.getPackageName().equals(n.packageName)) { f.delete(); throw new Stop("Tệp cập nhật không phải Hải đồ VN. Liên hệ Mr Công 0586 568 569."); }
        PackageInfo cur = pm.getPackageInfo(a.getPackageName(), PackageManager.GET_SIGNATURES);
        if (n.versionCode <= cur.versionCode) throw new Stop("Máy đã có bản này hoặc bản mới hơn.");
        if (n.signatures != null && cur.signatures != null && !Arrays.equals(n.signatures, cur.signatures))
            throw new Stop("Bản đang dùng ký bằng khoá cũ nên không cài đè được. Liên hệ Mr Công 0586 568 569 để được hướng dẫn, đừng gỡ app khi chưa sao lưu.");
    }

    private void install(File f) throws Exception {
        st("install");
        PackageInstaller pi = a.getPackageManager().getPackageInstaller();
        for (PackageInstaller.SessionInfo s : pi.getMySessions()) try { pi.abandonSession(s.getSessionId()); } catch (Exception ignored) { }
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        p.setAppPackageName(a.getPackageName());
        p.setSize(f.length());
        // Android 12+: xin cài không hỏi lại; máy nào không cho thì Android vẫn hiện hộp xác nhận như thường
        if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        int id = pi.createSession(p);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = new FileInputStream(f); OutputStream o = s.openWrite("app.apk", 0, f.length())) {
                byte[] b = new byte[1 << 16];
                int n;
                while ((n = in.read(b)) > 0) o.write(b, 0, n);
                s.fsync(o);
            }
            Intent i = new Intent(a, Status.class);
            int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            s.commit(PendingIntent.getBroadcast(a, id, i, fl).getIntentSender());
        } catch (Exception e) {
            try { pi.abandonSession(id); } catch (Exception ignored) { }
            throw e;
        }
    }

    /** Android báo kết quả cài. Khai báo trong manifest với exported=false: app khác không gửi giả được. */
    public static class Status extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) { Updater u = live; if (u != null) u.status(i); }
    }

    @SuppressWarnings("deprecation")
    private void status(Intent i) {
        int s = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            switch (s) {
                case PackageInstaller.STATUS_PENDING_USER_ACTION:
                    Intent q = i.getParcelableExtra(Intent.EXTRA_INTENT);
                    if (q == null) { err("Android không mở được hộp cài đặt."); return; }
                    st("confirm");
                    if (a.resumed) openConfirm(q); else confirm = q;
                    return;
                case PackageInstaller.STATUS_SUCCESS: st("done"); return;
                case PackageInstaller.STATUS_FAILURE_ABORTED: err("Đã huỷ cài đặt. Bấm Cập nhật ngay để cài lại, không phải tải lại."); return;
                case PackageInstaller.STATUS_FAILURE_STORAGE: err("Không đủ bộ nhớ để cài. Hãy dọn bớt máy rồi thử lại."); return;
                case PackageInstaller.STATUS_FAILURE_BLOCKED: err("Máy chặn cài đặt (Play Protect hoặc trình quản lý của hãng). Cho phép rồi bấm Cập nhật ngay lần nữa."); return;
                case PackageInstaller.STATUS_FAILURE_CONFLICT:
                case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE: err("Bản mới không cài đè được lên bản đang dùng. Liên hệ Mr Công 0586 568 569."); return;
                default: err("Cài đặt không thành công (mã " + s + ").");
            }
    }

    private void openConfirm(Intent q) {
        try { a.startActivity(q); } catch (Exception e) { err("Android không mở được hộp cài đặt."); }
    }

    private void st(String s) { a.js("window.onUpd&&onUpd({st:'" + s + "'})"); }
    private void err(String m) { a.js("window.onUpd&&onUpd({st:'err',msg:" + JSONObject.quote(m) + "})"); }
}
