# Test Case 4 – ONT boot-up cycle (Windows laptop)

`Run_Test4.bat` → `ONT_Bootup_Test.ps1`. **The script never switches the ONT power.** Your PDU / APC power
script does the power cycles shown in the flow chart. This script only watches the laptop side and measures
each boot-up.

## Setup
1. Connect the laptop to the ONT by **Ethernet**, and the Android phone by **Wi-Fi**. On the phone open
   ONT WiFi Heatmap → **ONT boot-up cycle (Test 4)** and start it with the same number of iterations.
   (The laptop Wi-Fi can be measured too – tick *Connect automatically* on its Wi-Fi profile.)
2. Double-click `Run_Test4.bat`. It asks first **how many ONT boot-ups to capture** (Enter = 10), whether to
   also measure the laptop Wi-Fi, then the ONT IP, whether IPv6 is mandatory, the marker file and the ONT details.
   There is **no ONT SSH / Telnet / GUI login** in this test.
3. Start or keep running your power script. Ctrl+C stops the test, and the results so far are kept.

## What is measured per boot, per medium (Ethernet and Wi-Fi)
- ONT power loss, and the number of power cuts seen in the cycle.
- T0, the ONT power-ON time.
- Link up or Wi-Fi association, with the SSID, BSSID, band, channel, RSSI and rate.
- IPv4: obtained yes/no, time from T0 and from link-up, gateway, DNS, DHCP server and lease. Also whether a new
  DHCP lease was issued after the boot (Windows `DHCPLeaseObtained`). APIPA is flagged.
- Global IPv6: obtained yes/no, times, origin (SLAAC or DHCPv6), router and DNS.
- ONT LAN IP reachable, Internet IPv4 and IPv6 (the first reply from 8.8.8.8 and from 2001:4860:4860::8888),
  and Windows NCSI "Internet" for IPv4 and IPv6.
- **10 × ping to 8.8.8.8 and 10 × ping to 2001:4860:4860::8888 with a 1000 ms gap**, sent from each medium's
  own address. All series run in parallel.

## ONT power-ON time (T0) – recommended: a marker file
Without a marker, T0 is estimated as *last power cut seen + 2 s*. The laptop cannot see a power cut while the
ONT's Ethernet port is still down. If the ONT was cut again during a short ON window (3–10 s), the estimate is
early by that window.

For the exact time, have the power script write a marker file right after the **final** power-ON. Then run the
test with `-PowerOnMarker C:\pdu\ont_on.txt`.

| Power script | Line to add after the final power-ON |
|---|---|
| Python | `open(r"C:\pdu\ont_on.txt","w").write(str(int(time.time()*1000)))` |
| PowerShell | `[DateTimeOffset]::Now.ToUnixTimeMilliseconds() \| Set-Content C:\pdu\ont_on.txt` |
| Batch | `echo on> C:\pdu\ont_on.txt` (the file time is used) |

## Outputs (`results\<PC>_<RunId>\`)
- `ONT_Bootup_….csv`: one row per boot × medium, with 75 columns including the KPI verdicts and the root cause.
- `.html` and `.pdf`: KPI pass/fail per medium, timing statistics, 3 charts, failure causes, iterations,
  setup.
- `.json` and `.log` (Windows DHCP / DHCPv6 / WLAN / NCSI events).

## Examples
```
Run_Test4.bat
Run_Test4.bat -Iterations 250 -PowerOnMarker C:\pdu\ont_on.txt
Run_Test4.bat -Iterations 20 -WifiAdapter none            (Ethernet only)
Run_Test4.bat -Iterations 20 -Ipv6Optional -WifiKick
powershell -File ONT_Bootup_Test.ps1 -Demo                (sample report, touches nothing)
```

## Android phone (Wi-Fi client)
ONT WiFi Heatmap app → **ONT boot-up cycle (Test 4)**. Iterations default to 10. Keep the screen open (it stays
awake). For each boot it records Wi-Fi association, IPv4, global IPv6, ONT LAN reply, Internet IPv4 / IPv6,
Android validation (the phone's equivalent of NCSI) and 10 + 10 pings at 1000 ms. It writes a CSV with **the same
75 columns** as the laptop CSV, plus a PDF, to `Download/ONT_Heatmaps`. Windows-only columns (DHCP lease obtained,
APIPA) and ONT-login columns (ONT kernel start, ONT sees this client) stay empty.
