# ONT WiFi Heatmap (Android)

Walk-test app that draws **2.4 GHz / 5 GHz Wi-Fi coverage heatmaps of an ONT** on a home layout,
reads **lower-layer Wi-Fi and cellular radio info**, and syncs results to **Google Sheets + Drive**.
Built for Marquis Technologies' ONT / Wi-Fi validation workflow.

![Sample heatmap](docs/sample-heatmap.jpg)

## Download
**[⬇ ONT-WiFi-Heatmap.apk (latest build)](https://github.com/Pritam10021994/WiFi_Heatmap_Android/releases/download/latest/ONT-WiFi-Heatmap.apk)** —
runs on any phone with **Android 10 (API 29) or newer**. Every push to `main` rebuilds it via GitHub Actions.

First login: **`admin` / `admin@123`** (change it in Settings → Users).

## Test flow

| # | Screen | What happens |
|---|---|---|
| 1 | **Login** | Up to **5 user IDs** (local, or pulled from the *Users* tab of the Google Sheet). |
| 2 | **ONT details** | Tester enters ONT model, firmware, Wi-Fi tech (2.4 / 5 GHz), optional serial/site/notes. **Auto-filled:** channel, frequency, channel width, Wi-Fi standard, SSID, BSSID (from the live association). Warns if the phone is on the other band. |
| 3 | **Home layout** | Upload JPG/PNG or PDF of the house. The app **detects walls, corners, interior doors and main gates** (pure-Kotlin image analysis: Otsu threshold → stroke-width estimation → morphological opening → Harris corners → wall-gap door detection → envelope flood-fill to tell doors from gates). |
| 4 | **Place ONT** | Tap a wall/corner — it **snaps to the nearest detected corner or wall** and becomes the Wi-Fi radiating reference point. |
| 5 | **Measurement points** | Tap to drop **1–50 points** (drag to move, pinch to zoom) or **Auto-place N** points spread across the rooms as a serpentine walking route. |
| 6 | **Survey** | Walk to the highlighted point → **Capture** samples RSSI at 1 Hz for **10–12 s** (configurable) with live countdown & sparkline; stores avg (mW-domain), min, max, median, σ, link rate, channel, BSSID (roaming flagged) and the serving cell. Auto-advances to the next point. Test **start time** stamped automatically. |
| 7 | **Submit data & generate heatmap** | Stamps **completion time**, fits a physical model `RSSI = A − 10·n·log10(d) − W·walls` anchored at the ONT, corrects it with IDW of the residuals, and renders a NetSpot/Ekahau-style map (walls stay visible, grey outside coverage, walk route, dBm labels, ONT badge, colour legend). **Test details card in the lower-right corner.** Shows coverage % ≥ −67 / −75 dBm. |
| 8 | **Export** | **JPG** heatmap, **CSV** (ONT details + point-by-point readings), **PDF** report (summary + heatmap + table) → saved to `Downloads/ONT_Heatmaps/`, or *Share* all three. |
| 9 | **Sync to server** | Manual. Writes the session, every reading, phone model & firmware and ONT details to Google Sheet; saves the heatmap to Drive as **`<ont_model>_<ont_Firmware>_<WiFi_Tech>_Date.jpg`** plus layout and raw JSON. *Sync all* on Home pushes every pending survey. |

Also included: **Radio monitor** — live Wi-Fi PHY/MAC (RSSI, freq/channel/width, standard, Tx/Rx PHY rate, BSSID), nearby APs, and cellular serving + neighbour cells (LTE RSRP/RSRQ/SINR/PCI/EARFCN/band, NR SS-RSRP/SS-RSRQ/SS-SINR/NR-ARFCN, WCDMA, GSM).

## Google Sheet / Drive setup
See **[apps-script/README.md](apps-script/README.md)** — paste `Code.gs`, run `setup`, deploy as Web App, paste the URL in the app. The script builds a Dashboard, a master `Test_Sessions` index, `RSSI_Readings`, an `ONT_Registry` per model+firmware+band, an `ONT_History` lookup with dropdowns, `Users` (max 5) and a `Sync_Log`.

## Permissions (asked on first launch)
* **Location (precise)** — Android only exposes SSID/BSSID, scan results and cell info with it. Keep Location **ON**.
* **Phone state** — network type / cellular details.
* **Nearby Wi-Fi devices** (Android 13+).

## Build
```bash
./gradlew assembleRelease        # → app/build/outputs/apk/release/app-release.apk
```
Kotlin 2.1 · Jetpack Compose (Material 3) · AGP 8.7 · minSdk 29 / targetSdk 35.
No Google Play Services, no OpenCV, no native code — everything is plain Kotlin + Android framework.

```
app/src/main/java/com/marquis/wifiheatmap/
  radio/       WifiReader (WifiInfo + NetworkCallback + scans), CellularReader, CaptureEngine
  floorplan/   FloorPlanAnalyzer (walls, corners, doors/gates, ONT snapping, auto-placement)
  heatmap/     HeatCore (path-loss fit + IDW field, palette), HeatmapRenderer (final image)
  export/      CSV / PDF / JPG to Downloads, share sheet
  sync/        SyncClient → Apps Script Web App
  data/        Models, JSON session store, 5-user store, settings
  ui/          Compose screens + zoomable FloorPlanCanvas
apps-script/   Code.gs (Sheet + Drive backend) and setup guide
```

## Notes & limits
* Android refreshes `WifiInfo` RSSI every ~3 s while the screen is on, so a 12 s capture typically contains 4–6 distinct readings (all 12 one-second samples are stored).
* Wi-Fi scans are OS-throttled (4 per 2 min); the live RSSI used for capture is not affected.
* Door/gate detection works best on clean architectural drawings (dark walls on light background). Photos of hand sketches work but may need the ONT/points placed manually.
* The signing key in `keystore/` is for internal distribution only, so each CI build installs over the previous one.
