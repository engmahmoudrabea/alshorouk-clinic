package com.shorouk.clinic;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.IOException;

public class ServerService extends Service {
    private static ClinicServer server;
    private PowerManager.WakeLock wl;
    private NotificationManager nm;
    private PendingIntent pi;
    private int noteId = 100;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("srv", "خدمة العيادة", NotificationManager.IMPORTANCE_LOW));
        NotificationChannel ac = new NotificationChannel("alerts", "تنبيهات الدكتور", NotificationManager.IMPORTANCE_HIGH);
        ac.enableVibration(true);
        nm.createNotificationChannel(ac);
        pi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, "srv")
                .setContentTitle("عيادة الشروق شغّالة")
                .setContentText("جهاز السكرتارية جاهز لاستقبال موبايل الدكتور")
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(1, n);
        if (wl == null) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shorouk:server");
            wl.acquire();
        }
        if (server == null) {
            try {
                server = new ClinicServer(getFilesDir(), 8000, new ClinicServer.Assets() {
                    @Override
                    public byte[] index() throws IOException {
                        return ClinicServer.readAll(getAssets().open("index.html"));
                    }
                });
                server.setListener(new ClinicServer.Listener() {
                    @Override
                    public void onNotify(String title, String text) {
                        if (MainActivity.visible || nm == null) return;
                        Notification n = new Notification.Builder(ServerService.this, "alerts")
                                .setContentTitle(title)
                                .setContentText(text)
                                .setSmallIcon(android.R.drawable.stat_notify_chat)
                                .setContentIntent(pi)
                                .setAutoCancel(true)
                                .build();
                        nm.notify(noteId++, n);
                    }
                });
                server.start();
            } catch (IOException e) {
                // البورت مشغول: يعني السيرفر شغّال بالفعل
            }
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (server != null) { server.stop(); server = null; }
        if (wl != null && wl.isHeld()) wl.release();
        super.onDestroy();
    }
}
