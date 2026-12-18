package vn.haido.mo;

import android.content.Context;
import android.hardware.GeomagneticField;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.WindowManager;

/**
 * Hướng mũi tàu (Heading) và tốc độ quay trở (ROT) từ cảm biến của điện thoại:
 *  - Heading: cảm biến xoay tổng hợp (Rotation Vector = la bàn + con quay + gia tốc), cộng độ lệch từ (declination)
 *    theo vị trí GPS để ra hướng thật. Máy nằm ngang: lấy theo cạnh trên màn hình; máy dựng đứng: lấy theo hướng camera sau.
 *  - ROT: con quay (gyroscope) chiếu lên phương thẳng đứng (theo trọng lực) nên đặt máy nghiêng thế nào cũng đúng.
 * Gửi về JS khoảng 4 lần/giây: onPhoneSensor(hdgThật, rot°/phút, độChínhXác 0..3, kiểu "flat"/"up", declination, cóConQuay, saiSố°)
 */
class PhoneSensors implements SensorEventListener {
    interface Out { void send(String js); }

    private final Context ctx;
    private final Out out;
    private final SensorManager sm;
    private final Handler h = new Handler(Looper.getMainLooper());
    private Sensor rotVec, gyro, grav, accel, mag;
    private boolean running = false, wanted = false;

    private final float[] R = new float[9];
    private double hSin = 0, hCos = 0; private boolean hHave = false; private long hT = 0;
    private boolean upright = false;
    private final float[] g = new float[3]; private boolean gHave = false;
    private double rot = 0; private boolean rotHave = false; private long gyroT = 0;
    private int acc = -1, magAcc = -1; private double accDeg = -1;
    private volatile float decl = 0; private long declT = 0;

    PhoneSensors(Context c, Out o) {
        ctx = c; out = o;
        sm = (SensorManager) c.getSystemService(Context.SENSOR_SERVICE);
        if (sm != null) {
            rotVec = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if (rotVec == null) rotVec = sm.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR);
            gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            grav = sm.getDefaultSensor(Sensor.TYPE_GRAVITY);
            accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            mag = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        }
    }

    String info() {
        return "{\"hdg\":" + (rotVec != null) + ",\"gyro\":" + (gyro != null) + ",\"mag\":" + (mag != null)
                + ",\"on\":" + running + "}";
    }

    void start() { wanted = true; resume(); }
    void stop() { wanted = false; pause(); }

    void resume() {
        if (!wanted || running || sm == null) return;
        running = true; hHave = false; rotHave = false; gHave = false;
        if (rotVec != null) sm.registerListener(this, rotVec, SensorManager.SENSOR_DELAY_GAME);
        if (gyro != null) sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
        if (grav != null) sm.registerListener(this, grav, SensorManager.SENSOR_DELAY_GAME);
        else if (accel != null) sm.registerListener(this, accel, SensorManager.SENSOR_DELAY_GAME);
        if (mag != null) sm.registerListener(this, mag, SensorManager.SENSOR_DELAY_UI);
        h.removeCallbacks(tick); h.postDelayed(tick, 250);
    }

    void pause() {
        if (!running) return;
        running = false;
        try { sm.unregisterListener(this); } catch (Exception ignored) {}
        h.removeCallbacks(tick);
    }

    /** Cập nhật độ lệch từ theo vị trí (gọi khi có GPS). */
    void setLocation(double lat, double lon, double alt) {
        long now = System.currentTimeMillis();
        if (now - declT < 600000 && declT != 0) return;
        try {
            GeomagneticField f = new GeomagneticField((float) lat, (float) lon, (float) alt, now);
            decl = f.getDeclination(); declT = now;
        } catch (Exception ignored) {}
    }

    private int displayRotation() {
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            return wm.getDefaultDisplay().getRotation();
        } catch (Exception e) { return Surface.ROTATION_0; }
    }

    @Override public void onSensorChanged(SensorEvent e) {
        int t = e.sensor.getType();
        if (t == Sensor.TYPE_ROTATION_VECTOR || t == Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) {
            try { SensorManager.getRotationMatrixFromVector(R, e.values); } catch (Exception ex) { return; }
            if (e.values.length > 4 && e.values[4] > 0) accDeg = Math.toDegrees(e.values[4]);
            // vectơ "cạnh trên màn hình" trong hệ toạ độ máy, theo chiều xoay màn hình
            float ux = 0, uy = 1;
            switch (displayRotation()) {
                case Surface.ROTATION_90: ux = -1; uy = 0; break;
                case Surface.ROTATION_180: ux = 0; uy = -1; break;
                case Surface.ROTATION_270: ux = 1; uy = 0; break;
            }
            // đổi sang hệ toạ độ Trái đất: X = Đông, Y = Bắc, Z = lên trên
            double wx = R[0] * ux + R[1] * uy, wy = R[3] * ux + R[4] * uy;
            double hz = Math.hypot(wx, wy);
            // máy dựng đứng (cạnh trên chĩa lên trời): lấy hướng camera sau (-Z của máy)
            if (upright ? hz > 0.62 : hz < 0.45) upright = !upright;
            double az;
            if (upright) az = Math.atan2(-R[2], -R[5]);
            else az = Math.atan2(wx, wy);
            double s = Math.sin(az), c = Math.cos(az);
            if (!hHave) { hSin = s; hCos = c; hHave = true; }
            else { hSin += (s - hSin) * 0.2; hCos += (c - hCos) * 0.2; }
            hT = System.currentTimeMillis();
        } else if (t == Sensor.TYPE_GRAVITY || t == Sensor.TYPE_ACCELEROMETER) {
            float k = t == Sensor.TYPE_GRAVITY ? 0.5f : 0.08f;      // gia tốc kế thô: lọc mạnh để còn lại trọng lực
            if (!gHave) { g[0] = e.values[0]; g[1] = e.values[1]; g[2] = e.values[2]; gHave = true; }
            else for (int i = 0; i < 3; i++) g[i] += (e.values[i] - g[i]) * k;
        } else if (t == Sensor.TYPE_GYROSCOPE) {
            if (!gHave) return;
            double n = Math.sqrt(g[0] * g[0] + g[1] * g[1] + g[2] * g[2]);
            if (n < 3) return;
            // tốc độ quay quanh phương thẳng đứng; dương = quay ngược chiều kim đồng hồ (sang trái) → đổi dấu: dương = sang phải (mạn phải)
            double wz = (e.values[0] * g[0] + e.values[1] * g[1] + e.values[2] * g[2]) / n;
            double r = -Math.toDegrees(wz) * 60.0;                    // °/phút
            long now = System.currentTimeMillis();
            double dt = gyroT == 0 ? 0.02 : Math.min(0.5, (now - gyroT) / 1000.0); gyroT = now;
            double a = 1 - Math.exp(-dt / 1.5);                         // làm mượt ~1,5 giây (sóng làm máy rung)
            if (!rotHave) { rot = r; rotHave = true; } else rot += (r - rot) * a;
        } else if (t == Sensor.TYPE_MAGNETIC_FIELD) {
            // chỉ dùng để biết độ chính xác (cần hiệu chỉnh hay chưa)
        }
    }

    @Override public void onAccuracyChanged(Sensor s, int a) {
        if (s.getType() == Sensor.TYPE_MAGNETIC_FIELD) magAcc = a;
        if (s.getType() == Sensor.TYPE_ROTATION_VECTOR || s.getType() == Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) acc = a;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            long now = System.currentTimeMillis();
            boolean hOk = hHave && now - hT < 2000;
            String hs = "null";
            if (hOk) {
                double hd = Math.toDegrees(Math.atan2(hSin, hCos)) + decl;
                hd = ((hd % 360) + 360) % 360;
                hs = String.format(java.util.Locale.US, "%.2f", hd);
            }
            String rs = rotHave && now - gyroT < 2000 ? String.format(java.util.Locale.US, "%.2f", rot) : "null";
            int a = magAcc >= 0 ? magAcc : acc;
            out.send("window.onPhoneSensor&&onPhoneSensor(" + hs + "," + rs + "," + a + ",'" + (upright ? "up" : "flat") + "',"
                    + String.format(java.util.Locale.US, "%.2f", decl) + "," + (gyro != null) + ","
                    + String.format(java.util.Locale.US, "%.1f", accDeg) + ")");
            h.postDelayed(this, 250);
        }
    };
}
