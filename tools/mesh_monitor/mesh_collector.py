#!/usr/bin/env python3
"""Mesh collector for the ONT (mac80211 / iw) and MediaTek EasyMesh APs (iwpriv).

Every few seconds it logs in over SSH to each node in lab.json, runs read-only commands and builds a
snapshot: nodes, radios, Wi-Fi clients, wired clients and the topology. mesh_hub.py imports it, serves
the live map and adds events and logs. It can still run alone and write snapshot.json.

Topology is detected automatically when a node's "parent" is "auto" (the default):
  Wi-Fi backhaul  an agent's apcli link (MediaTek) or its backhaul STA seen on another node's
                  backhaul BSS / radio (ONT wlan0-vap2) -> parent = the node owning that MAC
  Ethernet        the agent's MACs learned in another node's bridge table on a LAN port; the nearest
                  such node (no other candidate between them) is the parent
Wired clients are MACs learned on LAN ports that are not nodes and not Wi-Fi clients.

What it reads on each node (all read-only):
  iwpriv <radio> show stainfo   MediaTek MacTable dump; the driver prints it to the kernel log,
                                so markers are written to /dev/kmsg and the dump is read from dmesg
  /proc/net/dev                 bytes per Wi-Fi interface -> current throughput per node
  /proc/stat, /proc/meminfo     CPU and memory
  /proc/uptime
  /proc/net/arp, dhcp leases    client IP and hostname (best effort)

Setup:
  pip install paramiko
  python mesh_collector.py --init          # writes lab.json to edit (IPs, logins, parents)
  python mesh_collector.py                 # starts collecting -> snapshot.json
  python mesh_collector.py --parse dmesg.txt   # test the parser on a saved dmesg output
"""
import rtkmap
import nwamesh
import argparse, json, os, queue, re, shutil, socket, struct, subprocess, sys, threading, time, pathlib, datetime
import logging

# paramiko prints a full traceback from its own thread for every failed handshake (an agent that closes port 22, for one);
# the hub already reports each node's error on the map and in --test-login, so keep the console readable
logging.getLogger("paramiko").addHandler(logging.NullHandler())
logging.getLogger("paramiko").setLevel(logging.CRITICAL)
logging.getLogger("paramiko").propagate = False

EXAMPLE = {
    "interval": 5,
    "wanMbps": 1000,
    "ponLink": "GPON",
    "output": "snapshot.json",
    "nodes": [
        {"id": "ONT", "ip": "192.168.1.1", "user": "admin", "password": "CHANGE_ME", "parent": None, "root": True,
         "shell": {"enter": "sh", "password": "CHANGE_ME_SHELL_PASSWORD"},
         "driver": "iw", "radios": {"2.4G": "wlan1", "5G": "wlan0"}, "backhaulBss": ["wlan0-vap2"], "rtkmap": True,
         "leases": True},
        {"id": "M1", "ip": "192.168.1.2", "user": "root", "password": "CHANGE_ME", "parent": "auto",
         "backhaul": "auto", "radios": {"2.4G": "ra0", "5G": "rax0"}, "apcli": ["apcli0", "apclix0"],
         "bstaMac": ""},
        {"id": "M2", "ip": "192.168.1.3", "user": "root", "password": "CHANGE_ME", "parent": "auto",
         "backhaul": "auto", "radios": {"2.4G": "ra0", "5G": "rax0"}, "apcli": ["apcli0", "apclix0"]},
        {"id": "M3", "ip": "192.168.1.4", "user": "root", "password": "CHANGE_ME", "parent": "auto",
         "backhaul": "auto", "radios": {"2.4G": "ra0", "5G": "rax0"}, "apcli": ["apcli0", "apclix0"]},
    ],
}

# ---------------------------------------------------------------- parsing
TS = r"^\s*\[\s*[\d.]+\]\s?"
MAC = re.compile(r"^[0-9a-f]{2}(:[0-9a-f]{2}){5}$", re.I)


def strip_ts(line):
    return re.sub(TS, "", line)


def parse_mactable(text):
    """Parse one MediaTek 'Dump MacTable entries' block into a list of entries."""
    out, cur = [], None
    for raw in text.splitlines():
        line = strip_ts(raw).rstrip()
        tok = line.split()
        if len(tok) >= 17 and MAC.match(tok[0]):
            # MAC MODE AID WCID BSS PSM WMM MIMOPS RSSI0/1/2/3 PhMd(T/R) BW(T/R) MCS(T/R) SGI(T/R) STBC(T/R) Idle Rate(T/R) [extra]
            rssi = [int(x) for x in tok[8].split("/") if re.match(r"^-?\d+$", x)]
            valid = [r for r in rssi if -100 < r < 0]
            phm, bw, mcs, rate = (t.split("/") for t in (tok[9], tok[10], tok[11], tok[15]))
            m = re.match(r"(\d+)S-M(\d+)", mcs[0] or "")
            cur = {
                "mac": tok[0].lower(), "mode": tok[1], "aid": tok[2], "bss": tok[4], "psm": tok[5],
                "rssiChains": rssi, "rssi": max(valid) if valid else None,
                "phyModeTx": phm[0], "phyModeRx": phm[-1],
                "bw": int(re.sub(r"\D", "", bw[0]) or 0) or None,
                "nss": int(m.group(1)) if m else None, "mcs": int(m.group(2)) if m else None,
                "phyDownMbps": num(rate[0]), "phyUpMbps": num(rate[-1]),
                "idle": num(tok[14]), "connectedS": None,
            }
            out.append(cur)
        elif cur and "Time:" in line:
            t = re.search(r"Time:(\d+):(\d+):(\d+)", line)
            if t:
                cur["connectedS"] = int(t.group(1)) * 3600 + int(t.group(2)) * 60 + int(t.group(3))
        elif cur and "MaxCap:" in line:
            mm = re.search(r"(\d+)S-M(\d+)", line)
            if mm:
                cur["maxNss"] = int(mm.group(1))
    return out


def num(v):
    try:
        return float(v)
    except (TypeError, ValueError):
        return None


def std_of(phm):
    return {"HE": "11ax", "EHT": "11be", "VHT": "11ac", "HT": "11n", "HTMIX": "11n",
            "OFDM": "11a/g", "CCK": "11b"}.get((phm or "").upper(), phm)


def split_markers(dmesg):
    """Return {iface: block text} using the MESHMON markers written to /dev/kmsg."""
    blocks, cur = {}, None
    for line in dmesg.splitlines():
        m = re.search(r"MESHMON_BEGIN_(\S+)", line)
        if m:
            cur = m.group(1); blocks[cur] = []; continue
        if "MESHMON_END" in line:
            cur = None; continue
        if cur:
            blocks[cur].append(line)
    return {k: "\n".join(v) for k, v in blocks.items()}


def parse_netdev(text):
    d = {}
    for line in text.splitlines():
        if ":" in line:
            name, rest = line.split(":", 1)
            f = rest.split()
            if len(f) >= 9:
                d[name.strip()] = (int(f[0]), int(f[8]))  # rx bytes, tx bytes
    return d


def parse_cpu(text):
    for line in text.splitlines():
        if line.startswith("cpu "):
            v = [int(x) for x in line.split()[1:]]
            return sum(v), v[3] + (v[4] if len(v) > 4 else 0)
    return None


def sections(text):
    # a file without a final newline (the ONT's /tmp/topology_json) glues the next marker to its last line: split it off
    text = re.sub(r"(?<!^)(?<!\n)===MM ", "\n===MM ", text)
    out, cur = {}, None
    for line in text.splitlines():
        if line.startswith("===MM "):
            cur = line[6:].strip(); out[cur] = []
        elif cur:
            out[cur].append(line)
    return {k: "\n".join(v) for k, v in out.items()}


# ---------------------------------------------------------------- iw (mac80211) parsing
def _rate(line):
    """'1200.9 MBit/s HE-MCS 11 HE-NSS 2 160MHz HE-GI 0' -> dict"""
    r = {"mbps": num((re.search(r"([\d.]+)\s*MBit/s", line) or [None, None])[1])}
    m = re.search(r"(EHT|HE|VHT)-MCS (\d+)", line) or re.search(r"\b()MCS (\d+)", line)
    if m:
        r["std"] = {"EHT": "11be", "HE": "11ax", "VHT": "11ac", "": "11n"}[m.group(1)]
        r["mcs"] = int(m.group(2))
        if r["std"] == "11n":  # HT MCS 0-31 encodes streams
            r["nss"], r["mcs"] = r["mcs"] // 8 + 1, r["mcs"] % 8
    m = re.search(r"(?:EHT|HE|VHT)-NSS (\d+)", line)
    if m:
        r["nss"] = int(m.group(1))
    m = re.search(r"(\d+)MHz", line)
    r["bw"] = int(m.group(1)) if m else 20
    return r


def parse_iw_stations(text):
    """Parse 'iw dev <if> station dump' into {mac: fields}."""
    out, cur = {}, None
    for line in text.splitlines():
        m = re.match(r"^Station ([0-9a-fA-F:]{17})", line.strip())
        if m:
            cur = out[m.group(1).lower()] = {}
            continue
        if cur is None or ":" not in line:
            continue
        k, v = (x.strip() for x in line.split(":", 1))
        if k in ("rx bytes", "tx bytes", "tx packets", "rx packets", "tx retries", "tx failed", "inactive time"):
            cur[k] = int(re.sub(r"\D.*", "", v) or 0)
        elif k == "signal":
            cur["signal"] = int(v.split()[0])
            ch = re.search(r"\[([-\d, ]+)\]", v)
            cur["chains"] = [int(x) for x in ch.group(1).split(",")] if ch else []
        elif k == "connected time":
            cur["connected"] = int(v.split()[0])
        elif k == "tx bitrate":
            cur["tx"] = _rate(v)
        elif k == "rx bitrate":
            cur["rx"] = _rate(v)
        elif k == "authorized":
            cur["authorized"] = v == "yes"
    return out


def parse_iw_survey(text, freq=None):
    """Return the in-use channel of 'iw dev <if> survey dump': noise and active/busy ms.
    Some drivers (this Zyxel ONT) mark no entry [in use] and list a scan of 120 ms per channel;
    then the entry whose frequency matches the operating channel from 'iw dev' is used."""
    blk = None
    for part in re.split(r"Survey data from", text):
        if "[in use]" in part or (freq and re.search(r"frequency:\s*%d MHz" % freq, part)):
            blk = part
    if not blk:
        return {}
    g = lambda k: (lambda m: int(m.group(1)) if m else None)(re.search(k + r":\s*(-?\d+)", blk))
    return {"noise": g("noise"), "active": g("channel active time"), "busy": g("channel busy time"),
            "freq": g("frequency")}


def parse_iw_dev(text):
    """'iw dev' -> {ifname: {ssid, channel, freq, width, txpower}}"""
    out, cur = {}, None
    for line in text.splitlines():
        t = line.strip()
        m = re.match(r"Interface (\S+)", t)
        if m:
            cur = out[m.group(1)] = {}
        elif cur is not None:
            if t.startswith("ssid "):
                cur["ssid"] = t[5:]
            m = re.match(r"channel (\d+) \((\d+) MHz\), width: (\d+)", t)
            if m:
                cur.update(channel=int(m.group(1)), freq=int(m.group(2)), width=int(m.group(3)))
            m = re.match(r"addr ([0-9a-f:]{17})", t)
            if m:
                cur["addr"] = m.group(1)
            m = re.match(r"txpower ([\d.]+)", t)
            if m:
                cur["txpower"] = float(m.group(1))
            m = re.match(r"type (\S+)", t)
            if m:
                cur["type"] = m.group(1)
    return out


def band_of(freq):
    return None if not freq else "2.4G" if freq < 3000 else "5G" if freq < 5935 else "6G"


def iw_aps(n, dev):
    """[(band, ifname)] of the node's Wi-Fi AP interfaces: the lab.json "radios" names, or, with "radios": "auto"
    (or none given), every interface that 'iw dev' lists as type AP on a channel, so any mac80211 gateway or AP works
    without knowing its interface names."""
    r = n.get("radios")
    if isinstance(r, dict) and r:
        return list(r.items())
    return sorted(((band_of(d.get("freq")), ifc) for ifc, d in dev.items()
                   if d.get("type", "AP") in ("AP", "AP/VLAN") and band_of(d.get("freq"))), key=lambda x: (x[0], len(x[1]), x[1]))


# 2x2 HE PHY by channel width, for the app's capacity estimate
PHY_2X2 = {20: 287, 40: 574, 80: 1201, 160: 2402, 320: 4804}


# ---------------------------------------------------------------- collection
def node_cmd(n):
    if n.get("driver") == "iw":
        parts = ["echo '===MM iwdev'", "iw dev"]
        r = n.get("radios")
        if isinstance(r, dict) and r:
            for ifc in list(r.values()) + list(n.get("backhaulBss", [])):
                parts += [f"echo '===MM sta_{ifc}'", f"iw dev {ifc} station dump",
                          f"echo '===MM survey_{ifc}'", f"iw dev {ifc} survey dump"]
        else:   # "radios": "auto": every interface iw knows
            parts += ["for i in $(iw dev | sed -n 's/^[[:space:]]*Interface //p'); do echo \"===MM sta_$i\"; iw dev $i station dump;"
                      " echo \"===MM survey_$i\"; iw dev $i survey dump; done"]
        return "; ".join(parts + common_cmds(n))
    radios = list(n.get("radios", {}).values()) + list(n.get("apcli", []))
    parts = []
    for r in radios:
        parts.append(f"echo MESHMON_BEGIN_{r} > /dev/kmsg; iwpriv {r} show stainfo >/dev/null 2>&1")
    parts.append("echo MESHMON_END > /dev/kmsg; sleep 0.3")
    parts += ["echo '===MM dmesg'", "dmesg | tail -n 600"]
    return "; ".join(parts + common_cmds(n))


def common_cmds(n):
    parts = ["echo '===MM netdev'", "cat /proc/net/dev",
              "echo '===MM stat'", "head -1 /proc/stat",
              "echo '===MM mem'", "head -3 /proc/meminfo",
              "echo '===MM uptime'", "cat /proc/uptime",
              "echo '===MM arp'", "cat /proc/net/arp"]
    parts += ["echo '===MM ifaddr'", "for i in /sys/class/net/*; do echo ${i##*/} $(cat $i/address 2>/dev/null); done",
              "echo '===MM fdb'", "bridge fdb show 2>/dev/null",
              "echo '===MM brmacs'", "brctl showmacs br0 2>/dev/null; brctl showmacs br-lan 2>/dev/null",
              "echo '===MM brports'", "for p in /sys/class/net/*/brif/*; do echo ${p##*/} $(cat $p/port_no 2>/dev/null); done; "
              "for b in br0 br-lan; do brctl showstp $b 2>/dev/null | sed -n 's/^\\([^ ]*\\) (\\([0-9]*\\)).*/\\1 \\2/p'; done"]
    if n.get("rtkmap", n.get("driver") == "iw" and is_root(n)):   # Realtek EasyMesh controller files (read only)
        parts += ["echo '===MM meshtopo'", "cat /tmp/topology_json 2>/dev/null; echo",
                  "echo '===MM meshlog'", "tail -n 300 /tmp/log/meshlog 2>/dev/null",
                  "echo '===MM mapstatus'", "cat /tmp/map_status 2>/dev/null; echo"]
    if n.get("nwa", n.get("driver") == "iw" and is_root(n)):   # second gateway's mesh controller files (read only)
        parts += ["echo '===MM meshnwa'", "cat /tmp/mesh_nwa_info.json 2>/dev/null; echo",
                  "echo '===MM ussalog'", "tail -n 100 /tmp/ussawifievent.log 2>/dev/null"]
    if n.get("leases"):
        parts += ["echo '===MM leases'",
                  "cat /tmp/dhcp.leases /var/dhcp.leases /tmp/udhcpd.leases /var/udhcpd.leases 2>/dev/null",
                  "echo '===MM leasesjson'", "ubus call luci-rpc getDHCPLeases 2>/dev/null; echo"]
    return parts


ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\x1b[()][A-Z0-9]|\r")
PROMPT = re.compile(r"[>#$%:\]]\s*$")
PW_PROMPT = re.compile(r"pass(word|wd)[^\n]*:\s*$", re.I)
DENIED = re.compile(r"denied|incorrect|invalid|failed|wrong|error", re.I)


def read_until(ch, pattern, timeout, quiet=0.0):
    """Read an interactive channel until pattern matches the text (ANSI codes and CRs removed), or the timeout."""
    buf, t_end, last = "", time.time() + timeout, time.time()
    while time.time() < t_end:
        if ch.recv_ready():
            buf += ch.recv(65536).decode("utf-8", "replace")
            last = time.time()
            clean = ANSI.sub("", buf)
            if pattern.search(clean) and time.time() - last >= quiet:
                return clean
        else:
            clean = ANSI.sub("", buf)
            if quiet and clean and pattern.search(clean) and time.time() - last >= quiet:
                return clean
            time.sleep(0.05)
    raise TimeoutError("no prompt after %ss; last output: %r" % (timeout, ANSI.sub("", buf)[-200:]))


NL = "\r"   # what a terminal (PuTTY) sends for Enter; the tty turns it into a newline


def shell_login(ch, sh):
    """Vendor CLI -> Linux shell, the manual PuTTY steps: after the SSH login (admin) the CLI prompt appears,
    type the enter command ("sh"), answer the shell password, wait for the shell prompt. Returns the login transcript."""
    log = read_until(ch, PROMPT, sh.get("timeout", 10), quiet=0.6)
    for step in sh.get("before", []):                # optional extra CLI commands before "sh"
        ch.send(step + NL); log += read_until(ch, PROMPT, 10, quiet=0.4)
    ch.send(sh.get("enter", "sh") + NL)
    out = read_until(ch, PROMPT, sh.get("timeout", 10), quiet=0.6)
    log += out
    if PW_PROMPT.search(out.strip().splitlines()[-1] if out.strip() else ""):
        ch.send(str(sh.get("password", "")) + NL)
        out = read_until(ch, PROMPT, sh.get("timeout", 10), quiet=0.8)
        log += out.replace(str(sh.get("password", "")), "****") if sh.get("password") else out
        tail = out.strip().splitlines()[-3:] if out.strip() else []
        if any(DENIED.search(x) for x in tail) or (tail and PW_PROMPT.search(tail[-1])):
            raise PermissionError("shell password refused: %r" % "\n".join(tail)[-200:])
    # quiet, predictable shell: no echo, fixed prompt
    ch.send("stty -echo 2>/dev/null; PS1='MESHMON# '; export PS1" + NL)
    read_until(ch, re.compile(r"MESHMON# \s*$"), 8, quiet=0.3)
    return log


def shell_run(ch, cmd, timeout=20):
    """Run one command line in the logged-in shell and return its output (up to a unique end marker)."""
    mark = "MMEND%06d" % (int(time.time() * 1000) % 1000000)
    ch.send("%s; echo %s%s" % (cmd, mark, NL))
    txt = read_until(ch, re.compile(r"(?m)^%s\s*$" % mark), timeout)
    body = re.split(r"(?m)^%s\s*$" % mark, txt)[0]
    lines = body.split("\n")
    if lines and mark in lines[0]:                   # echo still on: drop the echoed command
        lines = lines[1:]
    return "\n".join(lines)


NOWIN = {"creationflags": 0x08000000} if os.name == "nt" else {}   # no console window per plink call


def find_plink(cfg=None):
    for p in [(cfg or {}).get("plink"), shutil.which("plink"), r"C:\Program Files\PuTTY\plink.exe",
              r"C:\Program Files (x86)\PuTTY\plink.exe"]:
        if p and os.path.exists(p):
            return p
    return None


class PlinkChannel:
    """PuTTY plink with a terminal, driven like a paramiko channel (send / recv_ready / recv)."""
    def __init__(self, argv):
        self.p = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, bufsize=0, **NOWIN)
        self.q, self.seen = queue.Queue(), b""
        threading.Thread(target=self._pump, daemon=True).start()

    def _pump(self):
        while True:
            b = self.p.stdout.read(4096)
            if not b:
                break
            self.seen = (self.seen + b)[-2000:]
            self.q.put(b)

    def recv_ready(self):
        if self.q.empty() and self.p.poll() is not None:
            time.sleep(0.2)
            if self.q.empty():
                raise EOFError("plink ended: " + ANSI.sub("", self.seen.decode("utf-8", "replace")).strip()[-300:]
                               + ("  (connect once with PuTTY and accept the host key, or set \"hostkey\" in lab.json)"
                                  if b"host key" in self.seen.lower() else ""))
        return not self.q.empty()

    def recv(self, n):
        out = b""
        while not self.q.empty() and len(out) < n:
            out += self.q.get_nowait()
        return out

    def send(self, s):
        self.p.stdin.write(s.encode())
        self.p.stdin.flush()

    def close(self):
        try:
            self.p.kill()
        except OSError:
            pass


def probe_ssh(ip, port=22, timeout=5):
    """Read the server's SSH banner and its KEXINIT (sent in clear): host key and key exchange algorithms."""
    s = socket.create_connection((ip, int(port)), timeout)
    try:
        s.sendall(b"SSH-2.0-MeshHub_probe\r\n")
        buf = b""
        while True:
            while b"\n" not in buf:
                buf += s.recv(4096)
            line, buf = buf.split(b"\n", 1)
            if line.startswith(b"SSH-"):
                banner = line.strip().decode("utf-8", "replace"); break
        while len(buf) < 5:
            buf += s.recv(4096)
        plen = struct.unpack(">I", buf[:4])[0]
        while len(buf) < 4 + plen:
            buf += s.recv(4096)
        pay, i, lists = buf[5:4 + plen - buf[4]], 17, []
        for _ in range(2):
            n = struct.unpack(">I", pay[i:i + 4])[0]
            lists.append(pay[i + 4:i + 4 + n].decode()); i += 4 + n
        return {"banner": banner, "kex": lists[0].split(","), "hostkeys": lists[1].split(",")}
    finally:
        s.close()


class Node:
    def __init__(self, cfg):
        self.cfg, self.cli, self.prev_net, self.prev_cpu, self.prev_t = cfg, None, None, None, None
        self.prev_sta, self.prev_survey = {}, {}
        self.ch, self.lock, self.login_log, self.plink = None, threading.Lock(), "", None

    def connect(self):
        how = self.cfg.get("ssh", "auto")            # auto: paramiko, then PuTTY plink if the key types don't match
        err = None
        if how in ("auto", "paramiko"):
            try:
                return self._connect_paramiko()
            except ImportError as e:
                err = e
            except Exception as e:
                if how == "paramiko" or not re.search(r"Incompatible|no acceptable|no matching", str(e), re.I):
                    raise
                err = e
        plink = find_plink(self.cfg)
        if not plink:
            raise RuntimeError(f"{err} - this SSH server only offers old key types. Fix: pip install \"paramiko<4\" "
                               f"(paramiko 4+ dropped ssh-rsa / ssh-dss), or install PuTTY so plink.exe can be used")
        self.plink = plink
        sh = self.cfg.get("shell")
        if sh:
            self.ch = PlinkChannel(self._plink_argv(tty=True))
            self.login_log = shell_login(self.ch, sh)
        self.cli = "plink"

    def _connect_paramiko(self):
        import paramiko
        self.cli = paramiko.SSHClient()
        self.cli.set_missing_host_key_policy(paramiko.AutoAddPolicy())
        try:
            self.cli.connect(self.cfg["ip"], port=int(self.cfg.get("port", 22)), username=self.cfg.get("user", "root"),
                             password=self.cfg.get("password") or None, timeout=8,
                             look_for_keys=not self.cfg.get("password"), allow_agent=False)
        except Exception:
            self.cli = None
            raise
        sh = self.cfg.get("shell")
        if sh:
            self.ch = self.cli.invoke_shell(width=4000, height=200)
            self.login_log = shell_login(self.ch, sh)

    def _plink_argv(self, tty, cmd=None):
        a = [self.plink, "-ssh", "-batch", "-no-antispoof", "-P", str(self.cfg.get("port", 22)), "-l", self.cfg.get("user", "root")]
        if self.cfg.get("password"):
            a += ["-pw", str(self.cfg["password"])]
        if self.cfg.get("hostkey"):
            a += ["-hostkey", self.cfg["hostkey"]]
        a += ["-t"] if tty else ["-T"]
        return a + [self.cfg["ip"]] + ([cmd] if cmd else [])

    def close(self):
        try:
            if self.ch is not None and hasattr(self.ch, "close"):
                self.ch.close()
            if self.cli not in (None, "plink"):
                self.cli.close()
        finally:
            self.cli, self.ch = None, None

    def run(self, cmd, timeout=20):
        with self.lock:
            try:
                if self.cli is None:
                    self.connect()
                if self.ch is not None:
                    return shell_run(self.ch, cmd, timeout)
                if self.cli == "plink":
                    r = subprocess.run(self._plink_argv(False, cmd), capture_output=True, timeout=timeout, **NOWIN)
                    out = r.stdout.decode("utf-8", "replace")
                    if r.returncode and not out.strip():
                        raise RuntimeError("plink: " + r.stderr.decode("utf-8", "replace").strip()[-300:])
                    return out
                _, so, _ = self.cli.exec_command(cmd, timeout=timeout)
                return so.read().decode("utf-8", "replace")
            except Exception:
                self.close()
                raise

    def poll(self):
        if self.cfg.get("ssh") is False:     # lab.json "ssh": false: never log in, draw the node from the gateway's data
            return {"error": "no SSH (\"ssh\": false in lab.json); shown from the gateway's data"}
        # a node that can't be reached is retried every 60 s, not every poll, so it doesn't slow the others down
        if getattr(self, "fail_until", 0) > time.time():
            return {"error": self.last_error + " (retry in %d s)" % (self.fail_until - time.time())}
        try:
            text = self.run(node_cmd(self.cfg))
            self.fail_until = 0
        except Exception as e:
            self.last_error = f"{type(e).__name__}: {e}"
            if re.search(r"protocol banner|Connection reset|closed by remote|EOF", str(e) + type(e).__name__, re.I):
                self.last_error = ("SSH refused: port 22 answers but the server closes the connection at once "
                                   "(SSH not allowed on this unit / from this PC). Set \"ssh\": false for it in lab.json")
            self.fail_until = time.time() + self.cfg.get("retrySec", 60)
            if not getattr(self, "warned", False):
                self.warned = True
                print(f"{self.cfg['id']} ({self.cfg.get('ip')}): {self.last_error}")
            return {"error": self.last_error}
        self.warned = False
        return sections(text)


def build(cfg, nodes, raw):
    normalize_cfg({"nodes": [x.cfg for x in nodes]})
    now = time.time()
    snap = {"source": "mesh_collector", "timestamp": datetime.datetime.now(datetime.timezone.utc).isoformat(),
            "wanMbps": cfg.get("wanMbps", 1000), "ponLink": cfg.get("ponLink", ""), "nodes": [], "clients": []}
    ipmap, names = {}, {}
    for s in raw.values():
        for line in (s.get("arp") or "").splitlines()[1:]:
            f = line.split()
            if len(f) >= 4 and MAC.match(f[3]):
                ipmap[f[3].lower()] = f[0]
        for line in (s.get("leases") or "").splitlines():
            f = line.split()
            if len(f) >= 4 and MAC.match(f[1]):
                ipmap.setdefault(f[1].lower(), f[2])
                if f[3] != "*":
                    names[f[1].lower()] = f[3]
    for s in raw.values():   # OpenWrt: host names the ONT's own GUI shows
        try:
            t = (s.get("leasesjson") or "").strip()
            j = json.JSONDecoder().raw_decode(t[t.index("{"):])[0] if "{" in t else {}
        except ValueError:
            j = {}
        for l in (j.get("dhcp_leases") or []) + (j.get("dhcp6_leases") or []):
            m = (l.get("macaddr") or "").lower()
            if MAC.match(m):
                if l.get("ipaddr"):
                    ipmap.setdefault(m, l["ipaddr"])
                if l.get("hostname"):
                    names.setdefault(m, l["hostname"])
    snap["_ip"], snap["_names"] = ipmap, names
    for node in nodes:
        n, s = node.cfg, raw[node.cfg["id"]]
        root = is_root(n)
        out = {"id": n["id"], "ip": n["ip"], "parent": None if root else n.get("parent", "auto"),
               "role": "controller" if root else "agent", "radios": [], "online": True,
               "driver": n.get("driver", "mtk")}
        if "error" in s:
            out["online"] = False
            out["drawAnyway"] = root  # keep the root so the map still draws
            out["error"] = s["error"]
            snap["nodes"].append(out); continue
        blocks = split_markers(s.get("dmesg", ""))
        net = parse_netdev(s.get("netdev", ""))
        dt = now - node.prev_t if node.prev_t else None
        # CPU / mem / uptime
        cpu = parse_cpu(s.get("stat", ""))
        if cpu and node.prev_cpu:
            tot, idle = cpu[0] - node.prev_cpu[0], cpu[1] - node.prev_cpu[1]
            out["cpuPct"] = round(100 * (1 - idle / tot)) if tot > 0 else None
        node.prev_cpu = cpu
        mem = dict(re.findall(r"(\w+):\s+(\d+)", s.get("mem", "")))
        if "MemTotal" in mem and ("MemAvailable" in mem or "MemFree" in mem):
            out["memPct"] = round(100 * (1 - int(mem.get("MemAvailable", mem.get("MemFree"))) / int(mem["MemTotal"])))
        if s.get("uptime"):
            out["uptimeS"] = int(float(s["uptime"].split()[0]))
        # throughput per Wi-Fi interface from byte counters
        down = up = 0.0
        iwd = parse_iw_dev(s.get("iwdev", "")) if n.get("driver") == "iw" else {}
        aps = {ifc for _, ifc in iw_aps(n, iwd) if iwd.get(ifc, {}).get("type") != "AP/VLAN"}   # agents' backhaul is not "served"
        if dt and node.prev_net:
            out["_ifRate"] = {ifc: (max(0, tx - node.prev_net[ifc][1]) * 8 / dt / 1e6, max(0, rx - node.prev_net[ifc][0]) * 8 / dt / 1e6)
                              for ifc, (rx, tx) in net.items() if ifc in node.prev_net}   # (down to the port, up from it)
            for ifc, (rx, tx) in net.items():
                fh = (ifc in aps) if n.get("driver") == "iw" else re.match(r"^ra[ix]?\d+$|^rax\d+$", ifc)
                if fh and ifc in node.prev_net:
                    prx, ptx = node.prev_net[ifc]
                    down += max(0, tx - ptx) * 8 / dt / 1e6
                    up += max(0, rx - prx) * 8 / dt / 1e6
            out["servedDownMbps"], out["servedUpMbps"] = round(down, 2), round(up, 2)
        # clients per radio
        if n.get("driver") == "iw":
            build_iw(n, node, s, snap, out, ipmap, names, dt)
            node.prev_net, node.prev_t = net, now
            snap["nodes"].append(out)
            continue
        for band, ifc in n.get("radios", {}).items():
            ents = parse_mactable(blocks.get(ifc, ""))
            stas = [e for e in ents if e["mode"].upper() == "STA"]
            out["radios"].append({"band": band, "ifname": ifc, "clients": len(stas)})
            for e in stas:
                snap["clients"].append({
                    "mac": e["mac"], "name": names.get(e["mac"], ""), "ip": ipmap.get(e["mac"], ""),
                    "node": n["id"], "band": band, "bw": e["bw"], "std": std_of(e["phyModeTx"]),
                    "nss": e["nss"], "mcs": e["mcs"], "rssi": e["rssi"], "rssiChains": e["rssiChains"],
                    "phyDownMbps": e["phyDownMbps"], "phyUpMbps": e["phyUpMbps"],
                    "connectedS": e["connectedS"], "powerSave": e["psm"] == "1",
                    "downMbps": 0, "upMbps": 0})
        # backhaul: an APCLI entry in the agent's own table means Wi-Fi backhaul
        bh = {"type": "wired", "linkMbps": 1000}
        for ifc in n.get("apcli", []):
            for e in parse_mactable(blocks.get(ifc, "")):
                if "CLI" in e["mode"].upper() and e["rssi"] is not None:
                    bh = {"type": "wifi", "band": "2.4G" if ifc == "apcli0" else "5G", "ifname": ifc,
                          "rssi": e["rssi"], "phyRateMbps": e["phyDownMbps"], "phyUpMbps": e["phyUpMbps"],
                          "mcs": e["mcs"], "nss": e["nss"], "bw": e["bw"], "mac": e["mac"]}
        if n.get("backhaul") in ("wired", "wifi") and n.get("backhaul") != bh["type"]:
            bh["type"] = n["backhaul"]
        if not root:
            out["backhaul"] = bh
        node.prev_net, node.prev_t = net, now
        snap["nodes"].append(out)
    resolve_topology(cfg, nodes, raw, snap)
    return snap


BH_SEEN = {}  # node id -> {bSTA mac: station fields} on that node's backhaul BSS


def is_root(n):
    """The gateway: "root": true, or "parent": null written out. A node without a "parent" key is an agent ("auto")."""
    return bool(n.get("root")) or ("parent" in n and n["parent"] in (None, "", "none"))


def normalize_cfg(cfg):
    """Exactly one root: the first node marked as root, else the first node in lab.json. Everything else is an agent."""
    nodes = cfg.get("nodes") or []
    roots = [n for n in nodes if is_root(n)]
    root = roots[0] if roots else (nodes[0] if nodes else None)
    for n in nodes:
        if n is root:
            n["parent"] = None
        elif is_root(n) or "parent" not in n:
            if is_root(n):
                print(f"lab.json: {n['id']} is also marked as the gateway; treating it as an agent (gateway = {root['id']})")
            n["parent"], n["root"] = "auto", False
    return cfg


# ---------------------------------------------------------------- topology + wired clients
WIFI_IF = re.compile(r"^(ra|rax|rai|apcli|apclix|wlan|wl\d|wds|mesh|ath|phy|wifi|mld)", re.I)


def parse_ifaddr(text):
    """'eth0 aa:bb:..' lines -> {ifname: mac} (zero / loopback MACs dropped)."""
    out = {}
    for line in (text or "").splitlines():
        f = line.split()
        if len(f) == 2 and MAC.match(f[1]) and f[1] != "00:00:00:00:00:00":
            out[f[0]] = f[1].lower()
    return out


def parse_fdb(sec):
    """Bridge table from 'bridge fdb show' or 'brctl showmacs' -> [(mac, port, local, ageing_s|None)]."""
    out = []
    for line in (sec.get("fdb") or "").splitlines():
        f = line.split()
        if len(f) >= 3 and MAC.match(f[0]) and "dev" in f and "master" in f:
            out.append((f[0].lower(), f[f.index("dev") + 1], "permanent" in f, None))
    if out:
        return out
    ports = {}
    for line in (sec.get("brports") or "").splitlines():
        f = line.split()
        if len(f) == 2:
            try:
                ports[int(f[1], 0)] = f[0]
            except ValueError:
                pass
    for line in (sec.get("brmacs") or "").splitlines():
        f = line.split()
        if len(f) >= 4 and f[0].isdigit() and MAC.match(f[1]):
            out.append((f[1].lower(), ports.get(int(f[0]), "port" + f[0]), f[2] == "yes", num(f[3])))
    return out


def _oct(m):
    return [int(x, 16) for x in m.split(":")]


def mac_owner(mac, node_macs):
    """Node that owns this MAC: exact, else the same unit by MAC adjacency (bytes 2-5 equal, last byte within 16,
    first byte equal or locally administered)."""
    mac = (mac or "").lower()
    if not MAC.match(mac):
        return None
    for nid, ms in node_macs.items():
        if mac in ms:
            return nid
    o, best = _oct(mac), (None, 99)
    for nid, ms in node_macs.items():
        for m in ms:
            q = _oct(m)
            same_first = (o[0] | 2) == (q[0] | 2) or (o[0] & 2) or (q[0] & 2)   # 92:f0:.. / a6:f0:.. are VAPs of 90:f0:..
            if o[1:5] == q[1:5] and same_first and abs(o[5] - q[5]) <= 16 and abs(o[5] - q[5]) < best[1]:
                best = (nid, abs(o[5] - q[5]))
    return best[0]


def _nearest(cands, portsets):
    """cands: [(node, port)]; the nearest is the one whose port toward the MAC holds no other candidate."""
    ids = {c[0] for c in cands}
    for nid, port in cands:
        if not (portsets.get(nid, {}).get(port, set()) & (ids - {nid})):
            return nid, port
    return cands[0] if cands else (None, None)


def classify(nodes):
    """Star / Daisy / Hybrid + backhaul media (E all Ethernet, W all Wi-Fi, X mixed), like the topology guide IDs."""
    root = next((o for o in nodes if o["role"] == "controller"), None)
    agents = [o for o in nodes if o["role"] != "controller" and o.get("online") and o.get("parent")]
    if not root or not agents:
        return {"shape": "Single", "media": "", "id": "ONT"}
    kids = {}
    for a in agents:
        kids.setdefault(a["parent"], []).append(a["id"])
    if all(a["parent"] == root["id"] for a in agents):
        shape, sid = "Star", "S"
    elif all(len(v) <= 1 for v in kids.values()):
        shape, sid = "Daisy", "D"
    else:
        shape, sid = "Hybrid", "H"
    media = {(a.get("backhaul") or {}).get("type") for a in agents}
    m = "E" if media == {"wired"} else "W" if media == {"wifi"} else "X"
    return {"shape": shape, "media": {"E": "Ethernet", "W": "Wi-Fi", "X": "Mixed"}[m], "id": f"{sid}-{m}",
            "chain": " / ".join(f"{a['parent']}→{a['id']}" for a in agents)}


def controller_view(cfg, cfgs, raw, snap, node_macs, outs, root):
    """Agents, their clients and LAN neighbours from the ONT's EasyMesh controller (/tmp/topology_json).
    Fills in agents the hub cannot log in to (or that are not in lab.json); returns {node id: (parent id, backhaul)}."""
    sec = raw.get(root) or {}
    topo = rtkmap.parse_topology(sec.get("meshtopo", ""))
    if not topo["raw_ok"] or len(topo["devices"]) < 2:
        nwa = nwamesh.parse_nwa(sec.get("meshnwa", ""))
        if nwa["raw_ok"] and nwa["devices"]:
            topo = nwa
    if not topo["raw_ok"]:
        return {}
    snap["controller"] = {"agents": max(0, len(topo["devices"]) - 1), "status": (sec.get("mapstatus") or "").strip()}
    have = {c["mac"] for c in snap["clients"]}
    ids, res = {}, {}
    by_ip = {c.get("ip"): i for i, c in cfgs.items() if c.get("ip")}
    for d in topo["devices"]:
        nid = root if d["depth"] == 0 else (mac_owner(d["mac"], node_macs) or by_ip.get(d["ip"]))
        if d["depth"] and nid and nid in outs and not outs[nid].get("online"):
            outs[nid].update(online=True, viaController=True, error=None, macs=[d["mac"]])   # in lab.json but no SSH
            node_macs.setdefault(nid, set()).add(d["mac"])
        if d["depth"] and not nid:                       # agent not in lab.json: draw it from the controller's data
            nid = "Agent-" + d["mac"][-5:].replace(":", "").upper()
            snap["nodes"].append({"id": nid, "ip": d["ip"] or snap.get("_ip", {}).get(d["mac"], ""), "role": "agent", "parent": None,
                                  "online": True, "radios": [], "viaController": True, "macs": [d["mac"]], "driver": "controller"})
            outs[nid] = snap["nodes"][-1]
            node_macs[nid] = {d["mac"]}
        ids[d["mac"]] = nid
        if d["depth"]:
            outs[nid].update(model=d.get("model"), serial=d.get("serial"), alMac=d["mac"], firmware=d.get("version"))
            NWA_METER.apply(d["mac"], d["backhaul"], time.time() * 1000)
            res[nid] = (ids.get(d["parent"], root), d["backhaul"])
            if outs[nid].get("viaController"):
                outs[nid]["parent"] = res[nid][0]
        ssh_ok = nid in raw and "error" not in raw[nid]
        if ssh_ok and d["depth"]:
            continue                                     # the node's own tables are better
        for st in d["stations"]:
            if st["mac"] in have or mac_owner(st["mac"], node_macs):
                continue
            have.add(st["mac"])
            snap["clients"].append({"mac": st["mac"], "node": nid, "band": st["band"], "rssi": st["rssi"], "bssid": st["bssid"],
                                    "phyDownMbps": st["phyDownMbps"], "phyUpMbps": st["phyUpMbps"], "connectedS": st["connectedS"],
                                    "downMbps": st.get("downMbps"), "upMbps": st.get("upMbps"), "btm": st.get("btm"),
                                    "ip": snap.get("_ip", {}).get(st["mac"], ""), "name": snap.get("_names", {}).get(st["mac"], ""),
                                    "medium": "wifi", "via": "controller"})
        for m in d["lan"]:
            if m in have or mac_owner(m, node_macs):
                continue
            have.add(m)
            snap["clients"].append({"mac": m, "node": nid, "medium": "ethernet", "band": "LAN", "rssi": None, "via": "controller",
                                    "ip": snap.get("_ip", {}).get(m, ""), "name": snap.get("_names", {}).get(m, "")})
    return res


def resolve_topology(cfg, nodes, raw, snap):
    outs = {o["id"]: o for o in snap["nodes"]}
    cfgs = {x.cfg["id"]: x.cfg for x in nodes}
    root = next((o["id"] for o in snap["nodes"] if o["role"] == "controller"), None)
    node_macs, fdbs = {}, {}
    for nid, c in cfgs.items():   # MACs given in lab.json count even when the node can't be reached
        node_macs[nid] = {m.lower() for m in ([c.get("mac")] if c.get("mac") else []) + list(c.get("macs", [])) + ([c["bstaMac"]] if c.get("bstaMac") else [])}
    for nid, c in cfgs.items():   # the MAC the ONT's ARP/DHCP table has for a node's IP is that node too (agent host MAC)
        if c.get("ip") and not is_root(c):
            node_macs[nid] |= {m for m, ip in snap.get("_ip", {}).items() if ip == c["ip"]}
    for nid, sec in raw.items():
        if "error" in sec:
            continue
        ifs = parse_ifaddr(sec.get("ifaddr"))
        outs[nid]["macs"] = sorted(set(ifs.values()))
        node_macs[nid] |= set(ifs.values())
        fdbs[nid] = parse_fdb(sec)
    # Wi-Fi "clients" that are really other nodes = Wi-Fi backhaul links
    bh_sta = {}
    keep = []
    for c in snap["clients"]:
        owner = mac_owner(c["mac"], node_macs)
        if owner and owner != c["node"]:
            bh_sta[owner] = c
        else:
            keep.append(c)
    snap["clients"] = keep
    ctl = controller_view(cfg, cfgs, raw, snap, node_macs, outs, root)
    # after the controller view, which knows every agent's MACs: only truly unknown 4-address stations become Agent-XXXX
    for nid, bl in list(BH_SEEN.items()):
        for mac in bl:
            if not mac_owner(mac, node_macs) and nid in outs:   # agent not in lab.json: draw it from its backhaul link
                aid = "Agent-" + mac[-5:].replace(":", "").upper()
                outs[aid] = {"id": aid, "ip": "", "role": "agent", "parent": None, "online": True, "radios": [], "viaGateway": True,
                             "macs": [mac], "driver": "seen"}
                snap["nodes"].append(outs[aid]); node_macs[aid] = {mac}
    for nid, bl in BH_SEEN.items():
        for mac, st in bl.items():
            owner = mac_owner(mac, node_macs)
            if owner and owner != nid and owner not in bh_sta:
                bh_sta[owner] = {"mac": mac, "node": nid, "band": "5G", "rssi": st.get("signal"),
                                 "phyDownMbps": st.get("tx", {}).get("mbps"), "phyUpMbps": st.get("rx", {}).get("mbps"),
                                 "mcs": st.get("tx", {}).get("mcs"), "nss": st.get("tx", {}).get("nss"), "bw": st.get("tx", {}).get("bw"),
                                 "downMbps": st.get("downMbps"), "upMbps": st.get("upMbps")}
    arp_ok = set()     # IPs the gateway has a complete ARP entry for: the node is alive even if its SSH is closed
    for line in (raw.get(root, {}).get("arp") or "").splitlines()[1:]:
        f = line.split()
        if len(f) >= 4 and f[2] == "0x2":
            arp_ok.add(f[0])
    for nid, o in outs.items():
        if nid != root and not o.get("online") and (nid in bh_sta or cfgs.get(nid, {}).get("ip") in arp_ok):
            o.update(online=True, viaGateway=True, error=None)
    # per node: port -> nodes learned there; uplink port = where the root is learned
    portsets, uplink = {}, {}
    for nid, fdb in fdbs.items():
        ps = portsets.setdefault(nid, {})
        for mac, port, local, age in fdb:
            if local:
                continue
            ow = mac_owner(mac, node_macs)
            if ow and ow != nid:
                ps.setdefault(port, set()).add(ow)
                if ow == root and nid != root:
                    uplink[nid] = port
    # bridge ports that carry an agent's Wi-Fi backhaul (its backhaul STA is learned there): never an Ethernet port
    wifi_port = {}
    for nid, fdb in fdbs.items():
        for mac, port, local, age in fdb:
            for ag, st in bh_sta.items():
                if st.get("node") == nid and st.get("mac") == mac:
                    wifi_port[(nid, port)] = ag

    def wired_port(nid, port):
        if (nid, port) in wifi_port:
            return False
        lan = cfgs.get(nid, {}).get("lanPorts")
        if lan:
            return port in lan
        return not WIFI_IF.match(port) and not port.startswith("br") and port != uplink.get(nid)
    # parents
    for nid, o in list(outs.items()):
        if nid == root:
            continue
        if o.get("viaController"):
            o["backhaul"] = dict(ctl.get(nid, (None, {}))[1] or {"type": "unknown"}, detectedBy="EasyMesh controller topology")
            st = bh_sta.get(nid)
            if st and o["backhaul"].get("type") in ("wifi", "unknown") and o["backhaul"].get("rssi") is None:
                o["backhaul"].update(type="wifi", rssi=st.get("rssi"), seenBy=st["node"])   # as the parent's radio hears it
                o["backhaul"].setdefault("phyRateMbps", st.get("phyDownMbps"))
            if st and st.get("downMbps") is not None:       # the parent's counters for this link beat the controller's
                o["backhaul"].update(downMbps=st["downMbps"], upMbps=st.get("upMbps"))
            par = ctl.get(nid, (None,))[0]
            if o["backhaul"].get("type") == "wifi" and o["backhaul"].get("rssi") is None and par:
                o["backhaul"]["rssiNote"] = (f"Only {par}'s radio measures this link, and the hub cannot log in to {par}; "
                                             "the gateway's mesh file gives the link rate but no RSSI")
            continue
        want = cfgs.get(nid, {}).get("backhaul", "auto")
        conf_parent = cfgs.get(nid, {}).get("parent", "auto")
        bh = o.get("backhaul") or {"type": "unknown"}
        parent, how = None, ""
        if want != "wired":
            if bh.get("type") == "wifi" and bh.get("mac"):
                parent, how = mac_owner(bh["mac"], node_macs), "apcli uplink"
            if not parent and nid in bh_sta:
                st = bh_sta[nid]
                parent, how = st["node"], "backhaul STA on " + st["node"]
                bh = {"type": "wifi", "band": st.get("band"), "rssi": st.get("rssi"), "phyRateMbps": st.get("phyDownMbps"),
                      "phyUpMbps": st.get("phyUpMbps"), "mcs": st.get("mcs"), "nss": st.get("nss"), "bw": st.get("bw"),
                      "mac": st.get("mac"), "seenBy": st["node"]}
            elif parent and nid in bh_sta and bh.get("rssi") is None:
                bh["rssi"] = bh_sta[nid].get("rssi")
            if nid in bh_sta and bh.get("type") == "wifi" and bh_sta[nid].get("downMbps") is not None:
                bh.setdefault("downMbps", bh_sta[nid]["downMbps"]); bh.setdefault("upMbps", bh_sta[nid].get("upMbps"))
        if not parent and want != "wifi":
            cands = [(p, port) for p, fdb in fdbs.items() if p != nid
                     for mac, port, local, age in fdb
                     if not local and mac_owner(mac, {nid: node_macs.get(nid, set())}) == nid and wired_port(p, port)]
            cands = list(dict.fromkeys(cands))
            if cands:
                parent, port = _nearest(cands, portsets)
                how = f"bridge table of {parent} ({port})"
                bh = {"type": "wired", "linkMbps": 1000, "port": port}
        if not parent and want != "wifi":   # learned behind another agent's Wi-Fi backhaul port: that agent is upstream
            behind = [wifi_port[(p, port)] for p, fdb in fdbs.items() for mac, port, local, age in fdb
                      if (p, port) in wifi_port and wifi_port[(p, port)] != nid and not local
                      and mac_owner(mac, {nid: node_macs.get(nid, set())}) == nid]
            if behind and nid not in ctl:
                parent, how = behind[0], f"behind {behind[0]}'s Wi-Fi backhaul (bridge table)"
                bh = {"type": "unknown"}
        if not parent and nid in ctl:
            parent, bh0 = ctl[nid]
            how = "EasyMesh controller topology"
            if bh0:
                bh = dict(bh, **bh0)
        if not parent and conf_parent not in ("auto", None, ""):
            parent, how = conf_parent, "lab.json"
        if not parent:
            parent, how = root, "assumed (no backhaul seen)"
            bh = {"type": bh.get("type", "unknown") if bh.get("type") != "wired" else "unknown"}
        if want in ("wired", "wifi"):
            bh["type"] = want
        bh["detectedBy"] = how
        o["parent"], o["backhaul"] = parent, bh
    # wired clients: non-node MACs on LAN ports, attached to the nearest node
    wifi_macs = {c["mac"] for c in snap["clients"]}
    seen = {}
    for p, fdb in fdbs.items():
        for mac, port, local, age in fdb:
            if local or mac in wifi_macs or mac_owner(mac, node_macs) or _oct(mac)[0] & 1:
                continue
            if age is not None and age > cfg.get("wiredAgeS", 120):
                continue
            if wired_port(p, port):
                seen.setdefault(mac, []).append((p, port))
    ipmap = {c["mac"]: c.get("ip") for c in snap["clients"]}
    for mac, cands in seen.items():
        p, port = _nearest(list(dict.fromkeys(cands)), portsets)
        behind = portsets.get(p, {}).get(port, set())
        snap["clients"].append({"mac": mac, "node": p, "medium": "ethernet", "port": port, "band": "LAN",
                                "ip": snap.get("_ip", {}).get(mac, ipmap.get(mac, "")), "name": snap.get("_names", {}).get(mac, ""),
                                "rssi": None, "behind": sorted(behind) if behind else None})
    wired_rates(snap, outs, fdbs, wired_port, portsets)
    for c in snap["clients"]:
        c.setdefault("medium", "wifi")
    snap.pop("_ip", None); snap.pop("_names", None)
    for o in outs.values():
        o.pop("_ifRate", None)
    for nid, o in outs.items():   # every MAC known to belong to a node, so the hub never reports a node as a client
        o["macs"] = sorted(set(o.get("macs") or []) | node_macs.get(nid, set()))
    snap["topology"] = classify(snap["nodes"])


BSS_MAP = {}  # bssid -> (node id, band), for the controller's meshlog


NWA_METER = nwamesh.LinkMeter()


def if_rate(o, port):
    """(down, up) Mb/s through a bridge port. For a VLAN port (eth1.0) the parent device (eth1) is read too, since
    some switch drivers count the traffic there only."""
    r = o.get("_ifRate") or {}
    c = [x for x in (r.get(port), r.get(port.split(".")[0]) if "." in port else None) if x]
    return max(c, key=sum) if c else None


def wired_rates(snap, outs, fdbs, wired_port, portsets):
    """Traffic of wired clients from their bridge port's byte counters (a port with one client = that client's rate),
    added to what the node serves. Agents seen only through the controller: their link traffic minus their children's."""
    per_port = {}
    for c in snap["clients"]:
        if c.get("medium") == "ethernet" and c.get("port"):
            per_port.setdefault((c["node"], c["port"]), []).append(c)
    for nid, o in outs.items():
        if not o.get("_ifRate"):
            continue
        ports = {port for _, port, local, _ in fdbs.get(nid, []) if not local and wired_port(nid, port)}
        ports |= {port for (p, port) in per_port if p == nid}
        dn = up = 0.0
        for port in ports:
            if portsets.get(nid, {}).get(port):       # another node is behind this port: its traffic is not served here
                continue
            r = if_rate(o, port)
            if not r:
                continue
            dn, up = dn + r[0], up + r[1]
            cs = per_port.get((nid, port), [])
            for c in cs:
                if len(cs) == 1:
                    c["downMbps"], c["upMbps"] = round(r[0], 2), round(r[1], 2)
                else:
                    c["portDownMbps"], c["portUpMbps"], c["portShared"] = round(r[0], 2), round(r[1], 2), len(cs)
        if o.get("servedDownMbps") is not None or dn or up:
            o["servedDownMbps"] = round((o.get("servedDownMbps") or 0) + dn, 2)
            o["servedUpMbps"] = round((o.get("servedUpMbps") or 0) + up, 2)
    for nid, o in outs.items():
        bh = o.get("backhaul") or {}
        if o.get("viaController") and bh.get("downMbps") is not None:
            kids = [k.get("backhaul") or {} for k in outs.values() if k.get("parent") == nid]
            o["servedDownMbps"] = round(max(0.0, bh["downMbps"] - sum(k.get("downMbps") or 0 for k in kids)), 2)
            o["servedUpMbps"] = round(max(0.0, (bh.get("upMbps") or 0) - sum(k.get("upMbps") or 0 for k in kids)), 2)
            o["servedFrom"] = "backhaul counters"


def build_iw(n, node, s, snap, out, ipmap, names, dt):
    BH_SEEN[n["id"]] = {}
    dev = parse_iw_dev(s.get("iwdev", ""))
    aps = iw_aps(n, dev)
    bands = {ifc: band for band, ifc in aps}
    for ifc, d in dev.items():
        if d.get("addr"):
            BSS_MAP[d["addr"]] = (n["id"], bands.get(ifc) or band_of(d.get("freq")) or ("backhaul" if ifc in n.get("backhaulBss", []) else ""))
    for band, ifc in aps:
        d = dev.get(ifc, {})
        sv = parse_iw_survey(s.get("survey_" + ifc, ""), d.get("freq"))
        util = None
        pv = node.prev_survey.get(ifc)
        if sv.get("active") and sv.get("busy") is not None:
            if pv and sv["active"] > pv["active"]:
                util = 100 * (sv["busy"] - pv["busy"]) / (sv["active"] - pv["active"])
            else:
                util = 100 * sv["busy"] / sv["active"]
            node.prev_survey[ifc] = sv
        stas = parse_iw_stations(s.get("sta_" + ifc, ""))
        if dev.get(ifc, {}).get("type") == "AP/VLAN":      # 4-address link = an agent's backhaul STA, not a client
            for mac, st in stas.items():                  # traffic over that link, from the station's byte counters
                prev = node.prev_sta.get(mac)
                if prev and dt and "tx bytes" in st and "tx bytes" in prev:
                    st["downMbps"] = round(max(0, st["tx bytes"] - prev["tx bytes"]) * 8 / dt / 1e6, 2)
                    st["upMbps"] = round(max(0, st.get("rx bytes", 0) - prev.get("rx bytes", 0)) * 8 / dt / 1e6, 2)
                node.prev_sta[mac] = st
            BH_SEEN.setdefault(n["id"], {}).update(stas)
            continue
        same = next((r for r in out["radios"] if r["band"] == band), None)
        if same:                           # another SSID (guest, backhaul) on a radio already listed: count its clients there
            same["clients"] += len(stas)
        else:
            out["radios"].append({"band": band, "ifname": ifc, "ssid": d.get("ssid"), "channel": d.get("channel"),
                                  "bw": d.get("width"), "txPowerDbm": d.get("txpower"), "noise": sv.get("noise"),
                                  "utilPct": round(util) if util is not None else None, "clients": len(stas)})
        if d.get("width") and not same:
            key = "fronthaulPhyMbps" if band == "5G" else "fronthaul24PhyMbps"
            out[key] = n.get(key) or PHY_2X2.get(d["width"], 1201)
        for mac, st in stas.items():
            prev = node.prev_sta.get(mac)
            dn = upm = None  # this ONT's driver reports no per-station byte counters
            if prev and dt and "tx bytes" in st and "tx bytes" in prev:
                dn = max(0, st.get("tx bytes", 0) - prev.get("tx bytes", 0)) * 8 / dt / 1e6
                upm = max(0, st.get("rx bytes", 0) - prev.get("rx bytes", 0)) * 8 / dt / 1e6
            node.prev_sta[mac] = st
            tx, rx = st.get("tx", {}), st.get("rx", {})
            pk = st.get("tx packets", 0)
            snap["clients"].append({
                "mac": mac, "name": names.get(mac, ""), "ip": ipmap.get(mac, ""), "node": n["id"],
                "band": band, "channel": d.get("channel"), "bw": tx.get("bw"), "std": tx.get("std"),
                "nss": tx.get("nss"), "mcs": tx.get("mcs"), "rssi": st.get("signal"), "rssiChains": st.get("chains"),
                "snr": (st["signal"] - sv["noise"]) if st.get("signal") is not None and sv.get("noise") else None,
                "phyDownMbps": tx.get("mbps"), "phyUpMbps": rx.get("mbps"),
                "downMbps": round(dn, 2) if dn is not None else None, "upMbps": round(upm, 2) if upm is not None else None,
                "retryPct": round(100 * st["tx retries"] / pk, 1) if pk and "tx retries" in st else None,
                "txFailed": st.get("tx failed"), "txPackets": pk or None,
                "connectedS": st.get("connected"), "inactiveMs": st.get("inactive time")})
    for ifc in n.get("backhaulBss", []):
        for mac, st in parse_iw_stations(s.get("sta_" + ifc, "")).items():
            BH_SEEN[n["id"]][mac] = st
    if BH_SEEN[n["id"]]:
        out["backhaulStations"] = {m: st.get("signal") for m, st in BH_SEEN[n["id"]].items()}



def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--config", default="lab.json")
    ap.add_argument("--init", action="store_true", help="write an example lab.json")
    ap.add_argument("--parse", help="parse a saved dmesg/stainfo text file and print JSON")
    ap.add_argument("--once", action="store_true", help="collect one snapshot and exit")
    a = ap.parse_args()
    if a.init:
        pathlib.Path(a.config).write_text(json.dumps(EXAMPLE, indent=2))
        print("Wrote", a.config, "- edit IPs, passwords and parents, then run without --init"); return
    if a.parse:
        text = pathlib.Path(a.parse).read_text(errors="replace")
        blocks = re.split(r"Dump MacTable entries info", text)
        print(json.dumps(parse_mactable(blocks[-1] if len(blocks) > 1 else text), indent=2)); return
    try:
        import paramiko  # noqa: F401
    except ImportError:
        sys.exit("paramiko is missing: run  pip install paramiko")
    cfg = normalize_cfg(json.loads(pathlib.Path(a.config).read_text()))
    nodes = [Node(n) for n in cfg["nodes"]]
    outp = pathlib.Path(cfg.get("output", "snapshot.json"))
    print(f"Collecting from {len(nodes)} nodes every {cfg.get('interval', 5)} s -> {outp.resolve()}")
    while True:
        t0 = time.time()
        raw = {n.cfg["id"]: n.poll() for n in nodes}
        snap = build(cfg, nodes, raw)
        tmp = outp.with_suffix(".tmp")
        tmp.write_text(json.dumps(snap, indent=1))
        tmp.replace(outp)
        errs = [f"{k}: {v['error']}" for k, v in raw.items() if "error" in v]
        topo = snap.get("topology", {})
        print(time.strftime("%H:%M:%S"), topo.get("id", ""), topo.get("chain", ""), f"{len(snap['clients'])} clients",
              ("ERR " + "; ".join(errs)) if errs else "")
        if a.once:
            break
        time.sleep(max(0.5, cfg.get("interval", 5) - (time.time() - t0)))


if __name__ == "__main__":
    main()
