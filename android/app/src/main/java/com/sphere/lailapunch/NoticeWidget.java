package com.sphere.lailapunch;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.RemoteViews;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Home-screen widget: the latest notices from the management, always visible on the phone's home screen.
 * Filled from the last background sync (about every 15 minutes) and every time the app is opened.
 */
public class NoticeWidget extends AppWidgetProvider {
    private static final int[] ROW = {R.id.row0, R.id.row1, R.id.row2};
    private static final int[] TITLE = {R.id.title0, R.id.title1, R.id.title2};
    private static final int[] META = {R.id.meta0, R.id.meta1, R.id.meta2};

    @Override
    public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        draw(ctx, mgr, ids);
        SyncJob.runNow(ctx);                      // fetch fresh notices; the job redraws the widget
    }

    @Override
    public void onEnabled(Context ctx) {
        SyncJob.runNow(ctx);
    }

    /** Redraw every placed widget from the saved notices (called after each sync). */
    static void refresh(Context ctx) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
        int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, NoticeWidget.class));
        if (ids != null && ids.length > 0) draw(ctx, mgr, ids);
    }

    private static PendingIntent open(Context ctx, String path, int code) {
        Intent i = new Intent(ctx, MainActivity.class).putExtra("open", path)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(ctx, code, i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void draw(Context ctx, AppWidgetManager mgr, int[] ids) {
        SharedPreferences p = ctx.getSharedPreferences(SyncJob.PREFS, Context.MODE_PRIVATE);
        RemoteViews v = new RemoteViews(ctx.getPackageName(), R.layout.widget_notices);
        v.setOnClickPendingIntent(R.id.head, open(ctx, "/m?tab=notices", 7000));
        v.setOnClickPendingIntent(R.id.empty, open(ctx, "/m?tab=notices", 7001));
        int shown = 0, unread = 0;
        String updated = "";
        try {
            JSONObject w = new JSONObject(p.getString("widget", "{}"));
            unread = w.optInt("unread");
            updated = w.optString("updated");
            JSONArray list = w.optJSONArray("notices");
            for (int i = 0; list != null && i < list.length() && shown < ROW.length; i++) {
                JSONObject n = list.optJSONObject(i);
                if (n == null) continue;
                boolean isNew = !n.optBoolean("read");
                String pri = n.optString("priority");
                String meta = ("URGENT".equals(pri) ? "🔴 URGENT · " : "IMPORTANT".equals(pri) ? "🟠 IMPORTANT · " : "")
                        + (isNew ? "NEW · " : "") + day(n.optString("at"));
                v.setTextViewText(META[shown], meta);
                v.setTextViewText(TITLE[shown], n.optString("title"));
                v.setInt(ROW[shown], "setBackgroundResource", isNew ? R.drawable.widget_row_new : R.drawable.widget_row);
                v.setViewVisibility(ROW[shown], View.VISIBLE);
                v.setOnClickPendingIntent(ROW[shown], open(ctx, "/m/notice/" + n.optInt("id"), 7100 + n.optInt("id")));
                shown++;
            }
        } catch (Exception ignored) {
        }
        for (int i = shown; i < ROW.length; i++) v.setViewVisibility(ROW[i], View.GONE);
        boolean loggedIn = !p.getString("token", "").isEmpty();
        v.setViewVisibility(R.id.empty, shown == 0 ? View.VISIBLE : View.GONE);
        v.setTextViewText(R.id.empty, loggedIn ? "No notice right now." : "Open LAILA Punch and log in to see notices.");
        v.setViewVisibility(R.id.badge, unread > 0 ? View.VISIBLE : View.GONE);
        v.setTextViewText(R.id.badge, unread > 9 ? "9+" : String.valueOf(unread));
        v.setTextViewText(R.id.updated, updated.isEmpty() ? "" : "updated " + updated);
        mgr.updateAppWidget(ids, v);
    }

    /** "2026-12-23T09:30" -> "23 Dec" */
    private static String day(String iso) {
        try {
            String[] m = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
            return Integer.parseInt(iso.substring(8, 10)) + " " + m[Integer.parseInt(iso.substring(5, 7)) - 1];
        } catch (Exception e) {
            return "";
        }
    }
}
