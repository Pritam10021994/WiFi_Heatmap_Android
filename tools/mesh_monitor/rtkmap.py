"""Realtek EasyMesh controller data on the ONT (rtkmap: map_controller + zyMAPSteer), read over the ONT login only.

  /tmp/topology_json        controller's view of the mesh: this device, its stations, LAN neighbours and
                            child_devices (agents), each with the same shape, nested
  /tmp/log/meshlog          controller events: client steering requests, BTM results, joins / leaves per BSS
  /tmp/map_status           {"m2_status": N}  (EasyMesh onboarding state)

Seen on the lab ONT 2026-12-17 (no agent joined then):
  {"device_name":"","serial_number":"00000000","software_version":"V4.1","ip_addr":"192.168.1.1",
   "mac_address":"909f225c2a58","lan_port_info":[{"Non_1905_neighbour_mac_address":"e86a649e1b60"}],
   "station_info":[],"neighbor_devices":[],"child_devices":[]}
With M1 + M2 joined over 5 GHz (2026-12-17), each child_devices entry had:
  device_name "EZMSDeivce", manufacturer, model_name "AAP4221ZY", serial_number, software_version, ip_addr "UNKNOWN",
  mac_address, child_rssi "85", child_band "5G", child_downlink "1081" / child_uplink "2162" (PHY Mb/s),
  child_last_data_downlink_rate_in_bps / ..._uplink_..., lan_port_info, station_info, neighbor_devices, child_devices
and station_info entries: station_mac, station_rssi "0", station_connected_band "2G"/"5G", station_downlink, station_uplink,
  last_data_downlink_rate(_in_bps), last_data_uplink_rate(_in_bps), bss_transition_support.
child_rssi / station_rssi are dBm + 110 (checked against the ONT web GUI 2026-12-17: child_rssi 85 / 83 shown as -25 / -23 dBm,
a phone shown at -50 dBm). 0 means "not reported".
"""
import datetime
import json
import re
import time

MAC_ANY = re.compile(r"^[0-9a-fA-F]{2}([:-]?[0-9a-fA-F]{2}){5}$")
BTM = {0: "accepted", 1: "rejected (unspecified)", 2: "rejected (insufficient beacon reports)", 3: "rejected (insufficient capacity)",
       4: "rejected (BSS termination undesired)", 5: "rejected (termination delay requested)", 6: "rejected (own candidate list)",
       7: "rejected (no suitable candidate)", 8: "rejected (leaving ESS)"}
REASON = {1: "unspecified", 2: "previous auth invalid", 3: "STA leaving", 4: "inactivity", 5: "AP busy", 6: "class 2 frame",
          7: "class 3 frame", 8: "STA leaving BSS", 15: "4-way handshake timeout", 34: "poor channel / excessive retries"}


def norm_mac(m):
    h = re.sub(r"[^0-9a-fA-F]", "", str(m or "")).lower()
    return ":".join(h[i:i + 2] for i in range(0, 12, 2)) if len(h) == 12 else ""


def _get(d, *keys):
    low = {str(k).lower(): v for k, v in d.items()}
    for k in keys:
        if k.lower() in low and low[k.lower()] not in (None, ""):
            return low[k.lower()]
    for k, v in low.items():                     # loose match: "sta_mac", "backhaul_rssi" ...
        for want in keys:
            if want.lower() in k and v not in (None, ""):
                return v
    return None


def _num(v):
    try:
        return float(str(v).split()[0])
    except (TypeError, ValueError, IndexError):
        return None


SCALE = {"mode": "offset110"}   # controller rssi numbers: offset110 (dBm + 110, this ONT) | rcpi | percent | dbm  (lab.json "controllerRssi")


def to_dbm(v):
    """Controller RSSI number -> dBm. Negative values are dBm already; 0 / missing = not reported."""
    v = _num(v)
    if v is None or v == 0:
        return None
    if v < 0:
        return int(v)
    if SCALE["mode"] == "offset110":
        return int(v - 110) if v <= 110 else None
    if SCALE["mode"] == "percent":
        return int(v - 100)
    if SCALE["mode"] == "dbm":
        return -int(v)
    return int(round(v / 2 - 110)) if v <= 220 else None


def _rssi(st):
    v = _get(st, "rssi", "signal", "signal_strength", "rcpi", "uplink_rcpi")
    return to_dbm(v)


def _band(st):
    b = str(_get(st, "band", "frequency_band", "freq_band", "radio") or "").strip().upper()
    f = _num(_get(st, "freq", "frequency", "channel_freq"))
    ch = _num(_get(st, "channel"))
    if b.startswith("2") or (f and f < 3000) or (ch and 0 < ch <= 14):
        return "2.4G"
    if b.startswith("6") or (f and f > 5925):
        return "6G"
    if b.startswith("5") or f or ch:
        return "5G"
    return ""


def parse_topology(text):
    """-> {"devices": [{mac, ip, name, parent, depth, stations: [...], lan: [macs], backhaul: {...}}], "raw_ok": bool}"""
    try:
        t = (text or "").strip()
        root = json.JSONDecoder().raw_decode(t[t.index("{"):])[0]   # ignore anything printed after the JSON
    except (ValueError, TypeError):
        return {"devices": [], "raw_ok": False}
    out = []

    def walk(d, parent, depth):
        if not isinstance(d, dict):
            return
        mac = norm_mac(_get(d, "mac_address", "al_mac", "almac", "mac"))
        stations = []
        for st in d.get("station_info") or d.get("stations") or []:
            if not isinstance(st, dict):
                continue
            sm = norm_mac(_get(st, "station_mac", "mac_address", "sta_mac", "mac"))
            if not sm:
                continue
            dn_bps, up_bps = _num(st.get("last_data_downlink_rate_in_bps")), _num(st.get("last_data_uplink_rate_in_bps"))
            stations.append({"mac": sm, "rssi": _rssi(st), "band": _band(st), "bssid": norm_mac(_get(st, "bssid", "connected_bss", "bss")),
                             "phyDownMbps": _num(st.get("station_downlink")) or _num(_get(st, "downlink_rate", "tx_rate", "phy_rate")) or None,
                             "phyUpMbps": _num(st.get("station_uplink")) or _num(_get(st, "uplink_rate", "rx_rate")) or None,
                             "downMbps": round(dn_bps / 1e6, 3) if dn_bps is not None else None,
                             "upMbps": round(up_bps / 1e6, 3) if up_bps is not None else None,
                             "btm": str(st.get("bss_transition_support", "")) == "1",
                             "connectedS": _num(_get(st, "connect_time", "connected_time", "assoc_time")), "raw": st})
        lan = [norm_mac(_get(x, "non_1905_neighbour_mac_address", "mac_address", "mac")) for x in d.get("lan_port_info") or [] if isinstance(x, dict)]
        bh = {}
        typ = str(_get(d, "backhaul_type", "backhaul_link_type", "link_type", "media_type", "backhaul_media") or "").lower()
        if typ:
            bh["type"] = "wired" if re.search(r"eth|wire|802\.3|lan", typ) else "wifi" if re.search(r"wi-?fi|wlan|802\.11|wireless|5g|2\.4", typ) else typ
        r = _num(_get(d, "backhaul_rssi", "uplink_rssi", "backhaul_signal"))
        if r is not None:
            bh["rssi"] = int(r)
        if parent is not None and "child_band" in d:      # Realtek: the uplink as the parent sees it
            cb = str(d.get("child_band") or "").strip().upper()
            if cb[:1] in ("2", "5", "6"):
                bh.setdefault("type", "wifi")
                bh["band"] = {"2": "2.4G", "5": "5G", "6": "6G"}[cb[0]]
                bh["rssi"] = to_dbm(d.get("child_rssi"))
                bh["rssiRaw"] = d.get("child_rssi")
                bh["phyRateMbps"], bh["phyUpMbps"] = _num(d.get("child_downlink")), _num(d.get("child_uplink"))
                dn, up = _num(d.get("child_last_data_downlink_rate_in_bps")), _num(d.get("child_last_data_uplink_rate_in_bps"))
                bh["downMbps"] = round(dn / 1e6, 3) if dn is not None else None
                bh["upMbps"] = round(up / 1e6, 3) if up is not None else None
            elif cb:
                bh.setdefault("type", "wired" if re.search(r"ETH|LAN|WIRE", cb) else cb.lower())
        ip = str(_get(d, "ip_addr", "ip_address", "ip") or "")
        out.append({"mac": mac, "ip": ip if re.match(r"^\d+\.\d+\.\d+\.\d+$", ip) else "", "name": _get(d, "device_name", "name") or "",
                    "model": d.get("model_name") or "", "serial": d.get("serial_number") or "",
                    "parent": parent, "depth": depth, "stations": stations, "lan": [m for m in lan if m], "backhaul": bh,
                    "version": _get(d, "software_version") or ""})
        for c in d.get("child_devices") or []:
            walk(c, mac, depth + 1)

    walk(root, None, 0)
    return {"devices": out, "raw_ok": True}


LOG = re.compile(r"^\[(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)\]\s*\[Mesh\](?:\[(\w+)\])?\s*(.*)$")


def parse_meshlog(text):
    """meshlog lines -> [{t (ms, local time of the ONT), kind, sta, bss, result, reason}], duplicates removed."""
    out, seen = [], set()
    for line in (text or "").splitlines():
        m = LOG.match(line.strip())
        if not m:
            continue
        ts, tag, msg = m.groups()
        t = int(time.mktime(datetime.datetime.strptime(ts, "%Y-%m-%d %H:%M:%S").timetuple()) * 1000)
        ev = None
        if (x := re.match(r"Req STA (\S+) to BSS (\S+?)\.?$", msg)):
            ev = {"kind": "steer_req", "sta": norm_mac(x[1]), "bss": norm_mac(x[2])}
        elif (x := re.match(r"STA:?(\S+) report BTM Result=(\d+)", msg)):
            ev = {"kind": "btm", "sta": norm_mac(x[1]), "result": int(x[2])}
        elif (x := re.match(r"STA (\S+) join - update to BSS=(\S+)", msg)):
            ev = {"kind": "join", "sta": norm_mac(x[1]), "bss": norm_mac(x[2])}
        elif (x := re.match(r"STA (\S+) leave BSS=(\S+)", msg)):
            ev = {"kind": "leave", "sta": norm_mac(x[1]), "bss": norm_mac(x[2])}
        elif (x := re.match(r"STA (\S+) leave ReasonCode=(\d+)", msg)):
            ev = {"kind": "reason", "sta": norm_mac(x[1]), "reason": int(x[2])}
        elif (x := re.match(r"STA (\S+) leave - Timeout", msg)):
            ev = {"kind": "timeout", "sta": norm_mac(x[1])}
        if ev:
            ev.update(t=t, tag=tag or "", line=line.strip())
            key = (ev["t"], ev["kind"], ev.get("sta"), ev.get("bss"), ev.get("result"), ev.get("reason"))
            if key not in seen:
                seen.add(key)
                out.append(ev)
    return out


class MeshlogTracker:
    """Turns new meshlog lines into hub events. bss_info(bss) -> (node id, band)."""

    def __init__(self, start_ms):
        self.start, self.done, self.where, self.last_reason, self.pending = start_ms - 5000, set(), {}, {}, {}

    def feed(self, text, bss_info):
        evs = []
        for e in parse_meshlog(text):
            key = (e["t"], e["kind"], e.get("sta"), e.get("bss"), e.get("result"), e.get("reason"))
            if key in self.done:
                continue
            self.done.add(key)
            sta, k = e["sta"], e["kind"]
            if k == "reason":
                self.last_reason[sta] = e["reason"]
            elif k == "steer_req":
                self.pending[sta] = e
            elif k == "btm":
                req = self.pending.pop(sta, None)
                node, band = bss_info(req["bss"]) if req else ("", "")
                if e["t"] >= self.start:
                    evs.append({"type": "STEER_REQUEST" if e["result"] == 0 else "STEER_REJECTED", "t": e["t"], "mac": sta,
                                "to": f"{node} {band}".strip(), "note": f"controller BTM request → {req['bss'] if req else '?'}: "
                                f"{BTM.get(e['result'], 'result %d' % e['result'])} (BTM status {e['result']})"})
            elif k == "join":
                old = self.where.get(sta)
                self.where[sta] = e["bss"]
                if old and old != e["bss"] and e["t"] >= self.start:
                    (n0, b0), (n1, b1) = bss_info(old), bss_info(e["bss"])
                    typ = "BAND_STEER" if n0 and n0 == n1 else "AP_STEER"
                    rc = self.last_reason.pop(sta, None)
                    evs.append({"type": typ, "t": e["t"], "mac": sta, "frm": f"{n0} {b0}".strip() or old, "to": f"{n1} {b1}".strip() or e["bss"],
                                "note": "controller log" + (f", left with reason {rc} ({REASON.get(rc, '?')})" if rc else "")})
            elif k == "leave":
                self.where.setdefault(sta, e["bss"])
            elif k == "timeout" and e["t"] >= self.start:
                evs.append({"type": "CLIENT_TIMEOUT", "t": e["t"], "mac": sta, "note": "controller: station timed out (no leave frame)"})
        return evs
