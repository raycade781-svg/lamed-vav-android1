package com.lamedvav.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.speech.tts.UtteranceProgressListener;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Lamed Vav for Android.
 *
 * The map app itself runs on the Lamed Vav unit (the Raspberry Pi in the T-top box) and is
 * shown here full screen. The phone reaches the unit over the wired car network
 * (USB-C Ethernet adapter -> cabin switch). What this shell adds over a browser:
 *   - spoken callouts through the phone's own text-to-speech (WebView has no speech engine)
 *   - screen stays on while the app is open
 *   - a setting for the unit's address and an offline screen with retry
 *   - GeoJSON export saved to Downloads
 */
public class MainActivity extends Activity {

    static final String DEFAULT_URL = "http://192.168.50.1:8090/";
    static final String OFFLINE_PAGE = "file:///android_asset/offline.html";

    private WebView web;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private final List<String[]> pendingSpeech = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private int utteranceCounter = 0;
    private int speaking = 0;
    private AudioManager audio;
    private AudioFocusRequest focus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences("lamedvav", MODE_PRIVATE);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Color.parseColor("#0F1318"));
        getWindow().setNavigationBarColor(Color.parseColor("#0F1318"));

        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0F1318"));
        setContentView(web);

        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);            // settings, drive log, friends are kept in localStorage
        ws.setDatabaseEnabled(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setCacheMode(WebSettings.LOAD_DEFAULT);
        ws.setAllowFileAccess(true);              // only for the bundled offline page
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);

        web.addJavascriptInterface(new Bridge(), "LamedVav");
        web.setWebViewClient(new Client());

        setupTts();

        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(unitUrl());
    }

    String unitUrl() {
        return prefs.getString("url", DEFAULT_URL);
    }

    void setUnitUrl(String url) {
        url = url.trim();
        if (url.isEmpty()) url = DEFAULT_URL;
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://" + url;
        if (!url.endsWith("/")) url = url + "/";
        prefs.edit().putString("url", url).apply();
        web.loadUrl(url);
    }

    // ---------------------------------------------------------------- web view

    private class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            Uri unit = Uri.parse(unitUrl());
            boolean sameUnit = u.getHost() != null && u.getHost().equals(unit.getHost()) && u.getPort() == unit.getPort();
            if (sameUnit || "file".equals(u.getScheme())) return false;
            // Outside links (map attribution, OpenStreetMap edit links) open in the phone's browser
            try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
            return true;
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
            if (req.isForMainFrame() && !req.getUrl().toString().startsWith("file:")) {
                view.loadUrl(OFFLINE_PAGE);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        // Let the page close an open panel or the layout editor first
        web.evaluateJavascript("(window.lvBack && window.lvBack()) ? 'yes' : 'no'", r -> {
            if (r != null && r.contains("yes")) return;
            if (web.canGoBack()) { web.goBack(); return; }
            showBackMenu();
        });
    }

    void showBackMenu() {
        new AlertDialog.Builder(this)
                .setTitle("Lamed Vav")
                .setItems(new CharSequence[]{"Reload", "Unit address…", "Exit"}, (d, which) -> {
                    if (which == 0) web.loadUrl(unitUrl());
                    else if (which == 1) askAddress();
                    else finish();
                })
                .show();
    }

    void askAddress() {
        EditText in = new EditText(this);
        in.setText(unitUrl());
        in.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("Unit address")
                .setMessage("Default is " + DEFAULT_URL)
                .setView(in)
                .setPositiveButton("Connect", (d, w) -> setUnitUrl(in.getText().toString()))
                .setNeutralButton("Default", (d, w) -> setUnitUrl(DEFAULT_URL))
                .setNegativeButton("Cancel", null)
                .show();
    }

    // ---------------------------------------------------------------- speech

    private void setupTts() {
        tts = new TextToSpeech(this, status -> {
            if (status != TextToSpeech.SUCCESS) return;
            tts.setLanguage(Locale.US);
            tts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            audio = (AudioManager) getSystemService(AUDIO_SERVICE);
            focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .build();
            // Music dips while a callout plays, then comes back
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) { }
                @Override public void onDone(String id) { ui.post(() -> release()); }
                @Override public void onError(String id) { ui.post(() -> release()); }
                @Override public void onStop(String id, boolean interrupted) { ui.post(() -> release()); }
            });
            Voice v = pickFemaleVoice();
            if (v != null) tts.setVoice(v);
            ttsReady = true;
            for (String[] p : pendingSpeech) speakNow(p[0], Float.parseFloat(p[1]), Float.parseFloat(p[2]));
            pendingSpeech.clear();
        });
    }

    /** Prefer an installed US-English female voice (Google's sfg/tpf/iob/iog/tpc voices are female). */
    private Voice pickFemaleVoice() {
        try {
            Voice best = null;
            int bestScore = -1;
            for (Voice v : tts.getVoices()) {
                Locale l = v.getLocale();
                if (!"en".equals(l.getLanguage())) continue;
                if (v.getFeatures() != null && v.getFeatures().contains("notInstalled")) continue;
                String n = v.getName().toLowerCase(Locale.US);
                int score = 0;
                if ("US".equals(l.getCountry())) score += 4;
                if (!v.isNetworkConnectionRequired()) score += 2;
                if (n.contains("female") || n.matches(".*-x-(sfg|tpf|iob|iog|tpc).*")) score += 8;
                if (score > bestScore) { bestScore = score; best = v; }
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    private void release() {
        if (speaking > 0) speaking--;
        if (speaking == 0 && audio != null) audio.abandonAudioFocusRequest(focus);
    }

    private void speakNow(String text, float rate, float pitch) {
        if (speaking++ == 0 && audio != null) audio.requestAudioFocus(focus);
        tts.setSpeechRate(rate);
        tts.setPitch(pitch);
        tts.speak(text, TextToSpeech.QUEUE_ADD, null, "lv" + (utteranceCounter++));
    }

    // ---------------------------------------------------------------- JS bridge

    /** Called from the page as window.LamedVav.* (see the shim at the top of index.html). */
    private class Bridge {
        @JavascriptInterface
        public void speak(String text, double rate, double pitch) {
            ui.post(() -> {
                if (!ttsReady) { pendingSpeech.add(new String[]{text, String.valueOf(rate), String.valueOf(pitch)}); return; }
                speakNow(text, (float) rate, (float) pitch);
            });
        }

        @JavascriptInterface
        public void stop() {
            ui.post(() -> {
                pendingSpeech.clear();
                if (ttsReady) tts.stop();
                speaking = 0;
                if (audio != null) audio.abandonAudioFocusRequest(focus);
            });
        }

        @JavascriptInterface
        public void save(String name, String text) {
            ui.post(() -> saveToDownloads(name, text));
        }

        @JavascriptInterface
        public String getUrl() { return unitUrl(); }

        @JavascriptInterface
        public void setUrl(String url) { ui.post(() -> setUnitUrl(url)); }

        @JavascriptInterface
        public void retry() { ui.post(() -> web.loadUrl(unitUrl())); }
    }

    private void saveToDownloads(String name, String text) {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/geo+json");
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri == null) throw new Exception("no uri");
                try (OutputStream os = getContentResolver().openOutputStream(uri)) { os.write(data); }
                toast("Saved to Downloads: " + name);
            } else {
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                File f = new File(dir, name);
                try (FileOutputStream os = new FileOutputStream(f)) { os.write(data); }
                toast("Saved: " + f.getAbsolutePath());
            }
        } catch (Exception e) {
            toast("Couldn't save the file");
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }

    @Override
    protected void onDestroy() {
        if (tts != null) tts.shutdown();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
