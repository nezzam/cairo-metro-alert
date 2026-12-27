package com.ayman.cairometroalert;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground service (location type) that owns GPS tracking while a trip is
 * active, so the widget, notification and voice alerts keep updating with the
 * screen off, the app backgrounded, or another app in front. Fully offline.
 *
 * Trip state lives in TripStore/SharedPreferences; this service only advances
 * via TripStore.advanceIfCurrent, so manual taps in MainActivity cannot
 * double-advance. Stops itself on arrival or when the trip ends.
 */
public class TrackingService extends Service implements LocationListener,
        SharedPreferences.OnSharedPreferenceChangeListener {
    public static final String ACTION_START = "com.ayman.cairometroalert.START_TRACKING";
    public static final String ACTION_STOP = "com.ayman.cairometroalert.STOP_TRACKING";
    public static final String ACTION_REFRESH = "com.ayman.cairometroalert.REFRESH_TRACKING";
    private static final String CHANNEL_ID = "metro_tracking";
    private static final int NOTIF_ID = 1001;
    private static final long DEBOUNCE_MS = 20000;
    private static final float ADVANCE_RADIUS_M = 400f;

    private LocationManager locationManager;
    private Alerter alerter;
    private PowerManager.WakeLock wakeLock;
    private boolean foreground;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable delayedStop = this::stopTracking;

    /** Start (or refresh) the service. Safe to call repeatedly. */
    public static void start(Context ctx) {
        // A location-type FGS cannot start without location permission
        // (Android 14+); manual advance in the app remains the fallback.
        if (!hasLocationPermission(ctx)) return;
        Intent i = new Intent(ctx, TrackingService.class).setAction(ACTION_START);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (Exception ignored) {
            // e.g. background-start restrictions; activity start will retry.
        }
    }

    public static void stop(Context ctx) {
        try { ctx.stopService(new Intent(ctx, TrackingService.class)); }
        catch (Exception ignored) {}
    }

    public static boolean hasLocationPermission(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED
                || ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onCreate() {
        super.onCreate();
        alerter = new Alerter(this);
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        getSharedPreferences(MetroWidgetProvider.PREFS, MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(this);
        createChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopTracking();
            return START_NOT_STICKY;
        }
        TripStore.Trip trip = TripStore.load(this);
        if (trip == null || trip.arrived()) {
            // Nothing to track. If we were started as a foreground service we
            // must still call startForeground before stopping (API 26+ rule).
            if (!foreground) promoteToForeground(trip);
            stopTracking();
            return START_NOT_STICKY;
        }
        if (!promoteToForeground(trip)) {
            // No location permission: a location-type FGS cannot start on
            // Android 14+. Manual advance in the app still works.
            stopSelf();
            return START_NOT_STICKY;
        }
        startGps();
        acquireWakeLock();
        updateNotification(trip);
        return START_STICKY;
    }

    private boolean promoteToForeground(TripStore.Trip trip) {
        if (foreground) return true;
        if (!hasLocationPermission(this)) return false;
        try {
            Notification n = buildNotification(trip);
            if (Build.VERSION.SDK_INT >= 29)
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
            else
                startForeground(NOTIF_ID, n);
            foreground = true;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void scheduleStopAfterAlert() {
        handler.removeCallbacks(delayedStop);
        handler.postDelayed(delayedStop, 8000);
    }

    private void stopTracking() {
        handler.removeCallbacks(delayedStop);
        stopGps();
        releaseWakeLock();
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
        }
        stopSelf();
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(delayedStop);
        getSharedPreferences(MetroWidgetProvider.PREFS, MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(this);
        stopGps();
        releaseWakeLock();
        if (alerter != null) alerter.shutdown();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // ---------- GPS ----------
    private void startGps() {
        if (locationManager == null) return;
        try {
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER))
                locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER, 3000, 20, this);
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                locationManager.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER, 3000, 20, this);
        } catch (SecurityException ignored) {}
    }

    private void stopGps() {
        if (locationManager != null) {
            try { locationManager.removeUpdates(this); } catch (Exception ignored) {}
        }
    }

    @Override public void onLocationChanged(Location loc) {
        TripStore.Trip trip = TripStore.load(this);
        if (trip == null || trip.arrived()) { stopTracking(); return; }
        if (System.currentTimeMillis() - trip.lastAdvanceMs < DEBOUNCE_MS) return;
        RouteLogic.Station next = RouteLogic.station(trip.route.path.get(trip.pos + 1));
        if (next == null || !next.hasCoords()) return;
        float[] dist = new float[1];
        Location.distanceBetween(loc.getLatitude(), loc.getLongitude(),
                next.lat, next.lon, dist);
        if (dist[0] <= ADVANCE_RADIUS_M
                && (!loc.hasAccuracy() || loc.getAccuracy() <= 500)) {
            TripStore.Trip advanced = TripStore.advanceIfCurrent(this, trip.pos);
            if (advanced != null) {
                alerter.fireDueAlert(advanced);
                updateNotification(advanced);
                if (advanced.arrived()) scheduleStopAfterAlert();
            }
        }
    }

    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}
    @Override public void onStatusChanged(String p, int s, Bundle b) {}

    // ---------- state sync (manual advance/undo/sound/end from activity) ----------
    @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (key == null) return;
        if (!key.equals("trip_pos") && !key.equals("active")
                && !key.equals("state") && !key.equals("trip_sound")) return;
        TripStore.Trip trip = TripStore.load(this);
        if (trip == null) { if (foreground) stopTracking(); return; }
        if (foreground) updateNotification(trip);
        if (trip.arrived() && foreground) {
            // Arrival alert is fired by whoever advanced; stop after it plays.
            scheduleStopAfterAlert();
        } else {
            handler.removeCallbacks(delayedStop); // undo after arrival
        }
    }

    // ---------- notification ----------
    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                "تتبع رحلة المترو", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("المحطة الجاية والتقدم أثناء رحلة المترو");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(TripStore.Trip trip) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_metro)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (trip == null) {
            b.setContentTitle("تنبيه المترو").setContentText("مفيش رحلة شغالة");
            return b.build();
        }
        SharedPreferences p = getSharedPreferences(MetroWidgetProvider.PREFS, MODE_PRIVATE);
        String title = p.getString("title", "المحطة الجاية");
        String next = p.getString("next", "");
        String sub = p.getString("sub", "");
        int remaining = trip.destIdx() - trip.pos;
        b.setContentTitle(title + ": " + next)
                .setContentText(sub + " - عديت " + trip.pos + " من " + trip.destIdx()
                        + " محطة، فاضل " + remaining)
                .setProgress(trip.destIdx(), trip.pos, false);
        return b.build();
    }

    private void updateNotification(TripStore.Trip trip) {
        if (!foreground) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        try { nm.notify(NOTIF_ID, buildNotification(trip)); }
        catch (Exception ignored) {}
    }

    // ---------- wake lock ----------
    private void acquireWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                    "cairometroalert:tracking");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire(6L * 60 * 60 * 1000); // trip expiry bound
        } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); }
        catch (Exception ignored) {}
        wakeLock = null;
    }
}
