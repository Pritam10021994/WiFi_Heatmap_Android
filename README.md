# ONT WiFi Heatmap + Master (Android)

Two Android apps for Marquis Technologies' ONT Wi-Fi validation:

| App | Install on | Test cases |
|---|---|---|
| **ONT WiFi Heatmap** (tester / slave) | every test phone, Android 10+ | **TC1** RSSI coverage heatmap · **TC2** throughput at every point · **TC3** Wi-Fi connect–disconnect with IPv4/IPv6 ping |
| **ONT WiFi Master** (controller) | one phone/tablet on the same ONT | Drives TC3 on **5–10 slave phones**: timers, start/stop, Wi-Fi OFF→ON, live status, aggregated results, CSV + Google Sheet |

Results go to **Google Sheets + Drive** through one Apps Script backend.

| RSSI heatmap (TC1) | Download-throughput heatmap (TC2) |
|---|---|
| ![RSSI](docs/sample-heatmap.jpg) | ![Throughput](docs/sample-throughput-heatmap.jpg) |

## Download
* **[⬇ ONT-WiFi-Heatmap.apk](https://github.com/Pritam10021994/WiFi_Heatmap_Android/releases/download/latest/ONT-WiFi-Heatmap.apk)** – tester/slave app
* **[⬇ ONT-WiFi-Master.apk](https://github.com/Pritam10021994/WiFi_Heatmap_Android/releases/download/latest/ONT-WiFi-Master.apk)** – controller app
* **[tools/wifi_test_server.py](tools/wifi_test_server.py)** – optional throughput server for a PC wired to the ONT

Every push to `main` rebuilds both APKs via GitHub Actions (same signing key, so updates install over the old version).
First login in the tester app: **`admin` / `admin@123`** (change it in Settings → Users).

## Test Case 1 + 2 – coverage survey (RSSI + throughput)

| # | Screen | What happens |
|---|---|---|
| 1 | **Login** | Up to **5 user IDs** (local, or pulled from the *Users* tab of the Google Sheet). |
| 2 | **ONT details** | Tester enters ONT model, firmware, Wi-Fi tech (2.4 / 5 GHz), optional serial/site/notes. **Auto-filled:** channel, frequency, channel width, Wi-Fi standard, SSID, BSSID (from the live association). Warns if the phone is on the other band. |
| 3 | **Home layout** | Upload JPG/PNG or PDF of the house. The app **detects walls, corners, interior doors and main gates** (pure-Kotlin image analysis: Otsu threshold → stroke-width estimation → morphological opening → Harris corners → wall-gap door detection → envelope flood-fill to tell doors from gates). |
| 4 | **Place ONT** | Tap a wall/corner — it **snaps to the nearest detected corner or wall** and becomes the Wi-Fi radiating reference point. |
| 5 | **Measurement points** | Tap to drop **1–50 points** (drag to move, pinch to zoom) or **Auto-place N** points spread across the rooms as a serpentine walking route. |
| 6 | **Survey** | Walk to the highlighted point → **Capture** samples RSSI at 1 Hz for **10–12 s** (configurable) with live countdown & sparkline; stores avg (mW-domain), min, max, median, σ, link rate, channel, BSSID (roaming flagged) and the serving cell. Auto-advances to the next point. Test **start time** stamped automatically. |
| 6b | **Throughput (TC2) – Ookla speedtest** | Right after the RSSI window the same point runs an **Ookla speedtest against _Bharti Airtel – Gurgaon_ (`speedtestggn1.airtel.in:8080`)** using the **Ookla TCP protocol** (`HI`/`PING`/`DOWNLOAD`/`UPLOAD` – what the Ookla app and CLI use, immune to HTTP redirects); if the server doesn't speak it, the OoklaServer HTTP endpoints are used with **redirects (incl. 307 → https) followed**. **Timed mode:** ping/jitter → **Download 30 s** → **5 s gap** → **Upload 30 s** (editable), 4 parallel streams that reconnect on any drop so every phase runs its full time. **One-shot mode:** DL then UL straight away (~12 s each) like the Ookla app — and if a timed run fails, it is **automatically redone as one-shot** (switch in *Radio settings*). Every socket is **bound to Wi-Fi**. **Sanity guard:** DL/UL above the Wi-Fi PHY rate is rejected, and the app refuses to measure against itself. |
| 7 | **Submit data & generate heatmap** | Stamps **completion time**, fits a physical model `RSSI = A − 10·n·log10(d) − W·walls` anchored at the ONT, corrects it with IDW of the residuals, and renders a NetSpot/Ekahau-style map (walls stay visible, grey outside coverage, walk route, dBm labels, ONT badge, colour legend). **Test details card in the lower-right corner.** Shows coverage % ≥ −67 / −75 dBm. When throughput was measured, **download and upload heatmaps** are rendered too (RSSI / ↓ / ↑ toggle). |
| 8 | **Export** | **JPG** (current map: RSSI, `_DL` or `_UL`), **CSV** (ONT details + point-by-point RSSI and DL/UL Mbps), **PDF** report (summary + all heatmaps + table) → `Downloads/ONT_Heatmaps/`, or *Share* everything. |
| 9 | **Sync to server** | Manual. Writes the session, every reading (incl. DL/UL), phone model & firmware and ONT details to Google Sheet; saves the heatmap to Drive as **`<ont_model>_<ont_Firmware>_<WiFi_Tech>_Date.jpg`** (+ `_DL.jpg`, `_UL.jpg`, layout and raw JSON). *Sync all* on Home pushes every pending survey. |

Also included: **Radio monitor** — live Wi-Fi PHY/MAC (RSSI, freq/channel/width, standard, Tx/Rx PHY rate, BSSID), nearby APs, and cellular serving + neighbour cells (LTE RSRP/RSRQ/SINR/PCI/EARFCN/band, NR SS-RSRP/SS-RSRQ/SS-SINR/NR-ARFCN, WCDMA, GSM).

## Test Case 3 – Wi-Fi connect–disconnect with data ping

Home → **Connect–Disconnect test** (works standalone, or remotely from the Master app).

| Step | What the app does | What is recorded |
|---|---|---|
| 1 | Shows the live connection | SSID, WLAN technology (2.4/5/6 GHz, channel, frequency, standard), AP BSSID, **client MAC as seen by the ONT**, link speed (Tx/Rx), RSSI, IPv4/gateway, IPv6, DNS, validated-internet flag |
| 2 | **Start test** → Wi-Fi OFF for the editable time (default 10 s) | time to confirm OFF, time actually held OFF |
| 3 | Wi-Fi ON → waits until Android auto-reconnects to the *same* SSID | radio-ON time, **client auto-connect time** (ON → association complete), full supplicant timeline |
| 4 | Waits for addresses | **IPv4** and **global IPv6** time (from Wi-Fi ON and from association), gateway, DNS, DHCP server, lease, Android "validated" time |
| 5 | After IPv4 + IPv6 are obtained it **waits 5 s**, pings IPv4 (8.8.8.8), **waits 5 s**, then pings IPv6 (2001:4860:4860::8888) – both bound to Wi-Fi (both delays editable) | sent/received, loss %, min/avg/max RTT, **time to first reply**, total ping time; Android "validated" time keeps being tracked during the waits |
| ↻ | Repeats for N iterations (0 = until stopped) with a gap | PASS/FAIL per iteration + summary (success %, avg/min/max connect, avg IPv4/IPv6, ping) |

Everything is editable: OFF time, iterations, gap, connect timeout, IP timeout, wait-before-ping, IPv4→IPv6 ping gap, "IPv6 mandatory", ONT model / firmware / serial, and a full **Ping settings** screen (also in the Master's Timers tab):

| Setting | Values | Applies to |
|---|---|---|
| IP Version | AUTO (IPv4 then IPv6) · IPV4 · IPV6 | all |
| Ping Type | ICMP · TCP (handshake time) · HTTP · HTTPS (time to first response) | – |
| Requests count · Interval (ms) · Request timeout (ms) · General timeout (s, ∞) | | all |
| Packet size (bytes, auto) · Time To Live (auto) · Don't Fragment (DONT / DO / WANT) | DF=DO + size 1472 = 1500-byte MTU test | **ICMP only** |
| Port (0 = 80 / 443) | | TCP / HTTP / HTTPS |
| Treat ECONNREFUSED as reached | | TCP only |
| Resolve host names (off = IP targets only, DNS never involved) | | all |
Runs keep going in the background (foreground service with location access + wake lock): minimizing the app, screen off or a phone call is not a disconnect – see [docs/test-audit.md](docs/test-audit.md), which also lists the known limits of every test. Since 1.8.0 a ping series passes only with at most 20 % loss (editable), every ping goes over Wi-Fi only, each test screen shows a *Ready to test?* check, Tests 5 and 6 are recovered if the phone closes the app, and Test 3 can stop after N failures in a row. Results: on-screen history, **CSV**, **PDF report**, **lower-layer .log**, *Share all* (CSV + PDF + log), **Sync** → `CD_Runs` + `CD_Iterations` tabs + PDF and log in Drive.

**PDF report summary:** number of iterations performed · auto-connect, **IPv4 address, IPv4 ping, IPv6 address, IPv6 ping pass/fail event ratios** (an event that was never reached because an earlier step failed is counted as "not reached", not as a fail) · Android device (model, Android version, build) · ONT (model, firmware, serial) and Wi-Fi link · configuration · timing min/avg/max · failure causes with the exact lower-layer cause · per-iteration table.

**Column "Validated (ms)"** = time from the Wi-Fi ON command until Android's NetworkMonitor marked the Wi-Fi network *VALIDATED*, i.e. its own internet check (HTTP 204 probe to `connectivitycheck.gstatic.com` + DNS) succeeded. Blank = Android never confirmed internet during that iteration (captive portal, no WAN, DNS broken, or probe blocked).

### Root-cause engine and multi-phone report (app 1.4.0 / Master 1.3.0)
* **RootCauseAnalyzer** (shared `protocol` module) classifies every failed iteration from all evidence it carries – fail stage, app reason, ping errno and timing, timeline, BSSID trail, network-lost time, IPv6 DNS/route state, Android version and the logcat cause – into a coded root cause with category, owner (ONT / client / ONT + client / upstream / test setup), confidence, evidence and recommended fix. Run-level findings mark each cause *Systematic* (≥ 80 %), *Frequent* (≥ 20 %) or *Intermittent*, plus observations (band steering, IPv6 DNS missing, partial ping loss). Works on old runs and imported CSVs too.
* **Master: "Start Test 3 on ALL online phones"**, automatic log collection from every phone when its run ends (logcat when READ_LOGS is granted, otherwise an evidence log from the timelines), **Import CSV files** (also Excel re-saved ones), and per run batch a **Comparative PDF** (KPI table, 7 charts: pass rate, event pass-rate matrix, auto-connect min/avg/max, address & validation times, ping loss, ONT BSSID/band share, root cause × phone) and a **ZIP** with PDF + CSV + all logs.
* CSV / Sheet: 8 new columns (Root cause code, Root cause, category, owner, confidence, evidence, recommended fix, Assoc BSSID) and run-level "Root causes".

### Lower-layer logs (exact cause, `.log` download)
Android lets an app read the **system** log (wpa_supplicant, Wi-Fi framework, DhcpClient/IpClient, NetworkMonitor) only with `READ_LOGS`, which is granted once from a PC:

```
adb shell pm grant com.marquis.wifiheatmap android.permission.READ_LOGS
```

After that, every Test Case 3 run captures those lines into `<runId>.log` (download / share / Drive) and each failed iteration gets a **"Lower-layer cause"** decoded from them – e.g. `802.11 association rejected by AP – status 17: AP unable to handle additional associated stations`, `Disconnected by AP – reason 15: 4-way handshake timeout`, `wpa_supplicant temporarily disabled the SSID – WRONG_KEY`, `DHCP: … timeout`, `IP provisioning failed (IpClient)`, `Internet validation probe … returned 0`, plus the raw evidence lines (CSV columns *Lower-layer cause* / *Lower-layer log lines*). For more detail enable *Developer options → Wi-Fi verbose logging*.

A **.pcap/.pcapng** of Wi-Fi traffic cannot be produced by a normal Android app (raw packet capture needs root or a VPN-service tap, and 802.11 management frames are never visible to apps). For packet captures use `adb bugreport` (contains wpa_supplicant + Wi-Fi dumps), a rooted phone with `tcpdump -i wlan0`, or a laptop in monitor mode / the ONT's own capture.

### Failure reasons (captured automatically)
Each failed step gets a root-cause sentence built from the supplicant / NetworkInfo timeline, scan results, LinkProperties and ICMP errors, e.g.:

* **Not connected:** SSID not found in scan (radio off / hidden / out of range / DFS) · 4-way handshake failed (wrong passphrase, WPA2/WPA3/PMF mismatch) · association rejected/timeout (client limit, MAC ACL, weak signal + scan RSSI) · 802.11 auth timeout · auto-joined a different saved network · SSID visible but Android did not try (auto-join off / below threshold) · radio did not turn on · airplane mode · Android refused the toggle.
* **No IPv4:** DHCPv4 timeout (no OFFER/ACK – server off, pool exhausted, VLAN/MAC filter) · APIPA 169.254.x.x · no default gateway (option 3 missing) · link dropped during DHCP · DHCP NAK / IP conflict.
* **No IPv6:** only link-local (no SLAAC prefix in RA – RA disabled, no WAN IPv6, or **DHCPv6-stateful only, which Android does not support**) · only ULA (no delegated prefix) · RA router-lifetime 0 (no default route).
* **Ping:** network/host unreachable · no replies + Android reports no internet (WAN/PPPoE down) · ICMP filtered upstream · partial loss %.

### Why the tester app targets Android API 28
Since Android 10, `WifiManager.setWifiEnabled()` only works for apps whose **targetSdk ≤ 28** (or device-owner/system apps).
The tester app therefore targets API 28 (it still runs on Android 10–15, internal distribution only). Rooted phones also fall
back to `svc wifi`. Some OEM skins (e.g. MIUI) show their own "allow app to change Wi-Fi" prompt the first time — choose *Always allow*.


## Test Case 3 on a Windows laptop (`tools/windows`)

Same agenda and the **same KPIs / CSV columns / PDF summary / Sheet sync** as the Android app, for Windows 10 (2004+) / 11 laptops – nothing to install.

1. Connect the laptop to the ONT SSID once and tick **Connect automatically**.
2. Copy `tools/windows` to the laptop and double-click **`Run_Test3.bat`** (asks for admin rights, then for iterations, OFF time, ping type, ONT details).
3. Results land in `tools/windows/results/<PC>_<RunId>/`: `.csv` (56 columns, identical to the app), `.pdf` + `.html` report, `.log` (lower-layer events), `.json`, optional `capture.pcapng`, `wlan-report.html`.

| Android | Windows equivalent |
|---|---|
| Wi-Fi OFF / ON | Disable / Enable the Wi-Fi adapter |
| Auto-connect | adapter media connected to the same SSID (`netsh wlan show interfaces`) |
| IPv4 / IPv6 | DHCPv4 address (APIPA 169.254 = fail) / global IPv6 (SLAAC / DHCPv6) |
| Validated (ms) | Windows **NCSI** reports *Internet* |
| Ping bound to Wi-Fi | ICMP `ping.exe -S <Wi-Fi IP>` (size / TTL / DF), TCP / HTTP / HTTPS sockets bound to the Wi-Fi IP |
| logcat lower-layer cause | Event logs: WLAN-AutoConfig (8002 connect failed, 11002 association failed, 11006 security failed, 8003 disconnected), DHCP / DHCPv6 client, NCSI |
| — | `-Capture` → **.pcapng** with `pktmon` (DHCP, DHCPv6, RA/NS, ICMP – open in Wireshark) |

Command-line options mirror the app: `-Iterations -OffSeconds -GapSeconds -ConnectTimeoutSec -IpTimeoutSec -PrePingDelaySec -PingGapSec -Ipv6Optional -PingIpVersion AUTO|IPV4|IPV6 -PingType ICMP|TCP|HTTP|HTTPS -PingCount -PingIntervalMs -PingTimeoutMs -PingGeneralTimeoutSec -PacketSize -Ttl -DontFragment DONT|DO|WANT -Port -RefusedNotReached -NoResolve -OntModel -OntFirmware -OntSerial -ScriptUrl -ApiKey -Capture`.
Example: `Run_Test3.bat -Iterations 100 -OffSeconds 10 -OntModel HG8145X6 -OntFirmware V5R021 -Capture`. Preview the report without touching Wi-Fi: `powershell -ExecutionPolicy Bypass -File WiFi_ConnDisc_Test.ps1 -Demo`.
Notes: RSSI is converted from Windows signal quality (dBm ≈ quality/2 − 100) unless Windows reports RSSI directly; Windows 11 24H2 needs *Location* on for desktop apps to read the SSID; for IPv6 ICMP the DF flag does not apply (IPv6 routers never fragment).

## Test 6 – Mesh live monitor (`Test6_Mesh_Live`, app 1.7.0)

Long-running, automatic check of an ONT + EasyMesh agents (M1, M2, M3) in **Star, Daisy or Hybrid** topology, with Ethernet or Wi-Fi backhaul.
Two parts work together:

| Part | Runs on | Does |
|---|---|---|
| **Test 6 in the app** (home → *Mesh live monitor*) | every test phone | Samples the link every 500 ms; pings the ONT (500 ms) and the internet (1 s); plays an emulated video stream (5 Mb/s, 2 s segments, 10 s buffer); runs a 4-stream speed burst every 10 min; detects band steering, AP steering, Wi-Fi drops, ping outages and buffering; writes a log folder per failure; reports live to the hub |
| **Hub** [`tools/mesh_monitor/mesh_hub.py`](tools/mesh_monitor/README.md) | the laptop on an ONT LAN port | Polls the ONT and every agent over SSH (read-only), detects the topology and every change of it, lists Wi-Fi **and Ethernet** clients, sees roams / band steers of every client, captures node logs for each failure and serves the live web map |

![Test 6 web map](docs/test6-mesh-map.png)

**Web map** (`http://<laptop>:8080/`): each node has four RSSI rings – **blue** good (≥ −60 dBm), **green** moderate (≥ −70), **yellow** poor (≥ −80), **red** bad – and every Wi-Fi client sits in the ring of its RSSI, joined by a **dashed** line; Ethernet clients hang off a **solid** line. Backhaul links are solid (Ethernet) or dashed (Wi-Fi, coloured by backhaul RSSI). Test phones are diamonds with their KPIs on the right. A banner flags topology changes.

**Failures and their logs.** One folder per event, on the phone (`Download` + Share) and on the hub (`mesh_logs/session_…/events/NNN_TYPE_time_client/`):

| Failure | Rule (editable in the app) | Phone captures | Hub adds |
|---|---|---|---|
| Wi-Fi disconnection | link lost | logcat −60 s / +15 s, samples.csv, probes.csv, dumpsys wifi, event.json | `node_<ID>_now.txt` and `_after.txt` from every node (dmesg, logread, station tables, bridge table, ARP), snapshots 60 s before / 15 s after |
| Ping failure | no reply for > 20 s in a row (gateway or internet), duration recorded | same | same |
| Video buffering | playback stalled > 2 s | same | same |
| Band steering / AP steering | BSSID change, graded by the ping gap (≤ 150 ms good, > 500 ms bad) | same | same, plus the roam of every other client the nodes report |

KPIs per phone: gateway and internet RTT, jitter, packet loss, VoIP MOS (ITU-T G.107 E-model), video startup / stalls / buffer, live and burst throughput, time in each RSSI zone and on each node, sticky-client detection. The PDF report gives a PASS / FAIL verdict with reasons.

Phone-only runs work too (leave *Hub URL* blank). Optional one-time grants from a PC: `adb shell pm grant com.marquis.wifiheatmap android.permission.READ_LOGS` (logcat per event) and `… android.permission.DUMP` (dumpsys wifi per event).

## Master app – controlling 5–10 slave phones

```
           ONT (DUT)  ── Wi-Fi ──  slave 1..10  (ONT WiFi Heatmap app, slave mode ON)
              │                          ▲   │  TCP 47877: hello / status / results
          LAN / Wi-Fi                    │   ▼
          Master phone  ── UDP 47878 beacon ──►  (auto-discovery)
          (ONT WiFi Master)   TCP 5299 throughput server (TC2)
```

1. Install **ONT-WiFi-Master.apk** on one phone kept on the ONT network (it never toggles its own Wi-Fi). It starts a control server, a discovery beacon and a throughput server.
2. On each slave: Connect–Disconnect screen → switch on **Controlled by Master app** (optionally set a device name / the Master IP).
3. Master → **Timers** tab: OFF duration, iterations, gap, timeouts, ping targets, start delay, **stagger between devices** (0 = all phones drop Wi-Fi together to stress the ONT).
4. Master → **Devices**: select phones (tap; long-press to rename/forget) → **Start**, **Stop**, **Wi-Fi OFF N s → ON**, **Identify** (vibrate + beep).
5. Live per-device status (iteration, phase, RSSI, pass/fail, connect/IPv4/IPv6/ping averages, last failure reason).
6. **Results** tab: per-device runs with every iteration, **CSV** export and **Sync** to the same Google Sheet.

A slave is unreachable while its own Wi-Fi is OFF, so the Master sends the *whole plan*; each slave runs it autonomously, switches
Wi-Fi back ON by itself, reconnects and uploads results it queued while offline. Commands for an offline slave are queued and delivered when it reconnects.

## Google Sheet / Drive setup
See **[apps-script/README.md](apps-script/README.md)** — paste `Code.gs`, run `setup`, deploy as Web App, paste the URL in the app. The script builds a Dashboard, a master `Test_Sessions` index (now with avg DL/UL and links to the throughput heatmaps), `RSSI_Readings` (with DL/UL per point), an `ONT_Registry` per model+firmware+band, an `ONT_History` lookup with dropdowns, **`CD_Runs`** + **`CD_Iterations`** for Test Case 3, `Users` (max 5) and a `Sync_Log`.
**Already deployed the first version?** Paste the new `Code.gs`, then *Deploy → Manage deployments → ✏ → Version: New version* (same URL). The new tabs/columns are created automatically on the next sync.

## Permissions (asked on first launch)
* **Location (precise)** — Android only exposes SSID/BSSID, scan results and cell info with it. Keep Location **ON**.
* **Phone state** — network type / cellular details.
* **Nearby Wi-Fi devices** (Android 13+), **storage** (Android 10 only, for exports).
* Change Wi-Fi state, multicast (Master discovery), foreground service + wake lock (background tests) – granted at install.

## Build
```bash
./gradlew :protocol:test assembleRelease   # → app/…/app-release.apk + master/…/master-release.apk
```
Kotlin 2.1 · Jetpack Compose (Material 3) · AGP 8.7 · minSdk 29 · tester targetSdk 28 (see above) · master targetSdk 35.
No Google Play Services, no OpenCV, no native code — everything is plain Kotlin + Android framework.

```
protocol/      pure-Kotlin module shared by both apps (JVM unit-tested in CI):
               CD models + summary, CdDiagnosis (failure reasons), control protocol (JSON lines),
               discovery beacon, WTH1 throughput client/server, CSV + Sheet payloads
app/src/main/java/com/marquis/wifiheatmap/
  cd/          WifiLink (toggle, supplicant/IP state, MAC), Pinger (ICMP bound to Wi-Fi), CdEngine (TC3),
               SlaveAgent (Master link), TestRuntime + TestService (background)
  radio/       WifiReader, CellularReader, CaptureEngine, ThroughputRunner (TC2), MasterDiscovery
  floorplan/   FloorPlanAnalyzer (walls, corners, doors/gates, ONT snapping, auto-placement)
  heatmap/     HeatCore (path-loss fit + IDW field, palette), HeatmapRenderer (final image)
  export/      CSV / PDF / JPG to Downloads, share sheet
  sync/        SyncClient → Apps Script Web App
  data/        Models, JSON session store, 5-user store, settings
  ui/          Compose screens + zoomable FloorPlanCanvas
master/        ONT WiFi Master app (MasterHub: control server + beacon + throughput server, Compose UI)
apps-script/   Code.gs (Sheet + Drive backend) and setup guide
tools/         wifi_test_server.py – WTH1 throughput server for a wired PC
```

## Notes & limits
* Android refreshes `WifiInfo` RSSI every ~3 s while the screen is on, so a 12 s capture typically contains 4–6 distinct readings (all 12 one-second samples are stored).
* Wi-Fi scans are OS-throttled (4 per 2 min); the live RSSI used for capture is not affected.
* Door/gate detection works best on clean architectural drawings (dark walls on light background). Photos of hand sketches work but may need the ONT/points placed manually.
* The signing key in `keystore/` is for internal distribution only, so each CI build installs over the previous one.
* Upgrading from v1.0: the tester app now targets API 28; Android installs it over v1.0 normally (same key).
* The Ookla client uses the OoklaServer HTTP interface on port 8080 (`/speedtest/latency.txt`, `/speedtest/random4000x4000.jpg`, `/speedtest/upload.php`, with `/download` + `/upload` fallbacks). Ping = TCP connect RTT (min of 10), jitter = mean |Δ| between samples – same method as the Ookla CLI. Results can differ a few % from the Ookla app, which picks server-specific stream counts.
* Throughput over LAN measures the Wi-Fi hop only if the server is wired to the ONT; a Master phone on Wi-Fi adds its own Wi-Fi hop (fine for relative comparisons).
* Mesh/extender setups: an iteration that reconnects to a different BSSID of the same SSID still passes, and the BSSID is recorded.
