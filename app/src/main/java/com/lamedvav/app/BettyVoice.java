package com.lamedvav.app;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * All speech goes through here, one phrase at a time, in order.
 * Plain phrases (turn-by-turn) play as the phone's voice. "Betty" phrases (cockpit callouts) are
 * made by the phone's female voice, then run through an intercom-style filter: narrow 400-3000 Hz
 * band, compression and a little hiss, so they sound like an aircraft warning system.
 * Urgent ones get a two-tone attention chime first. It's a sound-alike: no real recordings are used.
 */
class BettyVoice {
    static final class Job { String text; float rate, pitch; String fx; Pcm pcm; Job(String t, float r, float p, String f) { text = t; rate = r; pitch = p; fx = f; } }
    static final class Pcm { short[] s; int sr; Pcm(short[] s, int sr) { this.s = s; this.sr = sr; } }

    private final Context ctx;
    private final TextToSpeech tts;
    private final AudioManager audio;
    private final AudioFocusRequest focus;
    private final AudioAttributes attrs;
    private final LinkedBlockingQueue<Job> q = new LinkedBlockingQueue<>();
    private final Map<String, CountDownLatch> waits = new ConcurrentHashMap<>();
    private final Map<String, Pcm> cache = new LinkedHashMap<String, Pcm>(64, .75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Pcm> e) { return size() > 48; }
    };
    private volatile AudioTrack playing;
    private volatile int generation = 0;
    private volatile boolean alive = true;
    private int counter = 0;

    BettyVoice(Context ctx, TextToSpeech tts, AudioManager audio) {
        this.ctx = ctx; this.tts = tts; this.audio = audio;
        attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build();
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attrs).build();
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { }
            @Override public void onDone(String id) { done(id); }
            @Override public void onError(String id) { done(id); }
            @Override public void onStop(String id, boolean interrupted) { done(id); }
        });
        Thread t = new Thread(this::loop, "betty");
        t.setDaemon(true);
        t.start();
    }

    private void done(String id) { CountDownLatch l = waits.remove(id); if (l != null) l.countDown(); }

    void say(String text, float rate, float pitch, String fx) {
        if (fx != null && fx.endsWith("urgent")) stop();          // warnings cut in front
        q.offer(new Job(text, rate, pitch, fx == null ? "" : fx));
    }

    /** A warning chime from the page's recipe: [[startHz, endHz, ms, wave, vol, gapMs, decay], ...] */
    void chime(String json, boolean urgent, double volume) {
        Pcm p = renderChime(json, volume);
        if (p == null) return;
        if (urgent) stop();
        Job j = new Job("chime", 1, 1, "chime"); j.pcm = p;
        q.offer(j);
    }

    static Pcm renderChime(String json, double volume) {
        try {
            org.json.JSONArray a = new org.json.JSONArray(json);
            int sr = 24000;
            int total = 0;
            for (int i = 0; i < a.length(); i++) { org.json.JSONArray g = a.getJSONArray(i); total += (int) ((g.getDouble(2) + g.getDouble(5)) * sr / 1000); }
            if (total <= 0) return null;
            short[] out = new short[total + sr / 50];
            int pos = 0; double ph = 0, ph2 = 0, ph3 = 0;
            java.util.Random rnd = new java.util.Random(3);
            double vol = Math.max(0, Math.min(1, volume));
            for (int i = 0; i < a.length(); i++) {
                org.json.JSONArray g = a.getJSONArray(i);
                double f0 = g.getDouble(0), f1 = g.getDouble(1), ms = g.getDouble(2), v = g.getDouble(4), gap = g.getDouble(5);
                String wave = g.getString(3); boolean decay = g.optInt(6, 0) == 1;
                int n = (int) (ms * sr / 1000);
                for (int k = 0; k < n && pos < out.length; k++, pos++) {
                    double t = (double) k / n, f = f0 + (f1 - f0) * t;
                    ph += 2 * Math.PI * f / sr; ph2 += 2 * Math.PI * f * 2.76 / sr; ph3 += 2 * Math.PI * f * 5.4 / sr;
                    double x;
                    switch (wave) {
                        case "square": x = Math.signum(Math.sin(ph)) * 0.7; break;
                        case "sawtooth": x = ((ph / (2 * Math.PI)) % 1.0) * 2 - 1; x *= 0.7; break;
                        case "triangle": { double u = (ph / (2 * Math.PI)) % 1.0; x = 1 - 4 * Math.abs(u - 0.5); break; }
                        case "noise": x = rnd.nextDouble() * 2 - 1; break;
                        case "bell": x = (Math.sin(ph) + 0.5 * Math.sin(ph2) + 0.25 * Math.sin(ph3)) / 1.75; break;
                        default: x = Math.sin(ph);
                    }
                    double secs = (double) k / sr, len = ms / 1000.0;
                    double env = Math.min(1, secs / 0.004);
                    if (decay) env *= Math.exp(-6.0 * t); else env *= Math.min(1, Math.max(0, (len - secs) / 0.012));
                    out[pos] = (short) Math.max(-32767, Math.min(32767, x * env * v * vol * 0.8 * 32767));
                }
                pos += (int) (gap * sr / 1000);
            }
            return new Pcm(out, sr);
        } catch (Exception e) { return null; }
    }

    void stop() {
        generation++;
        q.clear();
        AudioTrack p = playing;
        if (p != null) try { p.pause(); p.flush(); p.stop(); } catch (Exception ignored) { }
    }

    void shutdown() { alive = false; stop(); q.offer(new Job("", 1, 1, "")); }

    // ------------------------------------------------------------ worker
    private void loop() {
        boolean haveFocus = false;
        while (alive) {
            Job j;
            try {
                j = haveFocus ? q.poll(700, TimeUnit.MILLISECONDS) : q.take();
            } catch (InterruptedException e) { return; }
            if (j == null) { audio.abandonAudioFocusRequest(focus); haveFocus = false; continue; }
            if (!alive || (j.text.isEmpty() && j.pcm == null)) continue;
            int gen = generation;
            Pcm pcm = j.pcm != null ? j.pcm : render(j);
            if (pcm == null || gen != generation) continue;
            if (!haveFocus) { audio.requestAudioFocus(focus); haveFocus = true; }
            play(pcm, gen);
        }
    }

    private Pcm render(Job j) {
        boolean betty = j.fx.startsWith("betty");
        // Betty: steady, slightly quick, a touch lower than the phone's default
        float rate = betty ? 1.1f : j.rate, pitch = betty ? 0.96f : j.pitch;
        String key = j.fx + "|" + rate + "|" + pitch + "|" + j.text;
        synchronized (cache) { Pcm c = cache.get(key); if (c != null) return c; }
        Pcm raw = synth(j.text, rate, pitch);
        if (raw == null) return null;
        Pcm out = betty ? intercom(raw, j.fx.endsWith("urgent")) : raw;
        synchronized (cache) { cache.put(key, out); }
        return out;
    }

    private Pcm synth(String text, float rate, float pitch) {
        File f = new File(ctx.getCacheDir(), "lv_say.wav");
        String id = "lvb" + (counter++);
        CountDownLatch l = new CountDownLatch(1);
        waits.put(id, l);
        synchronized (tts) {
            tts.setSpeechRate(rate);
            tts.setPitch(pitch);
            if (tts.synthesizeToFile(text, new Bundle(), f, id) != TextToSpeech.SUCCESS) { waits.remove(id); return null; }
        }
        try { if (!l.await(8, TimeUnit.SECONDS)) return null; } catch (InterruptedException e) { return null; }
        return readWav(f);
    }

    /** 16-bit PCM WAV reader (what Android's text-to-speech writes) */
    static Pcm readWav(File f) {
        try (RandomAccessFile r = new RandomAccessFile(f, "r")) {
            byte[] b = new byte[(int) r.length()];
            r.readFully(b);
            int sr = 22050, ch = 1, bits = 16, p = 12;
            while (p + 8 <= b.length) {
                String id = new String(b, p, 4, "US-ASCII");
                int len = le32(b, p + 4);
                if (id.equals("fmt ")) { ch = le16(b, p + 10); sr = le32(b, p + 12); bits = le16(b, p + 22); }
                if (id.equals("data")) {
                    if (bits != 16) return null;
                    int n = Math.min(len, b.length - p - 8) / 2 / ch;
                    short[] s = new short[n];
                    for (int i = 0; i < n; i++) s[i] = (short) le16(b, p + 8 + i * 2 * ch);
                    return new Pcm(s, sr);
                }
                p += 8 + len + (len & 1);
            }
        } catch (Exception ignored) { }
        return null;
    }
    static int le16(byte[] b, int i) { return (short) ((b[i] & 0xff) | (b[i + 1] << 8)); }
    static int le32(byte[] b, int i) { return (b[i] & 0xff) | ((b[i + 1] & 0xff) << 8) | ((b[i + 2] & 0xff) << 16) | (b[i + 3] << 24); }

    // ------------------------------------------------------------ the cockpit sound
    /** RBJ biquad */
    static final class Biquad {
        double b0, b1, b2, a1, a2, x1, x2, y1, y2;
        Biquad(boolean high, double f, double sr, double qv) {
            double w = 2 * Math.PI * f / sr, cs = Math.cos(w), al = Math.sin(w) / (2 * qv), a0 = 1 + al;
            if (high) { b0 = (1 + cs) / 2; b1 = -(1 + cs); b2 = (1 + cs) / 2; }
            else { b0 = (1 - cs) / 2; b1 = 1 - cs; b2 = (1 - cs) / 2; }
            a1 = -2 * cs; a2 = 1 - al;
            b0 /= a0; b1 /= a0; b2 /= a0; a1 /= a0; a2 /= a0;
        }
        double run(double x) { double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2; x2 = x1; x1 = x; y2 = y1; y1 = y; return y; }
    }

    static Pcm intercom(Pcm in, boolean urgent) {
        int sr = in.sr;
        Biquad h1 = new Biquad(true, 400, sr, 0.707), h2 = new Biquad(true, 400, sr, 0.707);
        Biquad l1 = new Biquad(false, 3000, sr, 0.707), l2 = new Biquad(false, 3000, sr, 0.707);
        Biquad pres = new Biquad(false, 1800, sr, 2.5);           // slight nasal "radio" presence
        int lead = urgent ? (int) (0.34 * sr) : 0, gap = (int) (0.03 * sr);
        double[] y = new double[lead + gap + in.s.length + gap];
        // attention chime: two short tones, high then low
        for (int i = 0; i < lead; i++) {
            double t = (double) i / sr, f, seg;
            if (t < 0.15) { f = 1180; seg = t; } else if (t >= 0.19) { f = 860; seg = t - 0.19; } else continue;
            double env = Math.max(0, Math.min(1, seg / 0.01) * Math.min(1, (0.15 - seg) / 0.02));
            double ph = 2 * Math.PI * f * t;
            y[i] = env * (0.3 * Math.signum(Math.sin(ph)) + 0.3 * Math.sin(ph));
        }
        double peak = 1e-6;
        java.util.Random rnd = new java.util.Random(7);
        for (int i = 0; i < in.s.length; i++) {
            double x = in.s[i] / 32768.0;
            x = l2.run(l1.run(h2.run(h1.run(x))));
            x += 0.35 * pres.run(x);
            x = Math.tanh(x * 3.2) / Math.tanh(3.2);               // compressed, slightly driven
            x += (rnd.nextDouble() - 0.5) * 0.012;                  // faint intercom hiss
            y[lead + gap + i] = x;
            peak = Math.max(peak, Math.abs(x));
        }
        short[] out = new short[y.length];
        double g = 0.89 / peak;
        for (int i = 0; i < y.length; i++) {
            double v = i < lead ? y[i] : y[i] * g;
            out[i] = (short) Math.max(-32767, Math.min(32767, v * 32767));
        }
        return new Pcm(out, sr);
    }

    // ------------------------------------------------------------ playback
    private void play(Pcm p, int gen) {
        AudioTrack t = null;
        try {
            t = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(p.sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(Math.max(p.s.length * 2, 4096))
                    .build();
            t.write(p.s, 0, p.s.length);
            playing = t;
            t.play();
            long end = System.currentTimeMillis() + (long) (p.s.length * 1000.0 / p.sr) + 150;
            while (System.currentTimeMillis() < end && gen == generation && alive) {
                if (t.getPlaybackHeadPosition() >= p.s.length) break;
                Thread.sleep(20);
            }
        } catch (Exception ignored) {
        } finally {
            playing = null;
            if (t != null) try { t.stop(); t.release(); } catch (Exception ignored) { }
        }
    }
}
