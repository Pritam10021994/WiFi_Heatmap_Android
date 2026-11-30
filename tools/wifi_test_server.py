#!/usr/bin/env python3
"""
WTH1 throughput server for the ONT WiFi Heatmap app (Test Case 2).

Run it on a PC/laptop that is WIRED to an ONT LAN port, then in the Android app
Settings → Throughput → "LAN server" enter this PC's IP (shown at start-up).

    python3 wifi_test_server.py            # listens on 0.0.0.0:5299
    python3 wifi_test_server.py --port 6000

Protocol (one TCP connection per stream):
    client -> "WTH1 DOWN <ms>\\n"   server -> "OK\\n" + random data for <ms>, then close
    client -> "WTH1 UP <ms>\\n"     server -> "OK\\n", reads until EOF, -> "RESULT <bytes> <ms>\\n"

Pure standard library, Python 3.7+.
"""
import argparse
import os
import socket
import threading
import time

CHUNK = 64 * 1024
MAX_MS = 60_000
PAYLOAD = os.urandom(CHUNK)
stats_lock = threading.Lock()
stats = {"active": 0, "down_bytes": 0, "up_bytes": 0}


def read_line(sock, limit=256):
    data = bytearray()
    while len(data) < limit:
        b = sock.recv(1)
        if not b:
            return None if not data else data.decode(errors="replace")
        if b == b"\n":
            return data.decode(errors="replace")
        data += b
    return data.decode(errors="replace")


def handle(conn, addr):
    with stats_lock:
        stats["active"] += 1
    try:
        conn.settimeout(10)
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        line = read_line(conn)
        parts = (line or "").strip().split()
        if len(parts) < 3 or parts[0] != "WTH1":
            conn.sendall(b"ERR bad request\n")
            return
        try:
            ms = max(100, min(MAX_MS, int(parts[2])))
        except ValueError:
            conn.sendall(b"ERR bad duration\n")
            return
        direction = parts[1].upper()
        if direction == "DOWN":
            conn.sendall(b"OK\n")
            end = time.monotonic() + ms / 1000.0
            sent = 0
            while time.monotonic() < end:
                conn.sendall(PAYLOAD)
                sent += len(PAYLOAD)
            with stats_lock:
                stats["down_bytes"] += sent
            print(f"[{time.strftime('%H:%M:%S')}] DOWN {addr[0]}  {sent * 8 / ms / 1000:.1f} Mbps")
        elif direction == "UP":
            conn.sendall(b"OK\n")
            conn.settimeout(ms / 1000.0 + 10)
            total, first = 0, None
            while True:
                try:
                    b = conn.recv(CHUNK)
                except socket.timeout:
                    break
                if not b:
                    break
                if first is None:
                    first = time.monotonic()
                total += len(b)
            dur = int((time.monotonic() - first) * 1000) if first else 0
            conn.sendall(f"RESULT {total} {dur}\n".encode())
            with stats_lock:
                stats["up_bytes"] += total
            if dur:
                print(f"[{time.strftime('%H:%M:%S')}] UP   {addr[0]}  {total * 8 / dur / 1000:.1f} Mbps")
        else:
            conn.sendall(b"ERR bad direction\n")
    except (OSError, socket.timeout):
        pass
    finally:
        with stats_lock:
            stats["active"] -= 1
        try:
            conn.close()
        except OSError:
            pass


def local_ips():
    ips = set()
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ips.add(s.getsockname()[0])
        s.close()
    except OSError:
        pass
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    return sorted(i for i in ips if not i.startswith("127."))


def main():
    ap = argparse.ArgumentParser(description="WTH1 throughput server for ONT WiFi Heatmap")
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=5299)
    args = ap.parse_args()

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((args.host, args.port))
    srv.listen(128)
    print(f"WTH1 throughput server listening on {args.host}:{args.port}")
    for ip in local_ips():
        print(f"  -> enter  {ip}  in the app (Settings → Throughput → LAN server)")
    try:
        while True:
            conn, addr = srv.accept()
            threading.Thread(target=handle, args=(conn, addr), daemon=True).start()
    except KeyboardInterrupt:
        print("\nbye")
    finally:
        srv.close()


if __name__ == "__main__":
    main()
