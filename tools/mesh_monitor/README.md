# Mesh hub for Test 6 (lab PC)

`mesh_hub.py` runs on the laptop or PC wired to an ONT LAN port. M1, M2 and M3 are bridged to the ONT, so that one machine reaches every node.
It polls the nodes over SSH with read-only commands, detects the topology, tracks every client, takes the live KPIs and failure logs from the
test phones running Test 6, and serves the live web map.

## One-time setup

1. Install Python 3.8+ and run `pip install "paramiko<4"`. Paramiko 4 and later dropped the `ssh-rsa` / `ssh-dss` host keys that older dropbear servers (like the ONT's) offer. If PuTTY is installed, the hub can also log in through its `plink.exe` (automatic fallback; force it with `"ssh": "plink"` on a node).
2. Copy this folder to the laptop, for example `C:\MeshHub`.
3. Run `python mesh_hub.py --init`. This writes `lab.json`.
4. Edit `lab.json`: `ip`, `user` and `password` of each node.
   * **ONT login** (pre-condition: SSH enabled on the ONT from the ACS, and the L2 / shell password). The hub repeats the PuTTY steps:
     SSH to the gateway IP on port 22 as `admin` with the admin password → the ONT's CLI → types `sh` → answers the shell password →
     Linux shell. In `lab.json` that is `"user": "admin"`, `"password": "<admin password>"` and
     `"shell": {"enter": "sh", "password": "<shell password>"}`. The same `shell` block works on any node whose SSH lands in a CLI;
     leave it out where SSH opens a shell directly (the MediaTek agents logged in as `root`).
   * Check the logins before a run: `python mesh_hub.py --test-login` (or `--test-login ONT`). It shows the login steps with the passwords hidden and the output of `id`, `uname -a` and `iw dev`.
   * Agent IPs unknown? `python mesh_hub.py --find-agents` logs in to the ONT, lists the hosts in its ARP table / DHCP leases and shows which answer SSH.
   * The shell stays open between polls (one login per node, not one per poll). Only read-only commands are sent. Leave `"parent": "auto"` and `"backhaul": "auto"` on the agents and the hub
   works the topology out by itself (see below). Set them only to force a value.
   * ONT (Zyxel, mac80211): `"driver": "iw"`, `radios` `wlan1` = 2.4 GHz, `wlan0` = 5 GHz, `backhaulBss` `["wlan0-vap2"]` (hidden EasyMesh backhaul).
   * Agents (MediaTek): `radios` `ra0` = 2.4 GHz, `rax0` = 5 GHz, `apcli` `["apcli0", "apclix0"]`.
   * `leases: true` on the node running DHCP (the ONT), so clients get IPs and host names.
   * `zones`: RSSI ring limits, default good −60, moderate −70, poor −80 dBm (keep them equal to the app's).
   * `lanPorts` (optional, per node): bridge ports that are Ethernet, if the automatic guess (anything not `ra*`, `rax*`, `apcli*`, `wlan*`, `wds*`, `br*`) is wrong.
   * `eventCmds` (optional, per node): the commands run when a failure is captured. Defaults below.
5. Allow TCP 8080 in the laptop's firewall (the phones post to it).

Try the map without any SSH: `python mesh_hub.py --demo`.

## Each run

```
python mesh_hub.py                 # prints the web-map URL and the Hub URL for the phones
```

1. Open the printed `http://<laptop>:8080/` in Chrome or Edge.
2. On each test phone: home → **Mesh live monitor** → *Hub URL* = `http://<laptop>:8080`, pick Star / Daisy / Hybrid, name the units, **Start**.
3. Use the phones normally, walk between units, change the topology. Every event shows in the timeline; failures get a **logs** link.
4. Stop on the phones (they save PDF + CSV to `Download`), then `Ctrl+C` the hub. Everything is in `mesh_logs/session_<date>_<time>/`.

The map fits the whole topology in the card: a Daisy chain is drawn left to right, Star and Hybrid top to bottom.
Mouse wheel or **+ / −** zooms, drag pans, **Fit** or a double-click shows everything again, **⛶** goes full screen.
Your zoom stays while the map refreshes and resets to Fit when a node moves.

Optional video source on the LAN (to keep the internet out of the video KPI): set the app's *Video source* to
`http://<laptop>:8080/video?bytes={bytes}`.

## EasyMesh controller on the ONT (ONT login only)

The lab ONT runs Realtek's EasyMesh stack (`map_controller`, `zyMAPSteer`, config `/etc/config/rtkmap`). With `"rtkmap": true` on the ONT
(the default in `--init`), every poll also reads, read-only:

| File | Gives |
|---|---|
| `/tmp/topology_json` | the controller's mesh tree: each agent (MAC, IP, parent, backhaul) with its Wi-Fi stations and LAN neighbours |
| `/tmp/log/meshlog` | the controller's steering log: BTM steering requests and results, joins / leaves per BSS with reason codes, timeouts |
| `/tmp/map_status` | EasyMesh onboarding state |

So agents you cannot log in to, or that are not in `lab.json`, are still drawn with their clients, and every steer the controller makes
appears in the timeline with its exact time, target BSS, BTM result (e.g. *rejected, no suitable candidate*) and the leave reason code.
New event types: **Steering request** (BTM accepted), **Steering request rejected** and **Client timed out** (the last two capture logs).
Steers seen in the controller log are not reported a second time from the poll-to-poll comparison.
Each failure folder also gets the last 200 meshlog lines, `topology_json` and the tail of `easymesh_log.txt` from the ONT.
Field names were checked on the lab ONT with M1 + M2 joined (2026-12-17): per agent `mac_address`, `serial_number`, `model_name`, `child_band`,
`child_rssi` (dBm + 110: 85 → −25 dBm, matching the ONT's own *Show AP Details* page; other scales: `"controllerRssi": "rcpi" | "percent" | "dbm"` in lab.json),
`child_downlink` / `child_uplink` (backhaul PHY) and `child_last_data_*_in_bps` (backhaul traffic); per client `station_mac`,
`station_connected_band`, `last_data_*_in_bps`. `station_rssi` (same scale) is 0 for clients the controller has no measurement for yet; those are drawn grey on the outer ring until it reports one.
The MAC that the ONT's ARP / DHCP table holds for an agent's lab.json IP (its host MAC, e.g. M1 `32:15:77:72:4b:13`) also counts as that agent, never as a client.
The controller gives agents no IP (`"UNKNOWN"`), so tell the hub which agent is which by MAC: `"mac": "30:bd:13:69:1b:98"` on M1 in lab.json.
`--find-agents` prints each agent's MAC, model and serial number (the serial is on the AP's label).

## Adding another gateway or AP (other vendors)

Any node whose Wi-Fi driver answers `iw` (mac80211 / nl80211) works with `"driver": "iw"` and `"radios": "auto"`:
the hub then reads every interface `iw dev` lists as `type AP`, works out 2.4 / 5 / 6 GHz from the channel, and merges
extra SSIDs (guest, backhaul) of one radio into that radio. No interface names are needed.

The CLI-to-shell step is set per node. Two lab gateways so far:

| Gateway | After SSH login (`admin`) | `"shell"` in lab.json |
|---|---|---|
| Zyxel (prompt `>`) | `sh`, then `Password:` | `{"enter": "sh", "password": "<L2 password>"}` |
| Quagga CLI (prompt `AONT#`) | `shell`, then `Password2:` | `{"enter": "shell", "password": "<shell password>"}` |

```json
{"id": "ONT", "ip": "192.168.1.1", "user": "admin", "password": "<admin password>",
 "shell": {"enter": "shell", "password": "<shell password>"},
 "driver": "iw", "radios": "auto", "rtkmap": false, "leases": true}
```

What the hub reads on the second gateway (checked with its `--discover` output, 2026-12-21: OpenWrt 21.02, `iw` 5.19):
2.4 GHz `wlan0-0`, 5 GHz `wlan1-0` plus hidden backhaul BSSs `wlan1-4` / `wlan1-5`. An agent on Wi-Fi backhaul appears as a
4-address station on an `AP/VLAN` interface (`wlan1-5.sta2`); the hub treats every station on an `AP/VLAN` interface as a mesh agent,
never as a client, and draws it as `Agent-XXXX` when its MAC is not in lab.json. The gateway's virtual MACs
(`92:` / `a2:` / `a6:f0:4c:43:a2:8x` next to `90:f0:4c:43:a2:80`) are matched to their unit even though the first byte differs.
An agent whose SSH is closed but that has a complete ARP entry on the gateway, or a backhaul link, is shown as online.

Its mesh controller writes `/tmp/mesh_nwa_info.json` (read by `nwamesh.py`, on by default for an `iw` root, `"nwa": false` turns it off):
every agent with IP, serial, model, online state, its `next-hop` (the parent unit; a router id is the unit's MAC as a little-endian
number) and the active link's medium (`wifi-5` / `wifi-24` / Ethernet) and data rate, plus Wi-Fi and Ethernet clients per agent.
That gives the real tree even when the agents' SSH is closed. Without the file, agents learned in the gateway's bridge table on the
port that carries another agent's Wi-Fi backhaul are drawn behind that agent. `/tmp/ussawifievent.log` adds events:
**Agent backhaul dropped** (failure, with the 802.11 reason code), **Agent backhaul connected**, **Client disassociated** (reason code)
and **Channel change**. That log's clock is not the gateway's local time, so its lines are timed when the hub first sees them.

`"rtkmap": false` because only the Zyxel has the Realtek EasyMesh controller files; agents behind another gateway are still found
from their backhaul station on the gateway's radios and from the bridge tables, when their MACs are in lab.json.

Agents that accept TCP port 22 but close it at once (paramiko: *Error reading SSH protocol banner*) are reported once on the console
and on the map; put `"ssh": false` on them in lab.json to stop trying. They are still drawn from the gateway's mesh controller data,
bridge table and ARP table.

To see what a new device offers, run `python mesh_hub.py --discover ONT`. It runs read-only commands (interfaces, `iw` station and
survey dumps, other Wi-Fi tools, bridge, ARP and leases, mesh / steering processes and files, `ubus list`) and saves
`discover_ONT.txt` with the passwords masked. Send that file to have the device's controller or driver added.

## How the topology is detected

| Link | Evidence |
|---|---|
| Wi-Fi backhaul | the agent's `apcli` link (MediaTek MacTable) points at its uplink's MAC, or the agent's backhaul STA is seen on another node's radio or backhaul BSS (`wlan0-vap2` on the ONT) |
| Ethernet backhaul | the agent's MACs are learned in another node's bridge table on an Ethernet port. The nearest such node (no other candidate on that port) is the parent, which separates Daisy from Star |
| Ethernet clients | non-node MACs learned on Ethernet ports (not Wi-Fi clients, not multicast, aged < 120 s), placed on the nearest node |

### Traffic (Mb/s now)

| Where | From |
|---|---|
| Wi-Fi client | the station's byte counters (`iw station dump`), where the driver gives them |
| Ethernet client | its bridge port's byte counters (`/proc/net/dev`, e.g. `eth1.0`, or `eth1` when only the parent counts). A port with one client is that client's rate; a shared port shows the port total. Not available for clients of an agent without SSH |
| Wi-Fi backhaul link | the gateway's station counters for the agent's backhaul STA; deeper links from the controller's `total-bytes-rx/tx` in `mesh_nwa_info.json` |
| Node "↓ Mb/s" | its AP radios plus its Ethernet client ports (not the backhaul to other agents). An agent without SSH: its link minus its child agents' links |

If a port shows 0 while a client streams, the switch or NAT offload is forwarding that traffic in hardware without passing the Linux counters.

MACs of one unit are matched by adjacency (bytes 2–5 equal, last byte within 16, locally-administered bit ignored), the same way the app groups radios.
The shape is **Star** (all agents on the ONT), **Daisy** (a chain) or **Hybrid**, with **E** (all Ethernet), **W** (all Wi-Fi) or **X** (mixed) backhaul,
for example `S-W`, `D-E`, `H-X`, the IDs of the topology guide. A change of parent, backhaul medium or shape is a `TOPOLOGY_CHANGE` / `BACKHAUL_CHANGE` event.

## Events

| Event | From | Log capture |
|---|---|---|
| AP steer, band steer (any client) | hub: a client changes node / band between polls; phone: BSSID change | yes |
| Wi-Fi client left (missing for more than `leaveGraceSec`, default 20 s; shorter drop-outs only fade the client on the map) | hub | yes |
| Agent timed out on the controller (meshlog timeout for an agent's own backhaul or host MAC) | ONT controller | yes |
| Wi-Fi disconnected, gateway / internet ping failure > 20 s, video buffering > 2 s | phone | yes |
| Topology change, backhaul change, node unreachable | hub | yes |
| Client joined, Ethernet client joined / left, node back, speed burst, mark | hub / phone | no |

Failures within 5 s of each other share one folder (a roam seen by the hub and by the phone). Each folder holds `event.json`,
`snapshots_before.jsonl` (60 s), `snapshots_after.jsonl` (15 s), `node_<ID>_now.txt` and `node_<ID>_after.txt` from every node,
and `phone_<name>/` with the phone's logcat, samples, probes and dumpsys.

Default `eventCmds` (read-only): ONT `date; uptime; dmesg | tail -n 400; logread | tail -n 400; iw dev; iw dev <each> station dump; bridge fdb show; cat /proc/net/arp`;
agents `date; uptime; dmesg | tail -n 400; logread | tail -n 400; cat /proc/net/arp; brctl showmacs br0; client_db.txt`.

## HTTP endpoints

| | |
|---|---|
| `GET /` | web map |
| `GET /snapshot.json` | nodes, clients, topology, phones, last 300 events |
| `GET /events.csv` | all events of the session |
| `GET /files/...` | the session folder (event logs) |
| `GET /video?bytes=N` | N random bytes (LAN video / speed source) |
| `POST /phone` | phone status every 2 s (`PhoneStatus` JSON from the app) |
| `POST /phone/log` | one failure folder from a phone |
| `POST /mark` | marker in the timeline |

## Collector notes (unchanged from the Mesh Monitor collector)

* The ONT driver gives no per-client byte counters, retries or connected time, and its survey has no `[in use]` mark (matched by frequency).
* MediaTek `iwpriv <if> show stainfo` prints to the kernel log; the collector writes a marker line to `/dev/kmsg` before each dump. That is the only write.
* `python mesh_collector.py --parse dmesg.txt` tests the MacTable parser on a saved output. `python -m unittest test_mesh_hub.py` runs the offline tests.
