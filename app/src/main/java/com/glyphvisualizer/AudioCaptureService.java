package com.glyphvisualizer;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import com.nothing.ketchum.Common;
import com.nothing.ketchum.GlyphException;
import com.nothing.ketchum.GlyphFrame;
import com.nothing.ketchum.GlyphManager;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class AudioCaptureService extends Service {

    private static final String TAG = "GlyphViz:Service";

    // ── Notification ───────────────────────────────────────────────────────
    private static final String CHANNEL_ID = "glyph_viz_channel";
    private static final int    NOTIF_ID   = 1;

    // ── Audio ──────────────────────────────────────────────────────────────
    private static final int   SAMPLE_RATE = 44100;
    private static final int   FFT_SIZE    = 4096;   // ~10.77 Hz/bin
    private static final int   HOP_SIZE    = 256;    // hop every ~6ms → ~170fps analysis — minimal latency
    private static final float HZ_PER_BIN  = (float) SAMPLE_RATE / FFT_SIZE;

    // ── Phone (2) indices (README) ─────────────────────────────────────────
    // A1=0  A2=1  B1=2  C1_1–C1_16=3–18  C2–C6=19–23  E1=24  D1_1–D1_8=25–32
    private static final int CH_A1  = 0;
    private static final int CH_A2  = 1;
    private static final int CH_B1  = 2;
    private static final int CH_C2  = 19;
    private static final int CH_C3  = 20;
    private static final int CH_C4  = 21;
    private static final int CH_C5  = 22;
    private static final int CH_C6  = 23;
    private static final int CH_E1  = 24;
    // C1 arc: indices 3–18  (16 segments, bottom-right to top-left)
    // D1 bar: indices 25–32 (8 segments, bottom to top)

    // ── 8 perceptual frequency bands ──────────────────────────────────────
    // Each gets its own adaptive baseline — song doesn't matter, always reactive
    //
    //  Band  Range          Glyph   Role
    //  0     20–80 Hz       C6      Sub-bass / kick body
    //  1     80–180 Hz      C5      Bass guitar / kick punch  ─┐ combined
    //  2     180–400 Hz     C4      Upper bass / warmth         │ → B1 ring
    //  3     400–1000 Hz    A1      Low mids / vocals body    ─┘
    //  4     1000–3000 Hz   A2      Presence / vocals clarity
    //  5     3000–6000 Hz   B1      Upper mids / bite / consonants ← repurposed
    //  6     6000–12000 Hz  C2      Air / hi-hats / sibilance
    //  7     12000–20000 Hz C3      Sparkle / cymbals / brilliance
    //
    // B1 ring = fired by combined low-end energy (bands 0+1+2) as one unit
    // C6,C5,C4 = individual low-end strip indicators
    // A1,A2    = mids / vocals
    // B1 strip = upper-mid bite (note: B1 is also the ring — we use it for both;
    //            when ring fires it overrides anyway)
    // C2,C3    = treble/air
    // C1 arc   = real-time RMS VU meter (16 LEDs)
    // D1 bar   = peak-hold meter (8 LEDs, segments hold briefly)
    // E1       = transient flash (any big hit across any band)

    private static final int[] BAND_CHANNELS = {
            CH_C6, CH_C5, CH_C4, CH_A1, CH_A2, CH_B1, CH_C2, CH_C3
    };
    private static final int[][] BAND_HZ = {
            {   20,    80 },
            {   80,   180 },
            {  180,   400 },
            {  400,  1000 },
            { 1000,  3000 },
            { 3000,  6000 },
            { 6000, 12000 },
            {12000, 20000 },
    };
    private static final int NUM_BANDS = 8;

    // ── Adaptive engine constants ──────────────────────────────────────────
    // Long-term baseline tracks the song's average energy per band.
    // Short-term envelope tracks current loudness.
    // We fire an LED when short > RATIO × long — fully adaptive to any song.
    // Lower RATIO_ON = fires more easily. Tighter hysteresis = snappier off.
    // Faster ENV_ATTACK = near-instant response to transients.
    // Slower ENV_DECAY = LEDs hold for a visible flash before dropping.
    // BASE_SLOW very close to 1 = baseline barely moves, so ratio spikes sharply.
    private static final float RATIO_ON   = 2.0f;  // only clear beats fire — no false triggers
    private static final float RATIO_OFF  = 1.5f;  // drop off when energy falls back to normal
    private static final float ENV_ATTACK = 0.03f; // very fast attack
    private static final float ENV_DECAY  = 0.82f; // hold through beat, clean drop after
    private static final float BASE_SLOW  = 0.998f; // very slow drift — sharp ratio spikes
    private static final float BASE_FAST  = 0.90f; // fast reset in silence

    // D1 peak hold
    private static final int PEAK_HOLD_FRAMES = 4; // short peak hold — follows music tightly

    // ── State ──────────────────────────────────────────────────────────────
    // State is inside processFrame method below

    // ── Glyph ──────────────────────────────────────────────────────────────
    private GlyphManager mGM          = null;
    private boolean      mSessionOpen = false;
    private final Handler mHandler    = new Handler(Looper.getMainLooper());

    private final GlyphManager.Callback mGlyphCallback = new GlyphManager.Callback() {
        @Override
        public void onServiceConnected(ComponentName cn) {
            Log.d(TAG, "Glyph connected");
            if      (Common.is22111()) mGM.register(com.nothing.ketchum.Glyph.DEVICE_22111);
            else if (Common.is20111()) mGM.register(com.nothing.ketchum.Glyph.DEVICE_20111);
            else if (Common.is23111()) mGM.register(com.nothing.ketchum.Glyph.DEVICE_23111);
            else if (Common.is23113()) mGM.register(com.nothing.ketchum.Glyph.DEVICE_23113);
            else if (Common.is24111()) mGM.register(com.nothing.ketchum.Glyph.DEVICE_24111);
            else                       mGM.register(com.nothing.ketchum.Glyph.DEVICE_22111);
            try { mGM.openSession(); mSessionOpen = true; Log.d(TAG, "Session open"); }
            catch (GlyphException e) { Log.e(TAG, "Session failed: " + e.getMessage()); }
        }
        @Override
        public void onServiceDisconnected(ComponentName cn) { mSessionOpen = false; }
    };

    // ── Binder ─────────────────────────────────────────────────────────────
    public class LocalBinder extends Binder {
        public AudioCaptureService getService() { return AudioCaptureService.this; }
    }
    private final IBinder mBinder = new LocalBinder();
    @Override public IBinder onBind(Intent i) { return mBinder; }

    // ── Lifecycle ──────────────────────────────────────────────────────────
    @Override
    public void onCreate() {
        super.onCreate();
        mGM = GlyphManager.getInstance(getApplicationContext());
        mGM.init(mGlyphCallback);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIF_ID, buildNotification());
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopCapture();
        if (mSessionOpen) try { mGM.closeSession(); } catch (GlyphException ignored) {}
        mGM.unInit();
        super.onDestroy();
    }

    // ── Public API ─────────────────────────────────────────────────────────
    private MediaProjection mProjection;
    private AudioRecord     mAudioRecord;
    private ExecutorService mExecutor;
    private volatile boolean mCapturing = false;

    public void startCapture(int resultCode, Intent data) {
        if (mCapturing) stopCapture();
        MediaProjectionManager pm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
        mProjection = pm.getMediaProjection(resultCode, data);
        if (mProjection == null) { Log.e(TAG, "Null projection"); return; }
        mProjection.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() { stopCapture(); stopSelf(); }
        }, mHandler);
        mExecutor = Executors.newSingleThreadExecutor();
        mExecutor.submit(this::captureLoop);
        Log.d(TAG, "startCapture OK");
    }

    public void stopCapture() {
        mCapturing = false;
        if (mAudioRecord != null) {
            try { mAudioRecord.stop(); } catch (Exception ignored) {}
            mAudioRecord.release(); mAudioRecord = null;
        }
        if (mProjection != null) { mProjection.stop(); mProjection = null; }
        if (mExecutor != null) { mExecutor.shutdownNow(); mExecutor = null; }
        mHandler.post(() -> { if (mGM != null && mSessionOpen) try { mGM.turnOff(); } catch (Exception ignored) {} });
    }

    // ── Capture + Analysis loop ────────────────────────────────────────────
    private void captureLoop() {
        AudioPlaybackCaptureConfiguration cfg =
                new AudioPlaybackCaptureConfiguration.Builder(mProjection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build();

        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, FFT_SIZE * 2);

        mAudioRecord = new AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(cfg)
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(bufSize)
                .build();

        if (mAudioRecord.getState() != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord init failed"); stopSelf(); return;
        }

        mAudioRecord.startRecording();
        mCapturing = true;
        Log.d(TAG, "Capture started ✓");

        // Pre-compute Hann window
        float[] hann = new float[FFT_SIZE];
        for (int i = 0; i < FFT_SIZE; i++)
            hann[i] = 0.5f * (1f - (float) Math.cos(2 * Math.PI * i / (FFT_SIZE - 1)));

        // Pre-compute band bin ranges
        int[] binLo = new int[NUM_BANDS];
        int[] binHi = new int[NUM_BANDS];
        for (int b = 0; b < NUM_BANDS; b++) {
            binLo[b] = Math.max(1, Math.round(BAND_HZ[b][0] / HZ_PER_BIN));
            binHi[b] = Math.min(FFT_SIZE / 2 - 1, Math.round(BAND_HZ[b][1] / HZ_PER_BIN));
        }

        float[] ring = new float[FFT_SIZE];
        int     ringPos = 0, filled = 0;
        short[] hop = new short[HOP_SIZE];
        float[] re = new float[FFT_SIZE];
        float[] im = new float[FFT_SIZE];

        // Warm up — baselines primed in processFrame on first frames

        while (mCapturing) {
            int read = mAudioRecord.read(hop, 0, HOP_SIZE);
            if (read <= 0) continue;

            // Fill ring buffer
            for (int i = 0; i < read; i++) {
                ring[ringPos] = hop[i] / 32768f;
                ringPos = (ringPos + 1) % FFT_SIZE;
            }
            filled = Math.min(filled + read, FFT_SIZE);
            if (filled < FFT_SIZE) continue;

            // Apply Hann + copy to FFT buffers
            for (int i = 0; i < FFT_SIZE; i++) {
                re[i] = ring[(ringPos + i) % FFT_SIZE] * hann[i];
                im[i] = 0f;
            }
            fft(re, im, FFT_SIZE);

            // Per-band magnitude (RMS of bins)
            float[] mag = new float[NUM_BANDS];
            for (int b = 0; b < NUM_BANDS; b++) {
                float sum = 0;
                int   cnt = Math.max(1, binHi[b] - binLo[b] + 1);
                for (int k = binLo[b]; k <= binHi[b]; k++)
                    sum += re[k]*re[k] + im[k]*im[k];
                mag[b] = (float) Math.sqrt(sum / cnt);
            }

            // Overall RMS
            float rms = 0;
            for (float v : mag) rms += v * v;
            rms = (float) Math.sqrt(rms / NUM_BANDS);

            final float[] m = mag.clone();
            final float   r = rms;
            mHandler.post(() -> processFrame(m, r));
        }
        Log.d(TAG, "Loop ended");
    }

    // ── Adaptive frame processor ───────────────────────────────────────────
    // Two-layer system:
    //   TRANSIENT layer: ultra-fast envelope vs frozen peak baseline → catches every beat hit
    //   SUSTAIN layer:   medium envelope vs slow baseline → holds LEDs during sustained notes
    // A band lights up if EITHER layer fires. This means:
    //   - Sharp kick/snare = transient fires instantly, holds briefly, drops clean
    //   - Sustained bass/vocals = sustain layer keeps it on through the note
    //   - Silence = both layers drop, LEDs go off cleanly between beats

    // Transient layer
    private final float[] mTEnv  = new float[NUM_BANDS]; // fast envelope
    private final float[] mTPeak = new float[NUM_BANDS]; // slowly-decaying peak (the "frozen" baseline)

    // Sustain layer  
    private final float[] mSEnv  = new float[NUM_BANDS]; // medium envelope
    private final float[] mSBase = new float[NUM_BANDS]; // slow baseline

    private float mRmsTEnv = 0, mRmsTPeak = 0.0001f;
    private float mRmsSEnv = 0, mRmsSBase = 0.0001f;

    // D1 peak hold
    private int mD1Peak = 0, mD1Hold = 0;
    private static final int D1_HOLD = 6;

    private int  mLastHash  = -999;
    private long mLastSendMs = 0;
    private static final long MIN_SEND_MS = 25;

    private void processFrame(float[] mag, float rms) {
        if (!mSessionOpen || mGM == null) return;
        long now = System.currentTimeMillis();
        if (now - mLastSendMs < MIN_SEND_MS) return;
        mLastSendMs = now;

        // ── Update both layers ─────────────────────────────────────────────
        for (int b = 0; b < NUM_BANDS; b++) {
            float m = mag[b];

            // TRANSIENT: fast attack (0.05), medium decay (0.7)
            // Peak decays very slowly (0.9995) so ratio spikes sharply on beats
            mTEnv[b]  = m > mTEnv[b]  ? 0.05f * mTEnv[b]  + 0.95f * m
                                       : 0.70f * mTEnv[b]  + 0.30f * m;
            mTPeak[b] = Math.max(mTPeak[b] * 0.9993f, mTEnv[b] * 0.3f);
            mTPeak[b] = Math.max(mTPeak[b], 0.0001f);

            // SUSTAIN: medium attack (0.2), slow decay (0.88)
            // Baseline very slow (0.9985) so sustained notes hold the LED on
            mSEnv[b]  = m > mSEnv[b]  ? 0.20f * mSEnv[b]  + 0.80f * m
                                       : 0.88f * mSEnv[b]  + 0.12f * m;
            mSBase[b] = mSEnv[b] > mSBase[b]
                      ? 0.9985f * mSBase[b] + 0.0015f * mSEnv[b]
                      : 0.9940f * mSBase[b] + 0.0060f * mSEnv[b];
            mSBase[b] = Math.max(mSBase[b], 0.0001f);
        }

        // Overall RMS — same two layers
        mRmsTEnv  = rms > mRmsTEnv  ? 0.05f * mRmsTEnv  + 0.95f * rms : 0.70f * mRmsTEnv  + 0.30f * rms;
        mRmsTPeak = Math.max(mRmsTPeak * 0.9993f, mRmsTEnv * 0.3f);
        mRmsTPeak = Math.max(mRmsTPeak, 0.0001f);
        mRmsSEnv  = rms > mRmsSEnv  ? 0.20f * mRmsSEnv  + 0.80f * rms : 0.88f * mRmsSEnv  + 0.12f * rms;
        mRmsSBase = mRmsSEnv > mRmsSBase ? 0.9985f * mRmsSBase + 0.0015f * mRmsSEnv
                                         : 0.9940f * mRmsSBase + 0.0060f * mRmsSEnv;
        mRmsSBase = Math.max(mRmsSBase, 0.0001f);

        // ── Per-band active state ──────────────────────────────────────────
        // Transient fires at 2.2x its peak (sharp, only on actual beats)
        // Sustain fires at 1.6x its baseline (catches held notes)
        boolean[] active = new boolean[NUM_BANDS];
        for (int b = 0; b < NUM_BANDS; b++) {
            float tRatio = mTEnv[b] / mTPeak[b];
            float sRatio = mSEnv[b] / mSBase[b];
            active[b] = tRatio > 2.2f || sRatio > 1.6f;
        }

        // ── Bass ring: combined low-end transient (bands 0+1+2) ───────────
        float bassT = (mTEnv[0]/mTPeak[0] + mTEnv[1]/mTPeak[1] + mTEnv[2]/mTPeak[2]) / 3f;
        float bassS = (mSEnv[0]/mSBase[0] + mSEnv[1]/mSBase[1] + mSEnv[2]/mSBase[2]) / 3f;
        boolean bassRing = bassT > 2.2f || bassS > 1.6f;

        // ── C1 arc VU (16 LEDs) ───────────────────────────────────────────
        float vuT = mRmsTEnv / mRmsTPeak;
        float vuS = mRmsSEnv / mRmsSBase;
        float vu  = Math.max(vuT / 3.0f, (vuS - 0.8f) / 1.2f); // blend both
        vu = Math.max(0f, Math.min(vu, 1f));
        int c1Fill = Math.round(vu * 16);

        // ── D1 peak hold bar (8 LEDs) ─────────────────────────────────────
        int d1Curr = Math.round(vu * 8);
        if (d1Curr >= mD1Peak) { mD1Peak = d1Curr; mD1Hold = D1_HOLD; }
        else if (mD1Hold > 0)  { mD1Hold--; }
        else                   { mD1Peak = Math.max(mD1Peak - 1, d1Curr); }

        // ── E1 transient flash: any band spiking sharply ──────────────────
        boolean e1 = false;
        for (int b = 0; b < NUM_BANDS; b++)
            if (mTEnv[b] / mTPeak[b] > 2.5f) { e1 = true; break; }

        // ── Build channel list ─────────────────────────────────────────────
        java.util.ArrayList<Integer> ch = new java.util.ArrayList<>();
        if (bassRing) ch.add(CH_B1);
        for (int b = 0; b < NUM_BANDS; b++) if (active[b]) ch.add(BAND_CHANNELS[b]);
        for (int i = 0; i < c1Fill; i++)  ch.add(3 + i);
        for (int i = 0; i < mD1Peak; i++) ch.add(25 + i);
        if (e1) ch.add(CH_E1);

        // Diff — only send if changed
        int hash = ch.hashCode() * 31 + c1Fill * 100 + mD1Peak;
        if (hash == mLastHash) return;
        mLastHash = hash;

        try {
            if (ch.isEmpty()) { mGM.turnOff(); return; }
            GlyphFrame.Builder b = mGM.getGlyphFrameBuilder();
            for (int c : ch) b.buildChannel(c);
            mGM.toggle(b.build());
        } catch (Exception e) {
            Log.e(TAG, "Glyph: " + e.getMessage());
        }
    }

    // ── Cooley–Tukey in-place FFT (no allocations) ────────────────────────
    private static void fft(float[] re, float[] im, int n) {
        int j = 0;
        for (int i = 1; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float t = re[i]; re[i] = re[j]; re[j] = t;
                      t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len;
            float wr = (float) Math.cos(ang), wi = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float cr = 1f, ci = 0f;
                for (int k = 0; k < len / 2; k++) {
                    float ur = re[i+k], ui = im[i+k];
                    float vr = re[i+k+len/2]*cr - im[i+k+len/2]*ci;
                    float vi = re[i+k+len/2]*ci + im[i+k+len/2]*cr;
                    re[i+k]       = ur+vr; im[i+k]       = ui+vi;
                    re[i+k+len/2] = ur-vr; im[i+k+len/2] = ui-vi;
                    float nr = cr*wr - ci*wi; ci = cr*wi + ci*wr; cr = nr;
                }
            }
        }
    }

    // ── Notification ───────────────────────────────────────────────────────
    private Notification buildNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel c = new NotificationChannel(
                    CHANNEL_ID, "Glyph Visualizer", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(c);
        }
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Glyph Visualizer")
                .setContentText("Adaptive frequency visualizer active")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi).setOngoing(true).setSilent(true).build();
    }
}
