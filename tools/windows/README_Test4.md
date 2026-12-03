# Test Case 4 – ONT boot-up cycle (Windows laptop)

`Run_Test4.bat` → `ONT_Bootup_Test.ps1`. **The script never switches the ONT power.** Your PDU / APC power
script does the power cycles shown in the flow chart. This script only watches the laptop side and measures
each boot-up.

## Setup
1. Connect the laptop to the ONT by **Ethernet and Wi-Fi**. Tick *Connect automatically* on the Wi-Fi profile.
2. Double-click `Run_Test4.bat`. It asks first **how many ONT boot-ups to capture**, then for the ONT IP,
   whether IPv6 is mandatory, the marker file, the ONT details, and the Telnet/SSH and web-GUI logins.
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
- The ONT's own view (optional): connected clients, port or Wi-Fi band, link speed, IP address, IP
  allocation time, LAN port status and ONT uptime. The ONT uptime gives the exact ONT kernel start time.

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

## ONT access (Telnet / SSH / web GUI)
- **Telnet** is built in (PuTTY-style auto-login, `--More--` paging, `su` / `enable` steps).
- **SSH** uses `plink.exe` from PuTTY. On first contact the host key is accepted once.
- **Web GUI**: the login form is auto-detected (hidden token fields are kept), or set `gui.loginUrl`,
  `gui.loginBody` and `gui.passwordEncoding` (`plain`, `base64`, `md5`, `sha256`, `sha256-token`). Status pages
  go in `gui.pages`.
- All commands and pages are in **`ont_profile.json`**. The `generic-linux` profile covers busybox ONTs
  (`/proc/net/arp`, DHCP leases, `brctl`, `wl` / `iw` station lists, `/sys/class/net/*/speed`, uptime).
  For a vendor CLI, fill in the `custom` profile and run with `-OntProfile custom`.
- **Read-only guard:** commands such as reboot, reset, restore, factory, set, save or commit, and GUI pages with
  an action name, are always skipped.
- The raw outputs of every query are saved in `ont_raw\`, so the parsers can be tuned to your firmware.

## Outputs (`results\<PC>_<RunId>\`)
- `ONT_Bootup_….csv`: one row per boot × medium, with 75 columns including the KPI verdicts and the root cause.
- `…_ONT_clients.csv`: ONT clients and port status for every boot.
- `.html` and `.pdf`: KPI pass/fail per medium, timing statistics, 3 charts, failure causes, iterations,
  ONT client view, setup.
- `.json`, `.log` (Windows DHCP / DHCPv6 / WLAN / NCSI events) and `ont_raw\`.

## Examples
```
Run_Test4.bat
Run_Test4.bat -Iterations 250 -PowerOnMarker C:\pdu\ont_on.txt -OntCli telnet -OntUser admin -OntGui
Run_Test4.bat -Iterations 20 -WifiAdapter none            (Ethernet only)
Run_Test4.bat -Iterations 20 -Ipv6Optional -WifiKick
powershell -File ONT_Bootup_Test.ps1 -Demo                (sample report, touches nothing)
```
