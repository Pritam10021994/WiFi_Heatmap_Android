"""Mesh controller data of the second lab gateway (OpenWrt 21.02, Nokia-style ndk stack), read-only.

Files (found with mesh_hub.py --discover, 2026-12-21):
  /tmp/mesh_nwa_info.json   {"aps": [{"<router-id>": {mac-address, ip-address, serial-num, hw-model, online, gateway,
                             next-hop, backhaul-quality, links: [{router-id, medium, state, to-gateway, data-rate-tx/rx}],
                             radios: [{medium, ssids: [{bssid, clients: [...]}]}], ethernet-clients: [{mac: {...}}]}}]}
                             A router id is the unit's MAC read as a little-endian number:
                             141434402173072 = 90:f0:4c:43:a2:80 (the gateway), so next-hop names the parent unit.
  /tmp/ussawifievent.log    "reported client=[mac] assoc on vap=[wlan1-5]", "... disassoc on vap=[..], reason code=[N]",
                             "reason=[r], oldCh->newCh=[40]->[64], oldBw->newBw=[80MHz]->[160MHz], ..."
parse_nwa() returns the same device list as rtkmap.parse_topology(), so the hub's controller view handles both.
"""
import json
import re

import rtkmap
from rtkmap import norm_mac, REASON


def rid_mac(rid):
    """Router id (int or str) -> MAC: the 6 MAC bytes as a little-endian integer."""
    try:
        v = int(str(rid).strip())
    except (TypeError, ValueError):
        return ""
    if not 0 < v < 1 << 48:
        return ""
    return ":".join("%02x" % b for b in v.to_bytes(6, "little"))


def _band(medium):
    m = str(medium or "").lower()
    return "2.4G" if "24" in m or "2.4" in m else "6G" if m.endswith("6") and "wifi" in m else "5G" if "5" in m else ""


def _mbps(kbps):
    try:
        v = float(kbps)
    except (TypeError, ValueError):
        return None
    return round(v / 1000, 1) if v > 0 else None


def _client_list(items):
    """clients / ethernet-clients come as [{"<mac>": {...}}] or [{...mac fields...}] or ["<mac>"]."""
    out = []
    for it in items or []:
        if isinstance(it, str):
            out.append((norm_mac(it), {}))
        elif isinstance(it, dict):
            m = norm_mac(rtkmap._get(it, "mac-address", "mac", "sta-mac", "station-mac") or "")
            if m:
                out.append((m, it))
            else:
                for k, v in it.items():
                    if norm_mac(k):
                        out.append((norm_mac(k), v if isinstance(v, dict) else {}))
    return [(m, d) for m, d in out if m]


def _rssi(d):
    for k in ("rssi", "signal", "rssi-dbm", "signal-strength", "uplink-rssi"):
        v = d.get(k)
        try:
            v = float(v)
        except (TypeError, ValueError):
            continue
        if v < 0:
            return int(v)
        if v > 0:
            return rtkmap.to_dbm(v)
    return None


def parse_nwa(text):
    try:
        t = (text or "").strip()
        j = json.JSONDecoder().raw_decode(t[t.index("{"):])[0]
    except (ValueError, TypeError):
        return {"devices": [], "raw_ok": False}
    aps = {}
    for entry in j.get("aps") or []:
        if not isinstance(entry, dict):
            continue
        for rid, a in entry.items():
            if isinstance(a, dict):
                mac = norm_mac(a.get("mac-address")) or rid_mac(rid)
                if mac:
                    aps[mac] = a
    if not aps:
        return {"devices": [], "raw_ok": True}
    gw = next((m for m, a in aps.items() if a.get("gateway") is True or str(a.get("gateway")).lower() == "true"), None)
    parent = {}
    for m, a in aps.items():
        if m == gw:
            continue
        p = rid_mac(a.get("next-hop"))
        if not p:
            up = [l for l in a.get("links") or [] if isinstance(l, dict) and l.get("to-gateway") and l.get("state", "active") == "active"]
            p = rid_mac(up[0].get("router-id")) if up else ""
        parent[m] = p
    root = gw or next((p for p in parent.values() if p and p not in aps), "") or "root"

    def depth(m, seen=()):
        if m == root or m not in parent or m in seen or len(seen) > 8:
            return 0 if m == root or m not in aps else 1
        return 1 + depth(parent[m], seen + (m,))

    devs = [{"mac": root if root != "root" else "", "ip": "", "name": "gateway", "model": "", "serial": "", "parent": None, "depth": 0,
             "stations": [], "lan": [], "backhaul": {}, "version": ""}]
    if gw:
        devs[0].update(_device(gw, aps[gw], None, 0))
    for m in sorted((m for m in aps if m != gw), key=lambda m: depth(m)):
        a = aps[m]
        if a.get("online") is False:
            continue
        devs.append(_device(m, a, parent.get(m) or root, max(1, depth(m))))
    return {"devices": devs, "raw_ok": True}


def _device(mac, a, parent, depth):
    stations = []
    for r in a.get("radios") or []:
        band = _band(r.get("medium"))
        for ss in r.get("ssids") or []:
            for m, c in _client_list(ss.get("clients")):
                stations.append({"mac": m, "rssi": _rssi(c), "band": band, "bssid": norm_mac(ss.get("bssid")),
                                 "phyDownMbps": _mbps(c.get("data-rate-tx") or c.get("phy-rate-tx")) or rtkmap._num(c.get("phy-rate")) or None,
                                 "phyUpMbps": _mbps(c.get("data-rate-rx") or c.get("phy-rate-rx")),
                                 "downMbps": None, "upMbps": None, "btm": bool(c.get("btm") or c.get("bss-transition")),
                                 "connectedS": rtkmap._num(c.get("connected-time") or c.get("uptime-sec")), "raw": c})
    # the agents also list their own internal virtual interfaces (locally administered MAC, port 0, rate 0) as Ethernet clients
    lan = [m for m, c in _client_list(a.get("ethernet-clients"))
           if not (int(m[:2], 16) & 2 and not rtkmap._num(c.get("port-number")) and not rtkmap._num(c.get("phy-rate")))]
    bh = {}
    if parent is not None:
        nh = str(a.get("next-hop", ""))
        links = [l for l in a.get("links") or [] if isinstance(l, dict) and l.get("state", "active") == "active"]
        up = [l for l in links if str(l.get("router-id")) == nh] or [l for l in links if l.get("to-gateway")]
        if up:
            l = up[0]
            med = str(l.get("medium") or "").lower()
            if "wifi" in med or "wlan" in med:
                bh = {"type": "wifi", "band": _band(med), "phyRateMbps": _mbps(l.get("data-rate-tx")), "phyUpMbps": _mbps(l.get("data-rate-rx")),
                      "bssid": norm_mac(l.get("remote-bssid")), "staMac": norm_mac(l.get("bssid"))}
                r = _rssi(l)
                if r is not None:
                    bh["rssi"] = r
            elif med:
                bh = {"type": "wired", "port": l.get("ifname") or l.get("port"), "linkMbps": _mbps(l.get("data-rate-tx")) or 1000}
            if l.get("total-bytes-rx") is not None:     # the agent's own counters for this link: rx = towards the agent
                bh["_bytes"] = (rtkmap._num(l.get("total-bytes-rx")) or 0, rtkmap._num(l.get("total-bytes-tx")) or 0,
                                rtkmap._num(l.get("stat-sample-time-ms")))
            bh["quality"] = a.get("backhaul-quality")
            bh["costToGateway"] = a.get("cost-to-gateway")
    ip = str(a.get("ip-address") or "")
    return {"mac": mac, "ip": ip if re.match(r"^\d+\.\d+\.\d+\.\d+$", ip) else "", "name": a.get("hostname") or "",
            "model": a.get("hw-model") or a.get("hostname") or "", "serial": a.get("serial-num") or "",
            "parent": parent, "depth": depth, "stations": stations, "lan": lan, "backhaul": bh,
            "version": a.get("software-version") or ""}


class LinkMeter:
    """Throughput of each backhaul link from the controller's byte counters (total-bytes-rx/tx), over the agent's own
    sample time when it gives one. The file is refreshed every few seconds, so an unchanged sample keeps the last rate."""
    def __init__(self):
        self.prev, self.last = {}, {}

    def apply(self, key, bh, now_ms):
        b = bh.pop("_bytes", None) if isinstance(bh, dict) else None
        if not b or bh.get("downMbps") is not None:
            return
        rx, tx, t = b[0], b[1], b[2] if b[2] else now_ms
        p = self.prev.get(key)
        if p and t > p[2] and rx >= p[0] and tx >= p[1]:
            dt = (t - p[2]) / 1000
            self.last[key] = (round((rx - p[0]) * 8 / dt / 1e6, 2), round((tx - p[1]) * 8 / dt / 1e6, 2), now_ms)
        if not p or t != p[2]:
            self.prev[key] = (rx, tx, t)
        last = self.last.get(key)
        if last and now_ms - last[2] < 60000:
            bh["downMbps"], bh["upMbps"] = last[0], last[1]


USSA = re.compile(r"reported client=\[([0-9a-fA-F:]{17})\] (assoc|disassoc) on vap=\[([^\]]+)\](?:, reason code=\[(\d+)\])?")
CHAN = re.compile(r"oldCh->newCh=\[(\d+)\]->\[(\d+)\], oldBw->newBw=\[([^\]]*)\]->\[([^\]]*)\]")


class UssaTracker:
    """New lines of ussawifievent.log -> events. The log's clock is not reliable (it is not in the gateway's local time zone
    and starts before NTP), so lines that exist at the first poll are skipped and new lines get the poll time."""

    def __init__(self):
        self.seen, self.primed = set(), False

    def feed(self, text, now_ms):
        lines = [l.strip() for l in (text or "").splitlines() if "USSA" in l or "client=" in l or "oldCh" in l]
        new = [l for l in lines if l not in self.seen]
        self.seen.update(lines)
        if len(self.seen) > 5000:
            self.seen = set(lines)
        if not self.primed:
            self.primed = True
            return []
        evs = []
        for l in new:
            m = USSA.search(l)
            if m:
                mac, what, vap, rc = m.group(1).lower(), m.group(2), m.group(3), m.group(4)
                e = {"t": now_ms, "mac": mac, "vap": vap, "kind": what}
                if rc:
                    e["reason"] = int(rc)
                    e["note"] = f"{what} on {vap}, reason {rc} ({REASON.get(int(rc), '?')})"
                else:
                    e["note"] = f"{what} on {vap}"
                evs.append(e)
                continue
            m = CHAN.search(l)
            if m and m.group(1) != m.group(2) and m.group(1) != "0":
                evs.append({"t": now_ms, "kind": "channel", "note": f"channel {m.group(1)} → {m.group(2)}, width {m.group(3)} → {m.group(4)}",
                            "frm": m.group(1), "to": m.group(2)})
        return evs
