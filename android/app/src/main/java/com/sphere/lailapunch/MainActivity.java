package com.sphere.lailapunch;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslCertificate;
import android.net.http.SslError;
import android.os.Bundle;
import android.text.InputType;
import android.util.Base64;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.ViewGroup;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.io.OutputStream;
import java.security.KeyStore;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import android.content.ContentValues;
import android.os.Build;
import android.provider.MediaStore;
import android.webkit.CookieManager;
import android.widget.Toast;
import android.provider.Settings;
import android.os.PowerManager;
import android.app.NotificationManager;
import android.app.NotificationChannel;
import android.webkit.JavascriptInterface;

/**
 * LAILA Punch - LAILA GROUP Payroll mobile attendance.
 * Opens the server's mobile punch page (/m) with camera and GPS allowed. The office server uses its own small
 * certificate authority: the app downloads it once from the server, asks the user to trust it, and from then on
 * accepts only certificates signed by that authority (also after the server's IP address changes).
 */
public class MainActivity extends Activity {
    private static final String PREFS = "lailapunch";
    private static final int REQ_PERMS = 1;
    private static final int REQ_FILE = 2;
    private static final String CREDIT = "Developed by LAILA GROUP IT Team – 01617144755";

    private SharedPreferences prefs;
    private WebView web;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;
    private PermissionRequest pendingRequest;
    private ValueCallback<Uri[]> fileCallback;
    private boolean askingTrust;
    private boolean askedBackground;
    static volatile boolean inFront;
    private static final int REQ_BG = 3;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        SyncJob.channels(this);
        askPermissions();
        if (server().isEmpty()) {
            showSetup(null);
        } else {
            showWeb();
            if (!prefs.getString("token", "").isEmpty()) {
                SyncJob.schedule(this);
                NoticeService.start(this);
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        inFront = true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        inFront = false;
    }

    @Override
    protected void onNewIntent(Intent intent) {          // a notice notification was tapped
        super.onNewIntent(intent);
        String path = intent.getStringExtra("open");
        if (path != null && web != null && !server().isEmpty()) web.loadUrl(server() + path);
    }

    /** Called by the server's mobile page (only inside this app). */
    private class Bridge {
        @JavascriptInterface
        public void setToken(String token) {
            if (token == null || token.isEmpty() || token.equals(prefs.getString("token", ""))) return;
            prefs.edit().putString("token", token).apply();
            SyncJob.schedule(MainActivity.this);
            SyncJob.runNow(MainActivity.this);
            runOnUiThread(() -> {
                NoticeService.start(MainActivity.this);
                askBatteryFree();
            });
        }

        @JavascriptInterface
        public boolean notificationsAllowed() {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            boolean ok = nm == null || nm.areNotificationsEnabled();
            if (ok && Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = nm.getNotificationChannel(SyncJob.CH_NOTICE);
                ok = ch == null || ch.getImportance() != NotificationManager.IMPORTANCE_NONE;
            }
            return ok;
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            runOnUiThread(() -> {
                if (Build.VERSION.SDK_INT >= 33 && !has(Manifest.permission.POST_NOTIFICATIONS)
                        && shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                    requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
                    return;
                }
                Intent i = Build.VERSION.SDK_INT >= 26
                        ? new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName())
                        : new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName()));
                try {
                    startActivity(i);
                } catch (Exception e) {
                    startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
                }
            });
        }

        @JavascriptInterface
        public boolean batteryFree() {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return Build.VERSION.SDK_INT < 23 || pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
        }

        @JavascriptInterface
        public void openBatterySettings() {
            runOnUiThread(() -> {
                prefs.edit().putBoolean("asked_battery", false).apply();
                askBatteryFree();
            });
        }

        @JavascriptInterface
        public void refreshNotices() {             // a notice was read in the app: update the home-screen widget
            SyncJob.runNow(MainActivity.this);
        }

        @JavascriptInterface
        public void trackingChanged(boolean on) {
            prefs.edit().putBoolean("tracking", on).apply();
            if (on) runOnUiThread(MainActivity.this::askBackgroundLocation);
        }
    }

    /** Phones put apps to sleep to save battery - then notices would only come when the app is opened. */
    private void askBatteryFree() {
        if (Build.VERSION.SDK_INT < 23 || prefs.getBoolean("asked_battery", false)) return;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;
        prefs.edit().putBoolean("asked_battery", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Get notices at once")
                .setMessage("So that notices from the management pop up even when LAILA Punch is closed, "
                        + "allow it to run in the background (choose \"Allow\" on the next screen). "
                        + "It uses very little battery.")
                .setPositiveButton("Continue", (d, w) -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                        } catch (Exception ignored) {
                        }
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    /** HR switched on location sharing: Android needs "Allow all the time" to send it while the app is closed. */
    private void askBackgroundLocation() {
        if (Build.VERSION.SDK_INT < 29 || askedBackground || has(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) return;
        askedBackground = true;
        new AlertDialog.Builder(this)
                .setTitle("Location sharing")
                .setMessage("HR has switched on location sharing for you during work hours. To send it while the app "
                        + "is closed, Android needs location access \"Allow all the time\" for LAILA Punch.\n\n"
                        + "Outside work hours nothing is stored.")
                .setPositiveButton("Continue", (d, w) -> {
                    if (Build.VERSION.SDK_INT == 29) {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG);
                    } else if (has(Manifest.permission.ACCESS_FINE_LOCATION)) {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG);
                    } else {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERMS);
                        askedBackground = false;
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
    }

    private String server() {
        return prefs.getString("server", "");
    }

    // ------------------------------------------------------------------ permissions
    private void askPermissions() {
        String[] need = Build.VERSION.SDK_INT >= 33
                ? new String[]{Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.POST_NOTIFICATIONS}
                : new String[]{Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION};
        boolean missing = false;
        for (String p : need) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing = true;
        }
        if (missing) requestPermissions(need, REQ_PERMS);
    }

    private boolean has(String perm) {
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_PERMS && prefs.getBoolean("tracking", false) && has(Manifest.permission.ACCESS_FINE_LOCATION))
            askBackgroundLocation();
        if (geoCallback != null) {
            geoCallback.invoke(geoOrigin, has(Manifest.permission.ACCESS_FINE_LOCATION)
                    || has(Manifest.permission.ACCESS_COARSE_LOCATION), false);
            geoCallback = null;
        }
        if (pendingRequest != null) {
            if (has(Manifest.permission.CAMERA)) {
                pendingRequest.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            } else {
                pendingRequest.deny();
            }
            pendingRequest = null;
        }
    }

    // ------------------------------------------------------------------ setup screen
    private static String normalise(String raw) {
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (s.endsWith("/m")) s = s.substring(0, s.length() - 2);
        if (s.isEmpty()) return "";
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            String host = s.contains(":") ? s.substring(0, s.indexOf(':')) : s;
            boolean ip = host.matches("\\d{1,3}(\\.\\d{1,3}){3}");
            if (s.endsWith(":8585")) {                // the office PC address: phones use the secure port
                s = host + ":8443";
            } else if (ip && !s.contains(":")) {
                s = s + ":8443";
            }
            s = "https://" + s;
        }
        return s;
    }

    private void showSetup(String error) {
        int pad = dp(20);
        ScrollView scroll = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, pad);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(box);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.lg_logo);
        box.addView(logo, new LinearLayout.LayoutParams(dp(96), dp(96)));

        TextView title = new TextView(this);
        title.setText("LAILA Punch");
        title.setTextSize(24);
        title.setTextColor(Color.parseColor("#E8332F"));
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, dp(8), 0, dp(4));
        box.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Mobile attendance for LAILA GROUP.\n\nType the address of the payroll server - ask HR / IT. "
                + "Examples:\n• 192.168.9.20  (in the office Wi-Fi)\n• 119.148.7.150:8443  (from anywhere)");
        hint.setTextSize(15);
        hint.setPadding(0, dp(8), 0, dp(12));
        box.addView(hint, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        final EditText addr = new EditText(this);
        addr.setHint("Server address");
        addr.setSingleLine(true);
        addr.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        addr.setText(server());
        box.addView(addr, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        if (error != null) {
            TextView err = new TextView(this);
            err.setText(error);
            err.setTextColor(Color.parseColor("#B3261E"));
            err.setPadding(0, dp(8), 0, 0);
            box.addView(err);
        }

        Button go = new Button(this);
        go.setText("Connect");
        go.setOnClickListener(v -> {
            String s = normalise(addr.getText().toString());
            if (s.isEmpty()) {
                addr.setError("Type the server address");
                return;
            }
            prefs.edit().putString("server", s).apply();
            showWeb();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        box.addView(go, lp);

        ImageView product = new ImageView(this);
        product.setImageResource(R.drawable.sphere_logo);
        product.setAdjustViewBounds(true);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(36);
        box.addView(product, plp);

        TextView credit = new TextView(this);
        credit.setText("LAILA GROUP Payroll · " + CREDIT + "\nVersion " + version());
        credit.setTextSize(12);
        credit.setGravity(Gravity.CENTER);
        credit.setTextColor(Color.parseColor("#666666"));
        box.addView(credit);

        web = null;
        setContentView(scroll);
    }

    private String version() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------------ web page
    private void showWeb() {
        web = new WebView(this);
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setGeolocationEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setUserAgentString(ws.getUserAgentString() + " LailaPunch/" + version());
        web.addJavascriptInterface(new Bridge(), "LailaApp");

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback cb) {
                if (has(Manifest.permission.ACCESS_FINE_LOCATION) || has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                    cb.invoke(origin, true, false);
                } else {
                    geoOrigin = origin;
                    geoCallback = cb;
                    requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_PERMS);
                }
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> {
                    boolean video = false;
                    for (String r : request.getResources()) {
                        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) video = true;
                    }
                    if (!video) {
                        request.deny();
                    } else if (has(Manifest.permission.CAMERA)) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
                    } else {
                        pendingRequest = request;
                        requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_PERMS);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"image/*", "application/pdf"});
                try {
                    startActivityForResult(Intent.createChooser(i, "Document"), REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                X509Certificate leaf = leafOf(error.getCertificate());
                X509Certificate ca = savedCa();
                if (leaf != null && ca != null && signedBy(leaf, ca)) {
                    handler.proceed();
                    return;
                }
                handler.cancel();
                if (leaf != null && !askingTrust) {
                    askingTrust = true;
                    fetchAndTrust(leaf);
                }
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
                if (req.isForMainFrame() && !askingTrust) {
                    showSetup("Cannot reach " + server() + " (" + err.getDescription() + "). Check the address and "
                            + "that you are in the office Wi-Fi or have internet.");
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                String base = Uri.parse(server()).getHost();
                if ("/m/logout".equals(u.getPath())) {        // logged out: no more background notices / location
                    prefs.edit().remove("token").remove("tracking").remove("last_notice").remove("widget").apply();
                    SyncJob.stop(MainActivity.this);
                    NoticeService.stop(MainActivity.this);
                    NoticeWidget.refresh(MainActivity.this);
                }
                if (base != null && base.equalsIgnoreCase(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));    // other links: phone browser
                } catch (Exception ignored) {
                }
                return true;
            }
        });
        web.setDownloadListener((url, ua, disposition, mime, length) -> downloadFile(url, mime));
        setContentView(web);
        String open = getIntent() != null ? getIntent().getStringExtra("open") : null;
        web.loadUrl(server() + (open != null && open.startsWith("/m") ? open : "/m"));
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQ_FILE && fileCallback != null) {
            Uri[] picked = null;
            if (result == RESULT_OK && data != null && data.getData() != null) picked = new Uri[]{data.getData()};
            fileCallback.onReceiveValue(picked);
            fileCallback = null;
        }
    }

    // ------------------------------------------------------------------ the server's own certificate authority
    private static X509Certificate parse(byte[] der) {
        try {
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            return (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(der));
        } catch (Exception e) {
            return null;
        }
    }

    private static X509Certificate leafOf(SslCertificate cert) {
        if (cert == null) return null;
        Bundle b = SslCertificate.saveState(cert);
        byte[] der = b == null ? null : b.getByteArray("x509-certificate");
        return der == null ? null : parse(der);
    }

    private X509Certificate savedCa() {
        String s = prefs.getString("ca", "");
        return s.isEmpty() ? null : parse(Base64.decode(s, Base64.DEFAULT));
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

    private static String fingerprint(X509Certificate c) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(c.getEncoded());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < d.length; i++) {
                if (i > 0) sb.append(':');
                sb.append(String.format("%02X", d[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return "?";
        }
    }

    /** Download the server's authority (plain HTTP on the office port) and ask the user to trust it once. */
    private void fetchAndTrust(final X509Certificate leaf) {
        final Uri u = Uri.parse(server());
        new Thread(() -> {
            X509Certificate ca = null;
            int port = u.getPort() > 0 ? u.getPort() : 443;
            // 1) over the same secure address (works from outside the office: only the HTTPS port is open)
            // 2) the office HTTP port. The authority is only accepted if it really signed the server's
            //    certificate, and the user confirms its fingerprint.
            String[] tries = {"https://" + u.getHost() + ":" + port + "/https/ca.crt",
                    "http://" + u.getHost() + ":8585/https/ca.crt"};
            for (String t : tries) {
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL(t).openConnection();
                    if (c instanceof HttpsURLConnection) {
                        SSLContext ctx = SSLContext.getInstance("TLS");
                        ctx.init(null, new TrustManager[]{acceptAny()}, null);
                        ((HttpsURLConnection) c).setSSLSocketFactory(ctx.getSocketFactory());
                        ((HttpsURLConnection) c).setHostnameVerifier((h, sess) -> true);
                    }
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(8000);
                    if (c.getResponseCode() == 200) {
                        InputStream in = c.getInputStream();
                        ByteArrayOutputStream out = new ByteArrayOutputStream();
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                        in.close();
                        X509Certificate got = parse(out.toByteArray());
                        if (got != null && signedBy(leaf, got)) {
                            ca = got;
                            break;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            final X509Certificate found = ca;
            runOnUiThread(() -> {
                if (found == null) {
                    askingTrust = false;
                    showSetup("The server's certificate is not trusted and its authority could not be downloaded "
                            + "from " + u.getHost() + ". Check the address (e.g. 119.148.7.150:8443) or ask IT.");
                    return;
                }
                new AlertDialog.Builder(this)
                        .setTitle("Trust this payroll server?")
                        .setMessage(found.getSubjectX500Principal().getName() + "\n\nFingerprint:\n" + fingerprint(found)
                                + "\n\nIT can check this fingerprint on the server: ADMIN → HTTPS.")
                        .setCancelable(false)
                        .setPositiveButton("Trust", (d, w) -> {
                            try {
                                prefs.edit().putString("ca", Base64.encodeToString(found.getEncoded(),
                                        Base64.NO_WRAP)).apply();
                            } catch (Exception ignored) {
                            }
                            askingTrust = false;
                            showWeb();
                        })
                        .setNegativeButton("Cancel", (d, w) -> {
                            askingTrust = false;
                            showSetup("Not connected - the server was not trusted.");
                        })
                        .show();
            });
        }).start();
    }

    // ------------------------------------------------------------------ payslip PDF -> Downloads, then open it
    private void downloadFile(final String url, final String mime) {
        if (Build.VERSION.SDK_INT < 29) {
            Toast.makeText(this, "Saving files needs Android 10 or newer - open the payslip on the website",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Toast.makeText(this, "Downloading…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                if (c instanceof HttpsURLConnection) {
                    SSLContext ctx = SSLContext.getInstance("TLS");
                    ctx.init(null, new TrustManager[]{trustManager()}, null);
                    ((HttpsURLConnection) c).setSSLSocketFactory(ctx.getSocketFactory());
                }
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null) c.setRequestProperty("Cookie", cookie);
                c.setConnectTimeout(10000);
                c.setReadTimeout(30000);
                if (c.getResponseCode() != 200) throw new Exception("server answered " + c.getResponseCode());
                String type = c.getContentType() != null ? c.getContentType().split(";")[0] :
                        (mime != null ? mime : "application/pdf");
                String name = Uri.parse(url).getLastPathSegment();
                if (name == null || name.isEmpty()) name = "document.pdf";
                name = "LAILA-" + name;
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, type);
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/LAILA Punch");
                Uri out = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (out == null) throw new Exception("cannot save in Downloads");
                InputStream in = c.getInputStream();
                OutputStream os = getContentResolver().openOutputStream(out);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.close();
                in.close();
                final String saved = name;
                runOnUiThread(() -> {
                    try {
                        Intent i = new Intent(Intent.ACTION_VIEW);
                        i.setDataAndType(out, type);
                        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(i);
                    } catch (Exception e) {
                        Toast.makeText(this, "Saved in Downloads/LAILA Punch: " + saved, Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Exception e) {
                final String why = e.getMessage();
                runOnUiThread(() -> Toast.makeText(this, "Download failed: " + why, Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    /** Only for downloading the server's authority before the user has trusted it (checked afterwards). */
    private static X509TrustManager acceptAny() {
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String auth) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String auth) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
    }

    /** Normal phone trust, plus certificates signed by the payroll server's own authority (after "Trust"). */
    private X509TrustManager trustManager() throws Exception {
        TrustManagerFactory f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        f.init((KeyStore) null);
        final X509TrustManager system = (X509TrustManager) f.getTrustManagers()[0];
        return new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String auth) throws java.security.cert.CertificateException {
                system.checkClientTrusted(chain, auth);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String auth) throws java.security.cert.CertificateException {
                X509Certificate ca = savedCa();
                if (ca != null && chain != null && chain.length > 0 && signedBy(chain[0], ca)) return;
                system.checkServerTrusted(chain, auth);
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return system.getAcceptedIssuers();
            }
        };
    }

    // ------------------------------------------------------------------ menu, back key
    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, 1, 0, "Reload");
        menu.add(0, 2, 0, "Change server");
        menu.add(0, 3, 0, "About");
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        switch (item.getItemId()) {
            case 1:
                if (web != null) web.reload(); else if (!server().isEmpty()) showWeb();
                return true;
            case 2:
                prefs.edit().remove("ca").remove("token").remove("tracking").remove("last_notice").apply();
                SyncJob.stop(this);
                NoticeService.stop(this);
                showSetup(null);
                return true;
            case 3:
                new AlertDialog.Builder(this)
                        .setTitle("LAILA Punch " + version())
                        .setMessage("LAILA GROUP Payroll mobile attendance for LAILA GROUP.\n\nServer: " + server()
                                + "\n\n" + CREDIT)
                        .setPositiveButton("OK", null)
                        .show();
                return true;
        }
        return super.onOptionsItemSelected(item);
    }

    @Override
    public void onBackPressed() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            super.onBackPressed();
        }
    }
}
