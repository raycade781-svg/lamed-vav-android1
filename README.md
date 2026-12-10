# Lamed Vav for Android

An Android app (Android 8.0 and newer) that runs Lamed Vav full screen on your phone.

## iPhone

Open **https://raycade781-svg.github.io/lamed-vav-android1/** in Safari, tap **Share → Add to Home Screen**, then open Lamed Vav from its icon. It runs full screen like an app: maps and views, search and turn-by-turn, plate-camera callouts and avoidance, warning sounds, drive log and friends. Tap the screen once after opening so iOS lets it make sound. Keep it on screen while driving.

Not on iPhone: Bluetooth/Wi-Fi device detection (Apple doesn't allow it for web apps), and team/friends hubs that use plain http:// addresses.

## Camera list

A GitHub job (`.github/workflows/web.yml`) rebuilds the list of every plate camera mapped on OpenStreetMap once a day and publishes it with the web app. Data © OpenStreetMap contributors, ODbL.

## Two ways to run

- **Phone only (no wiring):** maps, Satellite/Terrain views, search and turn-by-turn, license-plate camera callouts and avoidance, drive log, team and friends all run on the phone. It uses the phone's GPS, and listens with the phone's Bluetooth and Wi-Fi for Flock-style devices. Radio direction-finding (KrakenSDR) and the Valentine One need the unit, so those are hidden.
- **With the Lamed Vav unit:** everything, including radio direction-finding and the V1.

By default the app picks automatically: the unit if it answers, otherwise the phone. To choose, press Back on the main screen → **Run on**.

The map, routing, camera callouts, drive log and everything else still run on the Lamed Vav unit in the T-top box. The app opens them full screen and adds what a phone browser can't do well:

- **Voice:** callouts and turn-by-turn directions are spoken through the phone's own text-to-speech. It uses a US-English female voice if one is installed, and lowers your music while it talks.
- **Screen:** the screen stays on while the app is open.
- **Unit address:** it remembers the unit's address. If it can't reach the unit, it shows a "Can't reach the unit" screen, retries every 5 seconds and reconnects as soon as the unit answers.
- **Links:** outside links, such as OpenStreetMap edits, open in your normal browser.
- **Saving:** "Export GeoJSON" in the Discovered tab saves to Downloads.
- **Back button:** closes an open panel or the screen editor first. On the main screen it gives you Reload, Unit address… or Exit.
- **Music:** your music dips while a callout plays, then comes back.

## Connecting the phone (wired, no Wi-Fi)

1. Get a **USB-C to Ethernet adapter with power passthrough (USB-C PD)**, so the phone charges while it's connected.
2. Run a short Cat6 cable from the adapter to the free port on the cabin switch.
3. The unit gives the phone an address automatically. The app connects to `http://192.168.50.1:8090/`.

Most current Android phones (Pixel, Samsung, Motorola, OnePlus) support USB Ethernet adapters. If yours shows no Ethernet icon in the status bar, try another adapter, ideally one with a Realtek RTL8153 or ASIX AX88179 chip.

## Getting the APK

### Option A: GitHub builds it (already set up)

Every push to this repository builds a new APK and publishes it under **Releases**.

1. On your phone, open this repository on GitHub, then **Releases** → the newest build → **LamedVav.apk**.
2. Open the downloaded file. Android will ask you to allow installs from that source. Allow it once.

### Option B: Android Studio

1. Install Android Studio. Choose **File → Open** and pick this folder.
2. Let it sync. If it asks, let it use Gradle 8.7. Accept any SDK download it asks for.
3. Choose **Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
4. The APK is at `app/build/outputs/apk/debug/app-debug.apk`. To install it straight onto a phone that has USB debugging on, press **Run** instead.

This is a debug-signed build. It's fine for your own phones, but it's not set up for the Play Store.

## Important: update the unit too

The app loads the page from the unit, so copy the new `static/index.html` (included in the matching Lamed-Vav.zip) onto the Pi. Without it, voice won't work in the app. On the Pi:

```
sudo systemctl restart lamedvav
```

## Limits

- **Keep it on screen:** callouts only run while the app is open on screen. If you switch apps, Android may pause it.
- **Phone GPS isn't used:** position, heading and everything else come from the unit's own GPS.
