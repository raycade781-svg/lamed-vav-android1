package com.lamedvav.app;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.SparseArray;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Phone-only mode: the phone's own GPS, Bluetooth LE scanner and Wi-Fi scanner.
 * Nothing is transmitted; scans are passive listening. Results are queued for the page,
 * which decides what counts as a surveillance device.
 */
class PhoneSensors {
    private final Context ctx;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LocationManager lm;
    private volatile Location best;
    private BluetoothLeScanner ble;
    private WifiManager wifi;
    private boolean bleOn = false, wifiOn = false, gpsOn = false, started = false;
    private String bleMsg = "", wifiMsg = "";
    private final List<JSONObject> queue = new ArrayList<>();
    private final Map<String, Long> lastSeen = new HashMap<>();

    PhoneSensors(Context ctx) { this.ctx = ctx; }

    boolean has(String perm) {
        return ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    // ------------------------------------------------------------ location
    private final LocationListener locL = new LocationListener() {
        @Override public void onLocationChanged(Location l) {
            Location b = best;
            // GPS beats network fixes; a network fix only fills in until GPS has something recent
            if (b == null || LocationManager.GPS_PROVIDER.equals(l.getProvider())
                    || System.currentTimeMillis() - b.getTime() > 10000) best = l;
        }
        @Override public void onStatusChanged(String p, int s, Bundle e) { }
        @Override public void onProviderEnabled(String p) { }
        @Override public void onProviderDisabled(String p) { }
    };

    @SuppressLint("MissingPermission")
    private void startLocation() {
        if (!has(android.Manifest.permission.ACCESS_FINE_LOCATION) && !has(android.Manifest.permission.ACCESS_COARSE_LOCATION)) return;
        lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return;
        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER))
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500, 0, locL, Looper.getMainLooper());
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000, 0, locL, Looper.getMainLooper());
            Location last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            if (last == null) last = lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
            if (last != null && best == null) best = last;
            gpsOn = true;
        } catch (Exception ignored) { }
    }

    String locationJson() {
        Location l = best;
        if (l == null) return "null";
        try {
            JSONObject o = new JSONObject();
            o.put("lat", l.getLatitude());
            o.put("lon", l.getLongitude());
            o.put("acc", l.hasAccuracy() ? l.getAccuracy() : JSONObject.NULL);
            o.put("speed", l.hasSpeed() ? l.getSpeed() : JSONObject.NULL);
            o.put("bearing", l.hasBearing() ? l.getBearing() : JSONObject.NULL);
            o.put("t", l.getTime() / 1000.0);
            return o.toString();
        } catch (Exception e) { return "null"; }
    }

    // ------------------------------------------------------------ Bluetooth LE
    private final ScanCallback bleCb = new ScanCallback() {
        @Override public void onScanResult(int type, ScanResult r) { addBle(r); }
        @Override public void onBatchScanResults(List<ScanResult> rs) { for (ScanResult r : rs) addBle(r); }
        @Override public void onScanFailed(int code) { bleOn = false; bleMsg = "Bluetooth scan failed (" + code + ")"; }
    };

    private void addBle(ScanResult r) {
        try {
            String mac = r.getDevice().getAddress();
            ScanRecord rec = r.getScanRecord();
            String name = rec != null ? rec.getDeviceName() : null;
            JSONArray mfr = new JSONArray();
            if (rec != null) {
                SparseArray<byte[]> m = rec.getManufacturerSpecificData();
                if (m != null) for (int i = 0; i < m.size(); i++) mfr.put(m.keyAt(i));
            }
            offer("ble", mac, name, r.getRssi(), mfr);
        } catch (Exception ignored) { }
    }

    @SuppressLint("MissingPermission")
    private void startBle() {
        boolean allowed = Build.VERSION.SDK_INT >= 31 ? has("android.permission.BLUETOOTH_SCAN")
                : has(android.Manifest.permission.ACCESS_FINE_LOCATION);
        if (!allowed) { bleMsg = "Bluetooth permission off"; return; }
        BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter ad = bm != null ? bm.getAdapter() : null;
        if (ad == null) { bleMsg = "No Bluetooth"; return; }
        if (!ad.isEnabled()) { bleMsg = "Bluetooth is off"; return; }
        ble = ad.getBluetoothLeScanner();
        if (ble == null) { bleMsg = "Bluetooth is off"; return; }
        try {
            ScanSettings st = new ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build();
            ble.startScan(null, st, bleCb);
            bleOn = true; bleMsg = "";
        } catch (Exception e) { bleMsg = "Bluetooth scan blocked"; }
        // Android quietly weakens unfiltered scans after ~30 min: restart every 20 min
        ui.postDelayed(this::restartBle, 20 * 60 * 1000);
    }

    @SuppressLint("MissingPermission")
    private void restartBle() {
        try { if (ble != null && bleOn) ble.stopScan(bleCb); } catch (Exception ignored) { }
        bleOn = false;
        if (started) startBle();
    }

    // ------------------------------------------------------------ Wi-Fi
    private final BroadcastReceiver wifiRx = new BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        @Override public void onReceive(Context c, Intent i) {
            try {
                for (android.net.wifi.ScanResult r : wifi.getScanResults())
                    offer("wifi", r.BSSID, r.SSID, r.level, null);
            } catch (Exception ignored) { }
        }
    };

    private final Runnable wifiTick = new Runnable() {
        @Override public void run() {
            if (!started || wifi == null) return;
            try { wifiOn = wifi.isWifiEnabled() || wifi.isScanAlwaysAvailable(); wifi.startScan(); } catch (Exception ignored) { }
            wifiMsg = wifiOn ? "" : "Wi-Fi scanning off";
            // Android allows 4 scans per 2 minutes for an app on screen
            ui.postDelayed(this, 30000);
        }
    };

    private void startWifi() {
        if (!has(android.Manifest.permission.ACCESS_FINE_LOCATION)) { wifiMsg = "Location permission off"; return; }
        wifi = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wifi == null) { wifiMsg = "No Wi-Fi"; return; }
        if (Build.VERSION.SDK_INT >= 33)
            ctx.registerReceiver(wifiRx, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), Context.RECEIVER_EXPORTED);
        else
            ctx.registerReceiver(wifiRx, new IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION));
        ui.post(wifiTick);
    }

    // ------------------------------------------------------------ queue for the page
    private void offer(String kind, String mac, String name, int rssi, JSONArray mfr) {
        if (mac == null) return;
        long now = System.currentTimeMillis();
        String key = kind + mac;
        synchronized (queue) {
            Long t = lastSeen.get(key);
            if (t != null && now - t < 1500) return;    // same device, same moment
            lastSeen.put(key, now);
            if (lastSeen.size() > 5000) lastSeen.clear();
            try {
                JSONObject o = new JSONObject();
                o.put("kind", kind); o.put("mac", mac); o.put("name", name == null ? "" : name); o.put("rssi", rssi);
                if (mfr != null) o.put("mfr", mfr);
                queue.add(o);
                if (queue.size() > 2000) queue.remove(0);
            } catch (Exception ignored) { }
        }
    }

    String drain() {
        JSONArray a = new JSONArray();
        synchronized (queue) { for (JSONObject o : queue) a.put(o); queue.clear(); }
        return a.toString();
    }

    String status() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", bleOn || wifiOn);
            o.put("ble", bleOn); o.put("wifi", wifiOn); o.put("gps", gpsOn);
            String m = !bleMsg.isEmpty() ? bleMsg : wifiMsg;
            o.put("msg", (bleOn || wifiOn) ? "" : (m.isEmpty() ? "off" : m));
            return o.toString();
        } catch (Exception e) { return "{}"; }
    }

    // ------------------------------------------------------------ lifecycle
    void start() {
        if (started) { if (!gpsOn) startLocation(); if (!bleOn) startBle(); return; }
        started = true;
        startLocation();
        startBle();
        startWifi();
    }

    @SuppressLint("MissingPermission")
    void stop() {
        started = false;
        try { if (lm != null) lm.removeUpdates(locL); } catch (Exception ignored) { }
        try { if (ble != null && bleOn) ble.stopScan(bleCb); } catch (Exception ignored) { }
        try { if (wifi != null) ctx.unregisterReceiver(wifiRx); } catch (Exception ignored) { }
        ui.removeCallbacksAndMessages(null);
        bleOn = wifiOn = gpsOn = false;
    }
}
