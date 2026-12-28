# Test audit – where results can be wrong or slow (app 1.7.0 → 1.8.0)

Every test was checked by reading its code and, for the Android behaviour, the Android 10 / 11 / 14 source.
**Nothing here was reproduced on a phone yet.** *Fixed* = in 1.7.1, *Fixed in 1.8.0* = in the change after it, *Open* = not changed.

Impact: **High** = can turn a PASS into a FAIL or the reverse · **Medium** = a wrong number in the report · **Low** = small error or slow app.

## False "Wi-Fi disconnected" (all tests) – Fixed

**Cause.** When the app is minimized, the screen goes off or a call screen covers it, Android takes away its location access and hides three
fields: SSID (`<unknown ssid>`), BSSID (`02:00:00:00:00:00`) and network ID (`-1`). The tests used the network ID / BSSID to decide "connected",
so they saw a disconnect although Wi-Fi was up.

**Fix.**
1. The test services are now declared as *location* services, so Android keeps showing these fields while a test runs in the background.
2. One shared rule (`LinkState`) decides "connected" from the supplicant state and the frequency, which Android does not hide. If the name is hidden anyway, the test shows "AP hidden by Android" and never a disconnect, a power loss or a steer.
3. Wi-Fi stays out of power save and the CPU stays on during a run; the app asks once to be excluded from battery saving.

| Test | What went wrong in the background before |
|---|---|
| 1 / 2 Heatmap | Capture had no background service: it could pause, and the BSSID was blank, so a roam was not flagged |
| 3 Connect–disconnect | SSID could not be read → "not connected" → iteration FAIL; the link to the Master app dropped too |
| 4 Boot-up | Hidden BSSID = "ONT power loss" → extra power cut / aborted iteration |
| 5 Steering | "Wi-Fi lost" and "Reconnected" events, drops during the call → FAIL |
| 6 Mesh monitor | "Wi-Fi disconnected" failure with a log folder → FAIL |
| 7 Security (PR #4) | Same weakness, **still open**: see Test 7 |

**What Android still limits.** With the screen off, Android 14 source stops refreshing RSSI and link speed. Tests 5 and 6 now note how long the
screen was off, and the CSV has *AP hidden by Android* and *Screen on* columns. Ping, steer and disconnect results do not depend on RSSI.
If *Location* is switched off on the phone, the AP name stays hidden whatever the app does.

## Test 1 / 2 – RSSI and throughput heatmap

| # | Finding | Impact | Status |
|---|---|---|---|
| 1.1 | Android refreshes RSSI about every 3 s (6 s in some states), but the app samples every 1 s. 12 samples hold about 4 real readings, so σ and min/max look more certain than they are. | Medium | Open – use 20–30 s per point for final maps |
| 1.2 | If Wi-Fi drops during a capture, the point is still accepted with only a few samples. | Medium | Fixed in 1.8.0 – a point needs at least 80 % of its samples, otherwise the app asks to measure again |
| 1.3 | If the phone roams during a capture, both APs are averaged into one point. | Medium | Fixed in 1.8.0 – only the AP with the most samples is averaged, and the app advises to repeat the point |
| 1.4 | A blank BSSID could win the majority vote and hide the roam flag. | Medium | Fixed |
| 2.1 | Upload counts bytes handed to the phone's send buffer, not bytes the server received. Short or slow uploads read too high. | Low | Open – on normal runs the warm-up period removes this error; it matters only for short or slow uploads |
| 2.2 | The "faster than the Wi-Fi link" check is skipped when Android reports link speed 0. | Low | Open |
| 2.3 | Throughput runs after the RSSI window, so the two are not from the same moment. Stand still until both finish. | Low | By design |

## Test 3 – Connect–disconnect

| # | Finding | Impact | Status |
|---|---|---|---|
| 3.1 | An iteration passes when only **1** ping is answered (4 of 5 lost = PASS with a warning). | High | Fixed in 1.8.0 – more than 20 % loss is a FAIL (*Max ping loss*, editable) |
| 3.2 | Wrong password shown as "association rejected"; WAN down shown as an IPv6 problem. | High | Fixed in PR #3 (not merged) |
| 3.3 | If Android has not published the Wi-Fi network after 8 s, or refuses the ICMP socket, the ping is not tied to Wi-Fi and can go over mobile data → false PASS. | High | Fixed in 1.8.0 – without Wi-Fi the ping is not sent |
| 3.4 | State is polled every 100 ms: times have about ±0.1 s error and very short states can be missed. | Low | Open |
| 3.5 | With the screen off phones scan less, so auto-connect can look slower than it is. The screen now stays on while the test screen is open. | Medium | Fixed |

## Test 4 – ONT boot-up

| # | Finding | Impact | Status |
|---|---|---|---|
| 4.1 | T0 is the moment the phone joins Wi-Fi, not power-ON. The real boot time is longer than the reported times. The report names this T0 source. | Medium | By design – use the PDU time for the full boot time |
| 4.2 | Any Wi-Fi loss counts as an ONT power loss (channel change, deauth, walking away). | High | Fixed in 1.8.0 – Wi-Fi back within 20 s, or the ONT heard on air 3–20 s after the loss, is a short drop and not a power cut; the test keeps waiting for the real one |
| 4.3 | The phone may join another saved SSID and the app takes it as "ONT is up". | High | Fixed in 1.8.0 – another network does not count as "ONT up"; it is written in the timeline |
| 4.4 | Internet check and pings are not tied to Wi-Fi if Android has not published the network yet; mobile data can answer → "Internet up" too early. | High | Fixed in 1.8.0 – same rule as 3.3 |
| 4.5 | A series passes with 1 answered ping. | High | Fixed in 1.8.0 – same limit as 3.1 |
| 4.6 | The "link dropped during boot" warning exists, but the phone app never fills it. | Low | Fixed in 1.8.0 – short drops after the boot are counted and shown as a warning |
| 4.7 | The background service was stopped at the end although slave mode still needed it, and could be stopped during a run by Test 3. | Medium | Fixed |

## Test 5 – Steering during a call

| # | Finding | Impact | Status |
|---|---|---|---|
| 5.1 | A gateway reply slower than 200 ms counts as lost, because the timeout equals the probe interval. Weak signal or power save then looks like an interruption. | High | Fixed in 1.8.0 – a reply may take 1 s. Replies that arrive late in one bunch still show as a gap |
| 5.2 | The gateway address is read once. If it changes after a steer, all later probes count as lost. | High | Fixed in 1.8.0 – the probe follows the gateway, and a change is written as a mark |
| 5.3 | Rx / Tx kbps is for the whole phone (mobile data and other apps included), so "media stall" can be wrong. | Medium | Fixed in 1.8.0 – only the Wi-Fi interface is counted on Android 12+; before that, everything except mobile data |
| 5.4 | PCAPdroid runs as a VPN and has added 0.5–1.3 s to the RTT in an earlier run. With 5.1 this shows as heavy loss. | High | Partly – the longer timeout avoids the false loss, and the report says that PCAPdroid was recording. RTT stays higher with it |
| 5.5 | A normal mobile phone call also counts as "call active", even though it does not use Wi-Fi. | Medium | Fixed in 1.8.0 – only an app call (WhatsApp, Zoom…) counts; a mobile call is written as a mark |
| 5.6 | Steers in a period when the AP name was hidden got a false time and gap. They are now marked "exact time unknown", and "no steering seen" is INCONCLUSIVE instead of FAIL. | High | Fixed |

## Test 6 – Mesh live monitor

| # | Finding | Impact | Status |
|---|---|---|---|
| 6.1 | While Wi-Fi is down the internet ping is not tied to Wi-Fi, so mobile data answers it. Internet loss is under-reported exactly during a Wi-Fi drop. | High | Fixed in 1.8.0 – without Wi-Fi the ping counts as lost |
| 6.2 | Gateway replies slower than 500 ms (internet: 1 s) count as lost. | Medium | Fixed in 1.8.0 – 1 s for the gateway, 2 s for the internet |
| 6.3 | The 10-minute speed burst loads the link, but its pings still count in loss, jitter and MOS. | Medium | Fixed in 1.8.0 – pings during the burst are left out of loss, jitter and MOS |
| 6.4 | All samples and probes stay in memory and the full list is copied every 2 s. A 24 h run keeps over 400,000 records: slow app and slow report, or a crash on small phones. | Medium | Partly – the 2 s copy is gone, the app may use more memory and the run is saved every 30 s. Records still stay in memory: prefer runs up to 12 h |
| 6.5 | Time with a hidden AP name was counted for a nameless unit, and could give a false "sticky client" remark. | Low | Fixed |

## Test 7 – Wi-Fi security (only in PR #4)

| # | Finding | Impact | Status |
|---|---|---|---|
| 7.1 | "Connected" needs the network ID and SSID. In the background both are hidden, so a **wrong password that did connect would be reported as rejected**, and the control would fail. | High | Open – use `LinkState` and the test service when PR #4 is updated |
| 7.2 | The test network is WPA2-PSK only, so the control fails on a WPA3-only SSID. | High | Open |
| 7.3 | Start and end time are both written at the end of the run. | Low | Open |

## New checks in 1.8.0

- **Ready to test?** On the screens of Tests 3 to 6 the app shows what would spoil the result: Wi-Fi or Location off, weak signal, VPN / PCAPdroid, mobile data (Test 5), low battery, battery saving, little storage, no Wi-Fi log access. *Fix* opens the setting. Tests 5 and 6 also write these points in the report.
- **Recovery.** Tests 5 and 6 save the run every 30 s. If the phone closes the app, the report up to that point is built at the next start and marked as recovered.
- **Stop after fails (Test 3).** The run stops after N failed iterations in a row, so the ONT can be checked while it is still in the failed state. 0 = off (default).

## Not the same on the laptop

The Windows scripts of Tests 3 and 4 still pass a ping with one reply. Compare phone and laptop ping results with this in mind.
An older run (or a laptop file) that passed with more loss keeps its old rule when it is imported.

## Still open

1.1 (RSSI refresh of Android), 2.1, 2.2, 3.4, 6.4 (partly), and Test 7, which must use `LinkState` before PR #4 is merged.

## How to check the fix on a phone

1. Install 1.8.0, open it once, allow Location (*While using the app* is enough) and accept the battery question.
2. Start Test 6 next to the ONT. Minimize for 2 min, switch the screen off for 2 min, then take a phone call.
3. Expect no "Wi-Fi disconnected". The CSV shows *Connected = Yes* throughout and *AP hidden by Android = No*.
4. Power the ONT off for 10 s: one real "Wi-Fi disconnected" must still appear.
5. Test 4: switch the phone's Wi-Fi off and on within 10 s. The run must ignore it and keep waiting. Then cut the ONT power: the iteration must start.
6. Test 6: start a run, wait 2 min, close the app with *Force stop* and open it again. A recovered report must appear.
