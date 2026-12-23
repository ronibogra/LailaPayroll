package com.sphere.lailapunch;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Background work, about every 15 minutes (Android decides the exact moment):
 * 1. asks the server for notices and shows a phone notification for each new one;
 * 2. if HR switched location tracking on for this employee and it is work time, sends the phone's location.
 * Uses the long-lived device key the app received when the employee logged in.
 */
public class SyncJob extends JobService {
    static final String PREFS = "lailapunch";
    static final int JOB_PERIODIC = 41, JOB_NOW = 42;
    static final String CH_NOTICE = "notices", CH_TRACK = "tracking";

    // ------------------------------------------------------------------ scheduling
    static void schedule(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        for (JobInfo j : js.getAllPendingJobs()) if (j.getId() == JOB_PERIODIC) return;      // already planned
        js.schedule(new JobInfo.Builder(JOB_PERIODIC, new ComponentName(ctx, SyncJob.class))
                .setPeriodic(15 * 60 * 1000L)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)                      // survives a phone restart
                .build());
    }

    static void runNow(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js == null) return;
        js.schedule(new JobInfo.Builder(JOB_NOW, new ComponentName(ctx, SyncJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setOverrideDeadline(5000)
                .build());
    }

    static void stop(Context ctx) {
        JobScheduler js = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (js != null) js.cancelAll();
    }

    // ------------------------------------------------------------------ job
    @Override
    public boolean onStartJob(final JobParameters params) {
        new Thread(() -> {
            try {
                sync(this);
            } catch (Exception ignored) {
            }
            NoticeService.start(this);           // bring the notice connection back if Android stopped it
            jobFinished(params, false);
        }).start();
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }

    private static final Object LOCK = new Object();

    static void sync(Context ctx) throws Exception {
        synchronized (LOCK) {                    // the job and the notice connection never run it twice at once
            syncNow(ctx);
        }
    }

    private static void syncNow(Context ctx) throws Exception {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, MODE_PRIVATE);
        String server = p.getString("server", ""), token = p.getString("token", "");
        if (server.isEmpty() || token.isEmpty()) return;
        HttpURLConnection c = open(ctx, server + "/m/api/sync", token);
        int code = c.getResponseCode();
        if (code == 401) {                       // logged out / left the company: stop until the next login
            p.edit().remove("token").remove("widget").apply();
            NoticeWidget.refresh(ctx);
            return;
        }
        if (code != 200) return;
        JSONObject j = new JSONObject(read(c.getInputStream()));
        notices(ctx, p, j.optJSONArray("notices"));
        JSONObject w = new JSONObject();                          // for the home-screen widget
        w.put("unread", j.optInt("unread"));
        w.put("notices", j.optJSONArray("notices") != null ? j.optJSONArray("notices") : new JSONArray());
        String st = j.optString("server_time");
        w.put("updated", st.length() >= 16 ? st.substring(11, 16) : "");
        p.edit().putString("widget", w.toString()).apply();
        NoticeWidget.refresh(ctx);
        JSONObject t = j.optJSONObject("tracking");
        boolean on = t != null && t.optBoolean("enabled");
        boolean was = p.getBoolean("tracking", false);
        if (on != was) {
            p.edit().putBoolean("tracking", on).apply();
            notify(ctx, CH_TRACK, 9000, on ? "Location sharing is ON" : "Location sharing is OFF",
                    on ? "HR switched on location sharing for you: " + t.optString("start") + "–" + t.optString("end")
                            + " on work days. Please allow location \"all the time\" for LAILA Punch."
                            : "HR switched off location sharing for you.", "/m");
        }
        long now = System.currentTimeMillis();
        long every = Math.max(15, t != null ? t.optInt("interval", 15) : 15) * 60 * 1000L;
        if (on && t.optBoolean("active_now") && now - p.getLong("last_loc", 0) >= every - 60 * 1000L) {
            sendLocation(ctx, server, token);
            p.edit().putLong("last_loc", now).apply();
        }
    }

    private static void notices(Context ctx, SharedPreferences p, JSONArray list) {
        if (list == null) return;
        int last = p.getInt("last_notice", -1);
        int max = last;
        int shown = 0;
        for (int i = 0; i < list.length(); i++) {
            JSONObject n = list.optJSONObject(i);
            if (n == null) continue;
            int id = n.optInt("id");
            max = Math.max(max, id);
            if (id <= last || n.optBoolean("read")) continue;
            if (shown++ >= (last < 0 ? 3 : 5)) continue;         // first run: at most 3 unread ones, no flood
            String pri = n.optString("priority");
            String title = ("URGENT".equals(pri) ? "🔴 Urgent: " : "IMPORTANT".equals(pri) ? "Important: " : "📢 ")
                    + n.optString("title");
            notify(ctx, CH_NOTICE, 1000 + id, title, n.optString("text"), "/m/notice/" + id);
        }
        if (max != last) p.edit().putInt("last_notice", Math.max(max, 0)).apply();
    }

    // ------------------------------------------------------------------ location
    private static boolean has(Context ctx, String perm) {
        return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    private static void sendLocation(Context ctx, String server, String token) throws Exception {
        if (!has(ctx, Manifest.permission.ACCESS_FINE_LOCATION) && !has(ctx, Manifest.permission.ACCESS_COARSE_LOCATION))
            return;
        if (Build.VERSION.SDK_INT >= 29 && !has(ctx, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                && !MainActivity.inFront) return;
        Location loc = fix(ctx);
        if (loc == null) return;
        JSONObject b = new JSONObject();
        b.put("lat", loc.getLatitude());
        b.put("lng", loc.getLongitude());
        b.put("accuracy", Math.round(loc.getAccuracy()));
        b.put("battery", battery(ctx));
        b.put("source", "APP");
        HttpURLConnection c = open(ctx, server + "/m/api/location", token);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        OutputStream os = c.getOutputStream();
        os.write(b.toString().getBytes(StandardCharsets.UTF_8));
        os.close();
        c.getResponseCode();
    }

    @SuppressWarnings({"MissingPermission", "deprecation"})
    private static Location fix(Context ctx) {
        LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return null;
        Location best = null;
        try {
            for (String prov : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                if (!lm.isProviderEnabled(prov)) continue;
                Location l = lm.getLastKnownLocation(prov);
                if (l != null && System.currentTimeMillis() - l.getTime() < 3 * 60 * 1000
                        && (best == null || l.getAccuracy() < best.getAccuracy())) best = l;
            }
            if (best != null && best.getAccuracy() <= 100) return best;
            final Location[] got = {null};
            final CountDownLatch done = new CountDownLatch(1);
            HandlerThread ht = new HandlerThread("lailapunch-gps");
            ht.start();
            Looper looper = ht.getLooper();
            LocationListener ls = new LocationListener() {
                @Override
                public void onLocationChanged(Location l) {
                    if (got[0] == null || l.getAccuracy() < got[0].getAccuracy()) got[0] = l;
                    if (l.getAccuracy() <= 50) done.countDown();
                }

                @Override
                public void onStatusChanged(String s, int i, Bundle b) {
                }

                @Override
                public void onProviderEnabled(String s) {
                }

                @Override
                public void onProviderDisabled(String s) {
                }
            };
            for (String prov : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
                if (lm.isProviderEnabled(prov)) lm.requestLocationUpdates(prov, 0, 0, ls, looper);
            }
            done.await(45, TimeUnit.SECONDS);
            lm.removeUpdates(ls);
            ht.quitSafely();
            if (got[0] != null && (best == null || got[0].getAccuracy() < best.getAccuracy())) best = got[0];
        } catch (Exception ignored) {
        }
        return best;
    }

    private static int battery(Context ctx) {
        try {
            Intent i = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            return level >= 0 && scale > 0 ? Math.round(level * 100f / scale) : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // ------------------------------------------------------------------ notifications
    static void channels(Context ctx) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        NotificationChannel a = new NotificationChannel(CH_NOTICE, "Notices from management", NotificationManager.IMPORTANCE_HIGH);
        a.setDescription("New notices on the notice board");
        nm.createNotificationChannel(a);
        NotificationChannel b = new NotificationChannel(CH_TRACK, "Location sharing", NotificationManager.IMPORTANCE_DEFAULT);
        b.setDescription("When HR switches location sharing on or off");
        nm.createNotificationChannel(b);
    }

    @SuppressWarnings("deprecation")
    static void notify(Context ctx, String channel, int id, String title, String text, String path) {
        if (Build.VERSION.SDK_INT >= 33 && !has(ctx, Manifest.permission.POST_NOTIFICATIONS)) return;
        channels(ctx);
        Intent open = new Intent(ctx, MainActivity.class).putExtra("open", path)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, id, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(ctx, channel)
                : new Notification.Builder(ctx).setPriority(Notification.PRIORITY_HIGH);
        b.setSmallIcon(R.mipmap.ic_launcher).setContentTitle(title).setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(pi);
        ((NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE)).notify(id, b.build());
    }

    // ------------------------------------------------------------------ network (same trust as the app's web page)
    static X509Certificate savedCa(Context ctx) {
        String s = ctx.getSharedPreferences(PREFS, MODE_PRIVATE).getString("ca", "");
        if (s.isEmpty()) return null;
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(Base64.decode(s, Base64.DEFAULT)));
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean signedBy(X509Certificate leaf, X509Certificate ca) {
        try {
            leaf.checkValidity();
            leaf.verify(ca.getPublicKey());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    static HttpURLConnection open(Context ctx, String url, String token) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (c instanceof HttpsURLConnection) {
            final X509Certificate ca = savedCa(ctx);
            TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            f.init((KeyStore) null);
            final X509TrustManager system = (X509TrustManager) f.getTrustManagers()[0];
            X509TrustManager tm = new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String auth) throws java.security.cert.CertificateException {
                    system.checkClientTrusted(chain, auth);
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String auth) throws java.security.cert.CertificateException {
                    if (ca != null && chain != null && chain.length > 0 && signedBy(chain[0], ca)) return;
                    system.checkServerTrusted(chain, auth);
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return system.getAcceptedIssuers();
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{tm}, null);
            HttpsURLConnection h = (HttpsURLConnection) c;
            h.setSSLSocketFactory(sc.getSocketFactory());
            final HostnameVerifier normal = HttpsURLConnection.getDefaultHostnameVerifier();
            h.setHostnameVerifier((host, session) -> {
                if (normal.verify(host, session)) return true;
                try {             // the office server's own certificate (e.g. reached by its public IP)
                    Certificate[] peer = session.getPeerCertificates();
                    return ca != null && peer.length > 0 && signedBy((X509Certificate) peer[0], ca);
                } catch (Exception e) {
                    return false;
                }
            });
        }
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("User-Agent", "LailaPunch-sync");
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        return c;
    }

    static String read(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return b.toString("UTF-8");
    }
}
