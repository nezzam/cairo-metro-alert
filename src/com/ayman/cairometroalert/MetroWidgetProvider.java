package com.ayman.cairometroalert;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.os.Build;
import android.view.View;
import android.widget.RemoteViews;

/**
 * Light home-screen widget with trip progress + state colors.
 * State is shared via SharedPreferences; fully offline.
 * RemoteViews-safe views only (no plain View).
 *
 * Color scheme (strip + title + progress bar; widget stays light):
 *   normal (>2 to destination/transfer) : line color (blue/red/green)
 *   warn2  (2 stations to dest/transfer): amber/orange
 *   next_dest (next station is yours)   : red
 *   next_transfer / at_transfer         : purple (distinct from red)
 *   arrived                             : green
 *   idle                                : navy
 */
public class MetroWidgetProvider extends AppWidgetProvider {
    public static final String PREFS = "trip_state";

    public static final String STATE_NORMAL = "normal";
    public static final String STATE_WARN2 = "warn2";
    public static final String STATE_NEXT_DEST = "next_dest";
    public static final String STATE_NEXT_TRANSFER = "next_transfer";
    public static final String STATE_AT_TRANSFER = "at_transfer";
    public static final String STATE_ARRIVED = "arrived";

    public static final int NAVY = Color.rgb(13, 43, 69);
    public static final int AMBER = Color.rgb(217, 119, 6);    // #D97706
    public static final int RED = Color.rgb(179, 38, 30);      // #B3261E
    public static final int PURPLE = Color.rgb(123, 31, 162);  // #7B1FA2
    public static final int GREEN = Color.rgb(19, 121, 91);    // #13795B

    @Override public void onUpdate(Context ctx, AppWidgetManager mgr, int[] ids) {
        boolean small = this instanceof MetroWidgetSmallProvider;
        for (int id : ids) mgr.updateAppWidget(id, buildViews(ctx, small));
    }

    public static void updateAll(Context ctx) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(ctx);
        for (Class<?> cls : new Class<?>[]{MetroWidgetProvider.class, MetroWidgetSmallProvider.class}) {
            int[] ids = mgr.getAppWidgetIds(new ComponentName(ctx, cls));
            for (int id : ids)
                mgr.updateAppWidget(id, buildViews(ctx, cls == MetroWidgetSmallProvider.class));
        }
    }

    static RemoteViews buildViews(Context ctx, boolean small) {
        SharedPreferences p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        RemoteViews v = new RemoteViews(ctx.getPackageName(),
                small ? R.layout.widget_metro_small : R.layout.widget_metro);
        boolean active = p.getBoolean("active", false);
        int line = p.getInt("line", 1);
        String state = active ? p.getString("state", STATE_NORMAL) : "idle";
        int color = stateColor(state, line);
        v.setInt(R.id.widget_strip, "setBackgroundColor", color);
        v.setTextColor(R.id.widget_title, color);

        int passed = p.getInt("progress_passed", 0);
        int total = p.getInt("progress_total", 0);
        if (active && total > 0) {
            v.setViewVisibility(R.id.widget_progress, View.VISIBLE);
            v.setViewVisibility(R.id.widget_progress_text, View.VISIBLE);
            v.setProgressBar(R.id.widget_progress, total, Math.min(passed, total), false);
            v.setTextViewText(R.id.widget_progress_text,
                    "عديت " + passed + " من " + total + " محطة");
            v.setTextColor(R.id.widget_progress_text, color);
            if (Build.VERSION.SDK_INT >= 31) {
                v.setColorStateList(R.id.widget_progress, "setProgressTintList",
                        ColorStateList.valueOf(color));
                v.setColorStateList(R.id.widget_progress, "setProgressBackgroundTintList",
                        ColorStateList.valueOf(Color.rgb(227, 230, 234)));
            }
        } else {
            v.setViewVisibility(R.id.widget_progress, View.GONE);
            v.setViewVisibility(R.id.widget_progress_text, View.GONE);
        }

        if (active) {
            v.setTextViewText(R.id.widget_title, p.getString("title", "المحطة الجاية"));
            v.setTextViewText(R.id.widget_big, p.getString("next", ""));
            v.setTextViewText(R.id.widget_sub, p.getString("sub", ""));
        } else {
            v.setTextViewText(R.id.widget_title, "تنبيه المترو");
            v.setTextViewText(R.id.widget_big, "رحلة جديدة");
            String last = p.getString("last_trip", "");
            v.setTextViewText(R.id.widget_sub,
                    last.isEmpty() ? "دوس لبدء رحلة" : "آخر رحلة: " + last);
        }
        Intent open = new Intent(ctx, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        v.setOnClickPendingIntent(R.id.widget_root, pi);
        return v;
    }

    public static int stateColor(String state, int line) {
        if (STATE_WARN2.equals(state)) return AMBER;
        if (STATE_NEXT_DEST.equals(state)) return RED;
        if (STATE_NEXT_TRANSFER.equals(state) || STATE_AT_TRANSFER.equals(state)) return PURPLE;
        if (STATE_ARRIVED.equals(state)) return GREEN;
        if (STATE_NORMAL.equals(state)) return lineColor(line);
        return NAVY; // idle
    }

    public static int lineColor(int line) {
        switch (line) {
            case 2: return Color.rgb(179, 38, 30);   // red
            case 3: return Color.rgb(19, 121, 91);   // green
            default: return Color.rgb(23, 92, 211);  // blue
        }
    }
}
