# Wireshark packet capture + packet root cause (Test 3 & Test 4, Windows laptop)

**Versions:** PCAP_RootCause.ps1 1.0.2 · Pcap_Tools.ps1 1.0.0 · WiFi_ConnDisc_Test.ps1 1.1.0 · ONT_Bootup_Test.ps1 1.4.0

## One-time setup
1. Install **Wireshark** (https://www.wireshark.org/download.html). In the installer keep **Npcap** ticked.
2. Keep all files of this kit in one folder (the test scripts load `Pcap_Tools.ps1`, `Pcap_Supervisor.ps1`, `PCAP_RootCause.ps1` from next to themselves).

## Running
- `Run_Test3.bat` / `Run_Test4.bat` as before. When Wireshark is installed they ask
  **"Wireshark packet capture + packet root cause? y/n"** (Enter = yes).
- Capture runs hidden in the background on the adapters under test (Test 3: laptop Wi-Fi; Test 4: Ethernet and/or laptop Wi-Fi).
  Test 3 disables the Wi-Fi adapter every iteration and Test 4 loses the link at every power cut: the capture restarts by itself
  each time (`pcap\<MEDIUM>_capture_log.txt` shows every restart).
- At the end of the run the packet analysis runs automatically and opens `pcap_analysis\rootcause_report.html`
  (Test 3: when an iteration failed; Test 4: always - every boot gets a timeline).
- Re-analyse any old run: drag its result folder onto `Run_PCAP_RootCause.bat`.
- Command line: `Run_Test4.bat -Capture` · `-NoCapture` · `-SnapLen 0` (full packets; default keeps 1024 bytes per packet, enough for DHCP/DNS/RA/NCSI and much smaller files).

## What the analysis checks (in this order, first failure = packet verdict)
| Layer | Evidence in the packets | Codes |
|---|---|---|
| Capture | a capture file covers the iteration | NO-CAPTURE, NO-TRAFFIC |
| Wi-Fi | EAPOL 4-way handshake: msg 1/2 repeated, never msg 3 | RC-L2-HANDSHAKE |
| DHCPv4 | DISCOVER/REQUEST without OFFER/ACK, NAK, DECLINE, ARP conflict, slow ACK | RC-L3-DHCP4-TIMEOUT / -NOACK / -NAK, RC-L3-IP-CONFLICT |
| IPv6 | RS without RA, RA router lifetime 0, RA without prefix (M=0), DHCPv6 Solicit unanswered, DAD conflict, prefix change | RC-L3-V6-NO-RA / -RA-LIFETIME0 / -NO-PREFIX, RC-L3-DHCP6-TIMEOUT, RC-L3-V6-DAD |
| DNS | queries unanswered, SERVFAIL, REFUSED, answers only after N s | RC-WAN-DNS-NOANSWER / -SERVFAIL, OBS-DNS-LATE |
| Internet | ping without reply, ICMP *network unreachable* from the ONT, TCP SYN unanswered, NCSI 200 / redirect | RC-WAN-UNREACHABLE / -NOREPLY / -TCP-NOANSWER, OBS-HTTP-REDIRECT |
| Boot timing (Test 4) | DHCPACK vs first Internet answer | OBS-WAN-LATE (WAN came up N s after the LAN) |

Each row also says whether the packets **agree** with the app's fail stage, and shows the Windows event-log cause the test decoded.
Per failed iteration you get `iterNNN_<MEDIUM>_<code>.pcapng` with only that iteration's packets.

## Limits (be honest in the report)
- A normal Windows capture sees only the laptop's own traffic, **not** 802.11 management frames (association, deauth reason codes).
  For those, the Windows event-log cause column is the evidence.
- It does not see the Android phones' traffic in Test 3 on phones - use PCAPdroid on the phone for that.
- No ONT login, no ONT power control: the kit only listens on the laptop.
