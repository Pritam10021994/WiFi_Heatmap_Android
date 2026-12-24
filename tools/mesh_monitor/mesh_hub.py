#!/usr/bin/env python3
"""Mesh hub for Test 6 (Test6_Mesh_Live) of the ONT WiFi Heatmap app.

Run it on the laptop / PC wired to an ONT LAN port. It
  * polls the ONT and every agent (M1, M2, M3) over SSH with mesh_collector.py (read-only commands),
  * detects the topology (Star / Daisy / Hybrid, Ethernet or Wi-Fi backhaul) and every change of it,
  * tracks every client (Wi-Fi and Ethernet), its RSSI zone, roams and band steers,
  * receives live KPIs and failure events from the test phones running Test 6 (POST /phone),
  * captures node logs (dmesg / logread / station tables / bridge table) for every failure event and stores
    them next to the phone's own logs (POST /phone/log) in one folder per event,
  * serves the live web map at http://<this PC>:8080/ .

    pip install paramiko
    python mesh_hub.py --init            # writes lab.json (edit IPs / logins)
    python mesh_hub.py                   # live lab
    python mesh_hub.py --demo            # simulated lab, to try the web map without SSH

Pure standard library apart from paramiko (only needed for the live lab). Python 3.8+.
"""
import argparse
import concurrent.futures as cf
import collections
import datetime
import html
import json
import os
import pathlib
import random
import re
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

HERE = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import mesh_collector as mc  # noqa: E402
import rtkmap
import nwamesh  # noqa: E402

ZONES = {"good": -60, "moderate": -70, "poor": -80}
FAILURES = {"AP_STEER", "BAND_STEER", "CLIENT_LEAVE", "TOPOLOGY_CHANGE", "BACKHAUL_CHANGE", "NODE_DOWN",
            "WIFI_DISCONNECT", "GATEWAY_PING_FAIL", "INTERNET_PING_FAIL", "VIDEO_STALL", "STEER_REJECTED", "CLIENT_TIMEOUT",
            "AGENT_TIMEOUT", "BACKHAUL_DROP"}
LABELS = {"AP_STEER": "AP steer", "BAND_STEER": "Band steer", "CLIENT_JOIN": "Client joined", "CLIENT_LEAVE": "Wi-Fi client left",
          "WIRED_JOIN": "Ethernet client joined", "WIRED_LEAVE": "Ethernet client left", "TOPOLOGY_CHANGE": "Topology change",
          "BACKHAUL_CHANGE": "Backhaul change", "NODE_DOWN": "Node unreachable", "NODE_UP": "Node back",
          "WIFI_DISCONNECT": "Wi-Fi disconnected", "WIFI_RECONNECT": "Wi-Fi reconnected", "GATEWAY_PING_FAIL": "Gateway ping failure",
          "INTERNET_PING_FAIL": "Internet ping failure", "VIDEO_STALL": "Video buffering", "ROAM": "Roam (same unit)",
          "THROUGHPUT": "Throughput test", "MARK": "Mark", "CHANNEL_CHANGE": "Channel change",
          "STEER_REQUEST": "Steering request (BTM accepted)", "STEER_REJECTED": "Steering request rejected", "CLIENT_TIMEOUT": "Client timed out",
          "AGENT_TIMEOUT": "Agent timed out on the controller", "BACKHAUL_DROP": "Agent backhaul dropped",
          "BACKHAUL_UP": "Agent backhaul connected", "CLIENT_DISASSOC": "Client disassociated"}
# read-only commands run on every online node when a failure event is captured (override with "eventCmds" in lab.json)
EVENT_CMDS = {
    "iw": ["date", "uptime", "dmesg | tail -n 400", "logread 2>/dev/null | tail -n 400", "iw dev",
           "for i in $(iw dev | awk '/Interface/{print $2}'); do echo \"== $i\"; iw dev $i station dump; done",
           "bridge fdb show 2>/dev/null || brctl showmacs br0", "cat /proc/net/arp",
           "tail -n 200 /tmp/log/meshlog 2>/dev/null", "cat /tmp/topology_json /tmp/airtel_mesh_topology /tmp/map_status 2>/dev/null",
           "f=$(find /tmp /var -name easymesh_log.txt 2>/dev/null | head -n 1); [ -n \"$f\" ] && tail -n 300 \"$f\"",
           "cat /tmp/mesh_nwa_info.json 2>/dev/null; tail -n 200 /tmp/ussawifievent.log 2>/dev/null; tail -n 150 /tmp/ai_controller.log 2>/dev/null"],
    "mtk": ["date", "uptime", "dmesg | tail -n 400", "logread 2>/dev/null | tail -n 400",
            "cat /proc/net/arp", "brctl showmacs br0 2>/dev/null || bridge fdb show",
            "cat ~/client_db.txt /client_db.txt /tmp/client_db.txt 2>/dev/null | tail -n 200"],
}


def now_ms():
    return int(time.time() * 1000)


def hhmmss(t_ms):
    return datetime.datetime.fromtimestamp(t_ms / 1000).strftime("%H:%M:%S")


def zone(rssi, z=ZONES):
    if rssi is None or rssi == 0 or rssi < -127:
        return "NONE"
    return "GOOD" if rssi >= z["good"] else "MODERATE" if rssi >= z["moderate"] else "POOR" if rssi >= z["poor"] else "BAD"


def safe(s):
    return re.sub(r"[^A-Za-z0-9._-]+", "-", str(s)).strip("-")[:60] or "x"


# =========================================================================== hub state
class Hub:
    def __init__(self, cfg, logdir, demo=False):
        self.cfg, self.demo = cfg, demo
        self.zones = dict(ZONES, **cfg.get("zones", {}))
        self.lock = threading.RLock()
        self.snap = {"nodes": [], "clients": [], "topology": {}}
        self.prev = None
        self.history = collections.deque(maxlen=int(180 / max(1, cfg.get("interval", 5))) + 5)
        self.events = collections.deque(maxlen=2000)
        self.phones = {}
        self.phone_keys = {}        # (device, type, t) -> event id
        self.folders = {}           # event id -> folder name
        self.last_capture = (0, None)
        self.seq = 0
        self.started = now_ms()
        self.session = pathlib.Path(logdir) / time.strftime("session_%Y%m%d_%H%M%S")
        (self.session / "events").mkdir(parents=True, exist_ok=True)
        self.nodes = [] if demo else [mc.Node(n) for n in cfg["nodes"]]
        self.raw = {}
        self.pool = cf.ThreadPoolExecutor(max_workers=8)
        self.sim = Sim(cfg) if demo else None
        self.meshlog = rtkmap.MeshlogTracker(self.started)
        self.ussa = nwamesh.UssaTracker()
        self.ctl_steer = {}         # client mac -> time of the last steer the controller logged

    # ------------------------------------------------------------------ collection
    def poll_once(self):
        if self.sim:
            snap, self.raw = self.sim.step(), {}
        else:
            futs = {n.cfg["id"]: self.pool.submit(n.poll) for n in self.nodes}
            self.raw = {k: f.result() for k, f in futs.items()}
            snap = mc.build(self.cfg, self.nodes, self.raw)
            root = next((n.cfg["id"] for n in self.nodes if mc.is_root(n.cfg)), None)
            if root and self.raw.get(root, {}).get("meshlog"):
                self.controller_events(self.raw[root]["meshlog"], snap)   # first, so poll diffs don't double-report steers
            if root and self.raw.get(root, {}).get("ussalog"):
                self.ussa_events(self.raw[root]["ussalog"], snap)
        self.ingest(snap)

    def controller_events(self, text, snap):
        names = {c["mac"]: c.get("name") or c.get("phone") or "" for c in snap["clients"]}
        def bss_info(b):
            if b in mc.BSS_MAP:
                return mc.BSS_MAP[b]
            owner = mc.mac_owner(b, {o["id"]: set(o.get("macs") or []) for o in snap["nodes"]})
            return (owner or "", "")
        node_macs = {o["id"]: set(o.get("macs") or []) for o in snap["nodes"]}
        for e in self.meshlog.feed(text, bss_info):
            agent = mc.mac_owner(e["mac"], node_macs)
            if agent:   # the "station" is a mesh node itself (its backhaul or host MAC), not a client
                if e["type"] == "CLIENT_TIMEOUT":
                    self.add("AGENT_TIMEOUT", source="controller", t=e["t"], node=agent, mac=e["mac"],
                             note=f"{agent} ({e['mac']}) timed out on the controller: backhaul link dropped or the agent stalled")
                continue
            if e["type"] in ("AP_STEER", "BAND_STEER"):
                self.ctl_steer[e["mac"]] = e["t"]
            self.add(e["type"], source="controller", t=e["t"], client=names.get(e["mac"]) or e["mac"], mac=e["mac"],
                     frm=e.get("frm", ""), to=e.get("to", ""), note=e.get("note", ""))

    def ussa_events(self, text, snap):
        """Second gateway's Wi-Fi event log: backhaul drops of agents (with reason code), client disassociations, channel changes."""
        node_macs = {o["id"]: set(o.get("macs") or []) for o in snap["nodes"]}
        root = next((o["id"] for o in snap["nodes"] if o["role"] == "controller"), "")
        names = {c["mac"]: c.get("name") or "" for c in snap["clients"]}
        for e in self.ussa.feed(text, now_ms()):
            if e["kind"] == "channel":
                self.add("CHANNEL_CHANGE", source="gateway", t=e["t"], node=root, frm=e["frm"], to=e["to"], note=e["note"])
                continue
            agent = mc.mac_owner(e["mac"], node_macs)
            if agent and agent != root:
                self.add("BACKHAUL_DROP" if e["kind"] == "disassoc" else "BACKHAUL_UP", source="gateway", t=e["t"], node=agent,
                         mac=e["mac"], note=f"{agent}: {e['note']}")
            elif e["kind"] == "disassoc":
                self.add("CLIENT_DISASSOC", source="gateway", t=e["t"], node=root, mac=e["mac"],
                         client=names.get(e["mac"]) or e["mac"], note=e["note"])

    def loop(self):
        while True:
            t0 = time.time()
            try:
                self.poll_once()
            except Exception as e:  # keep the hub alive whatever a node prints
                print("poll error:", e)
            time.sleep(max(0.5, self.cfg.get("interval", 5) - (time.time() - t0)))

    # ------------------------------------------------------------------ merge + diff
    def ingest(self, snap):
        with self.lock:
            t = now_ms()
            snap["t"] = t
            prev = self.prev
            # a node that failed this poll keeps its last clients (marked stale) instead of "losing" them
            down = {o["id"] for o in snap["nodes"] if not o.get("online")}
            # a Wi-Fi client missing for less than leaveGraceSec is kept (faded) instead of a "left" + "joined" pair:
            # station lists on mesh controllers and power-saving phones drop out for a poll or two
            grace = float(self.cfg.get("leaveGraceSec", 20)) * 1000
            if prev:
                have = {c["mac"] for c in snap["clients"]}
                for c in prev["clients"]:
                    if c["mac"] in have or c.get("phoneOnly"):
                        continue
                    if c["node"] in down:
                        snap["clients"].append(dict(c, stale=True))
                    elif c.get("medium") != "ethernet" and t - c.get("goneSince", t) < grace:
                        snap["clients"].append(dict(c, stale=True, goneSince=c.get("goneSince", t)))
            for c in snap["clients"]:
                c["zone"] = zone(c.get("rssi"), self.zones) if c.get("medium") != "ethernet" else "LAN"
            self.merge_phones(snap)
            if prev:
                self.diff(prev, snap)
            self.prev = snap
            self.snap = snap
            self.history.append(snap)

    def merge_phones(self, snap):
        nodes = {o["id"]: set(o.get("macs") or []) for o in snap["nodes"]}
        names = {o["id"].lower(): o["id"] for o in snap["nodes"]}
        fresh = time.time() - 12
        for dev, p in self.phones.items():
            st = p["status"]
            if p["seen"] < fresh or not st.get("connected"):
                continue
            mac, ip = (st.get("mac") or "").lower(), st.get("ip") or ""
            c = next((c for c in snap["clients"] if (mac and c["mac"] == mac) or (ip and c.get("ip") == ip)), None)
            if c is None:
                node = mc.mac_owner(st.get("bssid"), nodes) or names.get((st.get("node") or "").lower())
                if not node:
                    node = (st.get("node") or "?") if (st.get("node") or "").lower() in names else \
                        next((o["id"] for o in snap["nodes"] if o["role"] == "controller"), "?")
                c = {"mac": mac or "phone:" + dev, "node": node, "medium": "wifi", "band": st.get("band"), "phoneOnly": True,
                     "ip": ip, "channel": st.get("channel"), "phyDownMbps": st.get("rxMbps"), "phyUpMbps": st.get("txMbps")}
                snap["clients"].append(c)
            c["phone"] = dev
            c["name"] = c.get("name") or dev
            if c.get("rssi") is None:
                c["rssi"] = st.get("rssi")
            c["phoneRssi"] = st.get("rssi")
            c["zone"] = zone(c.get("rssi"), self.zones)
            c["kpi"] = {k: st.get(k) for k in ("gateway", "internet", "video", "lastBurstMbps", "downKbps", "upKbps", "counts")}

    def diff(self, a, b):
        an, bn = {o["id"]: o for o in a["nodes"]}, {o["id"]: o for o in b["nodes"]}
        for nid, o in bn.items():
            was = an.get(nid)
            if was and was.get("online") and not o.get("online"):
                self.add("NODE_DOWN", node=nid, note=o.get("error", ""))
            elif was and not was.get("online") and o.get("online"):
                self.add("NODE_UP", node=nid)
            if was and o.get("online") and was.get("online") and o["role"] != "controller":
                pb, nb = was.get("backhaul") or {}, o.get("backhaul") or {}
                if was.get("parent") != o.get("parent"):
                    self.add("TOPOLOGY_CHANGE", node=nid, frm=f"{was.get('parent')} ({pb.get('type')})",
                             to=f"{o.get('parent')} ({nb.get('type')})", note=f"{nid} moved: {was.get('parent')} → {o.get('parent')}")
                elif pb.get("type") != nb.get("type") or (pb.get("type") == "wifi" and pb.get("band") != nb.get("band") and nb.get("band")):
                    self.add("BACKHAUL_CHANGE", node=nid, frm=f"{pb.get('type')} {pb.get('band') or ''}".strip(),
                             to=f"{nb.get('type')} {nb.get('band') or ''}".strip(), note=f"{nid} backhaul {pb.get('type')} → {nb.get('type')}")
        ta, tb = a.get("topology") or {}, b.get("topology") or {}
        if ta.get("id") and tb.get("id") and ta["id"] != tb["id"]:
            self.add("TOPOLOGY_CHANGE", frm=f"{ta.get('shape')} {ta.get('id')}", to=f"{tb.get('shape')} {tb.get('id')}",
                     note=f"Topology {ta.get('shape')} ({ta.get('id')}) → {tb.get('shape')} ({tb.get('id')})")
        ac, bc = {c["mac"]: c for c in a["clients"]}, {c["mac"]: c for c in b["clients"]}
        for mac, c in bc.items():
            o = ac.get(mac)
            who = c.get("name") or mac
            if o is None:
                self.add("WIRED_JOIN" if c.get("medium") == "ethernet" else "CLIENT_JOIN", client=who, mac=mac, node=c["node"], rssi=c.get("rssi"))
            elif c.get("medium") != "ethernet" and o.get("medium") != "ethernet":
                if now_ms() - self.ctl_steer.get(mac, 0) < 20000:
                    continue                    # the controller's log already reported this steer, with exact time
                if o["node"] != c["node"]:
                    self.add("AP_STEER", client=who, mac=mac, node=c["node"], frm=f"{o['node']} {o.get('band') or ''}".strip(),
                             to=f"{c['node']} {c.get('band') or ''}".strip(), rssi=c.get("rssi"), note=f"RSSI before {o.get('rssi')} dBm")
                elif o.get("band") != c.get("band") and o.get("band") and c.get("band"):
                    self.add("BAND_STEER", client=who, mac=mac, node=c["node"], frm=f"{o['node']} {o.get('band')}", to=f"{c['node']} {c.get('band')}",
                             rssi=c.get("rssi"), note=f"RSSI before {o.get('rssi')} dBm")
        for mac, o in ac.items():
            if mac not in bc:
                note = f"last RSSI {o.get('rssi')} dBm" if o.get("rssi") is not None else ""
                if o.get("goneSince"):
                    note = (note + f", not seen since {hhmmss(o['goneSince'])}").lstrip(", ")
                self.add("WIRED_LEAVE" if o.get("medium") == "ethernet" else "CLIENT_LEAVE", client=o.get("name") or mac, mac=mac,
                         node=o["node"], rssi=o.get("rssi"), note=note, t=o.get("goneSince"))

    # ------------------------------------------------------------------ events
    def add(self, typ, source="hub", t=None, node="", client="", mac="", frm="", to="", rssi=None, note="", duration=None):
        with self.lock:
            self.seq += 1
            e = {"id": self.seq, "t": t or now_ms(), "type": typ, "label": LABELS.get(typ, typ), "source": source, "node": node,
                 "client": client, "mac": mac, "from": frm, "to": to, "rssi": rssi, "note": note, "durationMs": duration,
                 "failure": typ in FAILURES, "folder": ""}
            self.events.append(e)
            with open(self.session / "events.jsonl", "a", encoding="utf-8") as f:
                f.write(json.dumps(e) + "\n")
            print(hhmmss(e["t"]), "EVENT", e["label"], client or node, frm, ("→ " + to) if to else "", note)
            if e["failure"]:
                self.capture(e)
            return e

    def capture(self, e):
        """One folder per failure; failures within 5 s share the folder (a roam seen by hub and phone)."""
        t0, folder = self.last_capture
        if folder and abs(e["t"] - t0) < 5000:
            e["folder"] = folder
            self.folders[e["id"]] = folder
            d = self.session / "events" / folder
            with open(d / "event.json", "r+", encoding="utf-8") as f:
                data = json.load(f)
                data["events"].append(e)
                f.seek(0); f.truncate(); json.dump(data, f, indent=1)
            return
        n = sum(1 for _ in (self.session / "events").iterdir()) + 1
        folder = f"{n:03d}_{e['type']}_{datetime.datetime.fromtimestamp(e['t'] / 1000).strftime('%H%M%S')}_{safe(e['client'] or e['node'] or e['source'])}"
        e["folder"] = folder
        self.folders[e["id"]] = folder
        self.last_capture = (e["t"], folder)
        d = self.session / "events" / folder
        d.mkdir(parents=True, exist_ok=True)
        (d / "event.json").write_text(json.dumps({"events": [e]}, indent=1), encoding="utf-8")
        hist = [s for s in self.history if s.get("t", 0) >= e["t"] - 60_000]
        (d / "snapshots_before.jsonl").write_text("".join(json.dumps(s) + "\n" for s in hist), encoding="utf-8")
        self.pool.submit(self._node_logs, d, "now")
        tm = threading.Timer(self.cfg.get("logAfterSec", 15), self._after, (d, e["t"]))
        tm.daemon = True
        tm.start()

    def _after(self, d, t):
        if not d.exists():
            return
        with self.lock:
            hist = [s for s in self.history if s.get("t", 0) > t]
        (d / "snapshots_after.jsonl").write_text("".join(json.dumps(s) + "\n" for s in hist), encoding="utf-8")
        self.pool.submit(self._node_logs, d, "after")

    def _node_logs(self, d, tag):
        if self.sim:
            for o in self.snap["nodes"]:
                (d / f"node_{o['id']}_{tag}.txt").write_text(self.sim.fake_log(o["id"]), encoding="utf-8")
            return
        for node in self.nodes:
            n = node.cfg
            cmds = n.get("eventCmds") or EVENT_CMDS["iw" if n.get("driver") == "iw" else "mtk"]
            script = "; ".join(f"echo '##### {c}'; {c}" for c in cmds)
            try:
                txt = node.run(script)
            except Exception as ex:
                txt = f"could not log in to {n['id']} ({n['ip']}): {ex}"
            raw = self.raw.get(n["id"], {})
            txt += "\n\n##### last collector output\n" + "\n".join(f"=== {k}\n{v}" for k, v in raw.items() if k != "dmesg")
            (d / f"node_{n['id']}_{tag}.txt").write_text(txt, encoding="utf-8")

    # ------------------------------------------------------------------ phones
    def phone_status(self, st):
        dev = st.get("device") or "phone"
        with self.lock:
            self.phones[dev] = {"status": st, "seen": time.time()}
            for ev in st.get("recent") or []:
                typ = ev.get("type", "")
                if typ in ("MARK",):
                    continue
                key = (dev, typ, ev.get("t"))
                if key in self.phone_keys:
                    old = next((x for x in self.events if x["id"] == self.phone_keys[key]), None)
                    if old is not None and ev.get("durationMs") and old.get("durationMs") != ev.get("durationMs"):
                        old["durationMs"] = ev["durationMs"]
                    continue
                if ev.get("t", 0) < self.started - 60_000:
                    continue
                frm = " ".join(x for x in (ev.get("fromNode"), ev.get("fromBand")) if x)
                to = " ".join(x for x in (ev.get("toNode"), ev.get("toBand")) if x)
                note = ev.get("note") or ""
                if ev.get("interruptMs") is not None:
                    note = (note + f" gap {ev['interruptMs']} ms").strip()
                e = self.add(typ, source=dev, t=ev.get("t"), client=dev, node=ev.get("toNode") or st.get("node") or "", frm=frm, to=to,
                             rssi=ev.get("toRssi") or st.get("rssi"), note=note, duration=ev.get("durationMs"))
                self.phone_keys[key] = e["id"]

    def phone_log(self, body):
        dev = body.get("device") or "phone"
        key = (dev, body.get("event"), body.get("t"))
        with self.lock:
            eid = self.phone_keys.get(key)
            folder = self.folders.get(eid) if eid else None
            if not folder:
                e = self.add(body.get("event") or "MARK", source=dev, t=body.get("t"), client=dev, note=body.get("label", ""))
                self.phone_keys[key] = e["id"]
                folder = e["folder"] or f"phone_{safe(dev)}_{body.get('folder', 'log')}"
        d = self.session / "events" / folder / f"phone_{safe(dev)}"
        d.mkdir(parents=True, exist_ok=True)
        for name, txt in (body.get("files") or {}).items():
            (d / safe(name)).write_text(str(txt), encoding="utf-8")
        return folder

    def view(self):
        with self.lock:
            s = dict(self.snap)
            s["events"] = list(self.events)[-300:]
            s["phones"] = [dict(p["status"], seenAgo=round(time.time() - p["seen"], 1)) for p in self.phones.values()]
            s["zones"] = self.zones
            s["session"] = str(self.session)
            s["demo"] = self.demo
            s["started"] = self.started
            return s


# =========================================================================== demo lab
class Sim:
    """Simulated ONT + M1/M2/M3 that cycles Star → Daisy → Hybrid and moves clients around."""
    SHAPES = [("Star", {"M1": ("ONT", "wifi"), "M2": ("ONT", "wifi"), "M3": ("ONT", "wired")}),
              ("Daisy", {"M1": ("ONT", "wired"), "M2": ("M1", "wifi"), "M3": ("M2", "wifi")}),
              ("Hybrid", {"M1": ("ONT", "wifi"), "M2": ("ONT", "wired"), "M3": ("M2", "wifi")})]

    def __init__(self, cfg):
        self.k = 0
        self.r = random.Random(7)
        self.clients = []
        for i in range(9):
            self.clients.append({"mac": "a2:4c:%02x:10:%02x:%02x" % (i, i * 7, i * 13), "name": ["Pixel-8", "iPhone-15", "Galaxy-S23", "Laptop-HP",
                                 "Tab-A9", "Echo-Dot", "Moto-g57", "iPad", "Smart-TV"][i], "node": ["ONT", "M1", "M2", "M3"][i % 4],
                                 "band": "5G" if i % 3 else "2.4G", "rssi": -45 - i * 4})
        self.wired = [{"mac": "00:e0:4c:68:01:02", "name": "Lab-PC", "node": "ONT"}, {"mac": "3c:52:82:aa:10:20", "name": "IPTV-STB", "node": "M3"}]

    def step(self):
        self.k += 1
        shape, links = self.SHAPES[(self.k // 24) % 3]
        nodes = [{"id": "ONT", "ip": "192.168.1.1", "role": "controller", "parent": None, "online": True, "driver": "iw",
                  "macs": ["88:f3:d5:77:11:57", "88:f3:d5:77:11:58"], "cpuPct": 20 + self.r.randint(0, 15), "memPct": 48,
                  "servedDownMbps": round(self.r.uniform(20, 300), 1), "servedUpMbps": round(self.r.uniform(2, 30), 1),
                  "radios": [{"band": "2.4G", "ifname": "wlan1", "channel": 1, "bw": 20, "utilPct": self.r.randint(20, 60)},
                             {"band": "5G", "ifname": "wlan0", "channel": 44, "bw": 160, "utilPct": self.r.randint(5, 40)}]}]
        for i, nid in enumerate(("M1", "M2", "M3")):
            par, typ = links[nid]
            bh = {"type": typ, "detectedBy": "simulated"}
            if typ == "wifi":
                bh.update(band="5G", rssi=-55 - 6 * i + self.r.randint(-3, 3), phyRateMbps=1201, mcs=9, nss=2, bw=80, downMbps=round(self.r.uniform(5, 150), 1), upMbps=round(self.r.uniform(1, 20), 1))
            else:
                bh.update(linkMbps=1000, port="eth1")
            nodes.append({"id": nid, "ip": f"192.168.1.{i + 2}", "role": "agent", "parent": par, "online": not (self.k % 37 == 0 and nid == "M2"),
                          "driver": "mtk", "macs": ["44:5e:82:79:c8:%02x" % (0xd6 + 16 * i)], "backhaul": bh, "cpuPct": 15 + self.r.randint(0, 20),
                          "memPct": 40, "servedDownMbps": round(self.r.uniform(5, 120), 1), "servedUpMbps": round(self.r.uniform(1, 15), 1),
                          "radios": [{"band": "2.4G", "ifname": "ra0", "channel": 6}, {"band": "5G", "ifname": "rax0", "channel": 149}]})
        out = []
        for c in self.clients:
            c["rssi"] = max(-92, min(-30, c["rssi"] + self.r.randint(-4, 4)))
            if self.r.random() < 0.012:
                c["node"] = self.r.choice(["ONT", "M1", "M2", "M3"]); c["rssi"] = self.r.randint(-68, -48)
            elif self.r.random() < 0.012:
                c["band"] = "2.4G" if c["band"] == "5G" else "5G"
            out.append(dict(c, ip="192.168.1.%d" % (100 + self.clients.index(c)), medium="wifi", phyDownMbps=self.r.choice([287, 576, 864, 1201]),
                            phyUpMbps=self.r.choice([144, 288, 576]), std="11ax", channel=44 if c["band"] == "5G" else 1))
        for w in self.wired:
            out.append(dict(w, medium="ethernet", band="LAN", ip="192.168.1.%d" % (60 + self.wired.index(w)), rssi=None, port="lan2",
                            downMbps=round(self.r.uniform(1, 40), 1), upMbps=round(self.r.uniform(0.2, 5), 1)))
        snap = {"source": "demo", "timestamp": datetime.datetime.now(datetime.timezone.utc).isoformat(), "nodes": nodes, "clients": out}
        snap["topology"] = mc.classify(nodes)
        return snap

    def fake_log(self, nid):
        return f"# demo log for {nid}\n" + "\n".join(f"[{time.time() - i:.3f}] demo kernel line {i}" for i in range(20))


def demo_phone(hub):
    """A simulated Test 6 phone, so the KPI panel can be tried in --demo."""
    r = random.Random(3)
    t_fail = None
    while True:
        snap = hub.snap
        c = next((c for c in snap.get("clients", []) if c.get("name") == "Moto-g57"), None)
        if c:
            loss = r.choice([0, 0, 0, 1.5, 3])
            st = {"device": "Moto g57 (demo)", "model": "motorola moto g57", "runId": "MESH-demo", "ip": c["ip"], "mac": c["mac"], "ssid": "LabMesh",
                  "connected": True, "bssid": "", "node": c["node"], "band": c["band"], "channel": c.get("channel"), "rssi": c["rssi"],
                  "zone": zone(c["rssi"]), "txMbps": 864, "rxMbps": 576, "downKbps": r.randint(3000, 9000), "upKbps": r.randint(100, 600),
                  "gateway": {"sent": 60, "lost": int(loss), "avgMs": round(r.uniform(2, 9), 1), "jitterMs": round(r.uniform(0.5, 4), 1), "lossPct": loss,
                              "mos": round(r.uniform(3.9, 4.4), 2)},
                  "internet": {"sent": 30, "lost": 0, "avgMs": round(r.uniform(18, 40), 1), "jitterMs": round(r.uniform(1, 8), 1), "lossPct": 0.0,
                               "mos": round(r.uniform(3.8, 4.3), 2)},
                  "video": {"segments": 120, "stalls": 1, "longStalls": 0, "bufferMs": r.randint(4000, 10000), "playing": True, "avgFetchMbps": 38.2},
                  "lastBurstMbps": 412.5, "counts": {"Band steer": 2, "AP steer": 1}, "recent": [], "t": now_ms()}
            if r.random() < 0.04:
                t_fail = now_ms()
            if t_fail and now_ms() - t_fail < 20000:
                st["recent"] = [{"t": t_fail, "type": "VIDEO_STALL", "durationMs": 2600, "grade": "BAD", "note": "buffer empty 2.6 s"}]
            hub.phone_status(st)
        time.sleep(2)


# =========================================================================== HTTP
class Handler(BaseHTTPRequestHandler):
    hub = None
    server_version = "MeshHub/1.0"

    def log_message(self, fmt, *args):
        pass

    def _send(self, code, body, ctype="application/json", extra=None):
        data = body if isinstance(body, bytes) else body.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Cache-Control", "no-store")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "Content-Type")
        self.end_headers()

    def do_GET(self):
        u = urllib.parse.urlparse(self.path)
        q = urllib.parse.parse_qs(u.query)
        if u.path in ("/", "/index.html"):
            return self._send(200, (HERE / "index.html").read_bytes(), "text/html; charset=utf-8")
        if u.path == "/snapshot.json":
            return self._send(200, json.dumps(self.hub.view()))
        if u.path == "/raw.txt":   # last collector output per node, for troubleshooting
            txt = "\n".join(f"########## {nid}\n" + "\n".join(f"===== {k}\n{v}" for k, v in sec.items()) for nid, sec in self.hub.raw.items())
            return self._send(200, txt or "no poll yet", "text/plain; charset=utf-8")
        if u.path == "/events.csv":
            cols = ["t", "time", "type", "label", "source", "node", "client", "mac", "from", "to", "rssi", "durationMs", "note", "folder"]
            rows = [",".join(cols)]
            for e in self.hub.events:
                e = dict(e, time=datetime.datetime.fromtimestamp(e["t"] / 1000).strftime("%Y-%m-%d %H:%M:%S.%f")[:-3])
                rows.append(",".join('"%s"' % str(e.get(c, "") if e.get(c) is not None else "").replace('"', '""') for c in cols))
            return self._send(200, "\r\n".join(rows) + "\r\n", "text/csv", {"Content-Disposition": "attachment; filename=mesh_events.csv"})
        if u.path == "/video":
            n = min(int((q.get("bytes") or q.get("size") or ["1250000"])[0]), 200_000_000)
            self.send_response(200)
            self.send_header("Content-Type", "application/octet-stream")
            self.send_header("Content-Length", str(n))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            block = os.urandom(65536)
            try:
                while n > 0:
                    k = min(n, len(block)); self.wfile.write(block[:k]); n -= k
            except (BrokenPipeError, ConnectionResetError):
                pass
            return
        if u.path.startswith("/files"):
            rel = urllib.parse.unquote(u.path[len("/files"):]).lstrip("/")
            base = self.hub.session.resolve()
            p = (base / rel).resolve()
            if base not in p.parents and p != base:
                return self._send(403, "forbidden", "text/plain")
            if p.is_dir():
                items = sorted(p.iterdir())
                li = "".join(f'<li><a href="/files/{urllib.parse.quote(str(x.relative_to(base)))}{"/" if x.is_dir() else ""}">{html.escape(x.name)}</a></li>' for x in items)
                return self._send(200, f"<html><body style='font-family:sans-serif'><h3>{html.escape(str(p))}</h3><ul>{li}</ul></body></html>", "text/html")
            if p.is_file():
                return self._send(200, p.read_bytes(), "application/json" if p.suffix == ".json" else "text/plain; charset=utf-8")
            return self._send(404, "not found", "text/plain")
        return self._send(404, "not found", "text/plain")

    do_HEAD = do_GET

    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        if n > 64_000_000:
            return self._send(413, '{"error":"too large"}')
        try:
            body = json.loads(self.rfile.read(n) or b"{}")
        except ValueError:
            return self._send(400, '{"error":"bad json"}')
        u = urllib.parse.urlparse(self.path).path
        if u == "/phone":
            self.hub.phone_status(body)
            return self._send(200, '{"ok":true}')
        if u == "/phone/log":
            folder = self.hub.phone_log(body)
            return self._send(200, json.dumps({"ok": True, "folder": folder}))
        if u == "/mark":
            self.hub.add("MARK", source="web", note=str(body.get("note", ""))[:200])
            return self._send(200, '{"ok":true}')
        return self._send(404, '{"error":"not found"}')


def lan_ips():
    import socket
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM); s.connect(("192.168.1.1", 80)); ips.add(s.getsockname()[0]); s.close()
    except OSError:
        pass
    return sorted(ips) or ["<this-PC-IP>"]


def find_agents(cfg):
    """Log in to the ONT, read its ARP table and DHCP leases, then try SSH (port 22) on every LAN host from this PC."""
    root = next(n for n in cfg["nodes"] if mc.is_root(n))
    node = mc.Node(root)
    try:
        txt = node.run("cat /proc/net/arp; echo ===LEASES; cat /tmp/dhcp.leases /var/dhcp.leases /tmp/udhcpd.leases 2>/dev/null")
        topo = rtkmap.parse_topology(node.run("cat /tmp/topology_json 2>/dev/null"))
    finally:
        node.close()
    if topo["raw_ok"]:
        ag = [d for d in topo["devices"] if d["depth"]]
        print(f"EasyMesh controller on the ONT reports {len(ag)} agent(s)" + (":" if ag else " (none joined right now)."))
        for d in ag:
            bh = d["backhaul"]
            print(f"  agent MAC {d['mac']}  {d['model']} serial {d['serial']}  parent {d['parent']}  "
                  f"backhaul {bh.get('type', '?')} {bh.get('band', '')} {bh.get('rssi', '')} dBm  {len(d['stations'])} clients"
                  + (f"  IP {d['ip']}" if d["ip"] else ""))
        if ag:
            print('Name them in lab.json:  {"id": "M1", "mac": "<agent MAC>", "ip": "<IP if you know it>", ...}')
    arp, leases = txt.split("===LEASES", 1) if "===LEASES" in txt else (txt, "")
    names = {}
    for line in leases.splitlines():
        f = line.split()
        if len(f) >= 4 and mc.MAC.match(f[1]):
            names[f[2]] = (f[1].lower(), f[3])
    hosts = {}
    for line in arp.splitlines()[1:]:
        f = line.split()
        if len(f) >= 6 and mc.MAC.match(f[3]) and f[3] != "00:00:00:00:00:00" and f[0] != root["ip"]:
            hosts[f[0]] = (f[3].lower(), names.get(f[0], ("", ""))[1], f[5])
    for ip, (mac, nm) in names.items():
        hosts.setdefault(ip, (mac, nm, "?"))
    print(f"{len(hosts)} hosts known to the ONT. Trying SSH on each (agents answer on port 22):")
    for ip in sorted(hosts, key=lambda x: [int(p) for p in x.split(".")] if x.replace(".", "").isdigit() else [999]):
        mac, nm, dev = hosts[ip]
        try:
            pr = mc.probe_ssh(ip, 22, timeout=2)
            ssh = f"SSH  {pr['banner']}  keys: {', '.join(pr['hostkeys'])}"
        except Exception:
            ssh = "-"
        print(f"  {ip:15} {mac}  {nm or '':20} via {dev:8} {ssh}")
    print("Put the IPs that answer SSH (your M1, M2, M3) into lab.json.")
    return 0


def test_login(cfg, which):
    ok = True
    for n in cfg["nodes"]:
        if which != "all" and n["id"] != which:
            continue
        node = mc.Node(n)
        print(f"===== {n['id']}  ssh {n.get('user', 'root')}@{n['ip']}:{n.get('port', 22)}"
              + (f"  then '{n['shell'].get('enter', 'sh')}' + shell password" if n.get("shell") else ""))
        try:
            out = node.run("id; uname -a; cat /proc/uptime; iw dev 2>/dev/null | head -n 30; ls /sys/class/net")
            print("--- connected with " + ("PuTTY plink" if node.cli == "plink" else "paramiko"))
            if node.login_log:
                print("--- login steps (password hidden)\n" + node.login_log.strip()[-1500:])
            print("--- shell output\n" + out.strip())
            print(f"===== {n['id']}: OK\n")
        except Exception as e:
            ok = False
            print(f"===== {n['id']}: FAILED - {type(e).__name__}: {e}")
            try:
                pr = mc.probe_ssh(n["ip"], n.get("port", 22))
                print(f"      server {pr['banner']}, host key types: {', '.join(pr['hostkeys'])}")
            except Exception as pe:
                print(f"      SSH port not reachable ({type(pe).__name__}: {pe}) - check the IP, cable / Wi-Fi and that SSH is enabled")
            try:
                import paramiko
                print(f"      paramiko {paramiko.__version__}; PuTTY plink: {mc.find_plink(n) or 'not found'}")
            except ImportError:
                print(f"      paramiko not installed; PuTTY plink: {mc.find_plink(n) or 'not found'}")
            print()
        finally:
            node.close()
    return 0 if ok else 1


# read-only commands that show what a new gateway / AP offers, so it can be added to the hub (--discover)
DISCOVER = [
    ("system", "id; uname -a; cat /etc/os-release /etc/openwrt_release 2>/dev/null | head -n 12; cat /proc/uptime; busybox 2>&1 | head -n 1"),
    ("iw dev", "iw dev"),
    ("station + survey per interface", "for i in $(iw dev | sed -n 's/^[[:space:]]*Interface //p'); do echo \"== $i\"; "
                                       "iw dev $i info; iw dev $i station dump | head -n 80; iw dev $i survey dump | head -n 40; done"),
    ("other Wi-Fi tools", "for t in iwpriv wl hostapd_cli wpa_cli iwconfig mapd_cli ubus 1905_cli; do command -v $t; done"),
    ("hostapd sockets", "ls /var/run/hostapd* /tmp/run/hostapd* 2>/dev/null"),
    ("interfaces", "ls /sys/class/net; for i in /sys/class/net/*; do echo ${i##*/} $(cat $i/address 2>/dev/null); done"),
    ("bridge", "brctl show 2>/dev/null; bridge link 2>/dev/null | head -n 30; bridge fdb show 2>/dev/null | head -n 60"),
    ("arp + leases", "cat /proc/net/arp; ls -l /tmp/*.leases /var/*.leases /tmp/dhcp* /var/lib/misc 2>/dev/null"),
    ("mesh / steering processes", "ps w 2>/dev/null | grep -i -E 'mesh|map|1905|wfa|steer|son|hostapd|wifi|wlan' | grep -v grep || "
                                  "ps | grep -i -E 'mesh|map|1905|wfa|steer|son|hostapd|wifi|wlan' | grep -v grep"),
    ("mesh files", "ls /tmp /tmp/log /var/log /var/run 2>/dev/null; find /tmp /var /etc /configs -maxdepth 4 "
                   "\\( -iname '*mesh*' -o -iname '*1905*' -o -iname '*map*' -o -iname '*topolog*' -o -iname '*steer*' \\) 2>/dev/null | head -n 80"),
    ("ubus", "ubus list 2>/dev/null | head -n 100"),
    ("mesh / steering file contents", "for f in $(find /tmp /var /etc /configs -maxdepth 4 -type f \\( -iname '*mesh*' -o -iname '*1905*' "
     "-o -iname 'map_*' -o -iname '*topo*' -o -iname '*steer*' -o -iname '*BH*' \\) -size -300k 2>/dev/null | grep -v -E '\\.(odl|pcd|so|ko)$' | head -n 30) "
     "/tmp/connected_cache.txt /tmp/lanside_cache.txt /tmp/wifi_cache.txt /tmp/udhcpd_client_info /tmp/radio_access.json; "
     "do [ -f $f ] && { echo \"== $f\"; head -c 6000 $f; echo; }; done"),
    ("mesh / steering logs (last lines)", "for f in /tmp/nwa_events.log /tmp/ai_controller.log /tmp/ai-agent.log /tmp/ussawifievent.log "
     "/tmp/localrrm_controller_startup.log /tmp/log/meshlog /tmp/meshlog; do [ -f $f ] && { echo \"== $f\"; tail -n 120 $f; }; done"),
    ("mesh ubus methods (list only)", "for o in $(ubus list 2>/dev/null | grep -i -E 'map|mesh|lanhost|wireless|iwinfo|hostapd\\.'); do ubus -v list $o; done"),
    ("bridge macs", "brctl showmacs br-lan 2>/dev/null | head -n 60; brctl showmacs br0 2>/dev/null | head -n 60; "
     "for p in /sys/class/net/*/brif/*; do echo ${p##*/} $(cat $p/port_no 2>/dev/null); done"),
]
# keys whose values are masked in discover_<id>.txt (Wi-Fi / backhaul credentials can sit in mesh files)
SECRET_RX = re.compile(r'(?i)("?[\w.-]*(?:psk|passphrase|passwd|password|secret|key|credential)[\w.-]*"?\s*[:=]\s*"?)([^",\s}]+)')


def discover(cfg, which):
    n = next((x for x in cfg["nodes"] if x["id"] == which), None)
    if not n:
        print(f"No node '{which}' in lab.json; ids: {', '.join(x['id'] for x in cfg['nodes'])}"); return 1
    node, path = mc.Node(n), pathlib.Path(f"discover_{which}.txt")
    out = [f"### {which} {n['ip']}  {time.strftime('%Y-%m-%d %H:%M:%S')}"]
    try:
        for title, cmd in DISCOVER:
            print("...", title)
            try:
                out += [f"\n===== {title}\n$ {cmd}", node.run(cmd, timeout=40).strip()]
            except Exception as e:
                out += [f"\n===== {title}: FAILED {type(e).__name__}: {e}"]
                if title == "system":       # could not log in at all: --test-login shows why
                    print(f"Login failed: {type(e).__name__}: {e}. Run  python mesh_hub.py --test-login {which}")
                    break
    finally:
        node.close()
    text = "\n".join(out) + "\n"
    pw = [str(n.get("password") or ""), str((n.get("shell") or {}).get("password") or "")]
    for p in filter(None, pw):
        text = text.replace(p, "****")
    text = SECRET_RX.sub(lambda m: m.group(1) + "****", text)
    path.write_text(text, encoding="utf-8")
    print(f"Saved {path.resolve()} - send this file to add the device to the hub.")
    return 0


def main():
    for stream in (sys.stdout, sys.stderr):  # Windows consoles (cp1252) cannot print → or emoji
        try:
            stream.reconfigure(errors="replace")
        except (AttributeError, ValueError):
            pass
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--config", default="lab.json")
    ap.add_argument("--init", action="store_true", help="write an example lab.json")
    ap.add_argument("--demo", action="store_true", help="simulated lab (no SSH)")
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--logs", default="mesh_logs", help="folder for sessions, events and logs")
    ap.add_argument("--test-login", nargs="?", const="all", metavar="NODE_ID",
                    help="log in to each node (or one), show the login steps and a few read-only commands, then exit")
    ap.add_argument("--discover", metavar="NODE_ID",
                    help="run read-only checks on one node (interfaces, stations, mesh processes and files) and save discover_<ID>.txt")
    ap.add_argument("--find-agents", action="store_true", help="list the LAN hosts the ONT knows and which of them answer SSH, then exit")
    a = ap.parse_args()
    if a.init:
        ex = dict(mc.EXAMPLE, zones=ZONES, logAfterSec=15)
        ex.pop("output", None)
        pathlib.Path(a.config).write_text(json.dumps(ex, indent=2))
        print("Wrote", a.config, "- edit IPs and passwords, then run: python mesh_hub.py"); return
    if a.demo:
        cfg = {"interval": 3, "logAfterSec": 15}
    else:
        if not pathlib.Path(a.config).exists():
            sys.exit(f"{a.config} not found - run: python mesh_hub.py --init   (or try --demo)")
        try:
            import paramiko
            if int(paramiko.__version__.split(".")[0]) >= 4 and not mc.find_plink():
                print(f"Note: paramiko {paramiko.__version__} cannot talk to SSH servers that only offer ssh-rsa / ssh-dss keys "
                      f"(older dropbear). If a login fails with 'no acceptable host key', run:  pip install \"paramiko<4\"")
        except ImportError:
            if not mc.find_plink():
                sys.exit('paramiko is missing: run  pip install "paramiko<4"   (or install PuTTY for plink)')
        cfg = mc.normalize_cfg(json.loads(pathlib.Path(a.config).read_text()))
    if a.find_agents:
        return find_agents(cfg)
    if a.test_login:
        return test_login(cfg, a.test_login)
    if a.discover:
        return discover(cfg, a.discover)
    rtkmap.SCALE["mode"] = cfg.get("controllerRssi", "offset110")
    hub = Hub(cfg, a.logs, demo=a.demo)
    Handler.hub = hub
    threading.Thread(target=hub.loop, daemon=True).start()
    if a.demo:
        threading.Thread(target=demo_phone, args=(hub,), daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", a.port), Handler)
    print(f"Mesh hub {'(DEMO) ' if a.demo else ''}on port {a.port}. Logs: {hub.session.resolve()}")
    for ip in lan_ips():
        print(f"  web map:            http://{ip}:{a.port}/")
        print(f"  Test 6 'Hub URL':   http://{ip}:{a.port}")
        print(f"  video source:       http://{ip}:{a.port}/video?bytes={{bytes}}")
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        print("stopped")


if __name__ == "__main__":
    main()
