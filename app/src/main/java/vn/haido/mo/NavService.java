package vn.haido.mo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Dịch vụ chạy nền khi đi biển: giữ tiến trình ở mức ưu tiên "tiền cảnh" để Android không đóng băng GPS,
 * kết nối AIS / NMEA, cảnh báo neo – CPA – lệch tuyến và lệnh gửi máy lái khi tắt màn hình hoặc chuyển app khác.
 * Hiện một thông báo nhỏ thường trực (bắt buộc với dịch vụ tiền cảnh); bấm "Thoát" để tắt hẳn.
 */
public class NavService extends Service {
    static final String CH = "nav";
    static final String ACT_STOP = "vn.haido.mo.STOP_NAV";
    static volatile boolean running = false;
    private PowerManager.WakeLock wl;

    static void start(Context c) {
        Intent i = new Intent(c, NavService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
        } catch (Exception ignored) {}
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, NavService.class)); } catch (Exception ignored) {}
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACT_STOP.equals(intent.getAction())) {
            // nút "Thoát" trên thông báo: tắt dịch vụ và đóng app
            sendBroadcast(new Intent(ACT_STOP).setPackage(getPackageName()));
            stopSelf();
            return START_NOT_STICKY;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CH) == null) {
            NotificationChannel ch = new NotificationChannel(CH, "Chạy nền khi đi biển", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Giữ GPS, AIS và cảnh báo hoạt động khi tắt màn hình");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        int fl = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), fl);
        PendingIntent quit = PendingIntent.getService(this, 1, new Intent(this, NavService.class).setAction(ACT_STOP), fl);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_menu_compass)
                .setContentTitle("Hải đồ VN đang chạy nền")
                .setContentText("GPS · AIS · cảnh báo vẫn hoạt động khi tắt màn hình")
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Thoát", quit).build());
        Notification n = b.build();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            } else startForeground(7, n);
        } catch (Exception e) {
            // Android 14+: không được bắt đầu khi thiếu quyền vị trí / đang ở nền → bỏ qua, app vẫn chạy bình thường khi mở màn hình
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        if (wl == null) {
            try {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HaiDoVN:nav");
                wl.setReferenceCounted(false);
                wl.acquire();   // giữ CPU để đọc socket AIS, tính cảnh báo, phát còi khi tắt màn hình
            } catch (Exception ignored) {}
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        running = false;
        try { if (wl != null && wl.isHeld()) wl.release(); } catch (Exception ignored) {}
        wl = null;
        super.onDestroy();
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        // người dùng vuốt bỏ app khỏi danh sách gần đây: dừng chạy nền (tránh treo thông báo mãi)
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
