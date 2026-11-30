# Google Sheet + Drive backend (≈3 min setup)

The app never asks testers to sign in to Google. It POSTs each survey to a small
Apps Script **Web App** that runs as *you* (the sheet owner) and writes to your
Sheet and Drive.

## 1. Create the sheet and paste the script
1. Open <https://sheets.new> and name it e.g. **ONT WiFi Heatmap – Results**.
2. **Extensions → Apps Script**. Delete the sample code, paste all of [`Code.gs`](Code.gs), save.
3. (Optional) change `API_KEY` at the top. If you do, enter the same key in the app → Settings.
4. Select the function **`setup`** in the toolbar and press ▶ **Run**. Approve the permissions
   (Sheets + Drive). This builds every tab, formatting, dashboard and the Drive folder.

## 2. Deploy as a Web App
1. **Deploy → New deployment → ⚙ Web app**
2. *Execute as*: **Me** · *Who has access*: **Anyone**
3. **Deploy** → copy the URL ending in `/exec`.

## 3. Connect the phone
App → ⚙ Settings → paste the URL → **Test**. You should see *Server OK*.

> After editing `Code.gs` later, use **Deploy → Manage deployments → ✏ → Version: New version**
> so the same URL keeps working.

## What you get

| Tab | One row per | Use it for |
|---|---|---|
| **Dashboard** | — | KPIs (heatmaps, ONT builds, avg coverage, PASS/MARGINAL/FAIL), per-ONT-build summary, latest 10 tests |
| **Test_Sessions** | heatmap / test | Master index: ONT model, firmware, Wi-Fi tech, channel, phone model & firmware, start/end, RSSI stats, coverage %, verdict, links to heatmap JPG, Drive folder, raw JSON, **avg DL/UL Mbps + links to the throughput heatmaps** (TC2) |
| **ONT_History** | — | Pick ONT model (+ optional firmware / band) from dropdowns → every test ever done on it, newest first |
| **ONT_Registry** | model + firmware + band | First/last tested, number of tests, best & latest coverage, latest verdict |
| **RSSI_Readings** | measurement point | Point-by-point avg/min/max/median/σ, link rate, BSSID/roaming, serving-cell RSRP/RSRQ/SINR, **DL/UL Mbps** — perfect for pivots |
| **CD_Runs** | device × connect-disconnect run (TC3) | Device, phone model/firmware, source (standalone / Master), SSID/band/BSSID/client MAC, planned/done, pass/fail, success %, avg/min/max auto-connect, avg IPv4/IPv6 time, avg ping v4/v6, loss %, most common failure, config, link to raw JSON |
| **CD_Iterations** | iteration (TC3) | PASS/FAIL, failing stage + **reason**, warnings, OFF/ON/auto-connect/IPv4/IPv6/validated times, link snapshot (RSSI, BSSID, IPv4/IPv6, gateway, DNS, DHCP server, lease), full ping stats both families, state timeline |
| **Users** | tester | Up to **5** active IDs. Edit here, then *Settings → Pull users* in the app (admin) |
| **Sync_Log** | sync call | Audit trail and errors |

Verdict = **PASS** if ≥ 80 % of the floor area is at ≥ −67 dBm, **MARGINAL** ≥ 60 %, else **FAIL**
(change `PASS_COVERAGE` / `MARGINAL_COVERAGE` in `Code.gs`).

### Updating an existing deployment
Paste the new `Code.gs` → **Deploy → Manage deployments → ✏ → Version: New version → Deploy** (the URL stays the same).
New tabs and columns are added automatically on the next sync (existing rows are kept). The Master app uses the same URL + API key.

### Drive layout
```
ONT_WiFi_Heatmaps/
  ConnectDisconnect/<date>/<device>_<runId>.json               ← TC3 raw runs
  <ONT model>/
    <firmware>/
      <ont_model>_<ont_Firmware>_<WiFi_Tech>_<Date>.jpg        ← RSSI heatmap
      <ont_model>_<ont_Firmware>_<WiFi_Tech>_<Date>_DL.jpg     ← download-throughput heatmap (TC2)
      <ont_model>_<ont_Firmware>_<WiFi_Tech>_<Date>_UL.jpg     ← upload-throughput heatmap (TC2)
      <ont_model>_<ont_Firmware>_<WiFi_Tech>_<Date>_layout.jpg ← uploaded floor plan
      <ont_model>_<ont_Firmware>_<WiFi_Tech>_<Date>_raw.json   ← full unstructured session (all 1-s samples, cell info…)
```
Re-syncing the same survey replaces its files and rows instead of duplicating them.
If two different tests of the same build land on the same date, the second gets a `_HHmmss` suffix.
