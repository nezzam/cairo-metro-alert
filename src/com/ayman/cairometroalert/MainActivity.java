package com.ayman.cairometroalert;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.PowerManager;
import android.provider.Settings;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.*;

import java.text.SimpleDateFormat;
import java.util.*;

/**
 * Cairo Metro station alert, v1.7 light merged design + background tracking service.
 * Fully offline: embedded data, no INTERNET permission, GPS via LocationManager.
 * Sound mode defaults to speech at the start of EVERY trip.
 */
public class MainActivity extends Activity implements LocationListener {
    // colors
    private static final int NAVY = Color.rgb(13, 43, 69);
    private static final int INK = Color.rgb(23, 32, 42);
    private static final int MUTED = Color.rgb(85, 96, 106);
    private static final int BG = Color.rgb(247, 247, 245);
    private static final int CARD_BORDER = Color.rgb(221, 225, 230);
    private static final int ALERT_BG = Color.rgb(255, 243, 191);
    private static final int ALERT_BORDER = Color.rgb(245, 197, 24);
    private static final int CALM_BG = Color.rgb(238, 244, 255);
    private static final int RED = Color.rgb(179, 38, 30);
    private static final int GREEN = Color.rgb(19, 121, 91);

    // sound modes
    private static final int SOUND_SPEECH = 0, SOUND_TONE = 1, SOUND_SILENT = 2;
    private int soundMode = SOUND_SPEECH;
    private final Button[] soundBtns = new Button[3];

    private final List<String> displayNames = new ArrayList<>();
    private final Map<String, String> displayToEn = new HashMap<>();
    private AutoCompleteTextView startInput, destInput;
    private TextView summaryView, nearestNote;
    private Button starBtn;
    private LinearLayout favSection;
    private LinearLayout permCardContainer;
    private static final String FAV_PREFS = "favorites";
    private boolean locatingNearest;
    private final Runnable nearestTimeout = () -> {
        if (!locatingNearest) return;
        Location last = bestLastKnown();
        if (last != null) applyNearestStation(last);
        else {
            locatingNearest = false;
            stopGps();
            if (nearestNote != null) nearestNote.setText(
                    "معرفتش أحدد موقعك دلوقتي. اتأكد إن اللوكيشن شغال وحاول تاني، أو اختار المحطة يدوي.");
        }
    };
    private RouteLogic.Route route;
    private String startEn, destEn;

    private int pos;
    private boolean tracking;
    private long tripStartedMs;
    private static final long TRIP_EXPIRY_MS = 6L * 60 * 60 * 1000; // forgotten trip ends after 6h
    private TextView routeSummaryView, alertTitleView, alertBigView, alertSubView;
    private TextView chipArrival, chipDuration, chipFare;
    private LinearLayout timelineView, alertCard;
    private ProgressBar tripProgress;
    private TextView tripProgressText;
    private View lineStrip;
    private Button advanceBtn;
    private Alerter alerter;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private LocationManager locationManager;
    private final SharedPreferences.OnSharedPreferenceChangeListener tripSyncListener =
            (prefs, key) -> {
                if (key != null && (key.equals("trip_pos") || key.equals("active")
                        || key.equals("state") || key.equals("trip_sound")))
                    handler.post(this::syncFromStore);
            };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        for (RouteLogic.Station s : RouteLogic.allStations()) {
            StringBuilder lines = new StringBuilder();
            for (int l : RouteLogic.linesOf(s.en)) {
                if (lines.length() > 0) lines.append(" و");
                lines.append(l);
            }
            String disp = s.ar + " (خط " + lines + ")";
            displayNames.add(disp);
            displayToEn.put(disp, s.en);
            displayToEn.put(s.ar, s.en);
        }
        Collections.sort(displayNames);
        alerter = new Alerter(this);
        getSharedPreferences(MetroWidgetProvider.PREFS, MODE_PRIVATE)
                .registerOnSharedPreferenceChangeListener(tripSyncListener);
        if (!restoreSavedTrip()) showPlanScreen();
    }

    /**
     * If an active trip was saved (app closed mid-trip), restore the tracking
     * screen exactly where he was. Ended/expired/corrupt state reconciles the
     * widget back to idle. Returns true if a trip was restored.
     */
    private boolean restoreSavedTrip() {
        SharedPreferences p = getSharedPreferences(MetroWidgetProvider.PREFS, MODE_PRIVATE);
        if (!p.getBoolean("active", false)) {
            MetroWidgetProvider.updateAll(this); // reconcile widget to idle
            return false;
        }
        String s = p.getString("trip_start_en", null);
        String d = p.getString("trip_dest_en", null);
        long updated = p.getLong("trip_updated_ms", 0);
        long started = p.getLong("trip_started_ms", updated);
        boolean expired = System.currentTimeMillis() - Math.max(updated, started) > TRIP_EXPIRY_MS;
        RouteLogic.Route r = (s == null || d == null) ? null : RouteLogic.findRoute(s, d);
        int savedPos = p.getInt("trip_pos", 0);
        boolean arrivedSaved = MetroWidgetProvider.STATE_ARRIVED.equals(p.getString("state", ""));
        if (expired || r == null || savedPos < 0 || savedPos > r.path.size() - 1
                || (savedPos == r.path.size() - 1 && !arrivedSaved)) {
            // ended, forgotten (>6h), or unreadable: clear and idle the widget
            if (s != null && d != null && RouteLogic.station(s) != null
                    && RouteLogic.station(d) != null) {
                startEn = s; destEn = d;
            }
            endTripState();
            return false;
        }
        startEn = s; destEn = d; route = r; pos = savedPos;
        soundMode = p.getInt("trip_sound", SOUND_SPEECH);
        tripStartedMs = started;
        showTrackScreen(true);
        return true;
    }

    // ---------- UI helpers ----------
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (stroke != 0) g.setStroke(dp(1), stroke);
        return g;
    }

    private TextView text(String s, float size, boolean bold, int color) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int topMarginDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(topMarginDp);
        return p;
    }

    private Button primaryButton(String label, int fill) {
        Button b = new Button(this);
        b.setText(label); b.setTextSize(20); b.setTextColor(Color.WHITE);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(rounded(fill, 0, 14));
        b.setAllCaps(false);
        return b;
    }

    private LinearLayout header(String title) {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.VERTICAL);
        TextView t = text(title, 24, true, Color.WHITE);
        t.setPadding(dp(18), dp(14), dp(18), dp(14));
        h.setBackgroundColor(NAVY);
        h.addView(t);
        return h;
    }

    private LinearLayout screenRoot() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        root.setBackgroundColor(BG);
        return root;
    }

    private LinearLayout body() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(dp(16), dp(12), dp(16), dp(16));
        b.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        return b;
    }

    private AutoCompleteTextView stationInput(String hint) {
        AutoCompleteTextView v = new AutoCompleteTextView(this);
        v.setHint(hint); v.setTextSize(19); v.setThreshold(1);
        v.setTextColor(INK);
        v.setBackground(rounded(Color.WHITE, CARD_BORDER, 12));
        v.setPadding(dp(14), dp(12), dp(14), dp(12));
        v.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_dropdown_item_1line, displayNames));
        return v;
    }

    // ---------- Plan screen ----------
    private void showPlanScreen() {
        if (tracking) endTripState();
        tracking = false;
        locatingNearest = false;
        handler.removeCallbacks(nearestTimeout);
        stopGps();
        LinearLayout root = screenRoot();
        root.addView(planHeader());
        LinearLayout body = body();
        favSection = new LinearLayout(this);
        favSection.setOrientation(LinearLayout.VERTICAL);
        favSection.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        body.addView(favSection);
        permCardContainer = new LinearLayout(this);
        permCardContainer.setOrientation(LinearLayout.VERTICAL);
        body.addView(permCardContainer);
        body.addView(text("اختار محطة الركوب ومحطة النزول. التطبيق هيحسب المسار والتذكرة والوقت، وينبهك قبل محطتك ومحطة التغيير. بيشتغل من غير نت خالص.", 15, false, MUTED));

        // Boarding + destination stacked close together in one card,
        // with a small round swap button on the side overlapping the divider.
        FrameLayout stationCard = new FrameLayout(this);
        stationCard.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        stationCard.setBackground(rounded(Color.WHITE, CARD_BORDER, 16));

        LinearLayout stationStack = new LinearLayout(this);
        stationStack.setOrientation(LinearLayout.VERTICAL);
        stationStack.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        // extra right padding leaves a gutter for the swap button (RTL start side)
        stationStack.setPadding(dp(12), dp(10), dp(48), dp(10));

        stationStack.addView(text("هركب من", 14, true, MUTED));
        LinearLayout startRow = new LinearLayout(this);
        startRow.setOrientation(LinearLayout.HORIZONTAL);
        startRow.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        startRow.setGravity(Gravity.CENTER_VERTICAL);
        startInput = stationInput("اكتب اسم محطة الركوب");
        startRow.addView(startInput, new LinearLayout.LayoutParams(0, -2, 1f));
        Button locate = new Button(this);
        locate.setText("⌖"); // target glyph, no emoji
        locate.setTextSize(26); locate.setTextColor(NAVY); locate.setAllCaps(false);
        locate.setContentDescription("أقرب محطة ليا");
        locate.setBackground(rounded(CALM_BG, CARD_BORDER, 12));
        locate.setPadding(0, 0, 0, 0);
        locate.setOnClickListener(v -> findNearestStation());
        LinearLayout.LayoutParams locateLp = new LinearLayout.LayoutParams(dp(50), dp(50));
        locateLp.setMarginStart(dp(8));
        startRow.addView(locate, locateLp);
        stationStack.addView(startRow, lp(-1, -2, 4));

        nearestNote = text("", 14, false, GREEN);
        nearestNote.setVisibility(View.GONE);
        stationStack.addView(nearestNote, lp(-1, -2, 6));

        View divider = new View(this);
        divider.setBackgroundColor(CARD_BORDER);
        stationStack.addView(divider, lp(-1, dp(1), 10));

        stationStack.addView(text("هنزل في", 14, true, MUTED), lp(-1, -2, 10));
        destInput = stationInput("اكتب اسم محطة النزول");
        stationStack.addView(destInput, lp(-1, -2, 4));
        TextWatcher starWatcher = new StarWatcher(this);
        startInput.addTextChangedListener(starWatcher);
        destInput.addTextChangedListener(starWatcher);

        stationCard.addView(stationStack,
                new FrameLayout.LayoutParams(-1, -2));

        Button swap = new Button(this);
        swap.setText("⇅"); // up/down swap arrows, no emoji
        swap.setTextSize(22); swap.setTextColor(NAVY); swap.setAllCaps(false);
        swap.setContentDescription("تبديل محطة الركوب والنزول");
        swap.setBackground(rounded(Color.WHITE, CARD_BORDER, 23));
        swap.setPadding(0, 0, 0, 0);
        swap.setOnClickListener(v -> {
            CharSequence a = startInput.getText();
            startInput.setText(destInput.getText()); destInput.setText(a);
            route = null;
            summaryView.setText("المسار وسعر التذكرة والوقت هيظهروا هنا.");
        });
        FrameLayout.LayoutParams swapLp = new FrameLayout.LayoutParams(
                dp(46), dp(46), Gravity.CENTER_VERTICAL | Gravity.RIGHT);
        swapLp.rightMargin = dp(10);
        stationCard.addView(swap, swapLp);

        body.addView(stationCard, lp(-1, -2, 16));

        Button calc = primaryButton("احسب المسار والتذكرة", MetroWidgetProvider.lineColor(1));
        calc.setOnClickListener(v -> calculate());
        body.addView(calc, lp(-1, dp(56), 18));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(Color.WHITE, CARD_BORDER, 16));
        card.setPadding(dp(16), dp(12), dp(16), dp(12));
        summaryView = text("المسار وسعر التذكرة والوقت هيظهروا هنا.", 16, false, INK);
        card.addView(summaryView);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(card);
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        scrollLp.topMargin = dp(16);
        body.addView(scroll, scrollLp);

        Button start = primaryButton("ابدأ التتبع والتنبيه", NAVY);
        start.setTextSize(21);
        start.setOnClickListener(v -> {
            if (route == null) calculate();
            if (route == null) return;
            if (missingPermissions().isEmpty()) { showTrackScreen(); return; }
            StringBuilder msg = new StringBuilder(
                    "في صلاحيات ناقصة، والويدجت والتتبع في الخلفية محتاجينها:\n");
            for (String[] m : missingPermissions()) msg.append("\n- ").append(m[1]);
            msg.append("\n\nفعّلها من الكارت اللي فوق بأزرار «فعّل من الإعدادات»، "
                    + "أو ابدأ على أي حال واستخدم زرار «عديت محطة» يدوي.");
            new AlertDialog.Builder(this)
                    .setTitle("صلاحيات ناقصة")
                    .setMessage(msg.toString())
                    .setPositiveButton("ابدأ على أي حال", (d, w) -> showTrackScreen())
                    .setNegativeButton("فعّل الصلاحيات", null)
                    .show();
        });
        body.addView(start, lp(-1, dp(62), 14));

        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);
        refreshFavorites();
        refreshPermissionsCard();
        updateStar();
    }

    // ---------- favorites ----------
    /** Named class (not anonymous): the bundled D8 crashes on anonymous TextWatcher. */
    private static class StarWatcher implements TextWatcher {
        private final MainActivity activity;
        StarWatcher(MainActivity activity) { this.activity = activity; }
        @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
        @Override public void onTextChanged(CharSequence c, int a, int b, int d) { activity.updateStar(); }
        @Override public void afterTextChanged(Editable e) {}
    }

    private LinearLayout planHeader() {
        LinearLayout h = new LinearLayout(this);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
        h.setGravity(Gravity.CENTER_VERTICAL);
        h.setBackgroundColor(NAVY);
        h.setPadding(dp(18), dp(8), dp(12), dp(8));
        TextView t = text("تنبيه المترو", 24, true, Color.WHITE);
        h.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        starBtn = new Button(this);
        starBtn.setText("☆"); // empty star glyph, no emoji
        starBtn.setTextSize(30); starBtn.setTextColor(Color.WHITE); starBtn.setAllCaps(false);
        starBtn.setContentDescription("حفظ المشوار في المفضلة");
        starBtn.setBackground(rounded(Color.TRANSPARENT, 0, 12));
        starBtn.setPadding(0, 0, 0, 0);
        starBtn.setOnClickListener(v -> toggleFavorite());
        h.addView(starBtn, new LinearLayout.LayoutParams(dp(52), dp(52)));
        return h;
    }

    /** Favorites as [startEn, destEn] pairs, in saved order, no duplicates. */
    private List<String[]> loadFavorites() {
        List<String[]> out = new ArrayList<>();
        String raw = getSharedPreferences(FAV_PREFS, MODE_PRIVATE).getString("favs", "");
        if (raw == null || raw.isEmpty()) return out;
        for (String line : raw.split("\n")) {
            String[] parts = line.split("\\|", -1);
            if (parts.length == 2 && RouteLogic.station(parts[0]) != null
                    && RouteLogic.station(parts[1]) != null
                    && !parts[0].equals(parts[1])) out.add(parts);
        }
        return out;
    }

    private void saveFavorites(List<String[]> favs) {
        StringBuilder sb = new StringBuilder();
        for (String[] f : favs) {
            if (sb.length() > 0) sb.append("\n");
            sb.append(f[0]).append("|").append(f[1]);
        }
        getSharedPreferences(FAV_PREFS, MODE_PRIVATE).edit()
                .putString("favs", sb.toString()).apply();
    }

    private boolean isFavorite(String a, String b) {
        for (String[] f : loadFavorites())
            if (f[0].equals(a) && f[1].equals(b)) return true;
        return false;
    }

    /** Filled star when the current valid pair is already a favorite. */
    private void updateStar() {
        if (starBtn == null || startInput == null || destInput == null) return;
        String a = resolve(startInput), b = resolve(destInput);
        boolean fav = a != null && b != null && !a.equals(b) && isFavorite(a, b);
        starBtn.setText(fav ? "★" : "☆");
        starBtn.setTextColor(fav ? ALERT_BORDER : Color.WHITE);
        starBtn.setContentDescription(fav ? "إزالة المشوار من المفضلة" : "حفظ المشوار في المفضلة");
    }

    private void toggleFavorite() {
        String a = resolve(startInput), b = resolve(destInput);
        if (a == null || b == null || a.equals(b)) {
            Toast.makeText(this, "اختار محطة الركوب والنزول الأول عشان تحفظ المشوار في المفضلة",
                    Toast.LENGTH_LONG).show();
            return;
        }
        List<String[]> favs = loadFavorites();
        boolean removed = false;
        for (Iterator<String[]> it = favs.iterator(); it.hasNext();) {
            String[] f = it.next();
            if (f[0].equals(a) && f[1].equals(b)) { it.remove(); removed = true; }
        }
        if (!removed) favs.add(new String[]{a, b});
        saveFavorites(favs);
        refreshFavorites();
        updateStar();
        Toast.makeText(this, removed ? "اتشال المشوار من المفضلة" : "اتحفظ المشوار في المفضلة",
                Toast.LENGTH_SHORT).show();
    }

    private void refreshFavorites() {
        if (favSection == null) return;
        favSection.removeAllViews();
        List<String[]> favs = loadFavorites();
        if (favs.isEmpty()) { favSection.setVisibility(View.GONE); return; }
        favSection.setVisibility(View.VISIBLE);
        favSection.addView(text("المفضلة", 16, true, INK));
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        for (final String[] f : favs) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(rounded(Color.WHITE, CARD_BORDER, 14));
            row.setPadding(dp(14), dp(10), dp(8), dp(10));

            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(text("من " + RouteLogic.ar(f[0]) + " إلى " + RouteLogic.ar(f[1]),
                    17, true, INK));
            RouteLogic.Route r = RouteLogic.findRoute(f[0], f[1]);
            if (r != null) texts.addView(text(r.stops() + " محطة - التذكرة "
                    + RouteLogic.fareEgp(r.stops()) + " جنيه"
                    + (r.transfers() > 0 ? " - تغيير " + r.transfers() : ""),
                    14, false, MUTED));
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));

            Button del = new Button(this);
            del.setText("×");
            del.setTextSize(22); del.setTextColor(MUTED); del.setAllCaps(false);
            del.setContentDescription("حذف المشوار من المفضلة");
            del.setBackground(rounded(Color.TRANSPARENT, 0, 12));
            del.setPadding(0, 0, 0, 0);
            del.setOnClickListener(v -> new AlertDialog.Builder(this)
                    .setMessage("تحذف مشوار " + RouteLogic.ar(f[0]) + " - "
                            + RouteLogic.ar(f[1]) + " من المفضلة؟")
                    .setPositiveButton("حذف", (dlg, which) -> {
                        List<String[]> cur = loadFavorites();
                        for (Iterator<String[]> it = cur.iterator(); it.hasNext();) {
                            String[] c = it.next();
                            if (c[0].equals(f[0]) && c[1].equals(f[1])) it.remove();
                        }
                        saveFavorites(cur);
                        refreshFavorites();
                        updateStar();
                    })
                    .setNegativeButton("إلغاء", null)
                    .show());
            LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(dp(44), dp(44));
            delLp.setMarginStart(dp(10));
            row.addView(del, delLp);

            row.setOnClickListener(v -> {
                startInput.setText(displayName(f[0]));
                destInput.setText(displayName(f[1]));
                route = null;
                calculate();
                updateStar();
            });
            list.addView(row, lp(-1, -2, 8));
        }
        if (favs.size() > 3) {
            ScrollView scroll = new ScrollView(this);
            scroll.addView(list);
            favSection.addView(scroll, new LinearLayout.LayoutParams(-1, dp(210)));
        } else {
            favSection.addView(list);
        }
        favSection.addView(text("دوس على مشوار عشان يتحسب على طول، والنجمة فوق لحفظ مشوار جديد.",
                13, false, MUTED), lp(-1, -2, 6));
        // spacer before the intro/station card
        View spacer = new View(this);
        favSection.addView(spacer, new LinearLayout.LayoutParams(-1, dp(12)));
    }

    // ---------- nearest station (location button) ----------
    private void nearestMsg(String msg, int color) {
        if (nearestNote == null) return;
        nearestNote.setText(msg);
        nearestNote.setTextColor(color);
        nearestNote.setVisibility(View.VISIBLE);
    }

    private void findNearestStation() {
        if (Build.VERSION.SDK_INT >= 23
                && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
            nearestMsg("محتاج صلاحية الموقع عشان أجيب أقرب محطة ليك.", MUTED);
            requestPermissions(new String[]{
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION}, 2);
            return;
        }
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean anyProvider = false;
        try {
            anyProvider = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception ignored) {}
        if (!anyProvider) {
            nearestMsg("اللوكيشن مقفول على الموبايل. شغّله وحاول تاني، أو اختار المحطة يدوي.", RED);
            return;
        }
        Location last = bestLastKnown();
        if (last != null && System.currentTimeMillis() - last.getTime() < 120000) {
            applyNearestStation(last);
            return;
        }
        locatingNearest = true;
        nearestMsg("جاري تحديد موقعك...", MUTED);
        startGps();
        handler.removeCallbacks(nearestTimeout);
        handler.postDelayed(nearestTimeout, 20000);
    }

    private Location bestLastKnown() {
        if (locationManager == null)
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        Location best = null;
        String[] providers = {LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};
        for (String p : providers) {
            try {
                Location l = locationManager.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            } catch (Exception ignored) {}
        }
        return best;
    }

    private String displayName(String en) {
        StringBuilder lines = new StringBuilder();
        for (int l : RouteLogic.linesOf(en)) {
            if (lines.length() > 0) lines.append(" و");
            lines.append(l);
        }
        return RouteLogic.ar(en) + " (خط " + lines + ")";
    }

    private void applyNearestStation(Location loc) {
        locatingNearest = false;
        handler.removeCallbacks(nearestTimeout);
        stopGps();
        RouteLogic.Station nearest = null;
        float nearestDist = Float.MAX_VALUE;
        float[] dist = new float[1];
        for (RouteLogic.Station s : RouteLogic.allStations()) {
            if (!s.hasCoords()) continue;
            Location.distanceBetween(loc.getLatitude(), loc.getLongitude(), s.lat, s.lon, dist);
            if (dist[0] < nearestDist) { nearestDist = dist[0]; nearest = s; }
        }
        if (nearest == null) {
            nearestMsg("معرفتش أحدد أقرب محطة. اختار المحطة يدوي.", RED);
            return;
        }
        startInput.setText(displayName(nearest.en));
        startInput.setSelection(startInput.getText().length());
        route = null;
        summaryView.setText("المسار وسعر التذكرة والوقت هيظهروا هنا.");
        String distTxt = nearestDist < 1000
                ? "حوالي " + Math.round(nearestDist / 10f) * 10 + " متر"
                : "حوالي " + String.format(Locale.US, "%.1f", nearestDist / 1000f) + " كم";
        if (nearestDist > 2000)
            nearestMsg("أقرب محطة ليك بعيدة شوية: " + nearest.ar + " (" + distTxt
                    + ")، حطيتها محطة ركوب وتقدر تغيّرها.", RED);
        else
            nearestMsg("أقرب محطة ليك: " + nearest.ar + " (" + distTxt + ")", GREEN);
    }

    private String resolve(AutoCompleteTextView input) {
        String txt = input.getText().toString().trim();
        if (displayToEn.containsKey(txt)) return displayToEn.get(txt);
        String found = null;
        for (RouteLogic.Station s : RouteLogic.allStations()) {
            if (!txt.isEmpty() && s.ar.contains(txt)) {
                if (found != null) return null;
                found = s.en;
            }
        }
        return found;
    }

    private void calculate() {
        startEn = resolve(startInput);
        destEn = resolve(destInput);
        if (startEn == null || destEn == null) {
            summaryView.setText("اختار المحطتين من القائمة عشان الاسم يكون مضبوط.");
            route = null; return;
        }
        if (startEn.equals(destEn)) {
            summaryView.setText("محطة الركوب هي نفسها محطة النزول.");
            route = null; return;
        }
        route = RouteLogic.findRoute(startEn, destEn);
        if (route == null) { summaryView.setText("مفيش مسار."); return; }
        int[] time = RouteLogic.timeRangeMinutes(route.stops(), route.transfers());
        StringBuilder sb = new StringBuilder();
        sb.append("التذكرة: ").append(RouteLogic.fareEgp(route.stops())).append(" جنيه")
          .append("  •  ").append(route.stops()).append(" محطة")
          .append("\nالوقت المتوقع: ").append(time[0]).append("-").append(time[1])
          .append(" دقيقة (تقدير)");
        for (int i = 0; i < route.legs.size(); i++) {
            RouteLogic.Leg leg = route.legs.get(i);
            sb.append("\n\nخط ").append(leg.line)
              .append(" اتجاه ").append(leg.directionAr)
              .append(": من ").append(RouteLogic.ar(leg.stations.get(0)))
              .append(" إلى ").append(RouteLogic.ar(leg.stations.get(leg.stations.size() - 1)))
              .append(" (").append(leg.stops()).append(" محطة)");
            if (i < route.legs.size() - 1) {
                RouteLogic.Leg next = route.legs.get(i + 1);
                sb.append("\nغيّر في ").append(RouteLogic.ar(leg.stations.get(leg.stations.size() - 1)))
                  .append(" لخط ").append(next.line).append(" اتجاه ").append(next.directionAr);
            }
        }
        sb.append("\n\nالمحطات: ");
        for (int i = 0; i < route.path.size(); i++) {
            if (i > 0) sb.append(" - ");
            sb.append(RouteLogic.ar(route.path.get(i)));
        }
        summaryView.setText(sb.toString());
    }

    // ---------- Tracking screen (merged light design) ----------
    private void showTrackScreen() { showTrackScreen(false); }

    private void showTrackScreen(boolean restored) {
        tracking = true;
        if (!restored) {
            pos = 0;
            soundMode = SOUND_SPEECH; // default every new trip: speech
            tripStartedMs = System.currentTimeMillis();
        }
        if (!restored) TripStore.clearAnnounced(this);

        LinearLayout root = screenRoot();
        root.addView(header("تنبيه المترو"));
        lineStrip = new View(this);
        root.addView(lineStrip, new LinearLayout.LayoutParams(-1, dp(5)));

        LinearLayout body = body();
        permCardContainer = new LinearLayout(this);
        permCardContainer.setOrientation(LinearLayout.VERTICAL);
        body.addView(permCardContainer);
        routeSummaryView = text("", 16, false, MUTED);
        body.addView(routeSummaryView);

        alertCard = new LinearLayout(this);
        alertCard.setOrientation(LinearLayout.VERTICAL);
        alertCard.setPadding(dp(18), dp(14), dp(18), dp(14));
        alertTitleView = text("", 18, true, Color.rgb(122, 91, 0));
        alertBigView = text("", 36, true, INK);
        alertSubView = text("", 16, false, MUTED);
        alertCard.addView(alertTitleView);
        alertCard.addView(alertBigView);
        alertCard.addView(alertSubView);
        body.addView(alertCard, lp(-1, -2, 10));

        tripProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        tripProgress.setMax(1);
        tripProgress.setProgress(0);
        body.addView(tripProgress, lp(-1, dp(8), 12));
        tripProgressText = text("", 14, false, MUTED);
        body.addView(tripProgressText, lp(-1, -2, 4));

        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chipArrival = chip(chips, "الوصول");
        chipDuration = chip(chips, "الوقت");
        chipFare = chip(chips, "التذكرة");
        body.addView(chips, lp(-1, -2, 12));

        body.addView(text("خط السير", 16, true, INK), lp(-1, -2, 14));
        timelineView = new LinearLayout(this);
        timelineView.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(timelineView);
        LinearLayout.LayoutParams timelineLp = new LinearLayout.LayoutParams(-1, 0, 1f);
        timelineLp.topMargin = dp(4);
        body.addView(scroll, timelineLp);

        body.addView(soundSegmented(), lp(-1, dp(52), 10));

        advanceBtn = primaryButton("عديت محطة", NAVY);
        advanceBtn.setTextSize(24);
        advanceBtn.setOnClickListener(v -> advance(true));
        body.addView(advanceBtn, lp(-1, dp(68), 12));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button undo = new Button(this);
        undo.setText("رجوع"); undo.setTextSize(17); undo.setTextColor(NAVY); undo.setAllCaps(false);
        undo.setBackground(rounded(Color.WHITE, CARD_BORDER, 12));
        undo.setOnClickListener(v -> {
            if (pos <= 0) return;
            TripStore.Trip t = TripStore.setPosIfCurrent(this, pos, pos - 1);
            if (t == null) { syncFromStore(); return; }
            pos = t.pos;
            updateTrackUi();
            TrackingService.start(this); // in case undo followed arrival
        });
        Button stop = new Button(this);
        stop.setText("إنهاء الرحلة"); stop.setTextSize(17); stop.setTextColor(RED); stop.setAllCaps(false);
        stop.setBackground(rounded(Color.WHITE, CARD_BORDER, 12));
        stop.setOnClickListener(v -> showPlanScreen());
        LinearLayout.LayoutParams undoLp = new LinearLayout.LayoutParams(0, dp(50), 1f);
        undoLp.setMarginEnd(dp(8));
        row.addView(undo, undoLp);
        row.addView(stop, new LinearLayout.LayoutParams(0, dp(50), 1f));
        body.addView(row, lp(-1, -2, 10));

        root.addView(body, new LinearLayout.LayoutParams(-1, 0, 1f));
        setContentView(root);
        refreshSoundButtons();
        refreshPermissionsCard();
        updateTrackUi(); // persist state first so the service can read it
        requestPermissionsAndStartService();
        if (!restored) {
            RouteLogic.Leg first = route.legs.get(0);
            alerter.announce("اركب خط " + first.line + " اتجاه " + first.directionAr
                    + "، وهننبهك قبل محطتك", 1, soundMode, null);
        }
    }

    private TextView chip(LinearLayout parent, String label) {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setBackground(rounded(Color.WHITE, CARD_BORDER, 14));
        c.setPadding(dp(12), dp(8), dp(12), dp(8));
        c.addView(text(label, 13, false, MUTED));
        TextView value = text("", 19, true, INK);
        c.addView(value);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, -2, 1f);
        p.setMarginEnd(dp(8));
        parent.addView(c, p);
        return value;
    }

    private LinearLayout soundSegmented() {
        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setBackground(rounded(Color.WHITE, CARD_BORDER, 14));
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        String[] labels = {"كلام", "صوت تنبيه", "صامت"};
        for (int i = 0; i < 3; i++) {
            final int mode = i;
            Button b = new Button(this);
            b.setText(labels[i]); b.setTextSize(16); b.setAllCaps(false);
            b.setOnClickListener(v -> {
                soundMode = mode; refreshSoundButtons();
                if (tracking && route != null) TripStore.setSoundMode(this, mode);
            });
            soundBtns[i] = b;
            seg.addView(b, new LinearLayout.LayoutParams(0, -1, 1f));
        }
        return seg;
    }

    private void refreshSoundButtons() {
        for (int i = 0; i < 3; i++) {
            if (soundBtns[i] == null) continue;
            boolean on = i == soundMode;
            soundBtns[i].setBackground(on ? rounded(NAVY, 0, 11) : rounded(Color.WHITE, 0, 11));
            soundBtns[i].setTextColor(on ? Color.WHITE : MUTED);
            soundBtns[i].setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    // ---------- permissions + background tracking service ----------
    private void requestPermissionsAndStartService() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED)
            needed.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!needed.isEmpty())
            requestPermissions(needed.toArray(new String[0]), 1);
        // Start now too: if location is already granted the service runs while
        // the notification prompt is answered; if not, it stops itself and
        // onRequestPermissionsResult starts it after a grant.
        TrackingService.start(this);
    }
    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        boolean granted = false;
        for (int r : results) if (r == PackageManager.PERMISSION_GRANTED) granted = true;
        if (code == 3 || code == 4) {
            refreshPermissionsCard();
            if (tracking && TrackingService.hasLocationPermission(this))
                TrackingService.start(this);
        } else if (code == 1) {
            if (TrackingService.hasLocationPermission(this)) TrackingService.start(this);
            else Toast.makeText(this,
                    "من غير صلاحية الموقع التتبع التلقائي والويدجت مش هيتحدثوا في الخلفية، واستخدم زرار «عديت محطة»",
                    Toast.LENGTH_LONG).show();
        } else if (code == 2) {
            if (granted) findNearestStation();
            else nearestMsg("من غير صلاحية الموقع مش هقدر أجيب أقرب محطة. اختارها يدوي، أو اسمح بالصلاحية وحاول تاني.", RED);
        }
    }
    /** Activity GPS is only for the nearest-station button; trip GPS is the service's. */
    private void startGps() {
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER))
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 5000, 50, this);
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000, 50, this);
        } catch (SecurityException ignored) { }
    }
    private void stopGps() {
        if (locationManager != null) {
            try { locationManager.removeUpdates(this); } catch (Exception ignored) {}
        }
    }
    @Override public void onLocationChanged(Location loc) {
        if (locatingNearest) applyNearestStation(loc);
    }
    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}
    @Override public void onStatusChanged(String p, int s, Bundle b) {}

    /** Reflect service-side advances (GPS) in the open tracking screen. */
    private void syncFromStore() {
        if (!tracking || route == null) return;
        TripStore.Trip t = TripStore.load(this);
        if (t == null) {
            tracking = false;
            showPlanScreen();
            return;
        }
        if (t.pos != pos || t.soundMode != soundMode) {
            pos = t.pos;
            soundMode = t.soundMode;
            refreshSoundButtons();
            updateTrackUi();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        syncFromStore();
        refreshPermissionsCard(); // banner disappears once enabled in Settings
        if (tracking && TrackingService.hasLocationPermission(this))
            TrackingService.start(this);
    }

    // ---------- permissions card ----------
    /** Missing items as [key, title, why]. Empty when everything is enabled. */
    private List<String[]> missingPermissions() {
        List<String[]> out = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED)
            out.add(new String[]{"location", "الموقع الدقيق",
                    "عشان التطبيق يعرف إنك قربت من المحطة ويقدّم الويدجت لوحده في الخلفية"});
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        boolean gpsOn = false;
        try {
            gpsOn = lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception ignored) {}
        if (!gpsOn)
            out.add(new String[]{"gps", "خدمة الموقع (GPS) مقفولة",
                    "من غيرها مفيش تتبع تلقائي أثناء الحركة"});
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED)
            out.add(new String[]{"notifications", "الإشعارات",
                    "عشان إشعار التتبع يظهر فيه المحطة الجاية والتقدم وانت برا التطبيق"});
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null && !pm.isIgnoringBatteryOptimizations(getPackageName()))
                out.add(new String[]{"battery", "تحسين البطارية",
                        "لو شغال على التطبيق، أندرويد ممكن يوقف التتبع في الخلفية والويدجت يعلّق"});
        } catch (Exception ignored) {}
        return out;
    }

    private void refreshPermissionsCard() {
        if (permCardContainer == null) return;
        permCardContainer.removeAllViews();
        List<String[]> missing = missingPermissions();
        if (missing.isEmpty()) { permCardContainer.setVisibility(View.GONE); return; }
        permCardContainer.setVisibility(View.VISIBLE);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(rounded(Color.rgb(255, 244, 224),
                MetroWidgetProvider.AMBER, 16));
        card.setPadding(dp(14), dp(10), dp(14), dp(10));
        card.addView(text("صلاحيات محتاجها التتبع في الخلفية والويدجت", 16, true, INK));
        for (final String[] m : missing) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.addView(text(m[1], 15, true, INK));
            texts.addView(text(m[2], 13, false, MUTED));
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
            Button btn = new Button(this);
            btn.setText("location".equals(m[0]) || "notifications".equals(m[0])
                    ? "اسمح" : "فعّل من الإعدادات");
            btn.setTextSize(14); btn.setTextColor(Color.WHITE); btn.setAllCaps(false);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setBackground(rounded(NAVY, 0, 10));
            btn.setOnClickListener(v -> fixPermission(m[0]));
            LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(-2, dp(44));
            btnLp.setMarginStart(dp(10));
            row.addView(btn, btnLp);
            card.addView(row, lp(-1, -2, 8));
        }
        permCardContainer.addView(card, lp(-1, -2, 0));
        View spacer = new View(this);
        permCardContainer.addView(spacer, new LinearLayout.LayoutParams(-1, dp(12)));
    }

    private boolean askedBefore(String key) {
        return getSharedPreferences("perm_asked", MODE_PRIVATE).getBoolean(key, false);
    }
    private void markAsked(String key) {
        getSharedPreferences("perm_asked", MODE_PRIVATE).edit()
                .putBoolean(key, true).apply();
    }

    /** One tap straight to the right place: runtime prompt, or the exact Settings screen. */
    private void fixPermission(String key) {
        try {
            switch (key) {
                case "location":
                    if (!askedBefore("location")
                            || shouldShowRequestPermissionRationale(
                                    Manifest.permission.ACCESS_FINE_LOCATION)) {
                        markAsked("location");
                        requestPermissions(new String[]{
                                Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION}, 3);
                    } else {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:" + getPackageName())));
                    }
                    break;
                case "gps":
                    startActivity(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS));
                    break;
                case "notifications":
                    if (Build.VERSION.SDK_INT >= 33 && (!askedBefore("notifications")
                            || shouldShowRequestPermissionRationale(
                                    Manifest.permission.POST_NOTIFICATIONS))) {
                        markAsked("notifications");
                        requestPermissions(new String[]{
                                Manifest.permission.POST_NOTIFICATIONS}, 4);
                    } else if (Build.VERSION.SDK_INT >= 26) {
                        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
                        startActivity(i);
                    }
                    break;
                case "battery":
                    try {
                        startActivity(new Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + getPackageName())));
                    } catch (Exception e) {
                        startActivity(new Intent(
                                Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                    }
                    break;
            }
        } catch (Exception e) {
            Toast.makeText(this, "معرفتش أفتح الإعدادات، افتحها يدوي من إعدادات الموبايل",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void advance(boolean manual) {
        if (pos + 1 >= route.path.size()) return;
        TripStore.Trip t = TripStore.advanceIfCurrent(this, pos);
        if (t == null) { syncFromStore(); return; } // service already advanced
        pos = t.pos;
        updateTrackUi();
        alerter.fireDueAlert(t);
    }

    // ---------- route position helpers ----------
    private int nextTransferIndex() { return TripStore.nextTransferIndex(route, pos); }
    private RouteLogic.Leg legAfterTransfer(int transferIdx) {
        return TripStore.legAfterTransfer(route, transferIdx);
    }
    private RouteLogic.Leg currentLeg() { return TripStore.currentLeg(route, pos); }
    private int remainingTransfers() {
        int n = 0, idx = 0;
        for (int i = 0; i < route.legs.size() - 1; i++) {
            idx += route.legs.get(i).stops();
            if (idx > pos) n++;
        }
        return n;
    }
    private boolean isTransferIndex(int i) { return TripStore.isTransferIndex(route, i); }

    // ---------- tracking UI ----------
    private void updateTrackUi() {
        int destIdx = route.path.size() - 1;
        int remaining = destIdx - pos;
        int transferIdx = nextTransferIndex();
        RouteLogic.Leg leg = currentLeg();
        String state = tripState(remaining == 0, transferIdx, remaining);
        int stateColor = MetroWidgetProvider.stateColor(state, leg.line);
        lineStrip.setBackgroundColor(stateColor);
        routeSummaryView.setText(RouteLogic.ar(route.path.get(pos)) + " - " + RouteLogic.ar(destEn)
                + "  •  خط " + leg.line + " اتجاه " + leg.directionAr);

        boolean arrived = remaining == 0;
        boolean nextIsDest = remaining == 1;
        boolean nextIsTransfer = transferIdx == pos + 1;
        boolean atTransfer = isTransferIndex(pos) && !arrived;
        if (arrived) {
            alertCard.setBackground(rounded(Color.rgb(230, 244, 234), GREEN, 18));
            alertTitleView.setText("وصلت محطتك");
            alertTitleView.setTextColor(GREEN);
            alertBigView.setText(RouteLogic.ar(destEn));
            alertSubView.setText("انزل هنا، رحلة سعيدة");
        } else if (atTransfer) {
            RouteLogic.Leg next = legAfterTransfer(pos);
            alertCard.setBackground(rounded(Color.rgb(243, 232, 253),
                    MetroWidgetProvider.PURPLE, 18));
            alertTitleView.setText("محطة التغيير - انزل هنا");
            alertTitleView.setTextColor(MetroWidgetProvider.PURPLE);
            alertBigView.setText(RouteLogic.ar(route.path.get(pos)));
            alertSubView.setText(next == null ? "" :
                    "غيّر لخط " + next.line + " اتجاه " + next.directionAr
                    + " - فاضل " + remaining + " محطة على " + RouteLogic.ar(destEn));
        } else {
            int cardBg = nextIsDest ? Color.rgb(253, 236, 234)
                    : nextIsTransfer ? Color.rgb(243, 232, 253)
                    : MetroWidgetProvider.STATE_WARN2.equals(state)
                            ? Color.rgb(255, 244, 224) : CALM_BG;
            alertCard.setBackground(rounded(cardBg, stateColor, 18));
            alertTitleView.setText(nextIsDest ? "المحطة الجاية هي محطتك"
                    : nextIsTransfer ? "المحطة الجاية هي محطة التغيير" : "المحطة الجاية");
            alertTitleView.setTextColor(stateColor);
            alertBigView.setText(RouteLogic.ar(route.path.get(pos + 1)));
            String sub = "فاضل " + remaining + " محطة على " + RouteLogic.ar(destEn);
            if (nextIsTransfer) {
                RouteLogic.Leg next = legAfterTransfer(transferIdx);
                if (next != null) sub += " - هتغيّر لخط " + next.line + " اتجاه " + next.directionAr;
            } else if (transferIdx > 0) {
                sub += " - التغيير بعد " + (transferIdx - pos) + " محطة في "
                        + RouteLogic.ar(route.path.get(transferIdx));
            }
            if (nextIsDest || nextIsTransfer) sub = "استعد تنزل - " + sub;
            alertSubView.setText(sub);
        }

        int[] remTime = RouteLogic.timeRangeMinutes(remaining, remainingTransfers());
        long etaMs = System.currentTimeMillis() + ((remTime[0] + remTime[1]) / 2) * 60000L;
        chipArrival.setText(arrived ? "وصلت"
                : new SimpleDateFormat("h:mm", Locale.getDefault()).format(new Date(etaMs)));
        chipDuration.setText(remTime[0] + "-" + remTime[1] + " د");
        chipFare.setText(RouteLogic.fareEgp(route.stops()) + " جنيه");

        tripProgress.setMax(Math.max(1, destIdx));
        tripProgress.setProgress(pos);
        tripProgress.setProgressTintList(ColorStateList.valueOf(stateColor));
        tripProgress.setProgressBackgroundTintList(
                ColorStateList.valueOf(Color.rgb(227, 230, 234)));
        tripProgressText.setText("عديت " + pos + " من " + destIdx + " محطة"
                + (arrived ? " - وصلت" : " - فاضل " + remaining + " محطة"));
        tripProgressText.setTextColor(stateColor);

        buildTimeline(destIdx);
        advanceBtn.setEnabled(!arrived);
        saveWidgetState(arrived, nextIsTransfer, transferIdx, leg);
    }

    private void buildTimeline(int destIdx) {
        timelineView.removeAllViews();
        int from = Math.max(0, pos - 3);
        int to = Math.min(destIdx, pos + 1);
        for (int i = from; i <= to; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(8), dp(7), dp(8), dp(7));
            if (i == pos) row.setBackground(rounded(ALERT_BG, 0, 10));

            TextView dot = text(i < pos || i == pos ? "●" : "○", 15, true,
                    MetroWidgetProvider.lineColor(currentLeg().line));
            dot.setPadding(dp(6), 0, dp(10), 0);
            row.addView(dot);

            String label = RouteLogic.ar(route.path.get(i));
            int color = INK; boolean bold = false;
            if (i < pos) color = Color.rgb(153, 160, 168);
            if (i == pos) { label += " - إنت هنا"; bold = true; }
            if (i == pos + 1 && i == destIdx) { label += " - انزل هنا"; color = RED; bold = true; }
            else if (i == pos + 1 && isTransferIndex(i)) { label += " - غيّر هنا"; color = RED; bold = true; }
            else if (isTransferIndex(i)) label += " - محطة تغيير";
            row.addView(text(label, 17, bold, color));
            timelineView.addView(row);
        }
        if (to < destIdx) {
            TextView more = text("وبعدها " + (destIdx - to) + " محطة لحد " + RouteLogic.ar(destEn),
                    14, false, MUTED);
            more.setPadding(dp(14), dp(6), 0, 0);
            timelineView.addView(more);
        }
        TextView hint = text("التتبع شغال في الخلفية والويدجت بيتحدث لوحده. لو الـ GPS مش شغال تحت الأرض، دوس «عديت محطة» كل ما القطر يعدي محطة.",
                13, false, MUTED);
        hint.setPadding(dp(8), dp(10), 0, 0);
        timelineView.addView(hint);
    }

    // ---------- widget + persisted trip state ----------
    private String tripState(boolean arrived, int transferIdx, int remaining) {
        return TripStore.tripState(route, pos);
    }

    private void saveWidgetState(boolean arrived, boolean nextIsTransfer, int transferIdx,
                                 RouteLogic.Leg leg) {
        TripStore.write(this, startEn, destEn, route, pos, soundMode, tripStartedMs);
    }

    private void endTripState() {
        TrackingService.stop(this);
        TripStore.endTrip(this, startEn, destEn);
    }

    @Override protected void onDestroy() {
        handler.removeCallbacks(nearestTimeout);
        stopGps();
        getSharedPreferences(MetroWidgetProvider.PREFS, MODE_PRIVATE)
                .unregisterOnSharedPreferenceChangeListener(tripSyncListener);
        if (alerter != null) alerter.shutdown();
        // TrackingService keeps running in the background during a trip.
        super.onDestroy();
    }
}
