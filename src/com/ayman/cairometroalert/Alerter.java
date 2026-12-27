package com.ayman.cairometroalert;

import android.content.Context;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;

import java.util.Locale;

/** Speech / tone / vibration alerts, shared by activity and tracking service. */
public final class Alerter {
    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextToSpeech tts;
    private boolean ttsReady;
    private ToneGenerator toneGen;

    public Alerter(Context ctx) {
        this.ctx = ctx.getApplicationContext();
        tts = new TextToSpeech(this.ctx, status -> {
            if (status == TextToSpeech.SUCCESS && tts != null) {
                int r = tts.setLanguage(new Locale("ar"));
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA
                        && r != TextToSpeech.LANG_NOT_SUPPORTED;
            }
        });
        try { toneGen = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100); }
        catch (Exception ignored) { toneGen = null; }
    }

    /** Announce per sound mode; vibration pattern applied when non-null. */
    public void announce(String msg, int beeps, int soundMode, long[] pattern) {
        if (soundMode == TripStore.SOUND_SPEECH) {
            if (ttsReady && tts != null)
                tts.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "metro-alert");
            else playBeeps(beeps); // no Arabic voice: fall back to tone
        } else if (soundMode == TripStore.SOUND_TONE) {
            playBeeps(beeps);
        }
        // SOUND_SILENT: vibration + banner/notification only
        if (pattern != null) vibrate(pattern);
    }

    /** Fire the alert due at this trip position, once per alert key. */
    public void fireDueAlert(TripStore.Trip trip) {
        if (trip == null) return;
        TripStore.Alert a = TripStore.alertFor(trip);
        if (a == null) return;
        if (!TripStore.claimAlert(ctx, a.key)) return;
        announce(a.msg, a.beeps, trip.soundMode, a.pattern);
    }

    private void playBeeps(int count) {
        if (toneGen == null) return;
        for (int i = 0; i < count; i++) {
            handler.postDelayed(() -> {
                try { toneGen.startTone(ToneGenerator.TONE_PROP_BEEP, 350); }
                catch (Exception ignored) {}
            }, i * 500L);
        }
    }

    private void vibrate(long[] pattern) {
        try {
            Vibrator vib = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (vib != null) {
                if (Build.VERSION.SDK_INT >= 26)
                    vib.vibrate(VibrationEffect.createWaveform(pattern, -1));
                else vib.vibrate(pattern, -1);
            }
        } catch (Exception ignored) {}
    }

    public void shutdown() {
        if (tts != null) { tts.stop(); tts.shutdown(); tts = null; }
        if (toneGen != null) { toneGen.release(); toneGen = null; }
    }
}
