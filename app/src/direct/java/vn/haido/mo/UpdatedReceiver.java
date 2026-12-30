package vn.haido.mo;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Cài đè xong Android đóng app và không cho tự mở lại: hiện thông báo để khách chạm vào là mở. */
public class UpdatedReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) return;
        Updater.clean(c, null);
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel("upd", "Cập nhật ứng dụng", NotificationManager.IMPORTANCE_DEFAULT));
                b = new Notification.Builder(c, "upd");
            } else b = new Notification.Builder(c);
            Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            nm.notify(77, b.setSmallIcon(android.R.drawable.stat_sys_download_done)
                    .setContentTitle("Hải đồ VN đã cập nhật lên bản " + BuildConfig.VERSION_NAME)
                    .setContentText("Chạm để mở ứng dụng")
                    .setAutoCancel(true)
                    .setContentIntent(PendingIntent.getActivity(c, 77, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE))
                    .build());
        } catch (Exception ignored) { }
    }
}
