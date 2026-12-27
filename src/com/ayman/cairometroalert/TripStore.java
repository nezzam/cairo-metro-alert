package com.ayman.cairometroalert;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Single source of truth for the active trip, shared by MainActivity and
 * TrackingService. All position changes go through synchronized methods that
 * verify the expected position, so a GPS advance in the service and a manual
 * tap in the activity can never double-advance the same station.
 */
public final class TripStore {
    private TripStore() {}

    public static final int SOUND_SPEECH = 0, SOUND_TONE = 1, SOUND_SILENT = 2;

    public static final class Trip {
        public String startEn, destEn;
        public RouteLogic.Route route;
        public int pos, soundMode;
        public long startedMs, updatedMs, lastAdvanceMs, version;
        public boolean active;
        public int destIdx() { return route.path.size() - 1; }
        public boolean arrived() { return pos >= destIdx(); }
    }

    public static final class Alert {
        public final String key, msg;
        public final long[] pattern;
        public final int beeps;
        Alert(String key, String msg, long[] pattern, int beeps) {
            this.key = key; this.msg = msg; this.pattern = pattern; this.beeps = beeps;
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(MetroWidgetProvider.PREFS, Context.MODE_PRIVATE);
    }

    public static synchronized Trip load(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (!p.getBoolean("active", false)) return null;
        String s = p.getString("trip_start_en", null);
        String d = p.getString("trip_dest_en", null);
        if (s == null || d == null) return null;
        RouteLogic.Route r = RouteLogic.findRoute(s, d);
        if (r == null) return null;
        Trip t = new Trip();
        t.active = true; t.startEn = s; t.destEn = d; t.route = r;
        t.pos = p.getInt("trip_pos", 0);
        if (t.pos < 0 || t.pos > t.destIdx()) return null;
        t.soundMode = p.getInt("trip_sound", SOUND_SPEECH);
        t.startedMs = p.getLong("trip_started_ms", 0);
        t.updatedMs = p.getLong("trip_updated_ms", 0);
        t.lastAdvanceMs = p.getLong("last_advance_ms", 0);
        t.version = p.getLong("state_version", 0);
        return t;
    }

    /** Write full trip + widget display state. Caller must hold no lock; synchronized here. */
    public static synchronized void write(Context ctx, String startEn, String destEn,
            RouteLogic.Route route, int pos, int soundMode, long startedMs) {
        writeInternal(ctx, startEn, destEn, route, pos, soundMode, startedMs,
                prefs(ctx).getLong("last_advance_ms", 0));
    }

    private static void writeInternal(Context ctx, String startEn, String destEn,
            RouteLogic.Route route, int pos, int soundMode, long startedMs, long lastAdvanceMs) {
        int destIdx = route.path.size() - 1;
        int remaining = destIdx - pos;
        int transferIdx = nextTransferIndex(route, pos);
        RouteLogic.Leg leg = currentLeg(route, pos);
        boolean arrived = remaining == 0;
        boolean nextIsTransfer = transferIdx == pos + 1;
        SharedPreferences p = prefs(ctx);
        SharedPreferences.Editor e = p.edit();
        e.putBoolean("active", true);
        e.putString("state", tripState(route, pos));
        e.putInt("progress_passed", pos);
        e.putInt("progress_total", destIdx);
        e.putInt("remaining", remaining);
        e.putString("trip_start_en", startEn);
        e.putString("trip_dest_en", destEn);
        e.putInt("trip_pos", pos);
        e.putInt("trip_sound", soundMode);
        e.putLong("trip_started_ms", startedMs);
        e.putLong("trip_updated_ms", System.currentTimeMillis());
        e.putLong("last_advance_ms", lastAdvanceMs);
        e.putLong("state_version", p.getLong("state_version", 0) + 1);
        e.putInt("line", leg.line);
        if (arrived) {
            e.putString("title", "وصلت محطتك");
            e.putString("next", RouteLogic.ar(destEn));
            e.putString("sub", "انزل هنا - رحلة سعيدة");
        } else if (isTransferIndex(route, pos)) {
            RouteLogic.Leg next = legAfterTransfer(route, pos);
            e.putString("title", "محطة التغيير - انزل هنا");
            e.putString("next", RouteLogic.ar(route.path.get(pos)));
            e.putString("sub", next == null ? "" :
                    "انزل وغيّر لخط " + next.line + " اتجاه " + next.directionAr);
        } else {
            e.putString("title", remaining == 1 ? "المحطة الجاية هي محطتك"
                    : nextIsTransfer ? "المحطة الجاية هي محطة التغيير"
                    : remaining == 2 ? "فاضل محطتين على محطتك"
                    : (transferIdx > 0 && transferIdx - pos == 2)
                            ? "فاضل محطتين على محطة التغيير" : "المحطة الجاية");
            e.putString("next", RouteLogic.ar(route.path.get(pos + 1)));
            String sub = "فاضل " + remaining + " محطة - "
                    + RouteLogic.ar(route.path.get(pos)) + " - " + RouteLogic.ar(destEn);
            if (nextIsTransfer) {
                RouteLogic.Leg next = legAfterTransfer(route, transferIdx);
                if (next != null) sub = "انزل وغيّر لخط " + next.line + " اتجاه " + next.directionAr;
            }
            e.putString("sub", sub);
        }
        e.putString("last_trip", RouteLogic.ar(startEn) + " - " + RouteLogic.ar(destEn));
        e.commit();
        MetroWidgetProvider.updateAll(ctx);
    }

    /**
     * Advance one station only if the stored position still equals expectedPos.
     * Returns the new Trip, or null if someone else already advanced / trip over.
     */
    public static synchronized Trip advanceIfCurrent(Context ctx, int expectedPos) {
        Trip t = load(ctx);
        if (t == null || t.pos != expectedPos || t.arrived()) return null;
        long now = System.currentTimeMillis();
        writeInternal(ctx, t.startEn, t.destEn, t.route, t.pos + 1, t.soundMode,
                t.startedMs, now);
        return load(ctx);
    }

    /** Set position (undo) only if stored position still equals expectedPos. */
    public static synchronized Trip setPosIfCurrent(Context ctx, int expectedPos, int newPos) {
        Trip t = load(ctx);
        if (t == null || t.pos != expectedPos) return null;
        if (newPos < 0 || newPos > t.destIdx()) return null;
        // Undo re-arms alerts for stations ahead again.
        prefs(ctx).edit().remove("announced_keys").commit();
        writeInternal(ctx, t.startEn, t.destEn, t.route, newPos, t.soundMode,
                t.startedMs, 0);
        return load(ctx);
    }

    public static synchronized void setSoundMode(Context ctx, int mode) {
        Trip t = load(ctx);
        if (t == null) return;
        prefs(ctx).edit().putInt("trip_sound", mode)
                .putLong("trip_updated_ms", System.currentTimeMillis()).commit();
    }

    public static synchronized void clearAnnounced(Context ctx) {
        prefs(ctx).edit().remove("announced_keys").commit();
    }

    /** True (and records the key) the first time an alert key is claimed. */
    public static synchronized boolean claimAlert(Context ctx, String key) {
        SharedPreferences p = prefs(ctx);
        String raw = p.getString("announced_keys", "");
        for (String k : raw.split(",")) if (k.equals(key)) return false;
        p.edit().putString("announced_keys", raw.isEmpty() ? key : raw + "," + key).commit();
        return true;
    }

    public static synchronized void endTrip(Context ctx, String startEn, String destEn) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        e.putBoolean("active", false);
        e.remove("trip_start_en"); e.remove("trip_dest_en");
        e.remove("trip_pos"); e.remove("trip_sound");
        e.remove("trip_started_ms"); e.remove("trip_updated_ms");
        e.remove("last_advance_ms"); e.remove("announced_keys");
        e.remove("state"); e.remove("progress_passed");
        e.remove("progress_total"); e.remove("remaining");
        if (startEn != null && destEn != null
                && RouteLogic.station(startEn) != null && RouteLogic.station(destEn) != null)
            e.putString("last_trip", RouteLogic.ar(startEn) + " - " + RouteLogic.ar(destEn));
        e.commit();
        MetroWidgetProvider.updateAll(ctx);
    }

    // ---------- route position helpers (shared) ----------
    public static int nextTransferIndex(RouteLogic.Route route, int pos) {
        int idx = 0;
        for (int i = 0; i < route.legs.size() - 1; i++) {
            idx += route.legs.get(i).stops();
            if (idx > pos) return idx;
        }
        return -1;
    }

    public static RouteLogic.Leg legAfterTransfer(RouteLogic.Route route, int transferIdx) {
        int idx = 0;
        for (int i = 0; i < route.legs.size() - 1; i++) {
            idx += route.legs.get(i).stops();
            if (idx == transferIdx) return route.legs.get(i + 1);
        }
        return null;
    }

    public static RouteLogic.Leg currentLeg(RouteLogic.Route route, int pos) {
        int idx = 0;
        for (RouteLogic.Leg leg : route.legs) {
            idx += leg.stops();
            if (pos < idx) return leg;
        }
        return route.legs.get(route.legs.size() - 1);
    }

    public static boolean isTransferIndex(RouteLogic.Route route, int i) {
        int idx = 0;
        for (int k = 0; k < route.legs.size() - 1; k++) {
            idx += route.legs.get(k).stops();
            if (idx == i) return true;
        }
        return false;
    }

    public static String tripState(RouteLogic.Route route, int pos) {
        int remaining = route.path.size() - 1 - pos;
        int transferIdx = nextTransferIndex(route, pos);
        if (remaining == 0) return MetroWidgetProvider.STATE_ARRIVED;
        if (isTransferIndex(route, pos)) return MetroWidgetProvider.STATE_AT_TRANSFER;
        if (transferIdx == pos + 1) return MetroWidgetProvider.STATE_NEXT_TRANSFER;
        if (remaining == 1) return MetroWidgetProvider.STATE_NEXT_DEST;
        if (remaining == 2 || (transferIdx > 0 && transferIdx - pos == 2))
            return MetroWidgetProvider.STATE_WARN2;
        return MetroWidgetProvider.STATE_NORMAL;
    }

    /** Alert due at this position, or null. Same rules as before v1.7. */
    public static Alert alertFor(Trip t) {
        RouteLogic.Route route = t.route;
        int pos = t.pos;
        int destIdx = t.destIdx();
        int remaining = destIdx - pos;
        if (pos == destIdx)
            return new Alert("arrive-dest",
                    "وصلت محطتك " + RouteLogic.ar(t.destEn) + ". انزل هنا، رحلة سعيدة",
                    new long[]{0, 600, 200, 600, 200, 600}, 3);
        int idx = 0;
        for (int i = 0; i < route.legs.size() - 1; i++) {
            idx += route.legs.get(i).stops();
            if (idx == pos) {
                RouteLogic.Leg next = route.legs.get(i + 1);
                return new Alert("transfer-" + idx,
                        "انزل هنا في " + RouteLogic.ar(route.path.get(pos))
                                + " وغيّر لخط " + next.line + " اتجاه " + next.directionAr,
                        new long[]{0, 500, 200, 500}, 3);
            }
        }
        int transferIdx = nextTransferIndex(route, pos);
        if (transferIdx > 0) {
            int toTransfer = transferIdx - pos;
            RouteLogic.Leg next = legAfterTransfer(route, transferIdx);
            if (toTransfer == 2)
                return new Alert("t2-" + transferIdx,
                        "فاضل محطتين على محطة التغيير " + RouteLogic.ar(route.path.get(transferIdx)),
                        new long[]{0, 300}, 1);
            if (toTransfer == 1)
                return new Alert("t1-" + transferIdx,
                        "المحطة الجاية هي محطة التغيير " + RouteLogic.ar(route.path.get(transferIdx))
                                + "، استعد تنزل وتغيّر لخط "
                                + (next == null ? "" : next.line + " اتجاه " + next.directionAr),
                        new long[]{0, 400, 150, 400}, 2);
            return null;
        }
        if (remaining == 2)
            return new Alert("d2", "فاضل محطتين على محطتك " + RouteLogic.ar(t.destEn),
                    new long[]{0, 300}, 1);
        if (remaining == 1)
            return new Alert("d1",
                    "المحطة الجاية هي محطتك " + RouteLogic.ar(t.destEn) + "، استعد تنزل",
                    new long[]{0, 400, 150, 400}, 2);
        return null;
    }
}
