"""Offline tests of topology detection, wired clients and hub events:  python -m unittest test_mesh_hub.py"""
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import mesh_collector as mc  # noqa: E402
import mesh_hub as hub  # noqa: E402
import rtkmap  # noqa: E402
import nwamesh  # noqa: E402
import json  # noqa: E402

ONT, M1, M2, M3 = "88:f3:d5:77:11:57", "44:5e:82:79:c8:d6", "44:5e:82:79:c9:10", "44:5e:82:79:ca:40"


class N:
    def __init__(self, cfg):
        self.cfg = cfg


def setup(fdb, wifi_clients=(), bh_seen=None, apcli=None):
    """fdb: {node: [(mac, port)]}; returns snap after resolve_topology."""
    cfgs = [{"id": "ONT", "ip": "1", "parent": None, "driver": "iw"}] + [{"id": i, "ip": "x", "parent": "auto"} for i in ("M1", "M2", "M3")]
    macs = {"ONT": ONT, "M1": M1, "M2": M2, "M3": M3}
    raw = {}
    for c in cfgs:
        nid = c["id"]
        raw[nid] = {"ifaddr": f"br0 {macs[nid]}\neth0 {macs[nid]}\nlo 00:00:00:00:00:00",
                    "fdb": "\n".join(f"{m} dev {p} master br0" for m, p in fdb.get(nid, [])) + f"\n{macs[nid]} dev eth0 master br0 permanent"}
    snap = {"nodes": [{"id": c["id"], "ip": c["ip"], "role": "controller" if c["id"] == "ONT" else "agent", "online": True,
                       "parent": None if c["id"] == "ONT" else "auto",
                       "backhaul": (apcli or {}).get(c["id"], {"type": "wired", "linkMbps": 1000})} for c in cfgs],
            "clients": [dict(c) for c in wifi_clients], "_ip": {}, "_names": {}}
    mc.BH_SEEN.clear()
    mc.BH_SEEN.update(bh_seen or {})
    mc.resolve_topology({}, [N(c) for c in cfgs], raw, snap)
    return snap, {o["id"]: o for o in snap["nodes"]}


class Topology(unittest.TestCase):
    def test_star_wired(self):
        snap, n = setup({"ONT": [(M1, "eth1"), (M2, "eth2"), (M3, "eth3")],
                         "M1": [(ONT, "eth0")], "M2": [(ONT, "eth0")], "M3": [(ONT, "eth0")]})
        self.assertEqual([n[i]["parent"] for i in ("M1", "M2", "M3")], ["ONT"] * 3)
        self.assertEqual(n["M2"]["backhaul"]["type"], "wired")
        self.assertEqual(snap["topology"]["id"], "S-E")

    def test_daisy_wired_picks_nearest_bridge(self):
        snap, n = setup({"ONT": [(M1, "eth1"), (M2, "eth1"), (M3, "eth1")],
                         "M1": [(ONT, "eth0"), (M2, "eth1"), (M3, "eth1")],
                         "M2": [(ONT, "eth0"), (M1, "eth0"), (M3, "eth1")],
                         "M3": [(ONT, "eth0"), (M1, "eth0"), (M2, "eth0")]})
        self.assertEqual((n["M1"]["parent"], n["M2"]["parent"], n["M3"]["parent"]), ("ONT", "M1", "M2"))
        self.assertEqual(snap["topology"]["shape"], "Daisy")

    def test_wifi_backhaul_from_ont_backhaul_bss_and_hybrid(self):
        apcli_m3 = "46:5e:82:79:ca:41"      # M3's backhaul STA: locally administered + next MAC (same unit)
        snap, n = setup({"ONT": [(M1, "eth1"), (M2, "eth2"), (M3, "wlan0-vap2")], "M1": [(ONT, "eth0")], "M2": [(ONT, "eth0"), (M3, "rax0")]},
                        wifi_clients=[{"mac": apcli_m3, "node": "M2", "band": "5G", "rssi": -58, "phyDownMbps": 1201}])
        self.assertEqual(n["M3"]["parent"], "M2")
        self.assertEqual(n["M3"]["backhaul"]["type"], "wifi")
        self.assertEqual(n["M3"]["backhaul"]["rssi"], -58)
        self.assertFalse(any(c["mac"] == apcli_m3 for c in snap["clients"]), "backhaul STA must not be listed as a client")
        self.assertEqual(snap["topology"]["id"], "H-X")

    def test_wifi_backhaul_seen_on_ont_vap(self):
        snap, n = setup({"ONT": [(M1, "eth1")], "M1": [(ONT, "eth0")]},
                        bh_seen={"ONT": {"46:5e:82:79:c9:11": {"signal": -61, "tx": {"mbps": 864.0}}}})
        self.assertEqual((n["M2"]["parent"], n["M2"]["backhaul"]["type"], n["M2"]["backhaul"]["rssi"]), ("ONT", "wifi", -61))

    def test_wired_clients_attach_to_nearest_node_and_skip_wifi(self):
        pc, stb, phone = "00:e0:4c:68:01:02", "3c:52:82:aa:10:20", "a2:4c:06:10:2a:4e"
        snap, n = setup({"ONT": [(M1, "eth1"), (pc, "eth3"), (stb, "eth1"), (phone, "eth1"), ("01:00:5e:00:00:fb", "eth1")],
                         "M1": [(ONT, "eth0"), (stb, "eth2"), (phone, "rax0")]},
                        wifi_clients=[{"mac": phone, "node": "M1", "band": "5G", "rssi": -50}])
        wired = {c["mac"]: c for c in snap["clients"] if c["medium"] == "ethernet"}
        self.assertEqual(set(wired), {pc, stb})
        self.assertEqual((wired[pc]["node"], wired[stb]["node"], wired[stb]["port"]), ("ONT", "M1", "eth2"))

    def test_brctl_fallback(self):
        sec = {"brports": "eth0 0x1\neth1 0x2\nrax0 0x3", "brmacs": "port no\tmac addr\t\tis local?\tageing timer\n  2\taa:bb:cc:dd:ee:01\tno\t\t 3.21\n  1\taa:bb:cc:dd:ee:02\tyes\t\t 0.00"}
        self.assertEqual(mc.parse_fdb(sec), [("aa:bb:cc:dd:ee:01", "eth1", False, 3.21), ("aa:bb:cc:dd:ee:02", "eth0", True, 0.0)])


class Events(unittest.TestCase):
    def test_roam_band_steer_topology_and_phone_events(self):
        with tempfile.TemporaryDirectory() as d:
            h = hub.Hub({"interval": 5, "logAfterSec": 0.1}, d, demo=True)
            nodes = lambda m2: [{"id": "ONT", "role": "controller", "online": True, "parent": None},
                                {"id": "M1", "role": "agent", "online": True, "parent": "ONT", "backhaul": {"type": "wifi"}},
                                {"id": "M2", "role": "agent", "online": True, "parent": m2, "backhaul": {"type": "wifi"}}]
            c = lambda node, band, rssi: {"mac": "aa:aa:aa:aa:aa:01", "name": "Pixel", "node": node, "band": band, "rssi": rssi, "medium": "wifi"}
            h.ingest({"nodes": nodes("ONT"), "clients": [c("ONT", "5G", -72)], "topology": mc.classify(nodes("ONT"))})
            h.ingest({"nodes": nodes("ONT"), "clients": [c("ONT", "2.4G", -60)], "topology": mc.classify(nodes("ONT"))})
            h.ingest({"nodes": nodes("M1"), "clients": [c("M1", "5G", -50)], "topology": mc.classify(nodes("M1"))})
            types = [e["type"] for e in h.events]
            self.assertIn("BAND_STEER", types)
            self.assertIn("AP_STEER", types)
            self.assertIn("TOPOLOGY_CHANGE", types)
            self.assertEqual(h.snap["clients"][0]["zone"], "GOOD")
            # phone ping outage: opening event then the same event with its duration -> one event, updated
            st = {"device": "Moto", "connected": True, "ip": "", "recent": [{"t": hub.now_ms(), "type": "GATEWAY_PING_FAIL", "note": "8.8.8.8"}]}
            h.phone_status(st)
            st["recent"][0]["durationMs"] = 23000
            h.phone_status(st)
            pf = [e for e in h.events if e["type"] == "GATEWAY_PING_FAIL"]
            self.assertEqual(len(pf), 1)
            self.assertEqual(pf[0]["durationMs"], 23000)
            self.assertTrue(pf[0]["folder"])
            folder = h.phone_log({"device": "Moto", "event": "GATEWAY_PING_FAIL", "t": st["recent"][0]["t"], "files": {"logcat.txt": "x"}})
            self.assertEqual(folder, pf[0]["folder"])
            self.assertTrue((h.session / "events" / folder / "phone_Moto" / "logcat.txt").exists())

    def test_short_dropout_is_not_a_leave_and_agent_mac_is_not_a_client(self):
        """Lab 2026-12-18: one phone 'left' and 'joined' every 30-40 s, and M1's host MAC was reported as a timed-out client."""
        with tempfile.TemporaryDirectory() as d:
            h = hub.Hub({"interval": 5, "logAfterSec": 0.1, "leaveGraceSec": 20}, d, demo=True)
            nodes = [{"id": "ONT", "role": "controller", "online": True, "parent": None},
                     {"id": "M1", "role": "agent", "online": True, "parent": "ONT", "backhaul": {"type": "wifi"}, "macs": ["32:15:77:72:4b:13"]}]
            c = {"mac": "72:9f:08:59:74:ed", "name": "Phone", "node": "M1", "band": "5G", "rssi": -60, "medium": "wifi"}
            t = [1_000_000]
            real, hub.now_ms = hub.now_ms, lambda: t[0]
            self.addCleanup(setattr, hub, "now_ms", real)
            for present in (1, 0, 0, 1, 0, 1):     # gone for 10 s at most: no events
                h.ingest({"nodes": nodes, "clients": [dict(c)] if present else [], "topology": {}})
                t[0] += 5000
            self.assertEqual([e["type"] for e in h.events], [])
            self.assertTrue(any(x.get("stale") for x in h.prev["clients"]) is False)
            for _ in range(6):                        # gone for good: one leave, dated when it vanished
                h.ingest({"nodes": nodes, "clients": [], "topology": {}})
                t[0] += 5000
            lv = [e for e in h.events if e["type"] == "CLIENT_LEAVE"]
            self.assertEqual(len(lv), 1)
            self.assertEqual(lv[0]["t"], 1_000_000 + 6 * 5000)
            self.assertNotIn("CLIENT_JOIN", [e["type"] for e in h.events])
            # controller timeout for the agent's own MAC -> agent event on M1, not a client failure
            log = "[2026-12-18 09:10:01] [Mesh] STA 32:15:77:72:4b:13 leave - Timeout.\n"
            h.meshlog.start = 0
            h.controller_events(log, {"nodes": nodes, "clients": []})
            ag = [e for e in h.events if e["type"] in ("AGENT_TIMEOUT", "CLIENT_TIMEOUT")]
            self.assertEqual([(e["type"], e["node"]) for e in ag], [("AGENT_TIMEOUT", "M1")])

    def test_zones(self):
        self.assertEqual([hub.zone(r) for r in (-55, -60, -65, -75, -85, None)], ["GOOD", "GOOD", "MODERATE", "POOR", "BAD", "NONE"])


class FakeCli:
    """Interactive channel of an ONT: SSH login lands in a vendor CLI, 'sh' asks for the shell password, then ash."""
    def __init__(self, shell_pw="secret", cli="Airtel> ", enter="sh", pw_prompt="Password: ", shell_prompt="\x1b[1m# \x1b[0m"):
        self.out, self.state, self.pw, self.echo = ["Welcome to the ONT\r\n" + cli], "cli", shell_pw, True
        self.cli, self.enter, self.pw_prompt, self.shell_prompt = cli, enter, pw_prompt, shell_prompt

    def recv_ready(self):
        return bool(self.out)

    def recv(self, n):
        return self.out.pop(0).encode()

    def send(self, data):
        line = data.rstrip("\r\n")
        if self.state == "cli":
            if line == self.enter:
                self.state = "pw"; self.out.append(line + "\r\n" + self.pw_prompt)
            else:
                self.out.append(line + "\r\n" + self.cli)
        elif self.state == "pw":
            if line == self.pw:
                self.state = "sh"; self.out.append("\r\n\r\nBusyBox v1.31 built-in shell (ash)\r\n" + self.shell_prompt)
            else:
                self.out.append("\r\nIncorrect password\r\n" + self.cli); self.state = "cli"
        else:
            if line.startswith("stty -echo"):
                self.echo = False; self.out.append("MESHMON# ")
                return
            cmd, mark = line.rsplit("; echo ", 1)
            res = {"uname -a": "Linux ONT 4.4.198 #1 SMP mips GNU/Linux"}.get(cmd, "out of " + cmd)
            self.out.append(("" if not self.echo else line + "\r\n") + res + "\r\n" + mark + "\r\nMESHMON# ")


class ShellLogin(unittest.TestCase):
    def test_cli_sh_password_then_commands(self):
        ch = FakeCli()
        log = mc.shell_login(ch, {"enter": "sh", "password": "secret", "timeout": 3})
        self.assertIn("Password", log)
        self.assertNotIn("secret", log)
        self.assertEqual(mc.shell_run(ch, "uname -a").strip(), "Linux ONT 4.4.198 #1 SMP mips GNU/Linux")
        self.assertEqual(mc.shell_run(ch, "cat /proc/uptime").strip(), "out of cat /proc/uptime")

    def test_quagga_cli_shell_password2(self):
        """Second lab gateway 2026-12-21: 'AONT#' Quagga CLI, 'shell', 'Password2:', root@AONT:...# prompt."""
        ch = FakeCli(cli="\r\nHello, this is Quagga (version 1.2.4).\r\n\r\nAONT# ", enter="shell", pw_prompt="Password2: ",
                     shell_prompt="\r\nroot@AONT:/configs/overlay/home/admin# ")
        mc.shell_login(ch, {"enter": "shell", "password": "secret", "timeout": 3})
        self.assertEqual(mc.shell_run(ch, "uname -a").strip(), "Linux ONT 4.4.198 #1 SMP mips GNU/Linux")

    def test_ssh_false_and_refused_banner(self):
        """Lab 2026-12-21: the second gateway's agents accept TCP 22 and close it at once (paramiko 'Error reading SSH protocol banner')."""
        self.assertIn("ssh", mc.Node({"id": "M1", "ip": "x", "ssh": False}).poll()["error"])
        import socket, threading
        srv = socket.socket(); srv.bind(("127.0.0.1", 0)); srv.listen(5)
        self.addCleanup(srv.close)
        def acc():
            try:
                while True:
                    c, _ = srv.accept(); c.close()
            except OSError:
                pass
        threading.Thread(target=acc, daemon=True).start()
        n = mc.Node({"id": "M1", "ip": "127.0.0.1", "port": srv.getsockname()[1], "password": "x", "ssh": "plink", "plink": "/nonexistent"})
        self.assertIn("error", n.poll())          # no plink here: still an error entry, never an exception

    def test_wrong_shell_password(self):
        with self.assertRaises(PermissionError):
            mc.shell_login(FakeCli(), {"enter": "sh", "password": "nope", "timeout": 3})


FAKE_PLINK = r"""#!/usr/bin/env python3
import sys, os
w = lambda t: (sys.stdout.write(t), sys.stdout.flush())
w(">")
state = "cli"
buf = ""
while True:
    c = sys.stdin.read(1)
    if not c:
        break
    if c != "\r":
        buf += c; continue
    line, buf = buf, ""
    if state == "cli":
        if line == "sh": state = "pw"; w("sh\r\nPassword: ")
        else: w(line + "\r\n>")
    elif state == "pw":
        state = "sh" if line == "secret" else "cli"
        w("\r\nBusyBox v1.35.0 built-in shell (ash)\r\n~ # " if state == "sh" else "\r\nAccess denied\r\n>")
    else:
        if line.startswith("stty"): w("MESHMON# "); continue
        cmd, mark = line.rsplit("; echo ", 1)
        w(("Linux OpenWrt 5.10.138 aarch64" if cmd == "uname -a" else "?") + "\r\n" + mark + "\r\nMESHMON# ")
"""


class Plink(unittest.TestCase):
    @unittest.skipIf(sys.platform == "win32", "fake plink is a shebang script")
    def test_plink_channel_login_and_run(self):
        with tempfile.TemporaryDirectory() as d:
            fp = pathlib.Path(d) / "plink"
            fp.write_text(FAKE_PLINK.replace("/usr/bin/env python3", sys.executable))
            fp.chmod(0o755)
            node = mc.Node({"id": "ONT", "ip": "192.168.1.1", "user": "admin", "password": "x", "ssh": "plink", "plink": str(fp),
                            "shell": {"enter": "sh", "password": "secret", "timeout": 5}})
            self.assertEqual(node.run("uname -a").strip(), "Linux OpenWrt 5.10.138 aarch64")
            self.assertEqual(node.cli, "plink")
            node.close()

    def test_probe_reads_host_key_types(self):
        import socket, struct, threading
        srv = socket.socket(); srv.bind(("127.0.0.1", 0)); srv.listen(1)
        def serve():
            c, _ = srv.accept()
            c.recv(100)
            lists = [b"curve25519-sha256,diffie-hellman-group14-sha1", b"ssh-dss"] + [b"x"] * 8
            pay = bytes([20]) + b"\0" * 16 + b"".join(struct.pack(">I", len(x)) + x for x in lists) + b"\0" + b"\0\0\0\0"
            pad = 4
            c.sendall(b"SSH-2.0-dropbear_2019.78\r\n" + struct.pack(">IB", len(pay) + pad + 1, pad) + pay + b"\0" * pad)
            c.close()
        threading.Thread(target=serve, daemon=True).start()
        r = mc.probe_ssh("127.0.0.1", srv.getsockname()[1])
        self.assertEqual((r["banner"], r["hostkeys"]), ("SSH-2.0-dropbear_2019.78", ["ssh-dss"]))
        srv.close()


REAL_TOPO = '{"device_name":"","serial_number":"00000000","software_version":"V4.1","ip_addr":"192.168.1.1","mac_address":"909f225c2a58","lan_port_info":[{"Non_1905_neighbour_mac_address":"e86a649e1b60"}],"station_info":[],"neighbor_devices":[],"child_devices":[]}'
REAL_LOG = """[2026-12-16 19:27:48] [Mesh][ClientSteering] Req STA 16:9c:c6:85:2d:9b to BSS 90:9f:22:5c:2a:5e.
[2026-12-16 19:27:48] [Mesh][ClientSteering] Req STA 16:9c:c6:85:2d:9b to BSS 90:9f:22:5c:2a:5e.
[2026-12-16 19:27:48] [Mesh][ClientSteering] STA:16:9c:c6:85:2d:9b report BTM Result=0.
[2026-12-16 19:27:49] [Mesh] STA 16:9c:c6:85:2d:9b leave ReasonCode=3.
[2026-12-16 19:27:49] [Mesh] STA 16:9c:c6:85:2d:9b leave BSS=90:9f:22:5c:2a:5f
[2026-12-16 19:27:49] [Mesh] STA 16:9c:c6:85:2d:9b leave ReasonCode=3.
[2026-12-16 19:27:50] [Mesh] STA 16:9c:c6:85:2d:9b join - update to BSS=90:9f:22:5c:2a:5e
[2026-12-16 19:30:38] [Mesh][ClientSteering] Req STA 16:9c:c6:85:2d:9b to BSS 90:9f:22:5c:2a:5e.
[2026-12-16 19:30:39] [Mesh][ClientSteering] STA:16:9c:c6:85:2d:9b report BTM Result=7.
[2026-12-16 19:38:38] [Mesh] STA 16:9c:c6:85:2d:9b leave - Timeout.
"""


class Controller(unittest.TestCase):
    def test_real_topology_json(self):
        t = rtkmap.parse_topology(REAL_TOPO)
        self.assertTrue(t["raw_ok"])
        self.assertEqual(len(t["devices"]), 1)
        self.assertEqual((t["devices"][0]["mac"], t["devices"][0]["lan"]), ("90:9f:22:5c:2a:58", ["e8:6a:64:9e:1b:60"]))

    def test_nested_agents_and_stations(self):
        j = {"mac_address": "909f225c2a58", "ip_addr": "192.168.1.1", "station_info": [], "child_devices": [
            {"mac_address": "445e8279c8d6", "ip_addr": "192.168.1.20", "device_name": "M1", "backhaul_type": "Wi-Fi", "backhaul_rssi": -58,
             "station_info": [{"mac_address": "aabbccddee01", "rcpi": 100, "band": "5G"}], "lan_port_info": [{"Non_1905_neighbour_mac_address": "001122334455"}],
             "child_devices": [{"mac_address": "445e8279c9d6", "device_name": "M2", "backhaul_type": "Ethernet"}]}]}
        d = {x["name"] or "ONT": x for x in rtkmap.parse_topology(json.dumps(j))["devices"]}
        self.assertEqual((d["M1"]["parent"], d["M2"]["parent"]), ("90:9f:22:5c:2a:58", "44:5e:82:79:c8:d6"))
        self.assertEqual(d["M1"]["backhaul"], {"type": "wifi", "rssi": -58})
        self.assertEqual(d["M2"]["backhaul"]["type"], "wired")
        self.assertEqual((d["M1"]["stations"][0]["rssi"], d["M1"]["stations"][0]["band"]), (-10, "5G"))

    def test_meshlog_to_events(self):
        tr = rtkmap.MeshlogTracker(0)
        info = {"90:9f:22:5c:2a:5e": ("ONT", "2.4G"), "90:9f:22:5c:2a:5f": ("ONT", "5G")}.get
        evs = tr.feed(REAL_LOG, lambda b: info(b, ("", "")))
        types = [e["type"] for e in evs]
        self.assertEqual(types, ["STEER_REQUEST", "BAND_STEER", "STEER_REJECTED", "CLIENT_TIMEOUT"])
        steer = evs[1]
        self.assertEqual((steer["frm"], steer["to"]), ("ONT 5G", "ONT 2.4G"))
        self.assertIn("reason 3", steer["note"])
        self.assertIn("no suitable candidate", evs[2]["note"])
        self.assertEqual(tr.feed(REAL_LOG, lambda b: ("", "")), [], "lines already seen must not repeat")

    def test_controller_agent_not_in_lab_json_is_drawn(self):
        j = {"mac_address": "909f225c2a58", "child_devices": [{"mac_address": "445e8279c8d6", "ip_addr": "192.168.1.20", "device_name": "M1",
             "backhaul_type": "wifi", "station_info": [{"mac_address": "aabbccddee01", "rssi": -66, "band": "5G"}]}]}
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "parent": None, "driver": "iw", "rtkmap": True}]
        raw = {"ONT": {"ifaddr": "br0 90:9f:22:5c:2a:58", "meshtopo": json.dumps(j)}}
        snap = {"nodes": [{"id": "ONT", "ip": "192.168.1.1", "role": "controller", "online": True, "parent": None}], "clients": [], "_ip": {}, "_names": {}}
        mc.BH_SEEN.clear()
        mc.resolve_topology({}, [N(c) for c in cfgs], raw, snap)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertEqual((n["Agent-C8D6"]["parent"], n["Agent-C8D6"]["backhaul"]["type"]), ("ONT", "wifi"))
        self.assertEqual([(c["node"], c["rssi"]) for c in snap["clients"]], [("Agent-C8D6", -66)])
        self.assertEqual(snap["topology"]["id"], "S-W")


    def test_real_two_agents_from_lab(self):
        """topology_json from the lab ONT with M1 + M2 joined over 5 GHz (2026-12-17)."""
        child = lambda mac, serial, rssi, dn, up, sta: {"device_name": "EZMSDeivce", "manufacturer": "ZyXEL Communications Corp.", "model_name": "AAP4221ZY",
            "serial_number": serial, "software_version": "AAP4221ZY_R_1.12_dbg", "ip_addr": "UNKNOWN", "mac_address": mac, "child_rssi": rssi,
            "child_band": "5G", "child_downlink": dn, "child_uplink": up, "child_last_data_downlink_rate_in_bps": "18022",
            "child_last_data_uplink_rate_in_bps": "1058406", "lan_port_info": [], "station_info": sta, "neighbor_devices": [], "child_devices": []}
        sta = lambda m, b: {"station_mac": m, "station_rssi": "0", "station_connected_band": b, "station_downlink": "0", "station_uplink": "0",
                            "last_data_downlink_rate": "0", "last_data_uplink_rate": "0", "last_data_downlink_rate_in_bps": "0",
                            "last_data_uplink_rate_in_bps": "0", "bss_transition_support": "1"}
        j = {"device_name": "", "serial_number": "00000000", "software_version": "V4.1", "ip_addr": "192.168.1.1", "mac_address": "909f225c2a58",
             "lan_port_info": [{"Non_1905_neighbour_mac_address": "e86a649e1b60"}], "station_info": [],
             "neighbor_devices": [{"neighbor_mac": "30bd13691b98", "neighbor_name": "EZMSDeivce", "neighbor_rssi": "85", "neighbor_band": "5G"}],
             "child_devices": [child("30bd13691b98", "ATAAPBBF00000145", "85", "1081", "2162", []),
                               child("3015775a4b0c", "AZYAPB0000130194", "83", "1297", "576", [sta("169cc6852d9b", "2G"), sta("4a83d249f1d1", "5G")])]}
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "parent": None, "driver": "iw"},
                {"id": "M1", "ip": "192.168.1.2", "mac": "30:bd:13:69:1b:98", "parent": "auto"},
                {"id": "M2", "ip": "192.168.1.3", "mac": "30:15:77:5a:4b:0c", "parent": "auto"}]
        raw = {"ONT": {"ifaddr": "br0 90:9f:22:5c:2a:58", "meshtopo": json.dumps(j)}, "M1": {"error": "TimeoutError"}, "M2": {"error": "TimeoutError"}}
        snap = {"nodes": [{"id": "ONT", "ip": "192.168.1.1", "role": "controller", "online": True, "parent": None}] +
                         [{"id": i, "ip": "x", "role": "agent", "online": False, "parent": "auto"} for i in ("M1", "M2")], "clients": [], "_ip": {}, "_names": {}}
        mc.BH_SEEN.clear()
        mc.resolve_topology({}, [N(c) for c in cfgs], raw, snap)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertEqual(sorted(n), ["M1", "M2", "ONT"])
        self.assertTrue(n["M1"]["online"] and n["M2"]["online"])
        self.assertEqual((n["M1"]["parent"], n["M1"]["backhaul"]["type"], n["M1"]["backhaul"]["band"], n["M1"]["backhaul"]["rssi"]), ("ONT", "wifi", "5G", -25))
        self.assertEqual((n["M2"]["backhaul"]["phyRateMbps"], n["M2"]["serial"]), (1297.0, "AZYAPB0000130194"))
        cl = {c["mac"]: c for c in snap["clients"]}
        self.assertEqual((cl["16:9c:c6:85:2d:9b"]["node"], cl["16:9c:c6:85:2d:9b"]["band"], cl["16:9c:c6:85:2d:9b"]["rssi"]), ("M2", "2.4G", None))
        self.assertEqual((cl["e8:6a:64:9e:1b:60"]["node"], cl["e8:6a:64:9e:1b:60"]["medium"]), ("ONT", "ethernet"))
        self.assertEqual(snap["topology"]["id"], "S-W")

    def test_topology_file_without_newline_does_not_eat_next_section(self):
        """The ONT's topology_json has no final newline, so the next marker lands on the same line (bug seen in the lab)."""
        sec = mc.sections('===MM meshtopo\n{"mac_address":"909f225c2a58","child_devices":[]}===MM meshlog\nLINE1\n===MM mapstatus\n{"m2_status": 5 }===MM netdev\nX')
        self.assertEqual(sorted(sec), ["mapstatus", "meshlog", "meshtopo", "netdev"])
        self.assertTrue(rtkmap.parse_topology(sec["meshtopo"])["raw_ok"])
        self.assertEqual(sec["meshlog"], "LINE1")

    def test_controller_rssi_matches_ont_gui(self):
        """ONT web GUI 2026-12-17: agents at child_rssi 85 / 83 shown as -25 / -23 dBm; phone station_rssi 64 shown as about -50."""
        self.assertEqual([rtkmap.to_dbm(v) for v in ("85", "83", "64", "0", None)], [-25, -27, -46, None, None])

    def test_unreachable_lab_node_filled_from_controller_by_ip(self):
        j = {"mac_address": "909f225c2a58", "child_devices": [{"mac_address": "445e8279c8d6", "ip_addr": "192.168.1.20",
             "station_info": [{"mac_address": "aabbccddee01", "rssi": -52}]}]}
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "parent": None, "driver": "iw"}, {"id": "M1", "ip": "192.168.1.20", "parent": "auto"}]
        raw = {"ONT": {"ifaddr": "br0 90:9f:22:5c:2a:58", "meshtopo": json.dumps(j)}, "M1": {"error": "TimeoutError"}}
        snap = {"nodes": [{"id": "ONT", "ip": "192.168.1.1", "role": "controller", "online": True, "parent": None},
                          {"id": "M1", "ip": "192.168.1.20", "role": "agent", "online": False, "parent": "auto"}], "clients": [], "_ip": {}, "_names": {}}
        mc.BH_SEEN.clear()
        mc.resolve_topology({}, [N(c) for c in cfgs], raw, snap)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertEqual(len(snap["nodes"]), 2)
        self.assertTrue(n["M1"]["online"])
        self.assertEqual(n["M1"]["parent"], "ONT")
        self.assertEqual([(c["node"], c["rssi"]) for c in snap["clients"]], [("M1", -52)])

    def test_agent_host_mac_from_dhcp_is_the_agent_not_a_client(self):
        j = {"mac_address": "909f225c2a58", "child_devices": [{"mac_address": "3015775a4b0c", "ip_addr": "UNKNOWN",
             "station_info": [{"station_mac": "321577724b13", "station_rssi": 60}, {"station_mac": "729f085974ed", "station_rssi": 60}]}]}
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "parent": None, "driver": "iw"},
                {"id": "M1", "ip": "192.168.1.2", "parent": "auto", "mac": "30:15:77:5a:4b:0c"}]
        raw = {"ONT": {"ifaddr": "br0 90:9f:22:5c:2a:58", "meshtopo": json.dumps(j)}, "M1": {"error": "TimeoutError"}}
        snap = {"nodes": [{"id": "ONT", "ip": "192.168.1.1", "role": "controller", "online": True, "parent": None},
                          {"id": "M1", "ip": "192.168.1.2", "role": "agent", "online": False, "parent": "auto"}], "clients": [],
                "_ip": {"32:15:77:72:4b:13": "192.168.1.2"}, "_names": {}}
        mc.BH_SEEN.clear()
        mc.resolve_topology({}, [N(c) for c in cfgs], raw, snap)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertIn("32:15:77:72:4b:13", n["M1"]["macs"])
        self.assertEqual([c["mac"] for c in snap["clients"]], ["72:9f:08:59:74:ed"])

    def test_iw_auto_interfaces_on_another_gateway(self):
        """Second gateway (Quagga CLI, 'shell' + Password2:, iw 5.19, interface names unknown): radios found from 'iw dev'."""
        iwdev = """phy#1
\tInterface wl1.1
\t\tifindex 12
\t\taddr 3c:9e:ab:00:00:12
\t\tssid Guest
\t\ttype AP
\t\tchannel 36 (5180 MHz), width: 80 MHz, center1: 5210 MHz
\tInterface wl1
\t\taddr 3c:9e:ab:00:00:11
\t\tssid Lab
\t\ttype AP
\t\tchannel 36 (5180 MHz), width: 80 MHz, center1: 5210 MHz
\t\ttxpower 23.00 dBm
phy#0
\tInterface wl0
\t\taddr 3c:9e:ab:00:00:01
\t\tssid Lab
\t\ttype AP
\t\tchannel 6 (2437 MHz), width: 20 MHz, center1: 2437 MHz
\tInterface wl0-sta
\t\taddr 3c:9e:ab:00:00:02
\t\ttype managed
"""
        sta = lambda m, sig: f"Station {m} (on x)\n\tinactive time:\t10 ms\n\tsignal:  \t{sig} [{sig}, {sig}] dBm\n\ttx bitrate:\t1201.0 MBit/s\n"
        n = {"id": "GW", "ip": "192.168.1.1", "parent": None, "driver": "iw", "radios": "auto"}
        self.assertIn("Interface //p", mc.node_cmd(n))
        raw = {"GW": {"iwdev": iwdev, "sta_wl1": sta("aa:bb:cc:00:00:01", -48), "sta_wl1.1": sta("aa:bb:cc:00:00:02", -70),
                      "sta_wl0": sta("aa:bb:cc:00:00:03", -60), "sta_wl0-sta": sta("11:22:33:44:55:66", -40)}}
        snap = mc.build({}, [mc.Node(n)], raw)
        gw = snap["nodes"][0]
        self.assertEqual([(r["band"], r["ifname"], r["clients"]) for r in gw["radios"]], [("2.4G", "wl0", 1), ("5G", "wl1", 2)])
        self.assertEqual(sorted((c["mac"][-2:], c["band"], c["rssi"]) for c in snap["clients"]),
                         [("01", "5G", -48), ("02", "5G", -70), ("03", "2.4G", -60)])

    def test_second_gateway_4addr_backhaul_and_vap_macs(self):
        """discover_ONT.txt 2026-12-21 (OpenWrt 21.02, airoha): agent backhaul STA sits on AP/VLAN wlan1-5.sta2 (4addr),
        VAP MACs 92:/a2:/a6:f0:4c:43:a2:8x belong to br-lan 90:f0:4c:43:a2:80, agents answer ARP but not SSH."""
        iwdev = """phy#1
\tInterface wlan1-5.sta2
\t\taddr a6:f0:4c:43:a2:8a
\t\ttype AP/VLAN
\t\tchannel 64 (5320 MHz), width: 160 MHz, center1: 5250 MHz
\tInterface wlan1-5
\t\taddr a6:f0:4c:43:a2:8a
\t\tssid hidden
\t\ttype AP
\t\tchannel 64 (5320 MHz), width: 160 MHz, center1: 5250 MHz
\tInterface wlan1-0
\t\taddr 92:f0:4c:43:a2:8a
\t\tssid Lab
\t\ttype AP
\t\tchannel 64 (5320 MHz), width: 160 MHz, center1: 5250 MHz
phy#0
\tInterface wlan0-0
\t\taddr 92:f0:4c:43:a2:89
\t\tssid Lab
\t\ttype AP
\t\tchannel 1 (2412 MHz), width: 20 MHz, center1: 2412 MHz
"""
        sta = ("Station 92:bb:5c:a2:a8:5a (on wlan1-5.sta2)\n\tinactive time:\t930 ms\n\trx bytes:\t111724325\n\ttx bytes:\t20772347\n"
               "\tsignal:  \t-19 [-26, -20] dBm\n\ttx bitrate:\t36.0 MBit/s 80MHz HE-MCS 0 HE-NSS 1 HE-GI 0 HE-DCM 0\n\trx bitrate:\t6.0 MBit/s\n")
        arp = ("IP address       HW type     Flags       HW address            Mask     Device\n"
               "192.168.1.3      0x1         0x2         78:bb:5c:a2:a8:50     *        br-lan\n"
               "192.168.1.2      0x1         0x2         78:bb:5c:a7:90:e0     *        br-lan\n"
               "192.168.1.4      0x1         0x0         78:bb:5c:a9:93:00     *        br-lan\n")
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "driver": "iw", "radios": "auto", "parent": None},
                {"id": "M1", "ip": "192.168.1.2", "parent": "auto"}, {"id": "M2", "ip": "192.168.1.3", "parent": "auto"},
                {"id": "M3", "ip": "192.168.1.4", "parent": "auto"}]
        raw = {"ONT": {"iwdev": iwdev, "sta_wlan1-5.sta2": sta, "arp": arp,
                       "ifaddr": "br-lan 90:f0:4c:43:a2:80\nwlan1-0 92:f0:4c:43:a2:8a\nwlan1-5 a6:f0:4c:43:a2:8a"}}
        for c in cfgs[1:]:
            raw[c["id"]] = {"error": "TimeoutError: timed out"}
        mc.BH_SEEN.clear()
        snap = mc.build({}, [mc.Node(c) for c in cfgs], raw)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertEqual(snap["clients"], [])
        self.assertEqual([(r["band"], r["ifname"], r["clients"]) for r in n["ONT"]["radios"]], [("2.4G", "wlan0-0", 0), ("5G", "wlan1-0", 0)])
        self.assertEqual((n["M2"]["online"], n["M2"]["parent"], n["M2"]["backhaul"]["type"], n["M2"]["backhaul"]["rssi"]), (True, "ONT", "wifi", -19))
        self.assertTrue(n["M1"]["online"])            # complete ARP entry
        self.assertFalse(n["M3"]["online"])           # incomplete ARP entry, no SSH
        self.assertEqual(mc.mac_owner("a2:f0:4c:43:a2:8a", {"ONT": {"90:f0:4c:43:a2:80"}}), "ONT")
        # real bridge table: M1 and M3 are learned on the port that carries M2's Wi-Fi backhaul, so they sit behind M2
        raw["ONT"]["brmacs"] = ("port no\tmac addr\t\tis local?\tageing timer\n  2\t04:7c:16:f7:ca:28\tno\t\t   0.01\n"
                                " 11\t78:bb:5c:a2:a8:50\tno\t\t   0.62\n 11\t78:bb:5c:a7:90:e0\tno\t\t   0.96\n"
                                " 11\t78:bb:5c:a9:93:00\tno\t\t   0.60\n 11\t92:bb:5c:a2:a8:5a\tno\t\t   0.06\n")
        mc.BH_SEEN.clear()
        snap = mc.build({}, [mc.Node(c) for c in cfgs], raw)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertEqual([n[k]["parent"] for k in ("M1", "M2", "M3")], ["M2", "ONT", "M2"])
        self.assertEqual([(c["mac"], c["node"], c["medium"]) for c in snap["clients"]], [("04:7c:16:f7:ca:28", "ONT", "ethernet")])
        # an unknown 4-address station (agent not in lab.json) is drawn as an agent, not a client
        mc.BH_SEEN.clear()
        snap = mc.build({}, [mc.Node(cfgs[0])], {"ONT": raw["ONT"]})
        self.assertEqual([(o["id"], o["parent"]) for o in snap["nodes"]], [("ONT", None), ("Agent-A85A", "ONT")])

    def test_second_gateway_mesh_controller_file_and_event_log(self):
        """mesh_nwa_info.json layout from the lab gateway (2026-12-21): router ids are MACs as little-endian numbers,
        next-hop names the parent. M2 on the gateway over 5 GHz, M1 behind M2 over Wi-Fi, M3 behind M2 over Ethernet."""
        rid = lambda mac: str(int.from_bytes(bytes.fromhex(mac.replace(":", "")), "little"))
        self.assertEqual(rid("90:f0:4c:43:a2:80"), "141434402173072")
        self.assertEqual(nwamesh.rid_mac(141434402173072), "90:f0:4c:43:a2:80")
        gw, m1, m2, m3 = "90:f0:4c:43:a2:80", "78:bb:5c:a7:90:e0", "78:bb:5c:a2:a8:50", "78:bb:5c:a9:93:00"
        ap = lambda mac, ip, nh, med, extra=None: {rid(mac): dict({
            "hostname": "AAP321NK", "serial-num": "S" + mac[-2:], "hw-model": "AAP321NK", "ip-address": ip, "mac-address": mac.replace(":", "-"),
            "online": True, "gateway": False, "backhaul-quality": "good", "next-hop": int(rid(nh)),
            "links": [{"router-id": int(rid(nh)), "medium": med, "state": "active", "to-gateway": True, "data-rate-tx": 36000, "data-rate-rx": 648000}],
            "radios": [{"medium": "wifi-5", "ssids": [{"bssid": mac[:-2] + "5a", "clients": [{"aa-bb-cc-00-00-07": {"mac-address": "aa-bb-cc-00-00-07", "rssi": -61}}]}]}],
            "ethernet-clients": [{"6a-5b-7f-46-76-6a": {"mac-address": "6a-5b-7f-46-76-6a", "phy-rate": 0, "port-number": 0}}]}, **(extra or {}))}
        j = {"network": {}, "aps": [ap(m2, "192.168.1.3", gw, "wifi-5"), ap(m1, "192.168.1.2", m2, "wifi-5"), ap(m3, "192.168.1.4", m2, "ethernet")]}
        topo = nwamesh.parse_nwa(json.dumps(j, indent=4) + "\n")
        self.assertEqual([(d["mac"][-5:], d["depth"], (d["parent"] or "")[-5:]) for d in topo["devices"]],
                         [("a2:80", 0, ""), ("a8:50", 1, "a2:80"), ("90:e0", 2, "a8:50"), ("93:00", 2, "a8:50")])
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "driver": "iw", "radios": "auto", "parent": None},
                {"id": "M1", "ip": "192.168.1.2", "parent": "auto"}, {"id": "M2", "ip": "192.168.1.3", "parent": "auto"},
                {"id": "M3", "ip": "192.168.1.4", "parent": "auto"}]
        raw = {"ONT": {"iwdev": "", "meshnwa": json.dumps(j), "ifaddr": "br-lan 90:f0:4c:43:a2:80",
                       "brmacs": "port no\tmac addr\t\tis local?\tageing timer\n 11\t78:bb:5c:a7:90:e0\tno\t\t   0.96\n",
                       "brports": "eth0.0 1\nwlan1-5.sta2.10 11"}}
        for c in cfgs[1:]:
            raw[c["id"]] = {"error": "TimeoutError: timed out"}
        mc.BH_SEEN.clear()
        snap = mc.build({}, [mc.Node(c) for c in cfgs], raw)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertEqual({k: (n[k]["parent"], n[k]["backhaul"]["type"]) for k in ("M1", "M2", "M3")},
                         {"M1": ("M2", "wifi"), "M2": ("ONT", "wifi"), "M3": ("M2", "wired")})
        self.assertEqual(n["M2"]["backhaul"]["phyRateMbps"], 36.0)
        self.assertEqual(snap["topology"]["shape"], "Hybrid")
        self.assertIn(("aa:bb:cc:00:00:07", "M2", -61), [(c["mac"], c["node"], c["rssi"]) for c in snap["clients"]])
        # 6a:5b:.. is an agent's own virtual interface (locally administered, port 0, rate 0), not an Ethernet client
        self.assertNotIn("6a:5b:7f:46:76:6a", [c["mac"] for c in snap["clients"]])
        # event log: lines present at the first poll are history; later lines become events at poll time
        tr = nwamesh.UssaTracker()
        old = "USSA > Mon Dec 21 15:24:41 | NOTICE  | reported client=[92:bb:5c:a9:93:0a] assoc on vap=[wlan1-5]\n"
        self.assertEqual(tr.feed(old, 1), [])
        new = old + ("USSA > Mon Dec 21 15:34:35 | NOTICE  | reported client=[92:bb:5c:a9:93:0a] disassoc on vap=[wlan1-5], reason code=[8]\n"
                     "USSA > Mon Dec 21 15:34:41 | NOTICE  | reason=[1], oldCh->newCh=[40]->[64], oldBw->newBw=[80MHz]->[160MHz], oldTxPower->newTxPower=[30.0]->[30.0]\n")
        ev = tr.feed(new, 2)
        self.assertEqual([(e["kind"], e.get("reason"), e["t"]) for e in ev], [("disassoc", 8, 2), ("channel", None, 2)])
        with tempfile.TemporaryDirectory() as d:
            h = hub.Hub({"interval": 5, "logAfterSec": 0.1}, d, demo=True)
            h.ussa.feed(old, 1)
            h.ussa_events(new, snap)
            self.assertEqual([(e["type"], e["node"]) for e in h.events], [("BACKHAUL_DROP", "M3"), ("CHANNEL_CHANGE", "ONT")])

    def test_second_gateway_real_poll_2026_12_21(self):
        """Lab poll 2026-12-21 22:20: controller says gateway -> .3 (Wi-Fi) -> .2 and .4 (Wi-Fi). lab.json: M1=.3, M2=.2, M3=.4,
        and M3 had no "parent" key, which used to make it a second root ("WAN" uplink, no link drawn)."""
        rid = lambda mac: int.from_bytes(bytes.fromhex(mac.replace(":", "")), "little")
        gw, a3, a2, a4 = "90:f0:4c:43:a2:80", "78:bb:5c:a2:a8:50", "78:bb:5c:a7:90:e0", "78:bb:5c:a9:93:00"
        link = lambda to, tx, rx, up: {"router-id": rid(to), "medium": "wifi-5", "state": "active", "to-gateway": up,
                                       "data-rate-tx": tx, "data-rate-rx": rx}
        eth = lambda m, rate=0, port=0: {m.replace(":", "-"): {"mac-address": m.replace(":", "-"), "phy-rate": rate, "port-number": port}}
        ap = lambda mac, ip, nh, links, lan, g=False: {str(rid(mac)): {
            "hostname": "AOT4221NK" if g else "AAP321NK", "ip-address": ip, "mac-address": mac.replace(":", "-"), "online": True,
            "gateway": g, "next-hop": rid(nh) if nh else 0, "backhaul-quality": "good", "links": links,
            "radios": [{"medium": "wifi-5", "ssids": [{"bssid": "x", "clients": []}]}], "ethernet-clients": lan}}
        j = {"aps": [ap(a3, "192.168.1.3", gw, [link(gw, 36000, 288000, True), link(a2, 2401000, 2401000, False)],
                        [eth("6a:5b:7f:46:76:6a"), eth("f2:5f:55:cf:4f:dc")]),
                     ap(a2, "192.168.1.2", a3, [link(a3, 2401000, 2401000, True)], [eth("fe:f1:91:42:67:51"), eth("7a:16:5f:1c:3f:e4")]),
                     ap(a4, "192.168.1.4", a3, [link(a3, 1729000, 1441000, True)], [eth("16:2d:aa:e2:ec:00"), eth("12:e8:78:9b:c0:d2")]),
                     ap(gw, "192.168.1.1", None, [link(a3, 288000, 36000, False)], [eth("04:7c:16:f7:ca:28", 10, 1)], g=True)]}
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "driver": "iw", "radios": "auto", "parent": None},
                {"id": "M1", "ip": "192.168.1.3", "parent": "auto", "ssh": False}, {"id": "M2", "ip": "192.168.1.2", "ssh": False},
                {"id": "M3", "ip": "192.168.1.4", "ssh": False}]
        sta = "Station 92:bb:5c:a2:a8:5a (on wlan1-5.sta2)\n\tsignal:  \t-18 [-25, -19] dBm\n\ttx bitrate:\t6.0 MBit/s\n\trx bitrate:\t6.0 MBit/s\n"
        iwdev = ("phy#1\n\tInterface wlan1-5.sta2\n\t\taddr a6:f0:4c:43:a2:8a\n\t\ttype AP/VLAN\n\t\tchannel 64 (5320 MHz), width: 160 MHz\n"
                 "\tInterface wlan1-0\n\t\taddr 92:f0:4c:43:a2:8a\n\t\ttype AP\n\t\tchannel 64 (5320 MHz), width: 160 MHz\n")
        raw = {"ONT": {"iwdev": iwdev, "sta_wlan1-5.sta2": sta, "meshnwa": json.dumps(j, indent=4), "ifaddr": "br-lan 90:f0:4c:43:a2:80",
                       "brmacs": ("port no\tmac addr\t\tis local?\tageing timer\n  2\t04:7c:16:f7:ca:28\tno\t\t   0.02\n"
                                  " 11\t78:bb:5c:a2:a8:50\tno\t\t   0.20\n 11\t78:bb:5c:a7:90:e0\tno\t\t   0.39\n"
                                  " 11\t78:bb:5c:a9:93:00\tno\t\t   0.71\n 11\t92:bb:5c:a2:a8:5a\tno\t\t   0.06\n"),
                       "brports": "eth0.0 0x2\nwlan1-5.sta2.10 0xb\nwlan1-5.sta2.10 11\neth0.0 2",
                       "arp": "IP address HW type Flags HW address Mask Device\n192.168.1.5 0x1 0x2 04:7c:16:f7:ca:28 * br-lan\n"}}
        nodes = [mc.Node(c) for c in cfgs]
        for x in nodes[1:]:
            raw[x.cfg["id"]] = x.poll()
        mc.BH_SEEN.clear()
        snap = mc.build({}, nodes, raw)
        n = {o["id"]: o for o in snap["nodes"]}
        self.assertEqual([n[k]["role"] for k in ("ONT", "M1", "M2", "M3")], ["controller", "agent", "agent", "agent"])
        self.assertEqual({k: (n[k]["parent"], n[k]["backhaul"]["type"], n[k]["backhaul"].get("phyRateMbps")) for k in ("M1", "M2", "M3")},
                         {"M1": ("ONT", "wifi", 36.0), "M2": ("M1", "wifi", 2401.0), "M3": ("M1", "wifi", 1729.0)})
        self.assertEqual(n["M1"]["backhaul"]["rssi"], -18)
        self.assertIsNone(n["M2"]["backhaul"].get("rssi"))
        self.assertIn("M1's radio", n["M2"]["backhaul"]["rssiNote"])
        self.assertNotIn("rssiNote", n["M1"]["backhaul"])
        self.assertEqual([(c["mac"], c["node"], c["medium"]) for c in snap["clients"]], [("04:7c:16:f7:ca:28", "ONT", "ethernet")])
        self.assertEqual(snap["topology"]["shape"], "Hybrid")

    def test_second_gateway_traffic_rates(self):
        """Wired client rate from its bridge port's counters, the ONT -> M1 link from the ONT's station counters, deeper
        links from the controller's byte counters, and M1's own clients = its link minus its children's links."""
        rid = lambda mac: int.from_bytes(bytes.fromhex(mac.replace(":", "")), "little")
        gw, a3, a2, a4 = "90:f0:4c:43:a2:80", "78:bb:5c:a2:a8:50", "78:bb:5c:a7:90:e0", "78:bb:5c:a9:93:00"
        MB = 1_250_000      # bytes in 10 s at 1 Mb/s

        def raw_at(k):
            link = lambda to, up, rx: {"router-id": rid(to), "medium": "wifi-5", "state": "active", "to-gateway": up,
                                       "data-rate-tx": 2401000, "data-rate-rx": 2401000, "stat-sample-time-ms": 1000 + 10000 * k,
                                       "total-bytes-rx": 5 * MB + rx * k, "total-bytes-tx": 3 * MB + MB * k}
            ap = lambda mac, ip, nh, links, g=False: {str(rid(mac)): {"ip-address": ip, "mac-address": mac, "online": True, "gateway": g,
                                                                     "next-hop": rid(nh) if nh else 0, "links": links}}
            j = {"aps": [ap(a3, "192.168.1.3", gw, [link(gw, True, 20 * MB)]), ap(a2, "192.168.1.2", a3, [link(a3, True, 5 * MB)]),
                         ap(a4, "192.168.1.4", a3, [link(a3, True, 2 * MB)]), ap(gw, "192.168.1.1", None, [], g=True)]}
            sta = (f"Station 92:bb:5c:a2:a8:5a (on wlan1-5.sta2)\n\trx bytes:\t{9 * MB + 4 * MB * k}\n\ttx bytes:\t{7 * MB + 20 * MB * k}\n"
                   "\tsignal:  \t-18 [-25, -19] dBm\n\ttx bitrate:\t36.0 MBit/s\n\trx bitrate:\t6.0 MBit/s\n")
            iwdev = ("phy#1\n\tInterface wlan1-5.sta2\n\t\taddr a6:f0:4c:43:a2:8a\n\t\ttype AP/VLAN\n\t\tchannel 64 (5320 MHz), width: 160 MHz\n"
                     "\tInterface wlan1-0\n\t\taddr 92:f0:4c:43:a2:8a\n\t\ttype AP\n\t\tchannel 64 (5320 MHz), width: 160 MHz\n")
            dev = lambda name, rx, tx: f"{name}: {rx} 0 0 0 0 0 0 0 {tx} 0 0 0 0 0 0 0\n"
            netdev = "Inter-|\n face |bytes\n" + dev("eth1.0", MB + MB * k, MB + 10 * MB * k) + dev("eth1", 0, 0) \
                + dev("wlan1-5.sta2", 0, 50 * MB * k) + dev("wlan1-0", 0, 0)
            return {"ONT": {"iwdev": iwdev, "sta_wlan1-5.sta2": sta, "meshnwa": json.dumps(j), "ifaddr": "br-lan 90:f0:4c:43:a2:80",
                            "netdev": netdev, "brmacs": ("port no\tmac addr\t\tis local?\tageing timer\n  4\t04:7c:16:f7:ca:28\tno\t\t   0.02\n"
                                                         " 11\t92:bb:5c:a2:a8:5a\tno\t\t   0.06\n"),
                            "brports": "eth1.0 4\nwlan1-5.sta2.10 11",
                            "arp": "IP address HW type Flags HW address Mask Device\n192.168.1.5 0x1 0x2 04:7c:16:f7:ca:28 * br-lan\n"}}
        cfgs = [{"id": "ONT", "ip": "192.168.1.1", "driver": "iw", "radios": "auto", "parent": None},
                {"id": "M1", "ip": "192.168.1.3", "ssh": False}, {"id": "M2", "ip": "192.168.1.2", "ssh": False},
                {"id": "M3", "ip": "192.168.1.4", "ssh": False}]
        nodes = [mc.Node(c) for c in cfgs]
        mc.NWA_METER.__init__()
        for k in (0, 1):
            raw = raw_at(k)
            for x in nodes[1:]:
                raw[x.cfg["id"]] = x.poll()
            if k:
                nodes[0].prev_t -= 10          # the second poll is 10 s later
            mc.BH_SEEN.clear()
            snap = mc.build({}, nodes, raw)
        n = {o["id"]: o for o in snap["nodes"]}
        laptop = next(c for c in snap["clients"] if c["mac"] == "04:7c:16:f7:ca:28")
        self.assertEqual((laptop["port"], laptop["downMbps"], laptop["upMbps"]), ("eth1.0", 10.0, 1.0))
        self.assertEqual((n["ONT"]["servedDownMbps"], n["ONT"]["servedUpMbps"]), (10.0, 1.0))   # backhaul to M1 is not "served"
        self.assertEqual((n["M1"]["backhaul"]["downMbps"], n["M1"]["backhaul"]["upMbps"]), (20.0, 4.0))
        self.assertEqual((n["M2"]["backhaul"]["downMbps"], n["M3"]["backhaul"]["downMbps"]), (5.0, 2.0))
        self.assertEqual(n["M1"]["servedDownMbps"], 13.0)
        self.assertEqual((n["M2"]["servedDownMbps"], n["M3"]["servedDownMbps"]), (5.0, 2.0))


if __name__ == "__main__":
    unittest.main()
