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
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import org.json.JSONObject;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Map;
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
 *
 * Phone-only mode: when the unit can't be reached (or the user picks it), the same app runs from
 * inside the APK, served at https://app.lamedvav.local/, using the phone's GPS, Bluetooth and
 * Wi-Fi (see PhoneSensors). Radio direction-finding and the V1 need the unit.
 */
public class MainActivity extends Activity {

    static final String DEFAULT_URL = "http://192.168.50.1:8090/";
    static final String OFFLINE_PAGE = "file:///android_asset/offline.html";
    static final String APP_HOST = "app.lamedvav.local";
    static final String PHONE_URL = "https://" + APP_HOST + "/index.html";
    static final String LEAFLET = "https://cdnjs.cloudflare.com/ajax/libs/leaflet/1.9.4/";
    static final int PERM_REQ = 7;

    private String mode = "unit";          // what is loaded now: "unit" or "phone"
    private PhoneSensors sensors;
    private BettyVoice voice;

    private WebView web;
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private final List<String[]> pendingSpeech = new ArrayList<>();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private int utteranceCounter = 0;
    private AudioManager audio;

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
        // phone mode is served over https but talks to a team hub on plain http
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        web.addJavascriptInterface(new Bridge(), "LamedVav");
        web.setWebViewClient(new Client());

        setupTts();
        sensors = new PhoneSensors(this);
        start();
    }

    // ---------------------------------------------------------------- unit or phone

    String modePref() { return prefs.getString("mode", "auto"); }

    /** auto: use the unit if it answers within ~1.5 s, otherwise run on the phone alone */
    void start() {
        String m = modePref();
        if (m.equals("phone")) { loadPhone(); return; }
        if (m.equals("unit")) { loadUnit(); return; }
        final String u = unitUrl();
        new Thread(() -> {
            boolean ok = false;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(u + "api/state?since=999999").openConnection();
                c.setConnectTimeout(1500); c.setReadTimeout(1500);
                ok = c.getResponseCode() == 200;
                c.disconnect();
            } catch (Exception ignored) { }
            final boolean reachable = ok;
            ui.post(() -> { if (reachable) loadUnit(); else loadPhone(); });
        }).start();
    }

    void loadUnit() {
        mode = "unit";
        sensors.stop();
        web.loadUrl(unitUrl());
    }

    void loadPhone() {
        mode = "phone";
        List<String> need = new ArrayList<>();
        String[] perms = Build.VERSION.SDK_INT >= 31
                ? new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION, "android.permission.BLUETOOTH_SCAN"}
                : new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION};
        for (String p : perms) if (!sensors.has(p)) need.add(p);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), PERM_REQ);
        else sensors.start();
        web.loadUrl(PHONE_URL);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == PERM_REQ && "phone".equals(mode)) {
            sensors.start();
            if (!sensors.has(android.Manifest.permission.ACCESS_FINE_LOCATION) && !sensors.has(android.Manifest.permission.ACCESS_COARSE_LOCATION))
                toast("Lamed Vav needs location to show where you are");
        }
    }

    /** Files of the bundled app, served as https://app.lamedvav.local/... (and Leaflet, if bundled) */
    WebResourceResponse asset(String path) {
        try {
            InputStream in = getAssets().open(path);
            String mime = path.endsWith(".html") ? "text/html" : path.endsWith(".js") ? "application/javascript"
                    : path.endsWith(".css") ? "text/css" : path.endsWith(".png") ? "image/png"
                    : path.endsWith(".svg") ? "image/svg+xml" : path.endsWith(".json") ? "application/json" : "application/octet-stream";
            WebResourceResponse r = new WebResourceResponse(mime, "utf-8", in);
            Map<String, String> h = new HashMap<>();
            h.put("Access-Control-Allow-Origin", "*");
            h.put("Cache-Control", "no-cache");
            r.setResponseHeaders(h);
            return r;
        } catch (Exception e) {
            return null;
        }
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
        loadUnit();
    }

    // ---------------------------------------------------------------- web view

    private class Client extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            String url = req.getUrl().toString();
            if (APP_HOST.equals(req.getUrl().getHost())) {
                String path = req.getUrl().getPath();
                if (path == null || path.equals("/") || path.isEmpty()) path = "/index.html";
                if (path.startsWith("/api/")) return null;          // handled inside the page
                return asset("www" + path);
            }
            if (url.startsWith(LEAFLET)) {                          // bundled copy: map works on a weak signal
                WebResourceResponse r = asset("www/lib/leaflet/" + url.substring(LEAFLET.length()));
                if (r != null) return r;
            }
            return null;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            Uri unit = Uri.parse(unitUrl());
            boolean sameUnit = u.getHost() != null && u.getHost().equals(unit.getHost()) && u.getPort() == unit.getPort();
            if (sameUnit || "file".equals(u.getScheme()) || APP_HOST.equals(u.getHost())) return false;
            // Outside links (map attribution, OpenStreetMap edit links) open in the phone's browser
            try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
            return true;
        }

        @Override
        public void onReceivedError(WebView view, WebResourceRequest req, WebResourceError err) {
            if (req.isForMainFrame() && "unit".equals(mode)) {
                // unit went away: in auto mode carry on with the phone alone
                if (modePref().equals("auto")) loadPhone(); else view.loadUrl(OFFLINE_PAGE);
            }
        }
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
                .setItems(new CharSequence[]{"Reload", "Run on: " + modeLabel(), "Unit address…", "Exit"}, (d, which) -> {
                    if (which == 0) start();
                    else if (which == 1) askMode();
                    else if (which == 2) askAddress();
                    else finish();
                })
                .show();
    }

    String modeLabel() {
        String m = modePref();
        return m.equals("phone") ? "phone only" : m.equals("unit") ? "Lamed Vav unit" : "automatic (now " + ("phone".equals(mode) ? "phone" : "unit") + ")";
    }

    void askMode() {
        final String[] keys = {"auto", "phone", "unit"};
        int cur = java.util.Arrays.asList(keys).indexOf(modePref());
        new AlertDialog.Builder(this)
                .setTitle("Run Lamed Vav on")
                .setSingleChoiceItems(new CharSequence[]{
                        "Automatic: the unit when it's connected, otherwise the phone",
                        "Phone only: GPS, Bluetooth and Wi-Fi of this phone",
                        "Lamed Vav unit (wired)"}, cur, (d, w) -> {
                    prefs.edit().putString("mode", keys[w]).apply();
                    d.dismiss();
                    start();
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
            Voice v = pickFemaleVoice();
            if (v != null) tts.setVoice(v);
            voice = new BettyVoice(this, tts, audio);
            ttsReady = true;
            for (String[] p : pendingSpeech) voice.say(p[0], Float.parseFloat(p[1]), Float.parseFloat(p[2]), p[3]);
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

    // ---------------------------------------------------------------- JS bridge

    /** Called from the page as window.LamedVav.* (see the shim at the top of index.html). */
    private class Bridge {
        @JavascriptInterface
        public void speak(String text, double rate, double pitch) { speakFx(text, rate, pitch, ""); }

        /** fx: "" plain voice, "betty" cockpit callout, "betty-urgent" callout with attention chime */
        @JavascriptInterface
        public void speakFx(String text, double rate, double pitch, String fx) {
            ui.post(() -> {
                if (!ttsReady) { pendingSpeech.add(new String[]{text, String.valueOf(rate), String.valueOf(pitch), fx == null ? "" : fx}); return; }
                voice.say(text, (float) rate, (float) pitch, fx);
            });
        }

        /** Warning chime, played in turn with the voice; urgent ones clear what's queued first */
        @JavascriptInterface
        public void chime(String json, boolean urgent, double volume) {
            ui.post(() -> { if (voice != null) voice.chime(json, urgent, volume); });
        }

        @JavascriptInterface
        public void stop() {
            ui.post(() -> {
                pendingSpeech.clear();
                if (voice != null) voice.stop();
            });
        }

        @JavascriptInterface
        public void save(String name, String text) {
            ui.post(() -> saveToDownloads(name, text));
        }

        @JavascriptInterface
        public String getUrl() { return unitUrl(); }

        @JavascriptInterface
        public String mode() { return mode; }

        /** Fetch an https data service (cameras, search, routing) natively and hand the reply to the page.
         *  Avoids browser CORS failures when a busy server answers with an error page. */
        @JavascriptInterface
        public void httpAsync(int id, String url, String method, String body, String ctype) {
            new Thread(() -> {
                int st = 0; String txt;
                // plate-camera region files are big (a few MB) and versioned (?v=...): keep them on the phone
                File cached = null;
                if (url != null && url.contains("/cams/") && !url.contains("index.json")
                        && (url.contains(".github.io/") || url.contains("raw.githubusercontent.com/") || url.contains("cdn.jsdelivr.net/"))) {
                    File dir = new File(getFilesDir(), "cams");
                    dir.mkdirs();
                    cached = new File(dir, url.substring(url.indexOf("/cams/") + 6).replaceAll("[^A-Za-z0-9.=-]", "_"));
                }
                try {
                    if (url == null || !url.startsWith("https://")) throw new Exception("only https addresses");
                    if (cached != null && cached.length() > 0) {
                        byte[] b = new byte[(int) cached.length()];
                        try (java.io.FileInputStream fi = new java.io.FileInputStream(cached)) { int off = 0, n; while (off < b.length && (n = fi.read(b, off, b.length - off)) > 0) off += n; }
                        final String js0 = "window.__lvHttpDone&&window.__lvHttpDone(" + id + ",200," + JSONObject.quote(new String(b, StandardCharsets.UTF_8)) + ")";
                        ui.post(() -> web.evaluateJavascript(js0, null));
                        return;
                    }
                    HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                    c.setConnectTimeout(15000); c.setReadTimeout(90000);
                    c.setRequestMethod("POST".equalsIgnoreCase(method) ? "POST" : "GET");
                    c.setRequestProperty("User-Agent", "LamedVav-Android/1.1 (personal navigation app)");
                    c.setRequestProperty("Accept-Language", "en");
                    if ("POST".equalsIgnoreCase(method)) {
                        c.setDoOutput(true);
                        if (ctype != null && !ctype.isEmpty()) c.setRequestProperty("Content-Type", ctype);
                        try (OutputStream os = c.getOutputStream()) { os.write((body == null ? "" : body).getBytes(StandardCharsets.UTF_8)); }
                    }
                    st = c.getResponseCode();
                    InputStream in = st >= 400 ? c.getErrorStream() : c.getInputStream();
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    if (in != null) {
                        byte[] buf = new byte[16384]; int n;
                        while ((n = in.read(buf)) > 0 && bo.size() < 20_000_000) bo.write(buf, 0, n);
                        in.close();
                    }
                    txt = new String(bo.toByteArray(), StandardCharsets.UTF_8);
                    c.disconnect();
                    if (cached != null && st == 200) {
                        // drop older versions of the same region, then save this one
                        String base = cached.getName().replaceAll("_v=.*$", "");
                        File[] old = cached.getParentFile().listFiles();
                        if (old != null) for (File o : old) if (o.getName().startsWith(base)) o.delete();
                        try (FileOutputStream fo = new FileOutputStream(cached)) { fo.write(bo.toByteArray()); }
                    }
                } catch (Exception e) {
                    st = 0; txt = e.getMessage() == null ? "no connection" : e.getMessage();
                }
                final String js = "window.__lvHttpDone&&window.__lvHttpDone(" + id + "," + st + "," + JSONObject.quote(txt) + ")";
                ui.post(() -> web.evaluateJavascript(js, null));
            }).start();
        }

        @JavascriptInterface
        public String getLocation() { return sensors.locationJson(); }

        @JavascriptInterface
        public String scanResults() { return sensors.drain(); }

        @JavascriptInterface
        public String scanStatus() { return sensors.status(); }

        @JavascriptInterface
        public void setUrl(String url) { ui.post(() -> setUnitUrl(url)); }

        @JavascriptInterface
        public void retry() { ui.post(() -> start()); }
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
        if (voice != null) voice.shutdown();
        if (tts != null) tts.shutdown();
        if (sensors != null) sensors.stop();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
