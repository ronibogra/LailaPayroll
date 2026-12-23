package com.sphere.lailapunch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

/**
 * Keeps LAILA Punch connected while the employee is logged in, so a new notice pops up on the phone within about
 * a minute even when the app is closed (the 15-minute background job alone is often delayed or stopped by the phone).
 * Android requires a small permanent "LAILA Punch is on" notification for this; it is set to the lowest importance.
 */
public class NoticeService extends Service {
    static final String CH_SERVICE = "service";
    static final int NOTIF_ID = 8800;
    static final long EVERY_MS = 60 * 1000L;
    private HandlerThread thread;
    private Handler handler;
    private Runnable tick;

    static void start(Context ctx) {
        if (ctx.getSharedPreferences(SyncJob.PREFS, MODE_PRIVATE).getString("token", "").isEmpty()) return;
        Intent i = new Intent(ctx, NoticeService.class);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception ignored) {        // Android 12+: not allowed from the background - the job keeps working
        }
    }

    static void stop(Context ctx) {
        ctx.stopService(new Intent(ctx, NoticeService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CH_SERVICE, "Notice board connection",
                    NotificationManager.IMPORTANCE_MIN);
            ch.setDescription("Keeps LAILA Punch connected so new notices pop up at once");
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
        Intent open = new Intent(this, MainActivity.class).putExtra("open", "/m?tab=notices")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 8800, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        @SuppressWarnings("deprecation")
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH_SERVICE)
                : new Notification.Builder(this).setPriority(Notification.PRIORITY_MIN);
        Notification n = b.setSmallIcon(R.mipmap.ic_launcher).setContentTitle("LAILA Punch is on")
                .setContentText("You will get new notices from the management here").setOngoing(true)
                .setContentIntent(pi).build();
        if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        else startForeground(NOTIF_ID, n);
        thread = new HandlerThread("lailapunch-notices");
        thread.start();
        handler = new Handler(thread.getLooper());
        tick = new Runnable() {
            @Override
            public void run() {
                try {
                    SyncJob.sync(NoticeService.this);
                } catch (Exception ignored) {
                }
                if (getSharedPreferences(SyncJob.PREFS, MODE_PRIVATE).getString("token", "").isEmpty()) {
                    stopSelf();                               // logged out
                    return;
                }
                handler.postDelayed(this, EVERY_MS);
            }
        };
        handler.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;                                  // Android restarts it if it had to stop it
    }

    @Override
    public void onDestroy() {
        if (handler != null) handler.removeCallbacksAndMessages(null);
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
