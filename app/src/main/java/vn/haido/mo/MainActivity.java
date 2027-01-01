package vn.haido.mo;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Vibrator;
import android.provider.OpenableColumns;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class MainActivity extends Activity implements LocationListener {

    static final String HOST = "haido.local";
    static final String UA = "HaiDoMo/1.0 (Android; ung dung hai do ca nhan)";
    static final int REQ_LOC = 1, REQ_MBT = 10, REQ_GPX_IN = 11, REQ_GPX_OUT = 12, REQ_FILE_OUT = 13, REQ_DIR = 14;

    WebView web;
    PhoneSensors psens;
    PlayStore playStore;
    Updater updater;                // tự cập nhật (chỉ bản APK phát trực tiếp)
    // ---- chạy nền khi đi biển ----
    boolean bgWanted = false, resumed = false;
    final Runnable bgTick = new Runnable() {
        @Override public void run() {
            // khi màn hình tắt / app ở nền, trình duyệt giảm nhịp hẹn giờ của JS: nhịp này giữ cảnh báo + máy lái chạy đều
            if (!resumed && NavService.running) js("window.onBgTick&&onBgTick()");
            ui.postDelayed(this, 1000);
        }
    };
    final android.content.BroadcastReceiver stopRx = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { bgWanted = false; finishAndRemoveTask(); }
    };

    boolean hasLoc() {
        return android.os.Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    void bgApply() {
        if (bgWanted && hasLoc()) { if (!NavService.running) NavService.start(this); }
        else if (NavService.running) NavService.stop(this);
    }
    LocationManager lm;
    boolean gpsOn = false;
    final Handler ui = new Handler(Looper.getMainLooper());
    final Map<String, SQLiteDatabase> dbs = new ConcurrentHashMap<>();
    final Map<String, JSONObject> infos = new ConcurrentHashMap<>();
    // nhiều kết nối đọc cho mỗi tệp MBTiles để đọc ô song song trên nhiều nhân CPU (~75% số nhân)
    final Map<String, SQLiteDatabase[]> pools = new ConcurrentHashMap<>();
    final Map<String, String> paths = new ConcurrentHashMap<>();
    // hải đồ BSB/KAP (cắt ô theo yêu cầu) và SQLiteDB (RMaps/OsmAnd: {đảo zoom, đảo y})
    final Map<String, KapChart> kaps = new ConcurrentHashMap<>();
    final Map<String, boolean[]> sqm = new ConcurrentHashMap<>();
    static final String EXT_RE = "(?i)\\.(mbtiles|kap|sqlitedb)$";
    final java.util.concurrent.atomic.AtomicInteger rr = new java.util.concurrent.atomic.AtomicInteger();
    final int POOL = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors() * 3 / 4));
    String pendingGpx = null;
    byte[] pendingFile = null;      // báo cáo Excel đang chờ người dùng chọn chỗ lưu
    WebView printWeb = null;        // giữ tham chiếu tới khi in xong, nếu không trang in bị thu hồi giữa chừng

    // báo động
    ToneGenerator tone;
    boolean alarmOn = false;
    final Runnable alarmTick = new Runnable() {
        @Override public void run() {
            if (!alarmOn) return;
            try {
                if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
                tone.startTone(ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK, 800);
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null) {
                    if (android.os.Build.VERSION.SDK_INT >= 26)
                        v.vibrate(android.os.VibrationEffect.createOneShot(500, android.os.VibrationEffect.DEFAULT_AMPLITUDE));
                    else
                        v.vibrate(500);
                }
            } catch (Exception ignored) {}
            ui.postDelayed(this, 1200);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        loadCharts();
        installDefaultChart();

        web = new WebView(this);
        // Android 15+ (targetSdk 35) ép hiển thị tràn viền: chừa chỗ cho thanh trạng thái / thanh điều hướng / tai thỏ
        final android.widget.FrameLayout root = new android.widget.FrameLayout(this);
        root.setBackgroundColor(0xFF15263A);
        root.addView(web, new android.widget.FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        try {
            getWindow().setStatusBarColor(0xFF15263A);
            getWindow().setNavigationBarColor(0xFF15263A);
        } catch (Exception ignored) {}
        root.setOnApplyWindowInsetsListener((v, ins) -> {
            int l, t, r, btm;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = ins.getInsets(android.view.WindowInsets.Type.systemBars()
                        | android.view.WindowInsets.Type.displayCutout()
                        | android.view.WindowInsets.Type.ime());
                l = i.left; t = i.top; r = i.right; btm = i.bottom;
            } else {
                l = ins.getSystemWindowInsetLeft(); t = ins.getSystemWindowInsetTop();
                r = ins.getSystemWindowInsetRight(); btm = ins.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, btm);
            return ins;
        });
        root.requestApplyInsets();
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setSupportZoom(false);
        s.setTextZoom(100);
        web.setWebChromeClient(new WebChromeClient());
        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                String host = u.getHost();
                if (host == null || !(host.equals(HOST) || host.endsWith("." + HOST))) return null;
                try {
                    WebResourceResponse res = serve(u.getPath());
                    return res != null ? res : notFound();
                } catch (Exception e) {
                    return notFound();
                }
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        if (BuildConfig.PLAY) { playStore = new PlayStore(this, web); web.addJavascriptInterface(playStore, "PlayStore"); }
        updater = new Updater(this);
        updater.attach();
        web.loadUrl("https://" + HOST + "/index.html");

        psens = new PhoneSensors(this, this::js);
        bgWanted = getSharedPreferences("nav", MODE_PRIVATE).getBoolean("bg", true);
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(stopRx, new android.content.IntentFilter(NavService.ACT_STOP), Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(stopRx, new android.content.IntentFilter(NavService.ACT_STOP));
        } catch (Exception ignored) {}
        ui.postDelayed(bgTick, 1000);
        // Android 16 (targetSdk 36) dùng "quay lại dự đoán": onBackPressed không còn được gọi
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }
        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startGps();
        else requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOC);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (code == REQ_LOC) {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) { startGps(); bgApply(); }
            else toast("Chưa cấp quyền vị trí – không hiển thị được vị trí tàu");
        }
    }

    android.location.GnssStatus.Callback gnssCb;
    long lastSatMs = 0;

    // Cập cầu: GPS nhanh hết mức máy cho, cảm biến 10 lần/giây, dữ liệu NMEA không gom chờ
    boolean dock = false;
    void setDock(boolean on) {
        if (dock == on) return;
        dock = on;
        if (psens != null) psens.setFast(on);
        if (gpsOn && lm != null) try { lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, on ? 0 : 1000, 0, this, Looper.getMainLooper()); } catch (Exception ignored) {}   // cùng một bộ nghe: đăng ký lại là thay nhịp cũ
    }

    void startGps() {
        if (gpsOn || lm == null) return;
        try {
            // đăng ký cả khi GPS đang tắt: người dùng bật lên là nhận vị trí ngay, không phải mở lại app
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, dock ? 0 : 1000, 0, this, Looper.getMainLooper());
            gpsOn = true;
            if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) toast("Hãy bật GPS (Vị trí) trong cài đặt điện thoại");
            // số vệ tinh đang dùng / thấy được (hiển thị cạnh toạ độ)
            gnssCb = new android.location.GnssStatus.Callback() {
                @Override public void onSatelliteStatusChanged(android.location.GnssStatus st) {
                    long now = System.currentTimeMillis();
                    if (now - lastSatMs < 2000) return;
                    lastSatMs = now;
                    int used = 0, n = st.getSatelliteCount();
                    for (int i = 0; i < n; i++) if (st.usedInFix(i)) used++;
                    js("window.onSats&&onSats(" + used + "," + n + ")");
                }
            };
            try { lm.registerGnssStatusCallback(gnssCb, ui); } catch (Exception ignored) {}
            // vị trí cũ chỉ dùng nếu còn mới (dưới 2 phút) để không hiện sai chỗ lúc mới mở
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last != null && System.currentTimeMillis() - last.getTime() < 120000) onLocationChanged(last);
        } catch (SecurityException ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        bgApply();
        if (psens != null) psens.resume();
        if (playStore != null) playStore.onResume();
        if (updater != null) updater.onResume();
        if (!gpsOn && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) startGps();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (psens != null) psens.pause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (psens != null) psens.stop();
        if (playStore != null) playStore.destroy();
        if (updater != null) updater.destroy();
        ui.removeCallbacks(bgTick);
        try { unregisterReceiver(stopRx); } catch (Exception ignored) {}
        NavService.stop(this);
        try { if (lm != null) lm.removeUpdates(this); } catch (Exception ignored) {}
        try { if (lm != null && gnssCb != null) lm.unregisterGnssStatusCallback(gnssCb); } catch (Exception ignored) {}
        alarmOn = false;
        ui.removeCallbacks(alarmTick);
        ui.removeCallbacks(nmeaFlush);
        if (tone != null) tone.release();
        if (conns != null) { conns.destroy(); conns = null; }
        for (String id : new java.util.ArrayList<>(dbs.keySet())) closePool(id);
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() { handleBack(); }

    void handleBack() {
        if (web == null) { finish(); return; }
        web.evaluateJavascript("window.onBack?window.onBack():false", v -> { if (!"true".equals(v)) finish(); });
    }

    // ---------- GPS ----------
    @Override
    public void onLocationChanged(Location l) {
        if (psens != null) psens.setLocation(l.getLatitude(), l.getLongitude(), l.hasAltitude() ? l.getAltitude() : 0);
        js("window.onGps&&onGps(" + l.getLatitude() + "," + l.getLongitude() + ","
                + (l.hasSpeed() ? l.getSpeed() : -1) + "," + (l.hasBearing() ? l.getBearing() : -1) + ","
                + (l.hasAccuracy() ? l.getAccuracy() : -1) + "," + l.getTime() + ","
                + (android.os.SystemClock.elapsedRealtimeNanos() - l.getElapsedRealtimeNanos()) / 1000000 + ","
                + (android.os.Build.VERSION.SDK_INT >= 26 && l.hasSpeedAccuracy() ? l.getSpeedAccuracyMetersPerSecond() : -1) + ","
                + (android.os.Build.VERSION.SDK_INT >= 26 && l.hasBearingAccuracy() ? l.getBearingAccuracyDegrees() : -1) + ")");
    }
    @Override public void onStatusChanged(String p, int s, Bundle e) {}
    @Override public void onProviderEnabled(String p) { if (LocationManager.GPS_PROVIDER.equals(p)) toast("Đã bật GPS, đang dò vệ tinh…"); }
    @Override public void onProviderDisabled(String p) {}

    // ---------- tiện ích ----------
    void js(final String code) { ui.post(() -> { if (web != null) web.evaluateJavascript(code, null); }); }
    void toast(String m) { js("window.onToast&&onToast(" + JSONObject.quote(m) + ")"); }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        in.close();
        return o.toByteArray();
    }

    WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
    }

    WebResourceResponse image(byte[] d) throws Exception {
        String mime = "image/png";
        if (d.length > 2 && (d[0] & 0xff) == 0x1f && (d[1] & 0xff) == 0x8b) {      // ô vector nén gzip
            d = readAll(new java.util.zip.GZIPInputStream(new ByteArrayInputStream(d), 65536));
            mime = "application/x-protobuf";
        }
        if (d.length > 3) {
            if ((d[0] & 0xff) == 0xff && (d[1] & 0xff) == 0xd8) mime = "image/jpeg";
            else if (d[0] == 'R' && d[1] == 'I' && d[2] == 'F') mime = "image/webp";
        }
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Cache-Control", "max-age=86400");
        return new WebResourceResponse(mime, null, 200, "OK", h, new ByteArrayInputStream(d));
    }

    // ---------- phục vụ trang và ô bản đồ ----------
    WebResourceResponse serve(String path) throws Exception {
        if (path == null || path.equals("/") || path.equals("/index.html"))
            return new WebResourceResponse("text/html", "utf-8", getAssets().open("index.html"));
        String[] p = path.split("/");
        if (p.length > 2 && "s57".equals(p[1])) {
            byte[] d = "pack".equals(p[2]) ? s57Index() : p.length == 4 && "b".equals(p[2]) ? s57Packed(p[3]) : p.length == 5 && "u".equals(p[2]) ? s57().own(p[3], p[4]) : null;
            if (d == null) return null;
            Map<String, String> h = new HashMap<>();
            h.put("Cache-Control", "no-store");
            return new WebResourceResponse("application/octet-stream", null, 200, "OK", h, new ByteArrayInputStream(d));
        }
        if (p.length != 6) return null;
        int z = Integer.parseInt(p[3]), x = Integer.parseInt(p[4]), y = Integer.parseInt(p[5]);
        if (z < 0 || z > 22) return null;
        byte[] d = null;
        if ("m".equals(p[1])) d = chartTile(p[2], z, x, y);
        else if ("t".equals(p[1])) d = onlineTile(p[2], z, x, y);
        return d == null ? null : image(d);
    }

    // ---------- Hải đồ S-57 ----------
    S57Store s57Dir;
    S57Store s57() {
        if (s57Dir == null) s57Dir = new S57Store(new File(chartDir(), "s57"));
        return s57Dir;
    }

    // Bộ S-57 đi kèm bản cài (assets/s57.hdp, không nén trong APK nên đọc nhảy đoạn được): "HDS57" 1 0 0, độ dài mục lục, mục lục JSON, rồi các ô đã mã hoá
    final Map<String, long[]> s57At = new HashMap<>();
    byte[] s57Idx;

    byte[] s57Read(long off, int n) throws Exception {
        try (android.content.res.AssetFileDescriptor a = getAssets().openFd("s57.hdp"); FileInputStream in = new FileInputStream(a.getFileDescriptor())) {
            java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(n).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            long p = a.getStartOffset() + off;
            while (b.hasRemaining()) { int k = in.getChannel().read(b, p + b.position()); if (k <= 0) throw new java.io.EOFException(); }
            return b.array();
        }
    }

    synchronized byte[] s57Index() {
        if (s57Idx == null) try {
            byte[] h = s57Read(0, 12);
            if (!new String(h, 0, 5, StandardCharsets.US_ASCII).equals("HDS57") || h[5] != 1) return null;
            int n = java.nio.ByteBuffer.wrap(h, 8, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt();
            byte[] d = s57Read(12, n);
            JSONArray c = new JSONObject(new String(d, StandardCharsets.UTF_8)).getJSONArray("cells");
            for (int i = 0; i < c.length(); i++) { JSONObject o = c.getJSONObject(i); s57At.put(o.getString("n"), new long[]{12L + n + o.getLong("o"), o.getLong("z")}); }
            s57Idx = d;
        } catch (Exception e) { return null; }
        return s57Idx;
    }

    byte[] s57Packed(String name) throws Exception {
        if (s57Index() == null) return null;
        long[] a = s57At.get(name);
        return a == null ? null : s57Read(a[0], (int) a[1]);
    }

    String nameOf(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && c.getString(0) != null) return c.getString(0);
        } catch (Exception ignored) {}
        return "";
    }

    /** Chép một tệp S-57 hoặc một tệp zip chứa S-57. Trả về số tệp S-57 thấy được. */
    int s57Import(Uri u, String name, S57Store.Tally t) {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) return 0;
            if (!S57Store.isCell(name)) return s57().addZip(in, t, () -> impCancel);
            byte[] d = S57Store.read(in, S57Store.MAX);
            if (d == null) t.bad++; else s57().add(name, d, t);
            return 1;
        } catch (Exception e) { t.bad++; return 0; }
    }

    static SQLiteDatabase openDb(String path) {
        SQLiteDatabase d = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
        try { Cursor pc = d.rawQuery("PRAGMA mmap_size=268435456", null); pc.moveToFirst(); pc.close(); } catch (Exception ignored) {}
        return d;
    }

    SQLiteDatabase conn(String id) {
        SQLiteDatabase[] p = pools.get(id);
        if (p == null) return dbs.get(id);
        int i = Math.floorMod(rr.getAndIncrement(), p.length);
        SQLiteDatabase d = p[i];
        if (d == null) {
            synchronized (p) {
                if (p[i] == null) {
                    try { p[i] = openDb(paths.get(id)); } catch (Exception e) { return dbs.get(id); }
                }
                d = p[i];
            }
        }
        return d;
    }

    void closePool(String id) {
        kaps.remove(id);
        sqm.remove(id);
        SQLiteDatabase[] p = pools.remove(id);
        paths.remove(id);
        SQLiteDatabase main = dbs.remove(id);
        if (p != null) for (SQLiteDatabase d : p) if (d != null && d != main) try { d.close(); } catch (Exception ignored) {}
        if (main != null) try { main.close(); } catch (Exception ignored) {}
    }

    byte[] chartTile(String id, int z, int x, int y) {
        KapChart k = kaps.get(id);
        if (k != null) {
            try { return k.tile(z, x, y); } catch (Throwable e) { return null; }
        }
        SQLiteDatabase db = conn(id);
        if (db == null) return null;
        int tmsY = (1 << z) - 1 - y;
        boolean[] sq = sqm.get(id);
        // số nguyên ghép thẳng vào câu lệnh: so sánh đúng cả khi "tiles" là VIEW (không có kiểu cột)
        try {
            String q = sq != null
                    ? "SELECT image FROM tiles WHERE x=" + x + " AND y=" + (sq[1] ? tmsY : y) + " AND z=" + (sq[0] ? 17 - z : z) + " LIMIT 1"
                    : "SELECT tile_data FROM tiles WHERE zoom_level=" + z + " AND tile_column=" + x + " AND tile_row=" + tmsY + " LIMIT 1";
            Cursor c = db.rawQuery(q, null);
            try { return c.moveToFirst() ? c.getBlob(0) : null; } finally { c.close(); }
        } catch (Exception e) {
            if (sq == null) try { return bigTile(db, z, x, tmsY); } catch (Exception ignored) {}
            return null;   // tệp vừa bị xoá hoặc thay
        }
    }

    /** Ô lớn hơn cửa sổ 2 MB của Cursor: đọc từng khúc 1 MB. */
    byte[] bigTile(SQLiteDatabase db, int z, int x, int tmsY) {
        String w = " FROM tiles WHERE zoom_level=" + z + " AND tile_column=" + x + " AND tile_row=" + tmsY + " LIMIT 1";
        int n;
        try (Cursor c = db.rawQuery("SELECT length(tile_data)" + w, null)) { if (!c.moveToFirst()) return null; n = c.getInt(0); }
        if (n <= 0 || n > (64 << 20)) return null;
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(n);
        for (int p = 1; p <= n; p += 1 << 20)
            try (Cursor c = db.rawQuery("SELECT substr(tile_data," + p + "," + (1 << 20) + ")" + w, null)) {
                if (!c.moveToFirst()) return null;
                byte[] d = c.getBlob(0);
                o.write(d, 0, d.length);
            }
        return o.toByteArray();
    }

    byte[] onlineTile(String src, int z, int x, int y) throws Exception {
        String url;
        if ("osm".equals(src)) url = "https://tile.openstreetmap.org/" + z + "/" + x + "/" + y + ".png";
        else if ("sea".equals(src)) url = "https://tiles.openseamap.org/seamark/" + z + "/" + x + "/" + y + ".png";
        else return null;
        File f = new File(getFilesDir(), "tilecache/" + src + "/" + z + "/" + x + "/" + y + ".png");
        boolean have = f.exists() && f.length() > 0;
        // ô đã lưu dưới 30 ngày: dùng luôn; cũ hơn: thử tải lại, lỗi thì vẫn dùng bản cũ
        if (have && System.currentTimeMillis() - f.lastModified() < 30L * 86400000L) return readAll(new FileInputStream(f));
        byte[] d = null;
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(7000);
            c.setReadTimeout(10000);
            c.setRequestProperty("User-Agent", UA);
            if (c.getResponseCode() == 200) d = readAll(c.getInputStream());
            c.disconnect();
        } catch (Exception ignored) {}
        if (d != null && d.length > 0) {
            try {
                f.getParentFile().mkdirs();
                File tmp = new File(f.getPath() + ".tmp" + Thread.currentThread().getId());
                FileOutputStream o = new FileOutputStream(tmp);
                o.write(d);
                o.close();
                tmp.renameTo(f);
            } catch (Exception ignored) {}
            return d;
        }
        return have ? readAll(new FileInputStream(f)) : null;
    }

    // ---------- MBTiles ----------
    File chartDir() {
        File d = getExternalFilesDir("charts");
        if (d == null) d = new File(getFilesDir(), "charts");
        d.mkdirs();
        return d;
    }

    // Hải đồ nền mặc định đóng gói sẵn trong bản cài (assets/default.mbtiles): chép ra và bật một lần sau khi cài
    void installDefaultChart() {
        final File flag = new File(getFilesDir(), "default_chart_installed");
        if (flag.exists()) return;
        String[] names;
        try { names = getAssets().list(""); } catch (Exception e) { return; }
        boolean has = false;
        if (names != null) for (String n : names) if ("default.mbtiles".equals(n)) has = true;
        if (!has) return;
        new Thread(() -> {
            String id = "Hải đồ nền";
            File out = new File(chartDir(), id + ".mbtiles");
            File tmp = new File(chartDir(), id + ".mbtiles.part");
            try {
                toast("Đang cài hải đồ nền mặc định…");
                long size = -1;
                try { size = getAssets().openFd("default.mbtiles").getLength(); } catch (Exception ignored) {}
                try (InputStream in = getAssets().open("default.mbtiles"); OutputStream o = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[1 << 20];
                    long done = 0;
                    int n, lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        o.write(buf, 0, n);
                        done += n;
                        if (size > 0) {
                            int pct = (int) (done * 100 / size);
                            if (pct != lastPct && pct % 5 == 0) { lastPct = pct; js("window.onImportProgress&&onImportProgress(" + pct + "," + JSONObject.quote("hải đồ nền") + ")"); }
                        }
                    }
                }
                if (out.exists()) out.delete();
                if (!tmp.renameTo(out)) throw new Exception("rename");
                if (openChart(out)) {
                    flag.createNewFile();
                    new File(getFilesDir(), "default_chart_shown2").createNewFile();
                    toast("Đã cài hải đồ nền mặc định");
                    js("window.onChartsChanged&&onChartsChanged(" + JSONObject.quote(id) + ")");
                }
            } catch (Exception e) {
                tmp.delete();
                toast("Không cài được hải đồ nền (kiểm tra dung lượng trống)");
            }
        }).start();
    }

    void loadCharts() {
        File[] fs = chartDir().listFiles();
        if (fs == null) return;
        final java.util.List<File> l = new java.util.ArrayList<>();
        for (File f : fs) {
            if (ChartFolder.isChart(f.getName())) l.add(f);
            else if (f.getName().endsWith(".imp") && !impBusy) f.delete();    // chép dở từ lần trước (app bị tắt giữa chừng)
        }
        // Mở ngay vài tệp để có hải đồ khi vào app; thêm cả thư mục có thể ra hàng trăm tệp, phần còn lại mở dần ở luồng nền cho khỏi treo lúc khởi động
        java.util.Collections.sort(l, (a, b) -> {
            boolean x = a.getName().startsWith("Hải đồ nền"), y = b.getName().startsWith("Hải đồ nền");
            return x != y ? (x ? -1 : 1) : a.getName().compareTo(b.getName());
        });
        final int first = Math.min(12, l.size());
        for (int i = 0; i < first; i++) openChart(l.get(i));
        if (l.size() > first) new Thread(() -> {
            for (int i = first; i < l.size() && !isDestroyed(); i++) {
                openChart(l.get(i));
                if (i % 40 == 0) js("window.onChartsChanged&&onChartsChanged()");
            }
            js("window.onChartsChanged&&onChartsChanged()");
        }, "charts-load").start();
    }

    // Việc nặng cho từng tệp (đếm ô, giải mã KAP) xếp hàng trên 2 luồng, không mở mỗi tệp một luồng
    static final java.util.concurrent.ExecutorService work = java.util.concurrent.Executors.newFixedThreadPool(2);

    // Nhận dạng theo nội dung: "mbtiles" / "sqlitedb" / "kap" / null
    static String chartKind(File f) {
        byte[] h = new byte[16];
        try (FileInputStream in = new FileInputStream(f)) {
            if (in.read(h) < 16) return null;
        } catch (Exception e) {
            return null;
        }
        if (new String(h, 0, 15, StandardCharsets.ISO_8859_1).equals("SQLite format 3")) {
            SQLiteDatabase db = null;
            try {
                db = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
                java.util.Set<String> cols = new java.util.HashSet<>();
                Cursor c = db.rawQuery("PRAGMA table_info(tiles)", null);
                while (c.moveToNext()) cols.add(c.getString(1).toLowerCase());
                c.close();
                if (cols.contains("tile_data")) return "mbtiles";
                if (cols.contains("image") && cols.contains("z")) return "sqlitedb";
            } catch (Exception ignored) {
            } finally {
                if (db != null) try { db.close(); } catch (Exception ignored) {}
            }
            return null;
        }
        return KapChart.isKap(f) ? "kap" : null;
    }

    boolean openKap(File f) {
        try {
            final KapChart k = new KapChart(f, new File(getCacheDir(), "kap"));
            String id = f.getName().replaceAll(EXT_RE, "");
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", k.name.isEmpty() ? id : k.name);
            o.put("minzoom", k.minzoom);
            o.put("maxzoom", k.maxzoom);
            o.put("format", "png");
            o.put("type", "kap");
            o.put("size", f.length());
            JSONArray a = new JSONArray();
            for (double v : k.bounds) a.put(v);
            o.put("bounds", a);
            kaps.put(id, k);
            paths.put(id, f.getPath());
            infos.put(id, o);
            // giải mã ảnh một lần (lưu đệm), để các ô đầu tiên hiện nhanh. Có nhiều tệp thì thôi, tới lúc xem tệp nào mới giải mã tệp đó (mỗi tệp 50-200 MB đệm)
            if (kaps.size() <= 8) work.execute(() -> {
                try { k.image(); js("window.onChartsChanged&&onChartsChanged()"); } catch (Throwable ignored) {}
            });
            return true;
        } catch (Throwable e) {
            return false;
        }
    }

    boolean openSqlitedb(File f) {
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            boolean invZ = true, invY = false;
            try {
                Cursor c = db.rawQuery("SELECT * FROM info LIMIT 1", null);
                if (c.moveToFirst()) {
                    int i = c.getColumnIndex("tilenumbering");
                    if (i >= 0) invZ = "bigplanet".equalsIgnoreCase(c.getString(i) == null ? "" : c.getString(i));
                    i = c.getColumnIndex("inverted_y");
                    if (i >= 0) { String v = c.getString(i); invY = v != null && !v.isEmpty() && !"0".equals(v); }
                }
                c.close();
            } catch (Exception ignored) {}
            JSONObject zs = new JSONObject();
            int minz = 99, maxz = -1;
            Cursor c = db.rawQuery("SELECT z, MIN(x), MAX(x), MIN(y), MAX(y) FROM tiles GROUP BY z", null);
            while (c.moveToNext()) {
                int z = invZ ? 17 - c.getInt(0) : c.getInt(0);
                if (z < 0 || z > 24) continue;
                int y0 = c.getInt(3), y1 = c.getInt(4);
                if (invY) { int n = (1 << z) - 1, t = n - y1; y1 = n - y0; y0 = t; }
                JSONArray a = new JSONArray();
                a.put(c.getInt(1)); a.put(c.getInt(2)); a.put(y0); a.put(y1);
                zs.put(String.valueOf(z), a);
                minz = Math.min(minz, z); maxz = Math.max(maxz, z);
            }
            c.close();
            if (maxz < 0) throw new Exception("khong co o");
            String fmt = "png";
            c = db.rawQuery("SELECT image FROM tiles LIMIT 1", null);
            if (c.moveToFirst()) {
                byte[] d = c.getBlob(0);
                if (d != null && d.length > 2) {
                    if ((d[0] & 0xff) == 0xff && (d[1] & 0xff) == 0xd8) fmt = "jpg";
                    else if (d[0] == 'R' && d[1] == 'I') fmt = "webp";
                }
            }
            c.close();
            int bz = minz;
            for (int z = minz; z <= Math.min(maxz, 10); z++) if (zs.has(String.valueOf(z))) bz = z;
            JSONArray r = zs.getJSONArray(String.valueOf(bz));
            int n2 = 1 << bz;
            double x0 = r.getInt(0), x1 = r.getInt(1) + 1, y0 = r.getInt(2), y1 = r.getInt(3) + 1;
            JSONArray b = new JSONArray();
            b.put(x0 / n2 * 360 - 180);
            b.put(Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y1 / n2)))));
            b.put(x1 / n2 * 360 - 180);
            b.put(Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y0 / n2)))));
            String id = f.getName().replaceAll(EXT_RE, "");
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", id);
            o.put("minzoom", minz);
            o.put("maxzoom", maxz);
            o.put("format", fmt);
            o.put("type", "sqlitedb");
            o.put("size", f.length());
            o.put("bounds", b);
            o.put("zooms", zs);
            sqm.put(id, new boolean[]{invZ, invY});
            dbs.put(id, db);
            infos.put(id, o);
            SQLiteDatabase[] pool = new SQLiteDatabase[POOL];
            pool[0] = db;
            paths.put(id, f.getPath());
            pools.put(id, pool);
            return true;
        } catch (Exception e) {
            if (db != null) try { db.close(); } catch (Exception ignored) {}
            return false;
        }
    }

    boolean openChart(File f) {
        String kind = chartKind(f);
        if ("kap".equals(kind)) return openKap(f);
        if ("sqlitedb".equals(kind)) return openSqlitedb(f);
        if (kind == null) return false;
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(f.getPath(), null, SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS);
            Map<String, String> meta = new HashMap<>();
            try {
                Cursor c = db.rawQuery("SELECT name, value FROM metadata", null);
                while (c.moveToNext()) if (c.getString(0) != null) meta.put(c.getString(0), c.getString(1));
                c.close();
            } catch (Exception ignored) {}
            int minz, maxz;
            try {
                minz = Integer.parseInt(meta.get("minzoom").trim());
                maxz = Integer.parseInt(meta.get("maxzoom").trim());
            } catch (Exception e) {
                Cursor c = db.rawQuery("SELECT min(zoom_level), max(zoom_level) FROM tiles", null);
                c.moveToFirst();
                minz = c.getInt(0);
                maxz = c.getInt(1);
                c.close();
            }
            String fmt = "png";
            boolean lock = false;
            Cursor c = db.rawQuery("SELECT substr(tile_data,1,16) FROM tiles LIMIT 1", null);      // chỉ cần vài byte đầu: ô vector có thể lớn hơn mức 2 MB Cursor đọc được
            if (c.moveToFirst()) {
                byte[] d = c.getBlob(0);
                if (d != null && d.length > 2) {
                    if ((d[0] & 0xff) == 0xff && (d[1] & 0xff) == 0xd8) fmt = "jpg";
                    else if (d[0] == 'R' && d[1] == 'I') fmt = "webp";
                    else if ((d[0] & 0xff) == 0x89 && d[1] == 'P') fmt = "png";
                    else fmt = "pbf";
                    lock = d.length > 4 && d[0] == 'H' && d[1] == 'D' && d[2] == 'V' && d[3] == 1;      // ô đã mã hoá, trang web mở bằng chìa khoá của máy
                }
            }
            c.close();
            String id = f.getName().replaceAll(EXT_RE, "");
            JSONObject o = new JSONObject();
            o.put("id", id);
            String name = meta.get("name");
            String nm = name == null ? "" : name.trim();
            if (nm.isEmpty() || nm.equalsIgnoreCase("unnamed map") || nm.equalsIgnoreCase("untitled") || nm.equalsIgnoreCase("map")) nm = id;   // SAS Planet hay ghi "Unnamed map"
            if ("Hải đồ nền".equals(id)) nm = "Hải đồ nền";
            o.put("name", nm);
            o.put("minzoom", minz);
            o.put("maxzoom", maxz);
            o.put("format", fmt);
            if (lock) o.put("lock", true);
            String js = meta.get("json");
            if ("pbf".equals(fmt) && js != null && js.contains("\"depth_area\"")) o.put("enc", true);      // hải đồ vector kiểu S-57: app vẽ được
            o.put("size", f.length());
            String bs = meta.get("bounds");
            if (bs != null) {
                try {
                    String[] q = bs.split(",");
                    JSONArray a = new JSONArray();
                    for (int i = 0; i < 4; i++) a.put(Double.parseDouble(q[i].trim()));
                    o.put("bounds", a);
                } catch (Exception ignored) {}
            }
            try { Cursor pc = db.rawQuery("PRAGMA mmap_size=268435456", null); pc.moveToFirst(); pc.close(); } catch (Exception ignored) {}
            // Vùng phủ tính từ dữ liệu thật (SAS Planet và một số công cụ ghi sai vùng phủ trong metadata):
            // dùng mức zoom lớn nhất có dữ liệu trong khoảng <= 10
            try {
                for (int z = Math.min(maxz, 10); z >= minz; z--) {
                    Cursor bc = db.rawQuery("SELECT MIN(tile_column), MAX(tile_column), MIN(tile_row), MAX(tile_row) FROM tiles WHERE zoom_level=" + z, null);
                    boolean found = false;
                    if (bc.moveToFirst() && !bc.isNull(0)) {
                        int n2 = 1 << z;
                        double x0 = bc.getInt(0), x1 = bc.getInt(1) + 1;
                        double y0 = n2 - 1 - bc.getInt(3), y1 = n2 - bc.getInt(2);
                        JSONArray a = new JSONArray();
                        a.put(x0 / n2 * 360 - 180);
                        a.put(Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y1 / n2)))));
                        a.put(x1 / n2 * 360 - 180);
                        a.put(Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y0 / n2)))));
                        o.put("bounds", a);
                        found = true;
                    }
                    bc.close();
                    if (found) break;
                }
            } catch (Exception ignored) {}
            dbs.put(id, db);
            infos.put(id, o);
            SQLiteDatabase[] pool = new SQLiteDatabase[POOL];
            pool[0] = db;
            paths.put(id, f.getPath());
            pools.put(id, pool);
            computeZooms(f, id, db);
            return true;
        } catch (Exception e) {
            if (db != null) try { db.close(); } catch (Exception ignored) {}
            return false;
        }
    }

    // Đọc phạm vi ô của từng mức zoom (lưu kèm tệp .zooms.json để lần sau mở nhanh)
    void computeZooms(final File f, final String id, final SQLiteDatabase db) {
        work.execute(() -> {
            try {
                File side = new File(f.getPath() + ".zooms.json");
                String sig = f.length() + ":" + f.lastModified();
                JSONObject zs = null;
                if (side.exists()) {
                    JSONObject c = new JSONObject(new String(readAll(new FileInputStream(side)), StandardCharsets.UTF_8));
                    if (sig.equals(c.optString("sig"))) zs = c.getJSONObject("zooms");
                }
                if (zs == null) {
                    zs = new JSONObject();
                    Cursor c = db.rawQuery("SELECT zoom_level, MIN(tile_column), MAX(tile_column), MIN(tile_row), MAX(tile_row) FROM tiles GROUP BY zoom_level", null);
                    while (c.moveToNext()) {
                        int z = c.getInt(0);
                        if (z < 0 || z > 24) continue;
                        int n = (1 << z) - 1;
                        JSONArray a = new JSONArray();
                        a.put(c.getInt(1)); a.put(c.getInt(2)); a.put(n - c.getInt(4)); a.put(n - c.getInt(3));
                        zs.put(String.valueOf(z), a);
                    }
                    c.close();
                    JSONObject out = new JSONObject();
                    out.put("sig", sig);
                    out.put("zooms", zs);
                    FileOutputStream o = new FileOutputStream(side);
                    o.write(out.toString().getBytes(StandardCharsets.UTF_8));
                    o.close();
                }
                JSONObject info = infos.get(id);
                if (info != null && dbs.get(id) == db && zs.length() > 0) {
                    synchronized (info) { info.put("zooms", zs); }
                    js("window.onChartsChanged&&onChartsChanged()");
                }
            } catch (Exception ignored) {}
        });
    }

    // ---------- Thêm cả thư mục hải đồ (quét cả thư mục con) ----------
    static volatile boolean impBusy = false, impCancel = false;

    static final class FItem { Uri uri; String name, parent; long size; }

    void importFolder(final Uri tree) {
        if (impBusy) { toast("Đang thêm hải đồ, vui lòng đợi…"); return; }
        impBusy = true; impCancel = false;
        new Thread(() -> {
            JSONObject r = new JSONObject();
            try { folderRun(tree, r); }
            catch (Throwable e) { try { r.put("err", "Không đọc được thư mục này"); } catch (Exception ignored) {} }
            finally { impBusy = false; }
            js("window.onFolderDone&&onFolderDone(" + r + ")");
        }, "chart-folder").start();
    }

    void folderRun(Uri tree, JSONObject r) throws Exception {
        android.content.ContentResolver cr = getContentResolver();
        String root = android.provider.DocumentsContract.getTreeDocumentId(tree);
        java.util.List<FItem> found = new java.util.ArrayList<>();
        java.util.ArrayDeque<String[]> q = new java.util.ArrayDeque<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        q.add(new String[]{root, ""});
        seen.add(root);
        java.util.List<FItem> enc = new java.util.ArrayList<>(), zips = new java.util.ArrayList<>();
        int dirs = 0, packed = 0, skip = 0, failN = 0, locked = 0;
        long lastT = 0;
        JSONArray ids = new JSONArray(), fail = new JSONArray();
        r.put("ids", ids); r.put("fail", fail);
        while (!q.isEmpty() && !impCancel) {
            String[] d = q.poll();
            dirs++;
            Uri kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, d[0]);
            try (Cursor c = cr.query(kids, new String[]{android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE, android.provider.DocumentsContract.Document.COLUMN_SIZE}, null, null, null)) {
                while (c != null && c.moveToNext()) {
                    String id = c.getString(0), name = c.getString(1);
                    if (id == null || name == null) continue;
                    if (android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(c.getString(2))) {
                        if (!name.startsWith(".") && seen.add(id)) q.add(new String[]{id, name});
                    } else if (ChartFolder.isChart(name)) {
                        FItem f = new FItem();
                        f.uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id);
                        f.name = name; f.parent = d[1]; f.size = c.isNull(3) ? -1 : c.getLong(3);
                        found.add(f);
                    } else if (S57Store.isCell(name) || name.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) {
                        FItem f = new FItem();
                        f.uri = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, id);
                        f.name = name;
                        (S57Store.isCell(name) ? enc : zips).add(f);
                    } else if (ChartFolder.isPacked(name)) packed++;
                }
            } catch (Exception e) {
                if (dirs == 1) throw e;          // thư mục con không cho đọc thì bỏ qua, vẫn quét tiếp chỗ khác
                locked++;
            }
            long now = System.currentTimeMillis();
            if (now - lastT > 250) { lastT = now; js("window.onFolderScan&&onFolderScan(" + dirs + "," + (found.size() + enc.size()) + ")"); }
        }
        r.put("locked", locked);

        // Lọc trước khi chép: bỏ tệp không phải hải đồ và tệp đã có, rồi mới tính dung lượng cần
        java.util.List<FItem> todo = new java.util.ArrayList<>();
        long need = 0;
        for (int i = 0; i < found.size() && !impCancel; i++) {
            FItem f = found.get(i);
            boolean ok = false;
            byte[] sig = null;
            try (android.os.ParcelFileDescriptor pfd = cr.openFileDescriptor(f.uri, "r"); FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
                byte[] h = new byte[ChartFolder.HEAD];
                int n = 0, k;
                while (n < h.length && (k = in.read(h, n, h.length - n)) > 0) n += k;
                ok = ChartFolder.looksLikeChart(h, n);
                if (pfd.getStatSize() > 0) f.size = pfd.getStatSize();
                if (ok && f.size > 0) sig = ChartFolder.sig(in.getChannel(), f.size);
            } catch (Exception ignored) {}
            if (!ok) { failN++; if (fail.length() < 6) fail.put(f.name); }
            else if (ChartFolder.same(chartDir(), f.size, sig) != null) skip++;
            else { todo.add(f); need += Math.max(0, f.size); }
            long now = System.currentTimeMillis();
            if (now - lastT > 250) { lastT = now; js("window.onFolderScan&&onFolderScan(" + dirs + "," + found.size() + "," + (i + 1) + ")"); }
        }
        long free = chartDir().getUsableSpace();
        if (!impCancel && need > 0 && free < need + (100L << 20)) { r.put("need", need); r.put("free", free); todo.clear(); }

        long done = 0;
        for (int i = 0; i < todo.size() && !impCancel; i++) {
            FItem f = todo.get(i);
            try {
                // hai thư mục con có thể chứa cùng một tệp: tệp thứ hai lúc này đã có trong app
                try (android.os.ParcelFileDescriptor pfd = cr.openFileDescriptor(f.uri, "r"); FileInputStream in = new FileInputStream(pfd.getFileDescriptor())) {
                    if (ChartFolder.same(chartDir(), f.size, ChartFolder.sig(in.getChannel(), f.size)) != null) { skip++; done += Math.max(0, f.size); continue; }
                } catch (Exception ignored) {}
                String base = ChartFolder.freeName(chartDir(), f.name, f.parent);
                File tmp = new File(chartDir(), base + ".imp");
                boolean full = false;
                try (InputStream in = cr.openInputStream(f.uri); OutputStream o = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[1 << 20];
                    int n;
                    long part = 0;
                    while (!impCancel && (n = in.read(buf)) > 0) {
                        o.write(buf, 0, n);
                        part += n;
                        long now = System.currentTimeMillis();
                        if (now - lastT > 300) { lastT = now; js("window.onFolderProgress&&onFolderProgress(" + (i + 1) + "," + todo.size() + "," + JSONObject.quote(f.name) + "," + (done + part) + "," + need + ")"); }
                    }
                    full = !impCancel && (f.size <= 0 || part >= f.size);
                } catch (Exception e) { tmp.delete(); throw e; }
                done += Math.max(0, f.size);
                if (impCancel) { tmp.delete(); break; }
                String kind = full ? chartKind(tmp) : null;
                File out = kind == null ? null : new File(chartDir(), base + "." + kind);
                if (out != null) { new File(out.getPath() + ".zooms.json").delete(); if (!tmp.renameTo(out)) out = null; }
                if (out != null && !openChart(out)) { out.delete(); out = null; }
                if (out == null) { tmp.delete(); throw new Exception("chart"); }
                ids.put(base);
                js("window.onChartsChanged&&onChartsChanged()");
            } catch (Exception e) { failN++; if (fail.length() < 6) fail.put(f.name); }
        }
        // S-57: ô rời trước, rồi tới các tệp zip (zip không chứa S-57 thì tính là tệp nén chưa mở được)
        S57Store.Tally tal = new S57Store.Tally();
        int inZip = 0, all = enc.size() + zips.size();
        for (int i = 0; i < all && !impCancel; i++) {
            FItem f = i < enc.size() ? enc.get(i) : zips.get(i - enc.size());
            long now = System.currentTimeMillis();
            if (now - lastT > 300) { lastT = now; js("window.onFolderProgress&&onFolderProgress(" + (i + 1) + "," + all + "," + JSONObject.quote(f.name) + "," + i + "," + all + ")"); }
            int k = s57Import(f.uri, f.name, tal);
            if (i >= enc.size()) { inZip += k; if (k == 0) packed++; }
        }
        if (tal.any()) r.put("s57", new JSONObject(tal.json()));
        r.put("found", found.size() + enc.size() + inZip); r.put("packed", packed);
        r.put("skip", skip); r.put("failN", failN); r.put("cancel", impCancel);
    }

    // Chèn một hoặc nhiều tệp hải đồ (MBTiles / KAP / SQLiteDB), lần lượt từng tệp trên một luồng nền
    void importMbtilesMany(final java.util.List<Uri> picked) {
        new Thread(() -> {
            java.util.List<Uri> uris = new java.util.ArrayList<>();
            S57Store.Tally t = new S57Store.Tally();
            impCancel = false;
            for (Uri u : picked) {
                String nm = nameOf(u);
                if (!S57Store.isCell(nm) && !nm.toLowerCase(java.util.Locale.ROOT).endsWith(".zip")) uris.add(u);
                else if (s57Import(u, nm, t) == 0 && !t.any()) toast("Trong tệp zip này không có hải đồ S-57: " + nm);
            }
            if (t.any()) js("window.onS57Done&&onS57Done(" + t.json() + ")");
            if (uris.isEmpty()) return;
            int ok = 0, total = uris.size();
            String lastId = null;
            for (int k = 0; k < total; k++) {
                String id = importOne(uris.get(k), k + 1, total);
                if (id != null) {
                    ok++;
                    lastId = id;
                    if (k < total - 1) js("window.onChartsChanged&&onChartsChanged()");
                }
            }
            if (total > 1) toast("Đã chèn " + ok + "/" + total + " hải đồ");
            if (lastId != null && ok > 0) js("window.onChartsChanged&&onChartsChanged(" + JSONObject.quote(lastId) + ")");
        }).start();
    }

    String importOne(final Uri uri, int idx, int total) {
        String name = "haido.mbtiles";
        long size = -1;
        try {
            Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) {
                    int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (i >= 0 && c.getString(i) != null) name = c.getString(i);
                    i = c.getColumnIndex(OpenableColumns.SIZE);
                    if (i >= 0 && !c.isNull(i)) size = c.getLong(i);
                }
                c.close();
            }
        } catch (Exception ignored) {}
        name = name.replaceAll("[^\\p{L}\\p{N}._ -]", "_").replaceAll("['\"]", "_");
        String ext = ".mbtiles";
        java.util.regex.Matcher em = java.util.regex.Pattern.compile(EXT_RE).matcher(name);
        if (em.find()) { ext = "." + em.group(1).toLowerCase(); name = name.substring(0, em.start()); }
        name = name + ext;
        String id = name.replaceAll(EXT_RE, "");
        String label = (total > 1 ? "(" + idx + "/" + total + ") " : "") + name;
        File out = new File(chartDir(), name);
        File tmp = new File(chartDir(), name + ".part");
        try {
            infos.remove(id);
            closePool(id);
            try (InputStream in = getContentResolver().openInputStream(uri); OutputStream o = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 20];
                long done = 0;
                int n, lastPct = -1;
                while ((n = in.read(buf)) > 0) {
                    o.write(buf, 0, n);
                    done += n;
                    if (size > 0) {
                        int pct = (int) (done * 100 / size);
                        if (pct != lastPct) { lastPct = pct; js("window.onImportProgress&&onImportProgress(" + pct + "," + JSONObject.quote(label) + ")"); }
                    }
                }
            }
            // nhận dạng theo nội dung: đặt đúng đuôi tệp dù tên tệp gốc không có
            String kind = chartKind(tmp);
            if (kind == null) {
                tmp.delete();
                toast("Không đọc được hải đồ (cần MBTiles, KAP hoặc SQLiteDB): " + name);
                return null;
            }
            if (!("." + kind).equals(ext)) {
                File o2 = new File(chartDir(), id + "." + kind);
                tmp.renameTo(new File(o2.getPath() + ".part"));
                tmp = new File(o2.getPath() + ".part");
                out = o2;
            }
            for (String e2 : new String[]{".mbtiles", ".kap", ".sqlitedb"}) new File(chartDir(), id + e2).delete();
            new File(out.getPath() + ".zooms.json").delete();
            if (!tmp.renameTo(out)) throw new Exception("rename");
            if (openChart(out)) {
                toast("Đã chèn hải đồ: " + label);
                return id;
            }
            out.delete();
            toast("Không đọc được hải đồ: " + name);
        } catch (Exception e) {
            tmp.delete();
            toast("Không chèn được " + name + " (kiểm tra dung lượng trống)");
        }
        return null;
    }

    // ---------- Tải hải đồ từ Google Drive ----------
    volatile boolean dlBusy = false, dlCancel = false;

    File driveMetaFile() { return new File(chartDir(), ".drive.json"); }
    synchronized JSONObject driveMeta() {
        try { return new JSONObject(new String(readAll(new FileInputStream(driveMetaFile())), StandardCharsets.UTF_8)); }
        catch (Exception e) { return new JSONObject(); }
    }
    synchronized void driveMetaPut(String name, String id) {
        try {
            JSONObject m = driveMeta(); m.put(name, id);
            FileOutputStream o = new FileOutputStream(driveMetaFile()); o.write(m.toString().getBytes(StandardCharsets.UTF_8)); o.close();
        } catch (Exception ignored) {}
    }

    void driveRun(String json) {
        int ok = 0, skip = 0, fail = 0;
        String err = "";
        try {
            JSONArray a = new JSONArray(json);
            int n = a.length();
            for (int i = 0; i < n && !dlCancel; i++) {
                JSONObject f = a.getJSONObject(i);
                String fid = f.getString("id");
                String name = f.getString("name").replaceAll("[^\\p{L}\\p{N}._ &()-]", "_");
                if (!name.matches("(?i).*\\.(mbtiles|kap|sqlitedb)$")) continue;
                File out = new File(chartDir(), name);
                if (f.optInt("force", 0) == 0 && out.exists() && fid.equals(driveMeta().optString(name))) { skip++; continue; }
                long need = f.optLong("size", -1);
                if (need > 0) {
                    File part = drivePart(out, f.optString("url"));
                    long left = need - (part.exists() ? part.length() : 0), free = chartDir().getUsableSpace();
                    if (free < left + (50L << 20)) {
                        fail++;
                        err = "Không đủ bộ nhớ để tải " + name + ": cần " + (left >> 20) + " MB, máy còn trống " + (free >> 20) + " MB. Hãy dọn bớt ảnh, video hoặc hải đồ cũ rồi tải lại.";
                        break;
                    }
                }
                String url = f.optString("url"), hid = null;
                if (url.startsWith("https://haido-license.")) hid = f.optString("hid");      // kho mã hoá của máy chủ, chỉ cho máy có bản quyền
                else url = "https://drive.usercontent.google.com/download?id=" + fid + "&export=download&confirm=t";
                String e = driveOne(fid, url, hid, name, out, i + 1, n);
                if (e == null) ok++; else { fail++; if (err.isEmpty()) err = name + ": " + e; }
            }
        } catch (Exception e) { err = e.getMessage(); }
        js("window.onDriveDone&&onDriveDone(" + ok + "," + skip + "," + fail + "," + JSONObject.quote(dlCancel ? "Đã dừng tải" : err) + ")");
        js("window.onChartsChanged&&onChartsChanged()");
    }

    // tải một tệp; trả về null nếu xong, hoặc lý do lỗi. Có tải tiếp phần dở (mất sóng giữa chừng)
    /** Phần tải dở của kho mã hoá để riêng, không nối nhầm vào tệp cũ tải dở từ Drive. */
    static File drivePart(File out, String url) { return new File(out.getPath() + (url.startsWith("https://haido-license.") ? ".v1.part" : ".part")); }

    String driveOne(String fid, String url, String hid, String name, File out, int idx, int total) {
        File part = drivePart(out, url);
        for (int attempt = 0; attempt < 4 && !dlCancel; attempt++) {
            HttpURLConnection c = null;
            try {
                long have = part.exists() ? part.length() : 0;
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setRequestProperty("User-Agent", UA);
                if (hid != null) c.setRequestProperty("X-HD-Id", hid);
                if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                int code = c.getResponseCode();
                String ct = String.valueOf(c.getContentType());
                if (ct.startsWith("text/html")) return "Google Drive không cho tải (tệp chưa chia sẻ công khai hoặc đã quá lượt tải trong ngày)";
                if (hid != null && code == 403) return "máy chưa có bản quyền hoặc bản quyền đã hết hạn";
                if (code == 416 && have > 0) { part.delete(); throw new Exception("tải lại từ đầu"); }
                if (code != 200 && code != 206) throw new Exception("HTTP " + code);
                if (code == 200) have = 0;
                long len = c.getContentLengthLong(), size = len > 0 ? have + len : -1;
                try (InputStream in = c.getInputStream(); OutputStream o = new FileOutputStream(part, have > 0)) {
                    byte[] buf = new byte[1 << 18];
                    long done = have, lastT = 0;
                    int r;
                    while ((r = in.read(buf)) > 0) {
                        if (dlCancel) break;
                        o.write(buf, 0, r);
                        done += r;
                        long now = System.currentTimeMillis();
                        if (now - lastT > 500) { lastT = now; js("window.onDriveProgress&&onDriveProgress(" + idx + "," + total + "," + JSONObject.quote(name) + "," + done + "," + size + ")"); }
                    }
                }
                if (dlCancel) return "Đã dừng";
                if (size > 0 && part.length() < size) throw new Exception("mất kết nối");
                // thay tệp cũ cùng tên (nếu đang mở thì đóng trước)
                String cid = name.replaceAll(EXT_RE, "");
                infos.remove(cid); closePool(cid);
                for (String e2 : new String[]{".mbtiles", ".kap", ".sqlitedb"}) new File(chartDir(), cid + e2).delete();
                new File(out.getPath() + ".zooms.json").delete();
                if (!part.renameTo(out)) return "không ghi được tệp";
                if (!openChart(out)) { out.delete(); return "tệp không phải hải đồ hợp lệ"; }
                driveMetaPut(name, fid);
                js("window.onChartsChanged&&onChartsChanged()");
                return null;
            } catch (Exception e) {
                if (attempt == 3) return "lỗi mạng (" + e.getMessage() + "), bấm tải lại để tải tiếp";
                try { Thread.sleep(3000L * (attempt + 1)); } catch (InterruptedException ignored) {}
            } finally { if (c != null) c.disconnect(); }
        }
        return "Đã dừng";
    }

    // ---------- chọn / lưu tệp ----------
    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null) return;
        if (req == REQ_MBT) {
            java.util.List<Uri> list = new java.util.ArrayList<>();
            android.content.ClipData cd = data.getClipData();
            if (cd != null) for (int k = 0; k < cd.getItemCount(); k++) { Uri u = cd.getItemAt(k).getUri(); if (u != null) list.add(u); }
            else if (data.getData() != null) list.add(data.getData());
            if (!list.isEmpty()) importMbtilesMany(list);
            return;
        }
        if (data.getData() == null) return;
        final Uri uri = data.getData();
        if (req == REQ_DIR) { importFolder(uri); return; }
        if (req == REQ_GPX_IN) {
            new Thread(() -> {
                try {
                    byte[] d = readAll(getContentResolver().openInputStream(uri));
                    js("window.onGpxImported&&onGpxImported(" + JSONObject.quote(new String(d, StandardCharsets.UTF_8)) + ")");
                } catch (Exception e) { toast("Không đọc được tệp"); }
            }).start();
        } else if ((req == REQ_FILE_OUT && pendingFile == null) || (req == REQ_GPX_OUT && pendingGpx == null)) {
            // Android đã tắt app trong lúc chọn chỗ lưu: nội dung không còn, đừng để lại một tệp rỗng
            try { android.provider.DocumentsContract.deleteDocument(getContentResolver(), uri); } catch (Exception ignored) { }
            toast("Chưa lưu được tệp, hãy xuất lại");
        } else if (req == REQ_FILE_OUT && pendingFile != null) {
            final byte[] b = pendingFile; pendingFile = null;
            new Thread(() -> {
                try (OutputStream o = getContentResolver().openOutputStream(uri)) {
                    if (o == null) throw new Exception("null");
                    o.write(b);
                    toast("Đã lưu báo cáo");
                } catch (Exception e) { toast("Không ghi được tệp"); }
            }, "file-out").start();
        } else if (req == REQ_GPX_OUT && pendingGpx != null) {
            final String gpx = pendingGpx; pendingGpx = null;
            // ghi tệp ở luồng nền (tuyến/vết dài có thể vài MB), không làm khựng giao diện
            new Thread(() -> {
                try (OutputStream o = getContentResolver().openOutputStream(uri)) {
                    if (o == null) throw new Exception("null");
                    o.write(gpx.getBytes(StandardCharsets.UTF_8));
                    toast("Đã xuất tệp GPX");
                } catch (Exception e) { toast("Không ghi được tệp"); }
            }, "gpx-out").start();
        }
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] ch = f.listFiles();
        if (ch != null) for (File c : ch) deleteTree(c);
        f.delete();
    }

    void pickFolder() {
        if (impBusy) { toast("Đang thêm hải đồ, vui lòng đợi…"); return; }
        try { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_DIR); }
        catch (Exception e) { toast("Máy này không mở được trình chọn thư mục. Hãy dùng nút Chọn từng tệp"); }
    }

    void pick(int req) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        if (req == REQ_MBT) i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);   // chọn nhiều tệp cùng lúc
        try { startActivityForResult(i, req); } catch (Exception e) { toast("Không mở được trình chọn tệp"); }
    }

    // ---------- AIS ----------
    // ---------- Kết nối thiết bị (TCP / UDP / USB-COM) ----------
    Conns conns;
    Conns conns() {
        if (conns == null) conns = new Conns(this, new Conns.Sink() {
            @Override public void line(String id, String ln) { nmea(id, ln); }
            @Override public void status(String id, String st) {
                js("window.onConnStatus&&onConnStatus(" + JSONObject.quote(id) + "," + JSONObject.quote(st) + ")");
            }
        });
        return conns;
    }
    void stopAis() { if (conns != null) conns.closeAll(); }
    void aisStatus(String s) { js("window.onAisStatus&&onAisStatus(" + JSONObject.quote(s) + ")"); }

    // Gom các câu NMEA (AIS "!" và GPS/la bàn "$") gửi sang giao diện 5 lần mỗi giây
    final StringBuilder nmeaBuf = new StringBuilder();
    boolean nmeaPending = false;
    final Runnable nmeaFlush = new Runnable() {
        @Override public void run() {
            String s;
            synchronized (nmeaBuf) { s = nmeaBuf.toString(); nmeaBuf.setLength(0); nmeaPending = false; }
            if (web != null && s.length() > 0) web.evaluateJavascript("window.onNmeaBatch&&onNmeaBatch(" + JSONObject.quote(s) + ")", null);
        }
    };

    void nmea(String id, String ln) {
        ln = ln.trim();
        if (ln.length() < 6 || ln.length() > 300) return;
        if (ln.indexOf('!') < 0 && ln.indexOf('$') < 0) return;
        synchronized (nmeaBuf) {
            if (nmeaBuf.length() < 200000) nmeaBuf.append(id).append('\t').append(ln).append('\n');
            if (nmeaPending) return;
            nmeaPending = true;
        }
        ui.postDelayed(nmeaFlush, dock ? 30 : 200);
    }

    // ---------- cầu nối JavaScript ----------
    class Bridge {
        File dataFile(String key) {
            File d = new File(getFilesDir(), "data");
            d.mkdirs();
            return new File(d, key.replaceAll("[^a-zA-Z0-9_]", "_") + ".json");
        }

        /** Bật/tắt chạy nền khi đi biển (lưu lại cho lần mở sau). */
        @JavascriptInterface public void bgMode(final boolean on) {
            ui.post(() -> {
                bgWanted = on;
                getSharedPreferences("nav", MODE_PRIVATE).edit().putBoolean("bg", on).apply();
                if (on && android.os.Build.VERSION.SDK_INT >= 33
                        && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                    try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 21); } catch (Exception ignored) {}
                }
                bgApply();
            });
        }
        @JavascriptInterface public boolean bgOn() { return NavService.running; }
        /** Thoát hẳn (đã hỏi lại người dùng khi đang dẫn đường / canh neo). */
        @JavascriptInterface public void exitApp() { ui.post(() -> { bgWanted = false; finishAndRemoveTask(); }); }
        /** Thu nhỏ app, dịch vụ nền vẫn giữ GPS, AIS và báo động. */
        @JavascriptInterface public void minimize() { ui.post(() -> moveTaskToBack(true)); }

        @JavascriptInterface public void sensorStart() { ui.post(() -> { if (psens != null) psens.start(); }); }
        @JavascriptInterface public void sensorStop() { ui.post(() -> { if (psens != null) psens.stop(); }); }
        @JavascriptInterface public void dockMode(final boolean on) { ui.post(() -> setDock(on)); }
        @JavascriptInterface public String sensorInfo() { return psens != null ? psens.info() : "{}"; }
        /** Vị trí từ GPS tàu/AIS để tính độ lệch từ khi máy không có GPS riêng. */
        @JavascriptInterface public void sensorLoc(double lat, double lon) { if (psens != null) psens.setLocation(lat, lon, 0); }

        @JavascriptInterface public void ready() {
            // máy đã cài hải đồ nền bằng bản trước (vùng phủ sai): đưa bản đồ tới đúng vùng một lần
            File shown = new File(getFilesDir(), "default_chart_shown2");
            if (!shown.exists() && infos.containsKey("Hải đồ nền")) {
                try { shown.createNewFile(); } catch (Exception ignored) {}
                ui.postDelayed(() -> js("window.onChartsChanged&&onChartsChanged(" + JSONObject.quote("Hải đồ nền") + ")"), 800);
            }
        }

        @JavascriptInterface public String load(String key) {
            try {
                File f = dataFile(key);
                if (!f.exists()) return null;
                return new String(readAll(new FileInputStream(f)), StandardCharsets.UTF_8);
            } catch (Exception e) { return null; }
        }

        @JavascriptInterface public synchronized void save(String key, String val) {
            try {
                File f = dataFile(key), tmp = new File(f.getPath() + ".tmp");
                FileOutputStream o = new FileOutputStream(tmp);
                o.write(val.getBytes(StandardCharsets.UTF_8));
                o.close();
                tmp.renameTo(f);
            } catch (Exception ignored) {}
        }

        @JavascriptInterface public String listCharts() {
            JSONArray a = new JSONArray();
            for (JSONObject o : infos.values()) { synchronized (o) { try { a.put(new JSONObject(o.toString())); } catch (Exception ignored) {} } }
            return a.toString();
        }

        // ID máy cho bản quyền: ANDROID_ID cố định theo máy + khoá ký app. Đổi khoá ký (bản cũ, bản CH Play, bản APK) là ra ID khác, nên có thêm hwId() bên dưới
        @JavascriptInterface public String deviceId() {
            String a = android.provider.Settings.Secure.getString(getContentResolver(), android.provider.Settings.Secure.ANDROID_ID);
            return (a == null ? "" : a) + "|" + android.os.Build.MANUFACTURER + "|" + android.os.Build.MODEL;
        }

        /** Mã phần cứng (Widevine): không đổi khi gỡ rồi cài lại hay đổi khoá ký. Chỉ dùng cho bản quyền, app băm trước khi gửi. Rỗng = máy không có. */
        @JavascriptInterface public String hwId() {
            if (BuildConfig.PLAY) return "";
            android.media.MediaDrm d = null;
            try {
                d = new android.media.MediaDrm(new java.util.UUID(0xEDEF8BA979D64ACEL, 0xA3C827DCD51D21EDL));
                byte[] b = d.getPropertyByteArray(android.media.MediaDrm.PROPERTY_DEVICE_UNIQUE_ID);
                boolean same = true;      // mã toàn một giá trị (0000…, FFFF…) là mã giả, nhiều máy trùng nhau
                for (byte x : b) same &= x == b[0];
                if (b.length < 8 || same) return "";
                StringBuilder s = new StringBuilder();
                for (byte x : b) s.append(String.format("%02x", x));
                return s + "|" + android.os.Build.MANUFACTURER + "|" + android.os.Build.MODEL;
            } catch (Throwable e) { return "";
            } finally {
                try { if (d != null) { if (android.os.Build.VERSION.SDK_INT >= 28) d.close(); else d.release(); } } catch (Throwable ignored) { }
            }
        }

        @JavascriptInterface public void pickMbtiles() { ui.post(() -> pick(REQ_MBT)); }
        @JavascriptInterface public void pickChartFolder() { ui.post(() -> pickFolder()); }
        @JavascriptInterface public void folderCancel() { impCancel = true; }

        // ---- Kho hải đồ trên Google Drive ----
        @JavascriptInterface public void driveDownload(final String json) {
            if (dlBusy) { toast("Đang tải hải đồ, vui lòng đợi…"); return; }
            dlBusy = true; dlCancel = false;
            new Thread(() -> { try { driveRun(json); } finally { dlBusy = false; } }).start();
        }
        @JavascriptInterface public void driveCancel() { dlCancel = true; }
        @JavascriptInterface public String driveState() { return driveMeta().toString(); }
        // dung lượng còn trống nơi lưu hải đồ (byte)
        @JavascriptInterface public double freeSpace() { return (double) chartDir().getUsableSpace(); }

        @JavascriptInterface public void deleteChart(String id) {
            infos.remove(id);
            closePool(id);
            File[] fs = chartDir().listFiles();
            if (fs != null) for (File f : fs) {
                String nm = f.getName();
                if ((nm.matches("(?i).*\\.(mbtiles|kap|sqlitedb)$") && nm.replaceAll(EXT_RE, "").equals(id))
                        || nm.toLowerCase(java.util.Locale.ROOT).equals((id + ".mbtiles.zooms.json").toLowerCase(java.util.Locale.ROOT))) {
                    if (KapChart.isKap(f)) {
                        // xoá luôn bộ đệm giải mã KAP (idx.u8 có thể tới hàng trăm MB)
                        try { deleteTree(new KapChart(f, new File(getCacheDir(), "kap")).cache); } catch (Exception ignored) {}
                    }
                    f.delete();
                }
            }
        }

        @JavascriptInterface public String s57List() { return s57().list(); }
        @JavascriptInterface public void s57Delete(String name) { s57().delete(name); }

        @JavascriptInterface public void importGpx() { ui.post(() -> pick(REQ_GPX_IN)); }

        @JavascriptInterface public void exportGpx(final String name, String content) {
            pendingGpx = content;
            ui.post(() -> {
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("application/gpx+xml");
                i.putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, REQ_GPX_OUT); } catch (Exception e) { toast("Không mở được trình lưu tệp"); }
            });
        }

        /** Mạng đang dùng: none / wifi / cell / roam (chuyển vùng: app không tự tải để khỏi tốn tiền). */
        @JavascriptInterface public String netKind() {
            try {
                android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                android.net.NetworkCapabilities c = cm.getNetworkCapabilities(cm.getActiveNetwork());
                if (c == null || !c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) return "none";
                if (!c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR)) return "wifi";
                if (android.os.Build.VERSION.SDK_INT >= 28) return c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_ROAMING) ? "cell" : "roam";
                android.net.NetworkInfo i = cm.getActiveNetworkInfo();
                return i != null && i.isRoaming() ? "roam" : "cell";
            } catch (Exception e) { return ""; }
        }

        /** Lưu tệp nhị phân (báo cáo Excel) vào nơi người dùng chọn. */
        @JavascriptInterface public void exportFile(final String name, final String mime, String b64) {
            final byte[] b;
            try { b = android.util.Base64.decode(b64, android.util.Base64.DEFAULT); } catch (Exception e) { toast("Không tạo được tệp"); return; }
            ui.post(() -> {
                pendingFile = b;
                Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType(mime);
                i.putExtra(Intent.EXTRA_TITLE, name);
                try { startActivityForResult(i, REQ_FILE_OUT); } catch (Exception e) { pendingFile = null; toast("Không mở được trình lưu tệp"); }
            });
        }

        /** Mở màn hình in của Android (in ra máy in hoặc "Lưu dưới dạng PDF"). */
        @JavascriptInterface public void printHtml(final String title, final String html) {
            ui.post(() -> {
                final WebView w = new WebView(MainActivity.this);
                printWeb = w;
                w.setWebViewClient(new WebViewClient() {
                    boolean done = false;
                    @Override public void onPageFinished(WebView v, String url) {
                        if (done) return;
                        done = true;
                        try {
                            android.print.PrintManager pm = (android.print.PrintManager) getSystemService(Context.PRINT_SERVICE);
                            pm.print(title, v.createPrintDocumentAdapter(title), new android.print.PrintAttributes.Builder()
                                    .setMediaSize(android.print.PrintAttributes.MediaSize.ISO_A4).build());
                        } catch (Exception e) { toast("Máy này không hỗ trợ in / lưu PDF"); }
                    }
                });
                w.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
            });
        }

        @JavascriptInterface public void alarm(final boolean on) {
            ui.post(() -> {
                ui.removeCallbacks(alarmTick);
                alarmOn = on;
                if (on) alarmTick.run();
            });
        }

        @JavascriptInterface public void beep() {
            ui.post(() -> {
                try {
                    if (tone == null) tone = new ToneGenerator(AudioManager.STREAM_ALARM, 100);
                    tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 600);
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface public void connOpen(String json) { conns().open(json); }
        @JavascriptInterface public void connClose(String id) { conns().close(id); }
        @JavascriptInterface public void connSend(String id, String text) { conns().send(id, text); }
        @JavascriptInterface public String listSerial() { return conns().listUsb(); }
        @JavascriptInterface public void aisConnect(String host, int port, String proto) {
            try { conns().open(new JSONObject().put("id", "c0").put("type", proto).put("host", host).put("port", port).toString()); } catch (Exception ignored) {}
        }

        @JavascriptInterface public void aisDisconnect() { stopAis(); aisStatus("Đã ngắt"); }

        /** Mở bảng chia sẻ của Android (Zalo, tin nhắn, email…). */
        @JavascriptInterface public void shareText(final String text) {
            ui.post(() -> {
                try { startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Chia sẻ vị trí")); }
                catch (Exception e) { toast("Không mở được bảng chia sẻ"); }
            });
        }

        @JavascriptInterface public void openUrl(final String url) {
            if (url == null || !(url.startsWith("https://") || url.startsWith("http://") || url.startsWith("tel:"))) return;
            ui.post(() -> {
                try {
                    Intent i = new Intent(url.startsWith("tel:") ? Intent.ACTION_DIAL : Intent.ACTION_VIEW, Uri.parse(url));
                    startActivity(i);
                } catch (Exception e) {
                    toast("Không mở được liên kết");
                }
            });
        }
    }
}
